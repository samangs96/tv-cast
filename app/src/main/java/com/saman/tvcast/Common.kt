package com.saman.tvcast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Socket

/** Wire protocol shared by the sender (phone/tablet) and the receiver (TV box). */
object Proto {
    const val PORT = 47800
    const val SERVICE_TYPE = "_tvcast._tcp"

    const val HELLO = 1      // JSON {name, kind}
    const val VCONFIG = 2    // int width, int height
    const val VFRAME = 3     // long ptsUs, byte flags, H.264 data
    const val AUDIO = 4      // raw PCM, 48 kHz stereo 16-bit
    const val PLAY = 5       // JSON {url, title, sub?, subMime?}
    const val CMD = 6        // UTF-8 text command
    const val STATUS = 7     // JSON {pos, dur, playing, state}
    const val BYE = 8

    const val FLAG_KEY = 1
    const val FLAG_CONFIG = 2

    const val SAMPLE_RATE = 48000
    const val AUDIO_CHUNK = 3840 // 20 ms of 48 kHz stereo 16-bit
    const val MAX_MSG = 16 * 1024 * 1024
}

class Msg(val type: Int, val data: ByteArray)

/** A framed message connection: [type:1][length:4][payload]. Writes are thread-safe. */
class Link(private val socket: Socket) : Closeable {
    private val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 1 shl 16))
    private val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 1 shl 16))

    @Volatile
    var closed = false
        private set

    val localAddress get() = socket.localAddress

    init {
        socket.tcpNoDelay = true
    }

    fun read(): Msg {
        val type = input.readUnsignedByte()
        val len = input.readInt()
        if (len < 0 || len > Proto.MAX_MSG) throw IOException("bad message length $len")
        val buf = ByteArray(len)
        input.readFully(buf)
        return Msg(type, buf)
    }

    fun send(type: Int, data: ByteArray, off: Int = 0, len: Int = data.size) {
        synchronized(output) {
            output.writeByte(type)
            output.writeInt(len)
            output.write(data, off, len)
            output.flush()
        }
    }

    fun sendText(type: Int, text: String) = send(type, text.toByteArray(Charsets.UTF_8))

    fun sendConfig(width: Int, height: Int) {
        synchronized(output) {
            output.writeByte(Proto.VCONFIG)
            output.writeInt(8)
            output.writeInt(width)
            output.writeInt(height)
            output.flush()
        }
    }

    fun sendFrame(ptsUs: Long, flags: Int, data: ByteArray, len: Int) {
        synchronized(output) {
            output.writeByte(Proto.VFRAME)
            output.writeInt(9 + len)
            output.writeLong(ptsUs)
            output.writeByte(flags)
            output.write(data, 0, len)
            output.flush()
        }
    }

    override fun close() {
        closed = true
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }
}

/** Simple main-thread event bus between the services and SenderActivity. */
object Bus {
    private val main = Handler(Looper.getMainLooper())
    var onChange: (() -> Unit)? = null
    var onStatus: ((JSONObject) -> Unit)? = null

    fun changed() {
        main.post { onChange?.invoke() }
    }

    fun status(j: JSONObject) {
        main.post { onStatus?.invoke(j) }
    }
}

object Prefs {
    private fun p(ctx: Context) = ctx.getSharedPreferences("tvcast", Context.MODE_PRIVATE)

    fun mode(ctx: Context): String? = p(ctx).getString("mode", null)
    fun setMode(ctx: Context, mode: String?) = p(ctx).edit().putString("mode", mode).apply()

    fun mutePhone(ctx: Context): Boolean = p(ctx).getBoolean("mutePhone", true)
    fun setMutePhone(ctx: Context, v: Boolean) = p(ctx).edit().putBoolean("mutePhone", v).apply()

    fun lastHost(ctx: Context): String? = p(ctx).getString("host", null)
    fun lastName(ctx: Context): String = p(ctx).getString("hostName", null) ?: "TV"
    fun setLast(ctx: Context, host: String, name: String) =
        p(ctx).edit().putString("host", host).putString("hostName", name).apply()
}

object Util {
    fun localIps(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
    } catch (_: Exception) {
        emptyList()
    }

    fun deviceName(ctx: Context): String {
        val n = try {
            Settings.Global.getString(ctx.contentResolver, "device_name")
        } catch (_: Exception) {
            null
        }
        return if (n.isNullOrBlank()) Build.MODEL else n
    }

    fun displayName(ctx: Context, uri: Uri): String {
        val n = try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (_: Exception) {
            null
        }
        return n ?: (uri.lastPathSegment ?: "video")
    }

    fun formatTime(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, sec) else String.format("%02d:%02d", m, sec)
    }

    private val immutable = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0

    @Suppress("DEPRECATION")
    fun notification(ctx: Context, title: String, text: String, stopIntent: Intent): Notification {
        val channel = "cast"
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(channel, "پخش روی تلویزیون", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(ctx, channel) else Notification.Builder(ctx)
        val open = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, SenderActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or immutable
        )
        val stop = PendingIntent.getService(
            ctx, stopIntent.action.hashCode(), stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or immutable
        )
        return b.setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notif)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(R.drawable.ic_notif, "توقف", stop)
            .build()
    }
}

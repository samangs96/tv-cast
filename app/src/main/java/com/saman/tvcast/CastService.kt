package com.saman.tvcast

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import org.json.JSONObject
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Phone side of "send a video file": serves the file over HTTP and tells the TV to play it.
 * The TV plays it with its own player at full quality; this service relays remote-control commands.
 */
class CastService : Service() {

    companion object {
        const val ACTION_STOP = "com.saman.tvcast.STOP_CAST"
        const val EXTRA_HOST = "host"
        const val EXTRA_VIDEO = "video"
        const val EXTRA_SUB = "sub"
        const val EXTRA_TITLE = "title"

        @Volatile
        var running = false
            private set
        @Volatile
        var title: String = ""
            private set
        @Volatile
        private var instance: CastService? = null

        fun command(c: String) {
            instance?.sendCmd(c)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor()
    @Volatile
    private var link: Link? = null
    @Volatile
    private var http: FileHttpServer? = null
    @Volatile
    private var stopping = false
    @Volatile
    private var generation = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            sendCmd("stop")
            main.postDelayed({ stopSelf() }, 500)
            return START_NOT_STICKY
        }
        val host = intent?.getStringExtra(EXTRA_HOST)
        val video = intent?.getStringExtra(EXTRA_VIDEO)?.let { Uri.parse(it) }
        val sub = intent?.getStringExtra(EXTRA_SUB)?.let { Uri.parse(it) }
        val t = intent?.getStringExtra(EXTRA_TITLE) ?: "video"
        if (host == null || video == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val n = Util.notification(
            this, "در حال پخش روی تلویزیون", t,
            Intent(this, CastService::class.java).setAction(ACTION_STOP)
        )
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(2, n)
        }

        // A new video replaces the previous one.
        closeCurrent()
        val gen = ++generation
        running = true
        title = t
        instance = this
        Bus.changed()
        Thread({ run(gen, host, video, sub, t) }, "cast").start()
        return START_NOT_STICKY
    }

    private fun run(gen: Int, host: String, video: Uri, sub: Uri?, t: String) {
        var l: Link? = null
        try {
            val subData = sub?.let {
                try {
                    Subtitles.load(this, it)
                } catch (_: Exception) {
                    toast("زیرنویس خونده نشد، بدون زیرنویس پخش می‌شه")
                    null
                }
            }
            val s = Socket()
            s.connect(InetSocketAddress(host, Proto.PORT), 5000)
            s.keepAlive = true
            l = Link(s)
            link = l
            l.sendText(
                Proto.HELLO,
                JSONObject().put("name", Util.deviceName(this)).put("kind", "file").toString()
            )

            val ip = (l.localAddress as? Inet4Address)?.hostAddress
                ?: throw IOException("IPv4 address not found")
            val token = UUID.randomUUID().toString().replace("-", "").take(16)
            val srv = FileHttpServer(contentResolver, token, video, subData?.first)
            srv.start()
            http = srv

            val base = "http://$ip:${srv.port}/$token"
            val j = JSONObject().put("url", "$base/video").put("title", t)
            if (subData != null) j.put("sub", "$base/sub").put("subMime", subData.second)
            l.sendText(Proto.PLAY, j.toString())

            while (true) {
                val m = l.read()
                when (m.type) {
                    Proto.STATUS -> Bus.status(JSONObject(String(m.data, Charsets.UTF_8)))
                    Proto.BYE -> break
                }
            }
        } catch (e: Exception) {
            if (!stopping && gen == generation) {
                toast("ارتباط با تلویزیون برقرار نشد/قطع شد: ${e.message ?: ""}")
            }
        } finally {
            l?.close()
            if (gen == generation) main.post { stopSelf() }
        }
    }

    private fun sendCmd(c: String) {
        val l = link ?: return
        exec.execute {
            try {
                l.sendText(Proto.CMD, c)
            } catch (_: Exception) {
            }
        }
    }

    private fun closeCurrent() {
        val l = link
        link = null
        l?.close()
        http?.close()
        http = null
    }

    private fun toast(msg: String) {
        main.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show() }
    }

    override fun onDestroy() {
        stopping = true
        running = false
        instance = null
        generation++
        val l = link
        link = null
        exec.execute {
            try {
                l?.send(Proto.BYE, ByteArray(0))
            } catch (_: Exception) {
            }
            l?.close()
        }
        exec.shutdown()
        http?.close()
        http = null
        Bus.changed()
        super.onDestroy()
    }
}

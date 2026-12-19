package com.saman.tvcast

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** Runs on the TV box: waits for a phone/tablet and shows its screen or plays its video. */
class ReceiverActivity : Activity(), SurfaceHolder.Callback {

    private lateinit var root: FrameLayout
    private lateinit var idleView: View
    private lateinit var statusText: TextView
    private lateinit var surfaceView: SurfaceView
    private lateinit var playerView: PlayerView
    private var player: ExoPlayer? = null

    private val main = Handler(Looper.getMainLooper())
    private val sendExec = Executors.newSingleThreadExecutor()
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var session: Link? = null
    @Volatile
    private var surface: android.view.Surface? = null
    @Volatile
    private var destroyed = false
    private val decoder = VideoDecoder()

    private var nsd: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_receiver)

        root = findViewById(R.id.root)
        idleView = findViewById(R.id.idle)
        statusText = findViewById(R.id.status)
        surfaceView = findViewById(R.id.surface)
        playerView = findViewById(R.id.player)
        surfaceView.holder.addCallback(this)

        findViewById<TextView>(R.id.name).text = Util.deviceName(this)
        val ips = Util.localIps()
        findViewById<TextView>(R.id.ip).text =
            if (ips.isEmpty()) "به شبکه وصل نیست!" else "IP: " + ips.joinToString("  /  ")

        findViewById<Button>(R.id.btnChangeMode).setOnClickListener {
            Prefs.setMode(this, null)
            startActivity(Intent(this, MainActivity::class.java).putExtra("choose", true))
            finish()
        }
        startServer()
    }

    // ---------------------------------------------------------------- server

    private fun startServer() {
        thread(name = "server") {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(Proto.PORT))
                serverSocket = ss
                main.post { registerNsd() }
                while (!destroyed) {
                    val s = ss.accept()
                    s.keepAlive = true
                    val link = Link(s)
                    val old = session
                    session = link
                    old?.close()
                    thread(name = "session") { runSession(link) }
                }
            } catch (e: Exception) {
                if (!destroyed) main.post { statusText.text = "گیرنده شروع نشد: ${e.message}" }
            }
        }
    }

    private fun runSession(link: Link) {
        var pcm: PcmPlayer? = null
        try {
            val hello = link.read()
            if (hello.type != Proto.HELLO) throw IOException("bad hello")
            val name = JSONObject(String(hello.data, Charsets.UTF_8)).optString("name", "?")
            main.post { statusText.text = "وصل شد: $name" }

            while (!link.closed) {
                val m = link.read()
                when (m.type) {
                    Proto.VCONFIG -> {
                        val bb = ByteBuffer.wrap(m.data)
                        startMirror(bb.int, bb.int)
                    }
                    Proto.VFRAME -> {
                        val bb = ByteBuffer.wrap(m.data)
                        val pts = bb.long
                        val flags = bb.get().toInt()
                        decoder.feed(m.data, 9, m.data.size - 9, pts, flags)
                    }
                    Proto.AUDIO -> {
                        if (pcm == null) pcm = try { PcmPlayer() } catch (_: Exception) { null }
                        pcm?.write(m.data)
                    }
                    Proto.PLAY -> {
                        val j = JSONObject(String(m.data, Charsets.UTF_8))
                        main.post { startPlayback(j) }
                    }
                    Proto.CMD -> {
                        val c = String(m.data, Charsets.UTF_8)
                        main.post { handleCmd(c) }
                    }
                    Proto.BYE -> break
                }
            }
        } catch (_: Exception) {
            // connection closed
        } finally {
            pcm?.release()
            link.close()
            if (session === link) {
                session = null
                main.post { if (session == null) showIdle() }
            }
        }
    }

    // ---------------------------------------------------------------- mirror

    private fun startMirror(w: Int, h: Int) {
        main.post {
            stopPlayer()
            idleView.visibility = View.GONE
            playerView.visibility = View.GONE
            surfaceView.visibility = View.VISIBLE
            fitSurface(w, h)
        }
        val end = SystemClock.uptimeMillis() + 4000
        while (surface == null && SystemClock.uptimeMillis() < end) Thread.sleep(30)
        val s = surface ?: throw IOException("no surface")
        decoder.configure(w, h, s)
    }

    private fun fitSurface(w: Int, h: Int) {
        val pw = root.width
        val ph = root.height
        if (pw == 0 || ph == 0 || w == 0 || h == 0) return
        val scale = minOf(pw.toFloat() / w, ph.toFloat() / h)
        surfaceView.layoutParams =
            FrameLayout.LayoutParams((w * scale).toInt(), (h * scale).toInt(), Gravity.CENTER)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surface = holder.surface
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surface = null
        decoder.release()
    }

    // ---------------------------------------------------------------- video file

    private val statusTick = object : Runnable {
        override fun run() {
            val p = player ?: return
            sendStatus(p)
            main.postDelayed(this, 1000)
        }
    }

    private fun sendStatus(p: Player, error: String? = null) {
        val link = session ?: return
        val dur = if (p.duration == C.TIME_UNSET) 0L else p.duration
        val j = JSONObject()
            .put("pos", p.currentPosition)
            .put("dur", dur)
            .put("playing", p.isPlaying)
            .put("state", p.playbackState)
        if (error != null) j.put("error", error)
        val text = j.toString()
        sendExec.execute {
            try {
                link.sendText(Proto.STATUS, text)
            } catch (_: Exception) {
            }
        }
    }

    private fun startPlayback(j: JSONObject) {
        decoder.release()
        surfaceView.visibility = View.GONE
        idleView.visibility = View.GONE
        playerView.visibility = View.VISIBLE

        val p = player ?: ExoPlayer.Builder(this).build().also { np ->
            player = np
            playerView.player = np
            np.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    Toast.makeText(
                        this@ReceiverActivity, "پخش نشد: ${error.errorCodeName}", Toast.LENGTH_LONG
                    ).show()
                    sendStatus(np, error.errorCodeName)
                }
            })
        }
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setPreferredTextLanguage("fa")
            .build()

        val item = MediaItem.Builder().setUri(j.getString("url"))
        val sub = j.optString("sub", "")
        if (sub.isNotEmpty()) {
            item.setSubtitleConfigurations(
                listOf(
                    MediaItem.SubtitleConfiguration.Builder(Uri.parse(sub))
                        .setMimeType(j.optString("subMime", MimeTypes.APPLICATION_SUBRIP))
                        .setLanguage("fa")
                        .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                        .build()
                )
            )
        }
        p.setMediaItem(item.build())
        p.prepare()
        p.playWhenReady = true
        playerView.requestFocus()
        main.removeCallbacks(statusTick)
        main.post(statusTick)
    }

    private fun handleCmd(c: String) {
        if (c == "stop") {
            endSession()
            return
        }
        val p = player ?: return
        when {
            c == "toggle" -> if (p.isPlaying) p.pause() else p.play()
            c == "play" -> p.play()
            c == "pause" -> p.pause()
            c.startsWith("seek:") -> c.substring(5).toLongOrNull()?.let { p.seekTo(it) }
            c.startsWith("rel:") -> c.substring(4).toLongOrNull()?.let {
                p.seekTo((p.currentPosition + it).coerceAtLeast(0))
            }
        }
        sendStatus(p)
    }

    private fun stopPlayer() {
        main.removeCallbacks(statusTick)
        player?.stop()
    }

    // ---------------------------------------------------------------- state

    /** Ends the current connection (tells the phone) and goes back to the waiting screen. */
    private fun endSession() {
        val link = session
        session = null
        if (link != null) {
            sendExec.execute {
                try {
                    link.send(Proto.BYE, ByteArray(0))
                } catch (_: Exception) {
                }
                link.close()
            }
        }
        showIdle()
    }

    private fun showIdle() {
        stopPlayer()
        decoder.release()
        playerView.visibility = View.GONE
        surfaceView.visibility = View.GONE
        idleView.visibility = View.VISIBLE
        statusText.text = "منتظر گوشی یا تبلت…"
        findViewById<Button>(R.id.btnChangeMode).requestFocus()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (idleView.visibility != View.VISIBLE) {
            endSession()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    private fun registerNsd() {
        if (destroyed) return
        try {
            val mgr = getSystemService(Context.NSD_SERVICE) as NsdManager
            val info = NsdServiceInfo().apply {
                serviceName = Util.deviceName(this@ReceiverActivity)
                serviceType = Proto.SERVICE_TYPE
                port = Proto.PORT
            }
            val l = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) {}
                override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
                override fun onServiceUnregistered(info: NsdServiceInfo) {}
                override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
            }
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
            nsd = mgr
            nsdListener = l
        } catch (_: Exception) {
            // Discovery is optional; the phone can still connect by IP.
        }
    }

    override fun onDestroy() {
        destroyed = true
        main.removeCallbacksAndMessages(null)
        try {
            nsdListener?.let { nsd?.unregisterService(it) }
        } catch (_: Exception) {
        }
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        session?.close()
        session = null
        decoder.release()
        player?.release()
        player = null
        sendExec.shutdown()
        super.onDestroy()
    }
}

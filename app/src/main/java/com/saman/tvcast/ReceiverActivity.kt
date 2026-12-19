package com.saman.tvcast

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.graphics.Color
import android.media.AudioManager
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
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
    private val clock = SyncClock()
    private val decoder = VideoDecoder(clock)
    /** Phones allowed "only this time": until this screen is closed. */
    private val allowedNow = HashSet<String>()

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
        findViewById<TextView>(R.id.versionText).text = Util.version(this)
        val ips = Util.localIps()
        findViewById<TextView>(R.id.ip).text =
            if (ips.isEmpty()) "به شبکه وصل نیست!" else "IP: " + ips.joinToString("  /  ")

        findViewById<Button>(R.id.btnForget).setOnClickListener {
            Prefs.forgetPhones(this)
            Toast.makeText(this, "همهٔ دستگاه‌های مجاز پاک شدن؛ دفعهٔ بعد دوباره اجازه می‌پرسه", Toast.LENGTH_LONG).show()
        }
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
                    // The current session is only replaced once the new phone is allowed.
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
            val info = JSONObject(String(hello.data, Charsets.UTF_8))
            val name = info.optString("name", "?")
            val id = info.optString("id", "")
            if (!Prefs.isTrustedPhone(this, id) && !synchronized(allowedNow) { allowedNow.contains(id) }) {
                link.send(Proto.WAIT, ByteArray(0))
                if (!askToAllow(name, id)) {
                    try {
                        link.send(Proto.BYE, ByteArray(0))
                    } catch (_: Exception) {
                    }
                    return
                }
            }
            link.send(Proto.ACCEPT, ByteArray(0))
            if (info.optString("kind") == "mirror") {
                clock.reset()
                clock.audioShiftUs = Prefs.audioShiftMs(this) * 1000L
            }
            if (info.optString("kind") == "pair") {
                // Only a permission check from the phone's device list: keep what is playing.
                main.post { if (idleView.visibility == View.VISIBLE) statusText.text = "«$name» مجاز شد ✓" }
                return
            }
            val old = session
            session = link
            if (old !== link) old?.close()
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
                        clock.observe(pts)
                        decoder.feed(m.data, 9, m.data.size - 9, pts, flags)
                    }
                    Proto.AUDIO -> {
                        if (m.data.size > 8) {
                            val pts = ByteBuffer.wrap(m.data).long
                            clock.observe(pts)
                            if (pcm == null) pcm = try { PcmPlayer(clock) } catch (_: Exception) { null }
                            pcm?.write(pts, m.data, 8, m.data.size - 8)
                        }
                    }
                    Proto.PLAY -> {
                        val j = JSONObject(String(m.data, Charsets.UTF_8))
                        main.post { startPlayback(j) }
                    }
                    Proto.OPEN -> {
                        val url = JSONObject(String(m.data, Charsets.UTF_8)).getString("url")
                        main.post { openExternal(url) }
                        try {
                            link.send(Proto.BYE, ByteArray(0))
                        } catch (_: Exception) {
                        }
                        break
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

    // ---------------------------------------------------------------- permission

    /**
     * Asks on the TV whether this phone may connect. Blocks the session thread until the
     * owner answers with the remote (or 60 seconds pass, which counts as "no").
     */
    private fun askToAllow(name: String, id: String): Boolean {
        val answer = AtomicInteger(0) // 0 no, 1 once, 2 always
        val latch = CountDownLatch(1)
        var dialog: AlertDialog? = null
        main.post {
            if (destroyed) {
                latch.countDown()
                return@post
            }
            dialog = AlertDialog.Builder(this)
                .setTitle("درخواست اتصال")
                .setMessage("دستگاه «$name» می‌خواد به این تلویزیون وصل بشه.\nاجازه می‌دی؟")
                .setPositiveButton("اجازه بده (همیشه)") { _, _ ->
                    answer.set(2)
                    latch.countDown()
                }
                .setNeutralButton("فقط این بار") { _, _ ->
                    answer.set(1)
                    latch.countDown()
                }
                .setNegativeButton("نه") { _, _ -> latch.countDown() }
                .setOnCancelListener { latch.countDown() }
                .show()
        }
        val answered = latch.await(60, TimeUnit.SECONDS)
        if (!answered) main.post { dialog?.dismiss() }
        if (answer.get() == 2 && id.isNotEmpty()) Prefs.trustPhone(this, id)
        if (answer.get() == 1 && id.isNotEmpty()) synchronized(allowedNow) { allowedNow.add(id) }
        return answer.get() > 0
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
            rememberPosition(p)
            sendStatus(p)
            main.postDelayed(this, 1000)
        }
    }

    private fun sendStatus(p: Player, error: String? = null) {
        val link = session ?: return
        val dur = if (p.duration == C.TIME_UNSET) 0L else p.duration
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val j = JSONObject()
            .put("pos", p.currentPosition)
            .put("dur", dur)
            .put("playing", p.isPlaying)
            .put("state", p.playbackState)
            .put("index", p.currentMediaItemIndex)
            .put("count", p.mediaItemCount)
            .put("title", p.currentMediaItem?.mediaId ?: "")
            .put("audio", audioLabel(p))
            .put("subs", subLabel(p))
            .put("vol", "${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/${am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}")
        if (error != null) j.put("error", error)
        val text = j.toString()
        sendExec.execute {
            try {
                link.sendText(Proto.STATUS, text)
            } catch (_: Exception) {
            }
        }
    }

    /** Saves where the current video is, so it continues from there next time. */
    private fun rememberPosition(p: Player) {
        val id = p.currentMediaItem?.mediaId ?: return
        val dur = p.duration
        if (dur == C.TIME_UNSET || dur <= 0) return
        val pos = p.currentPosition
        when {
            pos >= dur - 120_000 -> Prefs.clearResume(this, id)
            pos > 30_000 -> Prefs.setResume(this, id, pos)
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
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .build()
        applySubtitleStyle()

        val arr = j.optJSONArray("items")
        val items = ArrayList<MediaItem>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val item = MediaItem.Builder()
                    .setUri(o.getString("url"))
                    .setMediaId(o.optString("title", "video $i"))
                val sub = o.optString("sub", "")
                if (sub.isNotEmpty()) {
                    item.setSubtitleConfigurations(
                        listOf(
                            MediaItem.SubtitleConfiguration.Builder(Uri.parse(sub))
                                .setMimeType(o.optString("subMime", MimeTypes.APPLICATION_SUBRIP))
                                .setLanguage("fa")
                                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                                .build()
                        )
                    )
                }
                items.add(item.build())
            }
        }
        if (items.isEmpty()) return
        val start = j.optInt("start", 0).coerceIn(0, items.size - 1)
        val resume = Prefs.resume(this, items[start].mediaId)
        p.setMediaItems(items, start, resume)
        p.prepare()
        p.playWhenReady = true
        if (resume > 0) {
            Toast.makeText(this, "ادامه از ${Util.formatTime(resume)}", Toast.LENGTH_LONG).show()
        }
        playerView.requestFocus()
        main.removeCallbacks(statusTick)
        main.post(statusTick)
    }

    private fun handleCmd(c: String) {
        when (c) {
            "stop" -> {
                endSession()
                return
            }
            "avsync:+", "avsync:-" -> {
                val v = (Prefs.audioShiftMs(this) + if (c.endsWith("+")) 50 else -50).coerceIn(-1000, 1000)
                Prefs.setAudioShiftMs(this, v)
                clock.audioShiftUs = v * 1000L
                val txt = when {
                    v > 0 -> "صدا $v میلی‌ثانیه دیرتر"
                    v < 0 -> "صدا ${-v} میلی‌ثانیه زودتر"
                    else -> "صدا بدون جابه‌جایی"
                }
                Toast.makeText(this, txt, Toast.LENGTH_SHORT).show()
                return
            }
            "vol:+", "vol:-" -> {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    if (c == "vol:+") AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                    AudioManager.FLAG_SHOW_UI
                )
                player?.let { sendStatus(it) }
                return
            }
        }
        val p = player ?: return
        when {
            c == "toggle" -> if (p.isPlaying) p.pause() else p.play()
            c == "play" -> p.play()
            c == "pause" -> p.pause()
            c == "next" -> if (p.hasNextMediaItem()) p.seekToNextMediaItem()
            c == "prev" -> if (p.hasPreviousMediaItem()) p.seekToPreviousMediaItem() else p.seekTo(0)
            c == "audio" -> cycleAudio(p)
            c == "subs" -> cycleSubtitles(p)
            c == "subsize:+" || c == "subsize:-" -> {
                val f = if (c.endsWith("+")) 1.15f else 1f / 1.15f
                Prefs.setSubScale(this, (Prefs.subScale(this) * f).coerceIn(0.6f, 3f))
                applySubtitleStyle()
            }
            c.startsWith("seek:") -> c.substring(5).toLongOrNull()?.let { p.seekTo(it) }
            c.startsWith("rel:") -> c.substring(4).toLongOrNull()?.let {
                p.seekTo((p.currentPosition + it).coerceAtLeast(0))
            }
        }
        sendStatus(p)
    }

    // ---------------------------------------------------------------- tracks

    private fun audioGroups(p: Player) =
        p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO && it.isSupported }

    private fun textGroups(p: Player) =
        p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT && it.isSupported }

    private fun trackName(f: androidx.media3.common.Format, n: Int): String {
        val label = f.label
        if (!label.isNullOrBlank()) return label
        val lang = f.language
        if (!lang.isNullOrBlank() && lang != "und") {
            val shown = Locale.forLanguageTag(lang).displayLanguage
            if (shown.isNotBlank()) return shown
        }
        return "#$n"
    }

    private fun audioLabel(p: Player): String {
        val groups = audioGroups(p)
        val cur = groups.indexOfFirst { it.isSelected }
        if (cur < 0) return ""
        return "${trackName(groups[cur].getTrackFormat(0), cur + 1)} (${cur + 1}/${groups.size})"
    }

    private fun subLabel(p: Player): String {
        if (p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)) return "خاموش"
        val groups = textGroups(p)
        if (groups.isEmpty()) return "ندارد"
        val cur = groups.indexOfFirst { it.isSelected }
        if (cur < 0) return "خاموش"
        return "${trackName(groups[cur].getTrackFormat(0), cur + 1)} (${cur + 1}/${groups.size})"
    }

    /** Switches to the next audio language (for dual-audio movies). */
    private fun cycleAudio(p: Player) {
        val groups = audioGroups(p)
        if (groups.size < 2) {
            Toast.makeText(this, "این فیلم فقط یک صدا دارد", Toast.LENGTH_SHORT).show()
            return
        }
        val next = groups[(groups.indexOfFirst { it.isSelected } + 1) % groups.size]
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(next.mediaTrackGroup, 0))
            .build()
        Toast.makeText(this, "صدا: ${trackName(next.getTrackFormat(0), groups.indexOf(next) + 1)}", Toast.LENGTH_SHORT).show()
    }

    /** Cycles subtitles: off -> 1st -> 2nd -> ... -> off. */
    private fun cycleSubtitles(p: Player) {
        val groups = textGroups(p)
        if (groups.isEmpty()) {
            Toast.makeText(this, "این فیلم زیرنویس ندارد", Toast.LENGTH_SHORT).show()
            return
        }
        val disabled = p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        val cur = if (disabled) -1 else groups.indexOfFirst { it.isSelected }
        val next = cur + 1
        val b = p.trackSelectionParameters.buildUpon()
        if (next >= groups.size) {
            b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            Toast.makeText(this, "زیرنویس خاموش", Toast.LENGTH_SHORT).show()
        } else {
            b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setOverrideForType(TrackSelectionOverride(groups[next].mediaTrackGroup, 0))
            Toast.makeText(this, "زیرنویس: ${trackName(groups[next].getTrackFormat(0), next + 1)}", Toast.LENGTH_SHORT).show()
        }
        p.trackSelectionParameters = b.build()
    }

    /** Big white subtitles with a black outline, readable from the sofa. */
    private fun applySubtitleStyle() {
        val sv = playerView.subtitleView ?: return
        sv.setStyle(
            CaptionStyleCompat(
                Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null
            )
        )
        sv.setApplyEmbeddedFontSizes(false)
        sv.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * Prefs.subScale(this))
    }

    /** Opens a link (e.g. YouTube) in the matching app on the box. */
    private fun openExternal(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "برنامه‌ای برای باز کردن این لینک روی باکس نصب نیست (مثلا یوتیوب)", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopPlayer() {
        main.removeCallbacks(statusTick)
        player?.let { rememberPosition(it) }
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

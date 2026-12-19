package com.saman.tvcast

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import android.widget.Toast
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Phone side of screen mirroring: captures the screen (and, on Android 10+, the audio
 * of other apps), encodes it to H.264 and streams it to the TV over the local network.
 */
class MirrorService : Service() {

    companion object {
        const val ACTION_STOP = "com.saman.tvcast.STOP_MIRROR"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_HOST = "host"
        const val EXTRA_MUTE = "mute"
        const val EXTRA_QUALITY = "quality"
        const val EXTRA_VOLKEYS = "volkeys"
        private const val VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val EXTRA_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"

        /** Mirror quality presets: long side, short side, bitrate. */
        val QUALITIES = arrayOf(
            Triple(1280, 720, 4_000_000),   // 0: smooth (weak Wi-Fi)
            Triple(1920, 1080, 8_000_000),  // 1: normal
            Triple(1920, 1080, 16_000_000), // 2: high
        )

        @Volatile
        var running = false
            private set
        @Volatile
        private var instance: MirrorService? = null

        /** Sends a control command (e.g. TV volume) to the TV while mirroring. */
        fun command(c: String) {
            val l = instance?.link ?: return
            Thread {
                try {
                    l.sendText(Proto.CMD, c)
                } catch (_: Exception) {
                }
            }.start()
        }
    }

    private var maxLong = 1920
    private var maxShort = 1080
    private var bitrate = 8_000_000

    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    @Volatile
    private var virtualDisplay: VirtualDisplay? = null
    @Volatile
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    @Volatile
    private var link: Link? = null
    @Volatile
    private var audioRecord: AudioRecord? = null
    @Volatile
    private var stopping = false
    @Volatile
    private var pendingResize = false
    private var displayListener: DisplayManager.DisplayListener? = null
    private var curW = 0
    private var curH = 0
    private var dpi = 320
    private var savedVolume = -1
    /** Phone media volume step held while mirroring: 1 lets both volume buttons be noticed. */
    private var baseIndex = 0
    private var volumeReceiver: BroadcastReceiver? = null
    /** Volume changes before this time are our own, not a button press. */
    @Volatile
    private var selfChangeUntil = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY

        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        val data = intent?.let { resultData(it) }
        val host = intent?.getStringExtra(EXTRA_HOST)
        if (data == null || host == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val audioOk = Build.VERSION.SDK_INT >= 29 &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val q = QUALITIES[(intent?.getIntExtra(EXTRA_QUALITY, 1) ?: 1).coerceIn(0, QUALITIES.size - 1)]
        maxLong = q.first
        maxShort = q.second
        bitrate = q.third
        startInForeground(audioOk)
        if (audioOk && intent?.getBooleanExtra(EXTRA_MUTE, true) == true) {
            baseIndex = if (intent.getBooleanExtra(EXTRA_VOLKEYS, true)) 1 else 0
            mutePhone()
            if (baseIndex > 0) watchVolumeKeys()
            toast("صدای گوشی قطع شد؛ صدا فقط از تلویزیون میاد")
        } else if (!audioOk) {
            toast("اجازهٔ «ضبط صدا» داده نشده؛ صدا به تلویزیون نمی‌ره")
        }
        running = true
        instance = this
        Bus.changed()

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = try {
            mpm.getMediaProjection(code, data)
        } catch (_: Exception) {
            null
        }
        if (proj == null) {
            toast("اجازهٔ ضبط صفحه داده نشد")
            stopSelf()
            return START_NOT_STICKY
        }
        projection = proj
        // Android 14+ requires a callback before createVirtualDisplay.
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                main.post { stopSelf() }
            }
        }, main)

        Thread({ run(host, audioOk) }, "mirror").start()
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun resultData(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else intent.getParcelableExtra(EXTRA_DATA)

    private fun startInForeground(audio: Boolean) {
        val n = Util.notification(
            this, "در حال میرور به تلویزیون", "برای قطع، «توقف» رو بزن",
            Intent(this, MirrorService::class.java).setAction(ACTION_STOP)
        )
        if (Build.VERSION.SDK_INT >= 29) {
            val base = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (audio && Build.VERSION.SDK_INT >= 30) {
                try {
                    startForeground(1, n, base or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                    return
                } catch (_: Exception) {
                    // fall back to projection only
                }
            }
            startForeground(1, n, base)
        } else {
            startForeground(1, n)
        }
    }

    private fun run(host: String, audioOk: Boolean) {
        try {
            val s = Socket()
            s.connect(InetSocketAddress(host, Proto.PORT), 5000)
            s.sendBufferSize = 1 shl 20
            val l = Link(s)
            link = l
            l.hello(this, "mirror") { toast("روی تلویزیون، با کنترل «اجازه بده» رو بزن") }

            val (w, h) = captureSize()
            val enc = createEncoder(w, h)
            val surf = enc.createInputSurface()
            enc.start()
            encoder = enc
            inputSurface = surf
            curW = w
            curH = h
            val proj = projection ?: return
            virtualDisplay = proj.createVirtualDisplay(
                "TVCast", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surf, null, null
            )
            l.sendConfig(w, h)
            main.post { watchRotation() }
            if (audioOk) Thread({ audioLoop(l) }, "mirror-audio").start()
            drainLoop(l)
        } catch (e: Exception) {
            if (!stopping) toast("ارتباط با تلویزیون برقرار نشد/قطع شد: ${e.message ?: ""}")
        } finally {
            main.post { stopSelf() }
        }
    }

    private fun drainLoop(l: Link) {
        val info = MediaCodec.BufferInfo()
        var buf = ByteArray(512 * 1024)
        while (!stopping) {
            if (pendingResize) {
                pendingResize = false
                reconfigure(l)
            }
            val enc = encoder ?: return
            val idx = enc.dequeueOutputBuffer(info, 20_000)
            if (idx < 0) continue
            if (info.size > 0) {
                val ob = enc.getOutputBuffer(idx)
                if (ob == null) {
                    enc.releaseOutputBuffer(idx, false)
                    continue
                }
                ob.position(info.offset)
                ob.limit(info.offset + info.size)
                if (buf.size < info.size) buf = ByteArray(info.size * 2)
                ob.get(buf, 0, info.size)
                var f = 0
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) f = f or Proto.FLAG_CONFIG
                if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) f = f or Proto.FLAG_KEY
                enc.releaseOutputBuffer(idx, false)
                l.sendFrame(info.presentationTimeUs, f, buf, info.size)
            } else {
                enc.releaseOutputBuffer(idx, false)
            }
        }
    }

    /** Phone rotated: rebuild the encoder at the new size so the TV gets a full-screen picture. */
    private fun reconfigure(l: Link) {
        val (w, h) = captureSize()
        if (w == curW && h == curH) return
        val vd = virtualDisplay ?: return
        vd.surface = null
        encoder?.let {
            try {
                it.stop()
            } catch (_: Exception) {
            }
            try {
                it.release()
            } catch (_: Exception) {
            }
        }
        inputSurface?.release()
        val enc = createEncoder(w, h)
        val surf = enc.createInputSurface()
        enc.start()
        encoder = enc
        inputSurface = surf
        vd.resize(w, h, dpi)
        vd.surface = surf
        curW = w
        curH = h
        l.sendConfig(w, h)
    }

    /** Screen size scaled to fit the quality preset (either orientation), rounded to multiples of 16. */
    private fun captureSize(): Pair<Int, Int> {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val m = DisplayMetrics()
        @Suppress("DEPRECATION")
        dm.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(m)
        dpi = m.densityDpi
        val sw = m.widthPixels
        val sh = m.heightPixels
        val long = maxOf(sw, sh)
        val short = minOf(sw, sh)
        val scale = minOf(1f, maxLong.toFloat() / long, maxShort.toFloat() / short)
        fun r16(v: Float) = maxOf(16, (v.toInt() / 16) * 16)
        return Pair(r16(sw * scale), r16(sh * scale))
    }

    private fun createEncoder(w: Int, h: Int): MediaCodec {
        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        f.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        // Keep sending frames when the screen is still, so the TV never freezes on a half frame.
        f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        if (Build.VERSION.SDK_INT >= 23) f.setInteger(MediaFormat.KEY_PRIORITY, 0)
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        return c
    }

    private fun watchRotation() {
        if (stopping) return
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) pendingResize = true
            }
        }
        dm.registerDisplayListener(listener, main)
        displayListener = listener
    }

    @SuppressLint("MissingPermission")
    private fun audioLoop(l: Link) {
        if (Build.VERSION.SDK_INT < 29) return
        val proj = projection ?: return
        try {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(Proto.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val min = AudioRecord.getMinBufferSize(
                Proto.SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
            )
            val rec = AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(maxOf(min * 2, Proto.AUDIO_CHUNK * 8))
                .setAudioPlaybackCaptureConfig(cfg)
                .build()
            audioRecord = rec
            rec.startRecording()
            // Capture changes the audio routing on some phones: mute again right after it starts.
            main.post { if (savedVolume >= 0) forceMute() }
            val chunk = ByteArray(Proto.AUDIO_CHUNK)
            val ts = AudioTimestamp()
            var framesRead = 0L
            while (!stopping) {
                val n = rec.read(chunk, 0, chunk.size)
                if (n < 0) break
                if (n == 0) continue
                val frames = (n / 4).toLong()
                // When the first sample of this chunk was captured, on the same clock the
                // screen frames are stamped with (monotonic, µs).
                val ptsUs = if (Build.VERSION.SDK_INT >= 24 &&
                    rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
                ) {
                    ts.nanoTime / 1000 + (framesRead - ts.framePosition) * 1_000_000L / Proto.SAMPLE_RATE
                } else {
                    System.nanoTime() / 1000 - frames * 1_000_000L / Proto.SAMPLE_RATE
                }
                framesRead += frames
                l.sendAudio(ptsUs, chunk, n)
            }
        } catch (e: Exception) {
            if (!stopping) {
                // No audio reaches the TV, so give the phone its sound back.
                main.post { restorePhoneVolume() }
                toast("صدا فرستاده نمی‌شه: ${e.message ?: ""}")
            }
        }
    }

    /**
     * Silences the phone's own speaker while mirroring. Playback capture is taken at full
     * gain before the device volume is applied, so the TV still gets the sound.
     */
    private fun mutePhone() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            savedVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        } catch (_: Exception) {
            savedVolume = -1
            return
        }
        forceMute(resetStep = true)
        main.removeCallbacks(keepMuted)
        main.postDelayed(keepMuted, 700)
    }

    /**
     * Mutes the phone's media sound in two ways (mute flag and volume 0). Some phones put
     * the sound back when audio capture starts or when an app like YouTube resumes, so
     * this is repeated while mirroring runs.
     */
    private fun forceMute(resetStep: Boolean = false) {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT < 23) {
                if (am.getStreamVolume(AudioManager.STREAM_MUSIC) > 0) {
                    selfChangeUntil = SystemClock.uptimeMillis() + 500
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
                }
                return
            }
            // A muted stream reports step 0, so it is left alone unless a button press
            // moved it (resetStep) or something un-muted it. Otherwise nothing is touched,
            // and the phone's volume bar stays still.
            val muted = am.isStreamMute(AudioManager.STREAM_MUSIC)
            if (muted && !resetStep) return
            selfChangeUntil = SystemClock.uptimeMillis() + 500
            if (resetStep || am.getStreamVolume(AudioManager.STREAM_MUSIC) != baseIndex) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, baseIndex, 0)
            }
            if (!am.isStreamMute(AudioManager.STREAM_MUSIC)) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
            }
        } catch (_: Exception) {
        }
    }

    private val keepMuted = object : Runnable {
        override fun run() {
            if (stopping || savedVolume < 0) return
            forceMute()
            main.postDelayed(this, 700)
        }
    }

    /**
     * The phone's volume buttons move its (muted) media volume one step away from
     * [baseIndex]. That change is passed on to the TV and the phone is put straight back.
     */
    private fun watchVolumeKeys() {
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (savedVolume < 0 || stopping) return
                if (intent.getIntExtra(EXTRA_STREAM_TYPE, -1) != AudioManager.STREAM_MUSIC) return
                if (SystemClock.uptimeMillis() < selfChangeUntil) return // our own change
                val value = intent.getIntExtra(EXTRA_STREAM_VALUE, baseIndex)
                if (value == baseIndex) return
                command(if (value > baseIndex) "vol:+" else "vol:-")
                forceMute(resetStep = true)
            }
        }
        try {
            val f = IntentFilter(VOLUME_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED) else registerReceiver(r, f)
            volumeReceiver = r
        } catch (_: Exception) {
        }
    }

    private fun restorePhoneVolume() {
        volumeReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {
            }
        }
        volumeReceiver = null
        main.removeCallbacks(keepMuted)
        if (savedVolume < 0) return
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= 23) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
            }
            am.setStreamVolume(AudioManager.STREAM_MUSIC, savedVolume, 0)
        } catch (_: Exception) {
        }
        savedVolume = -1
    }

    private fun toast(msg: String) {
        main.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show() }
    }

    override fun onDestroy() {
        stopping = true
        running = false
        instance = null
        displayListener?.let {
            (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(it)
        }
        val l = link
        link = null
        Thread {
            try {
                l?.send(Proto.BYE, ByteArray(0))
            } catch (_: Exception) {
            }
            l?.close()
        }.start()
        audioRecord?.let {
            try {
                it.stop()
            } catch (_: Exception) {
            }
            try {
                it.release()
            } catch (_: Exception) {
            }
        }
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        encoder?.let {
            try {
                it.stop()
            } catch (_: Exception) {
            }
            try {
                it.release()
            } catch (_: Exception) {
            }
        }
        inputSurface?.release()
        restorePhoneVolume()
        try {
            projection?.stop()
        } catch (_: Exception) {
        }
        Bus.changed()
        super.onDestroy()
    }
}

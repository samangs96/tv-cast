package com.saman.tvcast

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Hardware H.264 decoder that renders straight to a Surface, as soon as frames arrive. */
class VideoDecoder {
    private val lock = Any()
    private var codec: MediaCodec? = null

    fun configure(width: Int, height: Int, surface: Surface) {
        synchronized(lock) {
            releaseLocked()
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(width * height, 1 shl 20))
            if (Build.VERSION.SDK_INT >= 30) fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            c.configure(fmt, surface, null, 0)
            c.start()
            codec = c
            Thread({ drain(c) }, "decoder-out").start()
        }
    }

    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            try {
                val idx = c.dequeueOutputBuffer(info, 20_000)
                if (idx >= 0) c.releaseOutputBuffer(idx, info.size > 0)
            } catch (_: Exception) {
                return // codec was stopped/released
            }
        }
    }

    fun feed(data: ByteArray, off: Int, len: Int, ptsUs: Long, flags: Int) {
        synchronized(lock) {
            val c = codec ?: return
            try {
                var idx = -1
                var tries = 0
                while (idx < 0 && tries < 10) {
                    idx = c.dequeueInputBuffer(10_000)
                    tries++
                }
                if (idx < 0) return
                val buf = c.getInputBuffer(idx) ?: return
                buf.clear()
                buf.put(data, off, len)
                var f = 0
                if (flags and Proto.FLAG_CONFIG != 0) f = f or MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                if (flags and Proto.FLAG_KEY != 0) f = f or MediaCodec.BUFFER_FLAG_KEY_FRAME
                c.queueInputBuffer(idx, 0, len, ptsUs, f)
            } catch (_: Exception) {
                // Drop the frame; the next key frame (every second) recovers the picture.
            }
        }
    }

    fun release() {
        synchronized(lock) { releaseLocked() }
    }

    private fun releaseLocked() {
        val c = codec ?: return
        codec = null
        try {
            c.stop()
        } catch (_: Exception) {
        }
        try {
            c.release()
        } catch (_: Exception) {
        }
    }
}

@Suppress("DEPRECATION")
/** Plays raw PCM from the phone. Keeps latency low by dropping audio if it falls behind. */
class PcmPlayer {
    private val queue = ArrayBlockingQueue<ByteArray>(20)
    @Volatile
    private var running = true
    private val track: AudioTrack
    private val thread: Thread

    init {
        val min = AudioTrack.getMinBufferSize(
            Proto.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT
        )
        track = AudioTrack(
            AudioManager.STREAM_MUSIC, Proto.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 2, Proto.AUDIO_CHUNK * 6), AudioTrack.MODE_STREAM
        )
        track.play()
        thread = Thread({ loop() }, "pcm-out")
        thread.start()
    }

    private fun loop() {
        while (running) {
            val b = try {
                queue.poll(200, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            } ?: continue
            try {
                track.write(b, 0, b.size)
            } catch (_: Exception) {
                break
            }
        }
    }

    fun write(b: ByteArray) {
        if (!queue.offer(b)) {
            queue.clear()
            queue.offer(b)
        }
    }

    fun release() {
        running = false
        thread.interrupt()
        try {
            thread.join(500)
        } catch (_: InterruptedException) {
        }
        try {
            track.stop()
        } catch (_: Exception) {
        }
        try {
            track.release()
        } catch (_: Exception) {
        }
    }
}

package com.saman.tvcast

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Shared playout clock for mirroring. Video frames and audio chunks both carry the phone's
 * capture time (its monotonic clock, in µs). The TV maps that clock onto its own and plays
 * every frame and every sound at "capture time + a small fixed delay", so picture and
 * sound stay together no matter how differently each path buffers.
 */
class SyncClock {
    companion object {
        fun nowUs() = System.nanoTime() / 1000
        private const val NONE = Long.MAX_VALUE
        private const val MAX_DELAY_US = 900_000L
    }

    /** Playout delay: absorbs Wi-Fi jitter and the decoder's own latency. Grows if video is late. */
    @Volatile
    var delayUs = 120_000L
        private set

    /** Extra audio delay set by the user (positive = sound later), in µs. */
    @Volatile
    var audioShiftUs = 0L

    private var offsetUs = NONE
    private var windowMin = NONE
    private var windowStart = 0L

    @Synchronized
    fun reset() {
        offsetUs = NONE
        windowMin = NONE
        windowStart = 0L
        delayUs = 120_000L
    }

    /**
     * Called for every arriving packet. The smallest (arrival - capture) seen is the
     * clock offset plus the fastest network trip; it is re-measured every few seconds so
     * slow drift between the two clocks is followed.
     */
    @Synchronized
    fun observe(ptsUs: Long) {
        val now = nowUs()
        val s = now - ptsUs
        if (offsetUs == NONE || s < offsetUs) offsetUs = s
        if (s < windowMin) windowMin = s
        if (now - windowStart > 8_000_000L) {
            if (windowMin != NONE && windowStart != 0L) offsetUs = windowMin
            windowMin = NONE
            windowStart = now
        }
    }

    /** Local time (µs, System.nanoTime base) at which content captured at [ptsUs] should play. */
    @Synchronized
    fun targetUs(ptsUs: Long): Long =
        if (offsetUs == NONE) nowUs() else ptsUs + offsetUs + delayUs

    /** Video could not keep up with the delay: raise it for both streams, so they stay together. */
    fun reportVideoLate(lateUs: Long) {
        if (lateUs > 25_000L) {
            synchronized(this) { delayUs = minOf(MAX_DELAY_US, delayUs + lateUs / 2 + 10_000L) }
        }
    }
}

/** Hardware H.264 decoder that shows each frame at its synced time. */
class VideoDecoder(private val clock: SyncClock) {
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
                if (idx < 0) continue
                if (info.size <= 0) {
                    c.releaseOutputBuffer(idx, false)
                    continue
                }
                val target = clock.targetUs(info.presentationTimeUs)
                val ahead = target - SyncClock.nowUs()
                when {
                    ahead < 0 -> {
                        // Already late: show now, and give both streams more delay.
                        clock.reportVideoLate(-ahead)
                        c.releaseOutputBuffer(idx, true)
                    }
                    ahead > 1_000_000L -> c.releaseOutputBuffer(idx, true) // clock not settled yet
                    else -> c.releaseOutputBuffer(idx, target * 1000L) // shown at that exact time
                }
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

/**
 * Plays the phone's sound on the TV in step with the picture. For each chunk it works out
 * when that chunk would actually come out of the TV (using the audio device's own
 * timestamps); if that is too late the chunk is skipped, if too early silence is added.
 */
@Suppress("DEPRECATION")
class PcmPlayer(private val clock: SyncClock) {
    private class Chunk(val ptsUs: Long, val data: ByteArray, val off: Int, val len: Int)

    companion object {
        private const val RATE = Proto.SAMPLE_RATE
        private const val BYTES_PER_FRAME = 4 // stereo 16-bit
        private const val TOLERANCE_US = 35_000L
    }

    private val queue = ArrayBlockingQueue<Chunk>(100)
    @Volatile
    private var running = true
    private val track: AudioTrack
    private val thread: Thread
    private var framesWritten = 0L
    private val ts = AudioTimestamp()
    private val silence = ByteArray(Proto.AUDIO_CHUNK)

    init {
        val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        track = AudioTrack(
            AudioManager.STREAM_MUSIC, RATE, AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 2, Proto.AUDIO_CHUNK * 4), AudioTrack.MODE_STREAM
        )
        track.play()
        thread = Thread({ loop() }, "pcm-out")
        thread.start()
    }

    fun write(ptsUs: Long, data: ByteArray, off: Int, len: Int) {
        if (!queue.offer(Chunk(ptsUs, data, off, len))) {
            queue.clear()
            queue.offer(Chunk(ptsUs, data, off, len))
        }
    }

    /** Local time at which the next frame written to the track will be heard. */
    private fun nextHearUs(): Long {
        try {
            if (track.getTimestamp(ts) && ts.nanoTime > 0) {
                return ts.nanoTime / 1000 + (framesWritten - ts.framePosition) * 1_000_000L / RATE
            }
        } catch (_: Exception) {
        }
        val played = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        return SyncClock.nowUs() + (framesWritten - played) * 1_000_000L / RATE + 60_000L
    }

    private fun writeFully(b: ByteArray, off: Int, len: Int) {
        var o = off
        var left = len
        while (left > 0 && running) {
            val n = track.write(b, o, left)
            if (n <= 0) return
            o += n
            left -= n
            framesWritten += (n / BYTES_PER_FRAME).toLong()
        }
    }

    private fun loop() {
        while (running) {
            val c = try {
                queue.poll(200, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            } ?: continue
            try {
                val target = clock.targetUs(c.ptsUs) + clock.audioShiftUs
                var diff = nextHearUs() - target
                if (diff > TOLERANCE_US) {
                    // Sound would come out too late: skip this chunk to catch up with the picture.
                    continue
                }
                // Sound would come out too early: wait with silence.
                while (diff < -TOLERANCE_US && running) {
                    val frames = minOf((-diff) * RATE / 1_000_000L, (silence.size / BYTES_PER_FRAME).toLong())
                    writeFully(silence, 0, (frames * BYTES_PER_FRAME).toInt())
                    diff = nextHearUs() - target
                }
                writeFully(c.data, c.off, c.len)
            } catch (_: Exception) {
                break
            }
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

package com.saman.tvcast

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.media3.common.MimeTypes
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import kotlin.concurrent.thread

/**
 * Tiny HTTP server on the phone that streams the chosen video (with Range support,
 * so the TV can seek) and the optional subtitle. Only paths containing a random token work.
 */
class FileHttpServer(
    private val cr: ContentResolver,
    private val token: String,
    private val videos: List<Uri>,
    private val subtitle: ByteArray?,
) : Closeable {

    private val server = ServerSocket(0)
    val port: Int get() = server.localPort
    @Volatile
    private var closed = false
    private fun mimeOf(uri: Uri): String = (try {
        cr.getType(uri)
    } catch (_: Exception) {
        null
    }) ?: "video/mp4"

    fun start() {
        thread(name = "http", isDaemon = true) {
            while (!closed) {
                val s = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                thread(isDaemon = true) {
                    try {
                        handle(s)
                    } catch (_: Exception) {
                    } finally {
                        try {
                            s.close()
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }
    }

    private fun readLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 8192) throw IOException("header too long")
        }
        return sb.toString()
    }

    private fun handle(s: Socket) {
        val inp = BufferedInputStream(s.getInputStream())
        val requestLine = readLine(inp) ?: return
        val parts = requestLine.split(" ")
        if (parts.size < 2) return
        val method = parts[0]
        val path = parts[1]
        var range: String? = null
        while (true) {
            val h = readLine(inp) ?: break
            if (h.isEmpty()) break
            val i = h.indexOf(':')
            if (i > 0 && h.substring(0, i).trim().equals("range", ignoreCase = true)) {
                range = h.substring(i + 1).trim()
            }
        }
        val out = BufferedOutputStream(s.getOutputStream(), 1 shl 16)
        val videoIndex = if (path.startsWith("/$token/v/")) path.substringAfterLast('/').toIntOrNull() else null
        when {
            videoIndex != null && videoIndex in videos.indices -> serveVideo(videos[videoIndex], method, range, out)
            path == "/$token/sub" -> {
                val sub = subtitle
                if (sub == null) {
                    notFound(out)
                } else {
                    writeHeaders(
                        out, "200 OK",
                        mapOf("Content-Type" to "text/plain; charset=utf-8", "Content-Length" to sub.size.toString())
                    )
                    if (method != "HEAD") out.write(sub)
                }
            }
            else -> notFound(out)
        }
        out.flush()
    }

    private fun serveVideo(video: Uri, method: String, range: String?, out: OutputStream) {
        val mime = mimeOf(video)
        val pfd = cr.openFileDescriptor(video, "r") ?: return notFound(out)
        pfd.use {
            val size = it.statSize
            FileInputStream(it.fileDescriptor).use { fis ->
                if (size <= 0) {
                    // Unknown size (unusual provider): stream everything, no seeking.
                    writeHeaders(out, "200 OK", mapOf("Content-Type" to mime))
                    if (method != "HEAD") fis.copyTo(out, 1 shl 16)
                    return
                }
                var start = 0L
                var end = size - 1
                var partial = false
                if (range != null && range.startsWith("bytes=")) {
                    val spec = range.substring(6).split(",")[0].trim()
                    val dash = spec.indexOf('-')
                    if (dash >= 0) {
                        val a = spec.substring(0, dash).trim()
                        val b = spec.substring(dash + 1).trim()
                        if (a.isEmpty()) {
                            val n = b.toLongOrNull() ?: 0L
                            start = maxOf(0L, size - n)
                        } else {
                            start = a.toLongOrNull() ?: 0L
                            if (b.isNotEmpty()) end = minOf(size - 1, b.toLongOrNull() ?: (size - 1))
                        }
                        partial = true
                    }
                }
                if (start >= size || start > end) {
                    writeHeaders(
                        out, "416 Range Not Satisfiable",
                        mapOf("Content-Range" to "bytes */$size", "Content-Length" to "0")
                    )
                    return
                }
                val len = end - start + 1
                val headers = linkedMapOf(
                    "Content-Type" to mime,
                    "Accept-Ranges" to "bytes",
                    "Content-Length" to len.toString(),
                )
                if (partial) headers["Content-Range"] = "bytes $start-$end/$size"
                writeHeaders(out, if (partial) "206 Partial Content" else "200 OK", headers)
                if (method == "HEAD") return

                try {
                    fis.channel.position(start)
                } catch (_: Exception) {
                    var toSkip = start
                    while (toSkip > 0) {
                        val n = fis.skip(toSkip)
                        if (n <= 0) throw IOException("cannot seek")
                        toSkip -= n
                    }
                }
                val buf = ByteArray(256 * 1024)
                var left = len
                while (left > 0) {
                    val n = fis.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    left -= n
                }
            }
        }
    }

    private fun notFound(out: OutputStream) {
        writeHeaders(out, "404 Not Found", mapOf("Content-Length" to "0"))
    }

    private fun writeHeaders(out: OutputStream, status: String, headers: Map<String, String>) {
        val sb = StringBuilder("HTTP/1.1 ").append(status).append("\r\n")
        for ((k, v) in headers) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
    }

    override fun close() {
        closed = true
        try {
            server.close()
        } catch (_: Exception) {
        }
    }
}

/** Loads a subtitle file and converts it to UTF-8 (Persian .srt files are often Windows-1256). */
object Subtitles {
    fun load(ctx: Context, uri: Uri): Pair<ByteArray, String> {
        var bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IOException("subtitle not readable")
        val text: String = when {
            bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() ->
                String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() ->
                String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            else -> {
                if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
                    bytes = bytes.copyOfRange(3, bytes.size)
                }
                try {
                    Charsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes)).toString()
                } catch (_: CharacterCodingException) {
                    String(bytes, Charset.forName("windows-1256"))
                }
            }
        }
        val name = Util.displayName(ctx, uri).lowercase()
        val mime = when {
            name.endsWith(".vtt") -> MimeTypes.TEXT_VTT
            name.endsWith(".ass") || name.endsWith(".ssa") -> MimeTypes.TEXT_SSA
            else -> MimeTypes.APPLICATION_SUBRIP
        }
        return Pair(text.toByteArray(Charsets.UTF_8), mime)
    }
}

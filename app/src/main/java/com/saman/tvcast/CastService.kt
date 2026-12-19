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
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Phone side of "send a video": serves one or more files over HTTP (a playlist, e.g. a
 * series) or passes a web link, and tells the TV to play it. The TV plays with its own
 * player at full quality; this service relays remote-control commands and status.
 */
class CastService : Service() {

    companion object {
        const val ACTION_STOP = "com.saman.tvcast.STOP_CAST"
        const val EXTRA_HOST = "host"
        const val EXTRA_VIDEOS = "videos"
        const val EXTRA_SUB = "sub"
        const val EXTRA_LINK = "link"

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

        fun isYouTube(url: String): Boolean {
            val u = url.lowercase()
            return u.contains("youtube.com/") || u.contains("youtu.be/")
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
        val videos = intent?.getStringArrayListExtra(EXTRA_VIDEOS)?.map { Uri.parse(it) } ?: emptyList()
        val sub = intent?.getStringExtra(EXTRA_SUB)?.let { Uri.parse(it) }
        val webLink = intent?.getStringExtra(EXTRA_LINK)
        if (host == null || (videos.isEmpty() && webLink == null)) {
            stopSelf()
            return START_NOT_STICKY
        }

        val titles = videos.map { Util.displayName(this, it) }
        val t = when {
            webLink != null -> webLink
            titles.size == 1 -> titles[0]
            else -> "${titles.size} فیلم: ${titles[0]} …"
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
        Thread({ run(gen, host, videos, titles, sub, webLink) }, "cast").start()
        return START_NOT_STICKY
    }

    private fun run(gen: Int, host: String, videos: List<Uri>, titles: List<String>, sub: Uri?, webLink: String?) {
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
            l.hello(this, "file") { toast("روی تلویزیون، با کنترل «اجازه بده» رو بزن") }

            if (webLink != null) {
                if (isYouTube(webLink)) {
                    l.sendText(Proto.OPEN, JSONObject().put("url", webLink).toString())
                } else {
                    val item = JSONObject().put("url", webLink).put("title", webLink)
                    l.sendText(Proto.PLAY, JSONObject().put("items", JSONArray().put(item)).put("start", 0).toString())
                }
            } else {
                val ip = (l.localAddress as? Inet4Address)?.hostAddress
                    ?: throw IOException("IPv4 address not found")
                val token = UUID.randomUUID().toString().replace("-", "").take(16)
                val srv = FileHttpServer(contentResolver, token, videos, subData?.first)
                srv.start()
                http = srv

                val base = "http://$ip:${srv.port}/$token"
                val items = JSONArray()
                for (i in videos.indices) {
                    val item = JSONObject().put("url", "$base/v/$i").put("title", titles[i])
                    if (i == 0 && subData != null) item.put("sub", "$base/sub").put("subMime", subData.second)
                    items.put(item)
                }
                l.sendText(Proto.PLAY, JSONObject().put("items", items).put("start", 0).toString())
            }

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

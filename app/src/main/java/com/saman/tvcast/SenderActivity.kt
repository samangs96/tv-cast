package com.saman.tvcast

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.Inet4Address

/** Runs on the phone/tablet: finds the TV box and sends a video file or the screen. */
class SenderActivity : Activity() {

    private data class Tv(val name: String, val host: String)

    companion object {
        private const val REQ_VIDEO = 1
        private const val REQ_SUB = 2
        private const val REQ_PROJECTION = 3
        private const val REQ_PERMS = 4
    }

    private val main = Handler(Looper.getMainLooper())
    private val tvs = LinkedHashMap<String, Tv>()
    private var selected: Tv? = null

    private var nsd: NsdManager? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    private var pendingVideo: Uri? = null
    private var askedPerms = false
    private var userSeeking = false

    private lateinit var devicesList: LinearLayout
    private lateinit var searchText: TextView
    private lateinit var selectedText: TextView
    private lateinit var btnStopMirror: Button
    private lateinit var remotePanel: LinearLayout
    private lateinit var nowPlaying: TextView
    private lateinit var seek: SeekBar
    private lateinit var timeText: TextView
    private lateinit var btnPlayPause: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_sender)

        devicesList = findViewById(R.id.devicesList)
        searchText = findViewById(R.id.searchText)
        selectedText = findViewById(R.id.selectedText)
        btnStopMirror = findViewById(R.id.btnStopMirror)
        remotePanel = findViewById(R.id.remotePanel)
        nowPlaying = findViewById(R.id.nowPlaying)
        seek = findViewById(R.id.seek)
        timeText = findViewById(R.id.timeText)
        btnPlayPause = findViewById(R.id.btnPlayPause)

        Prefs.lastHost(this)?.let { host ->
            val tv = Tv(Prefs.lastName(this), host)
            tvs[host] = tv
            selected = tv
        }
        renderDevices()

        val manualIp = findViewById<EditText>(R.id.manualIp)
        findViewById<Button>(R.id.btnManual).setOnClickListener {
            val ip = manualIp.text.toString().trim()
            if (ip.isEmpty()) {
                toast("IP تلویزیون رو بنویس (روی صفحهٔ تلویزیون نوشته شده)")
            } else {
                val tv = Tv("تلویزیون ($ip)", ip)
                tvs[ip] = tv
                select(tv)
            }
        }

        findViewById<Button>(R.id.btnSendFile).setOnClickListener { pickVideo() }
        findViewById<Button>(R.id.btnMirror).setOnClickListener { startMirrorFlow() }
        val muteBox = findViewById<CheckBox>(R.id.chkMute)
        muteBox.isChecked = Prefs.mutePhone(this)
        muteBox.setOnCheckedChangeListener { _, checked -> Prefs.setMutePhone(this, checked) }
        btnStopMirror.setOnClickListener {
            startService(Intent(this, MirrorService::class.java).setAction(MirrorService.ACTION_STOP))
        }

        findViewById<Button>(R.id.btnBack10).setOnClickListener { CastService.command("rel:-10000") }
        findViewById<Button>(R.id.btnFwd10).setOnClickListener { CastService.command("rel:30000") }
        btnPlayPause.setOnClickListener { CastService.command("toggle") }
        findViewById<Button>(R.id.btnStopCast).setOnClickListener {
            startService(Intent(this, CastService::class.java).setAction(CastService.ACTION_STOP))
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) timeText.text = Util.formatTime(progress * 1000L) + " / " +
                    Util.formatTime(sb.max * 1000L)
            }

            override fun onStartTrackingTouch(sb: SeekBar) {
                userSeeking = true
            }

            override fun onStopTrackingTouch(sb: SeekBar) {
                userSeeking = false
                CastService.command("seek:${sb.progress * 1000L}")
            }
        })

        findViewById<Button>(R.id.btnChangeMode).setOnClickListener {
            Prefs.setMode(this, null)
            startActivity(Intent(this, MainActivity::class.java).putExtra("choose", true))
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        Bus.onChange = { refreshState() }
        Bus.onStatus = { onStatus(it) }
        refreshState()
        startDiscovery()
    }

    override fun onPause() {
        Bus.onChange = null
        Bus.onStatus = null
        stopDiscovery()
        super.onPause()
    }

    // ---------------------------------------------------------------- devices

    private fun startDiscovery() {
        if (discovery != null) return
        searchText.text = "در حال جستجوی تلویزیون…"
        val mgr = getSystemService(Context.NSD_SERVICE) as NsdManager
        nsd = mgr
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                main.post {
                    discovery = null
                    searchText.text = "جستجو کار نکرد. IP تلویزیون رو دستی بزن."
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) {
                main.post {
                    resolveQueue.addLast(info)
                    resolveNext()
                }
            }

            override fun onServiceLost(info: NsdServiceInfo) {}
        }
        try {
            mgr.discoverServices(Proto.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l)
            discovery = l
        } catch (_: Exception) {
            searchText.text = "جستجو کار نکرد. IP تلویزیون رو دستی بزن."
        }
    }

    private fun stopDiscovery() {
        val l = discovery ?: return
        discovery = null
        try {
            nsd?.stopServiceDiscovery(l)
        } catch (_: Exception) {
        }
        resolveQueue.clear()
    }

    @Suppress("DEPRECATION")
    private fun resolveNext() {
        if (resolving) return
        val info = resolveQueue.removeFirstOrNull() ?: return
        val mgr = nsd ?: return
        resolving = true
        try {
            mgr.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {
                    main.post {
                        resolving = false
                        resolveNext()
                    }
                }

                override fun onServiceResolved(si: NsdServiceInfo) {
                    val addr = si.host
                    main.post {
                        resolving = false
                        if (addr is Inet4Address) {
                            val host = addr.hostAddress
                            if (host != null) {
                                val tv = Tv(si.serviceName, host)
                                tvs[host] = tv
                                if (selected == null || selected?.host == host) select(tv) else renderDevices()
                                searchText.text = "تلویزیون پیدا شد ✓"
                            }
                        }
                        resolveNext()
                    }
                }
            })
        } catch (_: Exception) {
            resolving = false
        }
    }

    private fun select(tv: Tv) {
        selected = tv
        Prefs.setLast(this, tv.host, tv.name)
        renderDevices()
    }

    private fun renderDevices() {
        devicesList.removeAllViews()
        for (tv in tvs.values) {
            val b = Button(this)
            val mark = if (tv.host == selected?.host) "✔  " else ""
            b.text = "$mark${tv.name}  (${tv.host})"
            b.setAllCaps(false)
            b.setOnClickListener { select(tv) }
            devicesList.addView(b)
        }
        selectedText.text = selected?.let { "انتخاب شده: ${it.name}" } ?: "هنوز تلویزیونی انتخاب نشده"
    }

    private fun requireTv(): Tv? {
        val tv = selected
        if (tv == null) toast("اول تلویزیون رو انتخاب کن (یا IP رو دستی بزن)")
        return tv
    }

    // ---------------------------------------------------------------- video file

    private fun pickVideo() {
        if (requireTv() == null) return
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("video/*")
        startActivityForResult(i, REQ_VIDEO)
    }

    private fun askSubtitle() {
        AlertDialog.Builder(this)
            .setTitle("زیرنویس")
            .setMessage("فایل زیرنویس جدا (srt) هم داری؟")
            .setPositiveButton("انتخاب زیرنویس") { _, _ ->
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*")
                startActivityForResult(i, REQ_SUB)
            }
            .setNegativeButton("بدون زیرنویس") { _, _ -> pendingVideo?.let { startCast(it, null) } }
            .setOnCancelListener { pendingVideo?.let { startCast(it, null) } }
            .show()
    }

    private fun startCast(video: Uri, sub: Uri?) {
        val tv = requireTv() ?: return
        val i = Intent(this, CastService::class.java)
            .putExtra(CastService.EXTRA_HOST, tv.host)
            .putExtra(CastService.EXTRA_VIDEO, video.toString())
            .putExtra(CastService.EXTRA_TITLE, Util.displayName(this, video))
        if (sub != null) i.putExtra(CastService.EXTRA_SUB, sub.toString())
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        seek.progress = 0
        timeText.text = "در حال آماده‌سازی…"
    }

    private fun keepAccess(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {
        }
    }

    // ---------------------------------------------------------------- mirror

    private fun startMirrorFlow() {
        if (requireTv() == null) return
        if (MirrorService.running) {
            toast("میرور در حال اجراست")
            return
        }
        if (Build.VERSION.SDK_INT >= 23 && !askedPerms) {
            val need = ArrayList<String>()
            if (Build.VERSION.SDK_INT >= 29 &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
            ) need.add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) need.add(Manifest.permission.POST_NOTIFICATIONS)
            if (need.isNotEmpty()) {
                askedPerms = true
                toast("برای فرستادن صدا، اجازهٔ «ضبط صدا» رو بده")
                requestPermissions(need.toTypedArray(), REQ_PERMS)
                return
            }
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) startMirrorFlow()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_VIDEO -> {
                val uri = data?.data
                if (resultCode == RESULT_OK && uri != null) {
                    keepAccess(uri)
                    pendingVideo = uri
                    askSubtitle()
                }
            }
            REQ_SUB -> {
                val video = pendingVideo ?: return
                val sub = data?.data
                if (resultCode == RESULT_OK && sub != null) {
                    keepAccess(sub)
                    startCast(video, sub)
                } else {
                    startCast(video, null)
                }
            }
            REQ_PROJECTION -> {
                val tv = selected
                if (resultCode == RESULT_OK && data != null && tv != null) {
                    val i = Intent(this, MirrorService::class.java)
                        .putExtra(MirrorService.EXTRA_CODE, resultCode)
                        .putExtra(MirrorService.EXTRA_DATA, data)
                        .putExtra(MirrorService.EXTRA_HOST, tv.host)
                        .putExtra(MirrorService.EXTRA_MUTE, Prefs.mutePhone(this))
                    if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
                } else {
                    toast("میرور لغو شد")
                }
            }
        }
    }

    // ---------------------------------------------------------------- state

    private fun refreshState() {
        btnStopMirror.visibility = if (MirrorService.running) View.VISIBLE else View.GONE
        remotePanel.visibility = if (CastService.running) View.VISIBLE else View.GONE
        nowPlaying.text = CastService.title
    }

    private fun onStatus(j: JSONObject) {
        val err = j.optString("error", "")
        if (err.isNotEmpty()) {
            toast("تلویزیون نتونست پخش کنه ($err). شاید فرمت صدا/تصویر روی باکس پشتیبانی نمی‌شه.")
        }
        val pos = j.optLong("pos")
        val dur = j.optLong("dur")
        if (!userSeeking) {
            seek.max = (dur / 1000).toInt().coerceAtLeast(1)
            seek.progress = (pos / 1000).toInt()
            timeText.text = Util.formatTime(pos) + " / " + Util.formatTime(dur)
        }
        btnPlayPause.text = if (j.optBoolean("playing")) "⏸  توقف موقت" else "▶  پخش"
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}

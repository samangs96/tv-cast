package com.saman.tvcast

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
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
import android.os.Parcelable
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

/** Runs on the phone/tablet: finds the TV box and sends videos, links or the screen. */
class SenderActivity : Activity() {

    private data class Tv(val name: String, val host: String)

    companion object {
        private const val REQ_VIDEO = 1
        private const val REQ_SUB = 2
        private const val REQ_PROJECTION = 3
        private const val REQ_PERMS = 4
        private val QUALITY_NAMES = arrayOf("روان (720p)", "معمولی (1080p)", "بالا (1080p پرحجم)")
        private val URL_REGEX = Regex("https?://\\S+")
    }

    private val main = Handler(Looper.getMainLooper())
    private val tvs = LinkedHashMap<String, Tv>()
    private var selected: Tv? = null

    private var nsd: NsdManager? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    private var pendingVideos: List<Uri> = emptyList()
    /** Something shared from another app, waiting until a TV is chosen. */
    private var pendingShare: (() -> Unit)? = null
    private var askedPerms = false
    /** The TV we are currently asking for permission, if any. */
    private var pairing: String? = null
    private var userSeeking = false

    private lateinit var devicesList: LinearLayout
    private lateinit var searchText: TextView
    private lateinit var selectedText: TextView
    private lateinit var mirrorPanel: LinearLayout
    private lateinit var remotePanel: LinearLayout
    private lateinit var nowPlaying: TextView
    private lateinit var trackInfo: TextView
    private lateinit var seek: SeekBar
    private lateinit var timeText: TextView
    private lateinit var btnPlayPause: Button
    private lateinit var playlistRow: LinearLayout
    private lateinit var btnQuality: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_sender)

        findViewById<TextView>(R.id.versionText).text = Util.version(this)
        devicesList = findViewById(R.id.devicesList)
        searchText = findViewById(R.id.searchText)
        selectedText = findViewById(R.id.selectedText)
        mirrorPanel = findViewById(R.id.mirrorPanel)
        remotePanel = findViewById(R.id.remotePanel)
        nowPlaying = findViewById(R.id.nowPlaying)
        trackInfo = findViewById(R.id.trackInfo)
        seek = findViewById(R.id.seek)
        timeText = findViewById(R.id.timeText)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        playlistRow = findViewById(R.id.playlistRow)
        btnQuality = findViewById(R.id.btnQuality)

        Prefs.lastHost(this)?.let { host ->
            if (Prefs.isTrustedTv(this, host)) {
                val tv = Tv(Prefs.lastName(this), host)
                tvs[host] = tv
                selected = tv
            }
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
                renderDevices()
                askConnect(tv)
            }
        }

        findViewById<Button>(R.id.btnRefresh).setOnClickListener {
            stopDiscovery()
            val keep = selected
            tvs.clear()
            keep?.let { tvs[it.host] = it }
            renderDevices()
            startDiscovery()
        }
        findViewById<Button>(R.id.btnSendFile).setOnClickListener { pickVideo() }
        findViewById<Button>(R.id.btnSendLink).setOnClickListener { askLink() }
        findViewById<Button>(R.id.btnMirror).setOnClickListener { startMirrorFlow() }

        val muteBox = findViewById<CheckBox>(R.id.chkMute)
        muteBox.isChecked = Prefs.mutePhone(this)
        muteBox.setOnCheckedChangeListener { _, checked -> Prefs.setMutePhone(this, checked) }
        renderQuality()
        btnQuality.setOnClickListener {
            Prefs.setQuality(this, (Prefs.quality(this) + 1) % QUALITY_NAMES.size)
            renderQuality()
            if (MirrorService.running) toast("کیفیت جدید از میرور بعدی اعمال می‌شه")
        }

        findViewById<Button>(R.id.btnStopMirror).setOnClickListener {
            startService(Intent(this, MirrorService::class.java).setAction(MirrorService.ACTION_STOP))
        }
        findViewById<Button>(R.id.btnAudioEarlier).setOnClickListener { MirrorService.command("avsync:-") }
        findViewById<Button>(R.id.btnAudioLater).setOnClickListener { MirrorService.command("avsync:+") }
        findViewById<Button>(R.id.btnVolumeKeys).setOnClickListener { explainVolumeKeys() }
        findViewById<Button>(R.id.btnMVolDown).setOnClickListener { MirrorService.command("vol:-") }
        findViewById<Button>(R.id.btnMVolUp).setOnClickListener { MirrorService.command("vol:+") }

        findViewById<Button>(R.id.btnBack10).setOnClickListener { CastService.command("rel:-10000") }
        findViewById<Button>(R.id.btnFwd10).setOnClickListener { CastService.command("rel:30000") }
        btnPlayPause.setOnClickListener { CastService.command("toggle") }
        findViewById<Button>(R.id.btnPrev).setOnClickListener { CastService.command("prev") }
        findViewById<Button>(R.id.btnNext).setOnClickListener { CastService.command("next") }
        findViewById<Button>(R.id.btnAudio).setOnClickListener { CastService.command("audio") }
        findViewById<Button>(R.id.btnSubs).setOnClickListener { CastService.command("subs") }
        findViewById<Button>(R.id.btnSubSmaller).setOnClickListener { CastService.command("subsize:-") }
        findViewById<Button>(R.id.btnSubBigger).setOnClickListener { CastService.command("subsize:+") }
        findViewById<Button>(R.id.btnVolDown).setOnClickListener { CastService.command("vol:-") }
        findViewById<Button>(R.id.btnVolUp).setOnClickListener { CastService.command("vol:+") }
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

        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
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

    // ---------------------------------------------------------------- shared from other apps

    @Suppress("DEPRECATION")
    private fun handleShare(i: Intent?) {
        if (i == null) return
        val action = i.action
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return
        val uris = ArrayList<Uri>()
        if (action == Intent.ACTION_SEND) {
            (i.getParcelableExtra<Parcelable>(Intent.EXTRA_STREAM) as? Uri)?.let { uris.add(it) }
        } else {
            i.getParcelableArrayListExtra<Parcelable>(Intent.EXTRA_STREAM)?.forEach { p ->
                (p as? Uri)?.let { uris.add(it) }
            }
        }
        val text = i.getStringExtra(Intent.EXTRA_TEXT)
        i.action = null // handle once

        val job: (() -> Unit)? = when {
            uris.isNotEmpty() -> { -> castFiles(sortByName(uris), null) }
            text != null -> URL_REGEX.find(text)?.value?.let { url -> { castLink(url) } }
            else -> null
        }
        if (job == null) {
            toast("چیزی برای پخش پیدا نشد")
            return
        }
        if (selected == null) {
            pendingShare = job
            toast("اول تلویزیون رو انتخاب کن، بعد خودش پخش می‌شه")
        } else {
            job()
        }
    }

    // ---------------------------------------------------------------- devices

    private fun startDiscovery() {
        if (discovery != null) return
        renderDevices()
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

            override fun onServiceLost(info: NsdServiceInfo) {
                main.post {
                    val lost = tvs.values.filter { it.name == info.serviceName && it.host != selected?.host }
                    lost.forEach { tvs.remove(it.host) }
                    if (lost.isNotEmpty()) renderDevices()
                }
            }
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
                                if (selected?.host == host) selected = tv
                                renderDevices()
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

    /** Shows the TV's name and asks before using it, so the phone never picks a TV on its own. */
    private fun askConnect(tv: Tv) {
        if (isFinishing) return
        AlertDialog.Builder(this)
            .setTitle("اتصال به تلویزیون")
            .setMessage("«${tv.name}»\nIP: ${tv.host}\n\nبه این دستگاه وصل بشم؟")
            .setPositiveButton("آره، وصل شو") { _, _ -> pair(tv) }
            .setNegativeButton("نه", null)
            .show()
    }

    /**
     * Connects once to the TV so its owner can allow this phone with the remote.
     * Only when the TV says yes does the TV become the selected one.
     */
    private fun pair(tv: Tv) {
        if (pairing != null) return
        pairing = tv.host
        renderDevices()
        Thread {
            var error: String? = null
            try {
                val s = java.net.Socket()
                s.connect(java.net.InetSocketAddress(tv.host, Proto.PORT), 5000)
                Link(s).use { l ->
                    l.hello(this, "pair") {
                        main.post { selectedText.text = "روی تلویزیون «${tv.name}» با کنترل «اجازه بده» رو بزن…" }
                    }
                }
            } catch (e: Exception) {
                error = e.message ?: "وصل نشد"
            }
            main.post {
                pairing = null
                if (error == null) {
                    toast("به «${tv.name}» وصل شد ✓")
                    select(tv)
                } else {
                    toast("به «${tv.name}» وصل نشد: $error")
                    renderDevices()
                }
            }
        }.start()
    }

    private fun select(tv: Tv) {
        selected = tv
        Prefs.trustTv(this, tv.host)
        Prefs.setLast(this, tv.host, tv.name)
        renderDevices()
        pendingShare?.let {
            pendingShare = null
            it()
        }
    }

    private fun renderDevices() {
        devicesList.removeAllViews()
        for (tv in tvs.values) {
            val b = Button(this)
            b.text = when (tv.host) {
                selected?.host -> "✔  وصل: ${tv.name}\n${tv.host}"
                pairing -> "⏳  در انتظار تأیید تلویزیون: ${tv.name}\n${tv.host}"
                else -> "📺  ${tv.name}\n${tv.host}  —  برای اتصال بزن"
            }
            b.setAllCaps(false)
            b.setOnClickListener {
                if (tv.host == selected?.host) toast("الان به همین تلویزیون وصلی") else askConnect(tv)
            }
            devicesList.addView(b)
        }
        searchText.text = when {
            tvs.isEmpty() -> "در حال جستجوی تلویزیون… (اپ روی تلویزیون باید باز باشه)"
            else -> "دستگاه‌های آماده (${tvs.size}): روی هر کدوم بزنی، اول تأیید می‌گیره"
        }
        if (pairing == null) {
            selectedText.text = selected?.let { "وصل به: ${it.name}" } ?: "هنوز به تلویزیونی وصل نیستی؛ از لیست بالا یکی رو انتخاب کن"
        }
    }

    private fun renderQuality() {
        btnQuality.text = "کیفیت میرور: ${QUALITY_NAMES[Prefs.quality(this).coerceIn(0, QUALITY_NAMES.size - 1)]}"
    }

    private fun requireTv(): Tv? {
        val tv = selected
        if (tv == null) toast("اول تلویزیون رو انتخاب کن (یا IP رو دستی بزن)")
        return tv
    }

    // ---------------------------------------------------------------- videos and links

    private fun pickVideo() {
        if (requireTv() == null) return
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("video/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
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
            .setNegativeButton("بدون زیرنویس") { _, _ -> castFiles(pendingVideos, null) }
            .setOnCancelListener { castFiles(pendingVideos, null) }
            .show()
    }

    private fun askLink() {
        if (requireTv() == null) return
        val input = EditText(this)
        input.hint = "https://…"
        AlertDialog.Builder(this)
            .setTitle("فرستادن لینک")
            .setMessage("لینک یوتیوب (با اپ یوتیوب باکس باز می‌شه) یا لینک مستقیم فیلم (mp4، mkv، m3u8)")
            .setView(input)
            .setPositiveButton("پخش") { _, _ ->
                val url = URL_REGEX.find(input.text.toString())?.value
                if (url == null) toast("لینک معتبر نیست") else castLink(url)
            }
            .setNegativeButton("لغو", null)
            .show()
    }

    /** Episodes picked together play in name order (S01E01, S01E02, …). */
    private fun sortByName(uris: List<Uri>): List<Uri> =
        uris.map { it to Util.displayName(this, it).lowercase() }
            .sortedWith { a, b -> naturalCompare(a.second, b.second) }
            .map { it.first }

    private fun naturalCompare(a: String, b: String): Int {
        val ra = Regex("\\d+|\\D+").findAll(a).map { it.value }.toList()
        val rb = Regex("\\d+|\\D+").findAll(b).map { it.value }.toList()
        for (i in 0 until minOf(ra.size, rb.size)) {
            val x = ra[i]
            val y = rb[i]
            val c = if (x[0].isDigit() && y[0].isDigit()) {
                (x.toBigIntegerOrNull() ?: java.math.BigInteger.ZERO).compareTo(y.toBigIntegerOrNull() ?: java.math.BigInteger.ZERO)
            } else {
                x.compareTo(y)
            }
            if (c != 0) return c
        }
        return ra.size - rb.size
    }

    private fun castFiles(videos: List<Uri>, sub: Uri?) {
        val tv = requireTv() ?: return
        if (videos.isEmpty()) return
        val i = Intent(this, CastService::class.java)
            .putExtra(CastService.EXTRA_HOST, tv.host)
            .putStringArrayListExtra(CastService.EXTRA_VIDEOS, ArrayList(videos.map { it.toString() }))
        if (sub != null) i.putExtra(CastService.EXTRA_SUB, sub.toString())
        // Hand our read access to the files over to the service, so streaming keeps
        // working after this screen is closed.
        val all = videos + listOfNotNull(sub)
        val clip = ClipData.newRawUri("video", all[0])
        for (k in 1 until all.size) clip.addItem(ClipData.Item(all[k]))
        i.clipData = clip
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startCastService(i)
    }

    private fun castLink(url: String) {
        val tv = requireTv() ?: return
        val i = Intent(this, CastService::class.java)
            .putExtra(CastService.EXTRA_HOST, tv.host)
            .putExtra(CastService.EXTRA_LINK, url)
        startCastService(i)
        if (CastService.isYouTube(url)) toast("لینک یوتیوب روی تلویزیون باز می‌شه")
    }

    private fun startCastService(i: Intent) {
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        seek.progress = 0
        timeText.text = "در حال آماده‌سازی…"
        trackInfo.text = ""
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
                if (resultCode != RESULT_OK || data == null) return
                val uris = ArrayList<Uri>()
                val clip = data.clipData
                if (clip != null) {
                    for (k in 0 until clip.itemCount) clip.getItemAt(k).uri?.let { uris.add(it) }
                } else {
                    data.data?.let { uris.add(it) }
                }
                if (uris.isEmpty()) return
                uris.forEach { keepAccess(it) }
                pendingVideos = sortByName(uris)
                if (pendingVideos.size == 1) {
                    askSubtitle()
                } else {
                    toast("${pendingVideos.size} فیلم پشت سر هم پخش می‌شن")
                    castFiles(pendingVideos, null)
                }
            }
            REQ_SUB -> {
                if (pendingVideos.isEmpty()) return
                val sub = data?.data
                if (resultCode == RESULT_OK && sub != null) {
                    keepAccess(sub)
                    castFiles(pendingVideos, sub)
                } else {
                    castFiles(pendingVideos, null)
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
                        .putExtra(MirrorService.EXTRA_QUALITY, Prefs.quality(this))
                    if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
                } else {
                    toast("میرور لغو شد")
                }
            }
        }
    }

    // ---------------------------------------------------------------- state

    private fun renderVolumeKeys() {
        findViewById<Button>(R.id.btnVolumeKeys).text =
            if (VolumeKeyService.isEnabled(this)) "🎚 دکمه‌های صدای گوشی ← صدای تلویزیون: روشن ✓"
            else "🎚 کنترل صدای تلویزیون با دکمه‌های صدای گوشی (روشن کن)"
    }

    private fun explainVolumeKeys() {
        val on = VolumeKeyService.isEnabled(this)
        AlertDialog.Builder(this)
            .setTitle("صدای تلویزیون با دکمه‌های گوشی")
            .setMessage(
                (if (on) "الان روشنه ✓\n\n" else "") +
                    "وقتی چیزی روی تلویزیون پخش یا میرور می‌شه، دکمه‌های صدای گوشی صدای تلویزیون رو کم و زیاد می‌کنن. بقیهٔ وقت‌ها مثل همیشه کار می‌کنن.\n\n" +
                    "برای روشن کردن (فقط یک بار):\n" +
                    "۱. «باز کردن تنظیمات» رو بزن\n" +
                    "۲. Installed apps (برنامه‌های نصب‌شده)\n" +
                    "۳. TV Cast ← روشن\n\n" +
                    "اگه گزینه خاکستری بود: Settings ← Apps ← TV Cast ← منوی ⋮ بالا ← Allow restricted settings، بعد دوباره امتحان کن."
            )
            .setPositiveButton("باز کردن تنظیمات") { _, _ ->
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: Exception) {
                    toast("تنظیمات Accessibility باز نشد")
                }
            }
            .setNegativeButton("بستن", null)
            .show()
    }

    private fun refreshState() {
        renderVolumeKeys()
        mirrorPanel.visibility = if (MirrorService.running) View.VISIBLE else View.GONE
        remotePanel.visibility = if (CastService.running) View.VISIBLE else View.GONE
        nowPlaying.text = CastService.title
    }

    private fun onStatus(j: JSONObject) {
        val err = j.optString("error", "")
        if (err.isNotEmpty()) {
            toast("تلویزیون نتونست پخش کنه ($err). شاید فرمت فیلم یا لینک روی باکس پشتیبانی نمی‌شه.")
        }
        val pos = j.optLong("pos")
        val dur = j.optLong("dur")
        if (!userSeeking) {
            seek.max = (dur / 1000).toInt().coerceAtLeast(1)
            seek.progress = (pos / 1000).toInt()
            timeText.text = Util.formatTime(pos) + " / " + Util.formatTime(dur)
        }
        btnPlayPause.text = if (j.optBoolean("playing")) "⏸  توقف" else "▶  پخش"

        val count = j.optInt("count", 1)
        val index = j.optInt("index", 0)
        val title = j.optString("title", "")
        playlistRow.visibility = if (count > 1) View.VISIBLE else View.GONE
        if (title.isNotEmpty()) {
            nowPlaying.text = if (count > 1) "(${index + 1} از $count)  $title" else title
        }
        val parts = ArrayList<String>()
        j.optString("audio", "").takeIf { it.isNotEmpty() }?.let { parts.add("🎧 صدا: $it") }
        j.optString("subs", "").takeIf { it.isNotEmpty() }?.let { parts.add("💬 زیرنویس: $it") }
        j.optString("vol", "").takeIf { it.isNotEmpty() }?.let { parts.add("🔊 صدای تلویزیون: $it") }
        trackInfo.text = parts.joinToString("\n")
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}

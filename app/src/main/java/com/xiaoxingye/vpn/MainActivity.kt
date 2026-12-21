package com.xiaoxingye.vpn

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.RenderEffect
import android.graphics.Shader
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.integration.android.IntentIntegrator
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Single-activity UI with four pages switched by a liquid-glass bottom
 * navigation bar:
 *  0 zako主人的连接状态 — status, connect, mode switch, latency wave
 *    chart, traffic stats, website test, connectivity diagnostics.
 *  1 窝能连接的地方 — the full node list (nodes live only here).
 *  2 链接才不是主人瞎填写的地方 — scan / paste / subscription entry.
 *  3 设置 — version, mode & stats explanations, crash log, about.
 *
 * Connection handling follows the v1.7 audit fixes: connect re-entry
 * guard, pre-connect node validation, certificate pinning for nodes that
 * asked to skip verification (allowInsecure was removed from the core),
 * stored-node re-parse so parser fixes apply without re-fetching, and a
 * post-connect self-test. Mode switches while connected restart the core
 * through the service's serialized start path.
 */
class MainActivity : Activity() {

    private lateinit var tvHeaderSub: TextView
    private lateinit var tvStatusBig: TextView
    private lateinit var tvStatusDetail: TextView
    private lateinit var btnConnect: Button
    private lateinit var btnModeRule: Button
    private lateinit var btnModeGlobal: Button
    private lateinit var btnModeDirect: Button
    private lateinit var tvModeHint: TextView
    private lateinit var tvWaveMode: TextView
    private lateinit var waveView: WaveView
    private lateinit var tvWaveStats: TextView
    private lateinit var tvRate: TextView
    private lateinit var tvSessionTraffic: TextView
    private lateinit var tvHistoryTraffic: TextView
    private lateinit var btnSiteTest: Button
    private lateinit var btnDiagRun: Button
    private lateinit var btnLatency: Button
    private lateinit var listNodes: ListView
    private lateinit var tvNodeCount: TextView
    private lateinit var etSubUrl: EditText
    private lateinit var tvSubCurrent: TextView
    private lateinit var tvAddStatus: TextView
    private lateinit var tvVersion: TextView
    private lateinit var navIndicator: View

    private lateinit var pages: List<View>
    private lateinit var tabs: List<TextView>

    private val nodes = mutableListOf<Node>()
    private var selectedIndex: Int = -1
    private lateinit var adapter: NodeAdapter

    private var currentMode: XrayConfig.Mode = XrayConfig.Mode.RULE

    @Volatile
    private var currentPage: Int = 0

    @Volatile
    private var latencyTesting: Boolean = false

    @Volatile
    private var siteTesting: Boolean = false

    @Volatile
    private var connecting: Boolean = false

    @Volatile
    private var diagRunning: Boolean = false

    @Volatile
    private var lastDiagReport: String = ""

    @Volatile
    private var autoTestedStartedAt: Long = 0L

    @Volatile
    private var autoTestText: String? = null

    @Volatile
    private var modeRestarting: Boolean = false

    /** Snapshot for the wave sampler thread (nodes list is UI-thread owned). */
    @Volatile
    private var waveNode: Node? = null

    private val waveSamples = ArrayDeque<Int>()

    @Volatile
    private var waveLabel: String = "每 3 秒采样一次"

    private var pollExecutor: ScheduledExecutorService? = null

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            updateStatus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installCrashHandler()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvHeaderSub = findViewById(R.id.tvHeaderSub)
        tvStatusBig = findViewById(R.id.tvStatusBig)
        tvStatusDetail = findViewById(R.id.tvStatusDetail)
        btnConnect = findViewById(R.id.btnConnect)
        btnModeRule = findViewById(R.id.btnModeRule)
        btnModeGlobal = findViewById(R.id.btnModeGlobal)
        btnModeDirect = findViewById(R.id.btnModeDirect)
        tvModeHint = findViewById(R.id.tvModeHint)
        tvWaveMode = findViewById(R.id.tvWaveMode)
        waveView = findViewById(R.id.waveView)
        tvWaveStats = findViewById(R.id.tvWaveStats)
        tvRate = findViewById(R.id.tvRate)
        tvSessionTraffic = findViewById(R.id.tvSessionTraffic)
        tvHistoryTraffic = findViewById(R.id.tvHistoryTraffic)
        btnSiteTest = findViewById(R.id.btnSiteTest)
        btnDiagRun = findViewById(R.id.btnDiagRun)
        btnLatency = findViewById(R.id.btnLatency)
        listNodes = findViewById(R.id.listNodes)
        tvNodeCount = findViewById(R.id.tvNodeCount)
        etSubUrl = findViewById(R.id.etSubUrl)
        tvSubCurrent = findViewById(R.id.tvSubCurrent)
        tvAddStatus = findViewById(R.id.tvAddStatus)
        tvVersion = findViewById(R.id.tvVersion)
        navIndicator = findViewById(R.id.navIndicator)

        pages = listOf(
            findViewById(R.id.pageStatus),
            findViewById(R.id.pageNodes),
            findViewById(R.id.pageAdd),
            findViewById(R.id.pageSettings)
        )
        tabs = listOf(
            findViewById(R.id.tabStatus),
            findViewById(R.id.tabNodes),
            findViewById(R.id.tabAdd),
            findViewById(R.id.tabSettings)
        )
        tabs.forEachIndexed { index, tab ->
            tab.setOnClickListener { switchPage(index) }
        }
        setupNavGlass()

        nodes.addAll(Store.loadNodes(this))
        reparseStoredNodes()
        selectedIndex = Store.loadSelected(this)
        if (selectedIndex !in nodes.indices) selectedIndex = if (nodes.isEmpty()) -1 else 0
        waveNode = nodes.getOrNull(selectedIndex)
        currentMode = Store.loadMode(this)

        adapter = NodeAdapter()
        listNodes.adapter = adapter
        listNodes.setOnItemClickListener { _, _, position, _ ->
            selectedIndex = position
            waveNode = nodes.getOrNull(position)
            Store.saveSelected(this, position)
            adapter.notifyDataSetChanged()
            updateStatus()
        }
        listNodes.setOnItemLongClickListener { _, _, position, _ ->
            selectedIndex = position
            waveNode = nodes.getOrNull(position)
            confirmDelete()
            true
        }

        btnConnect.setOnClickListener { onConnectClicked() }
        btnModeRule.setOnClickListener { onModeSelected(XrayConfig.Mode.RULE) }
        btnModeGlobal.setOnClickListener { onModeSelected(XrayConfig.Mode.GLOBAL) }
        btnModeDirect.setOnClickListener { onModeSelected(XrayConfig.Mode.DIRECT) }
        findViewById<Button>(R.id.btnScan).setOnClickListener { startScan() }
        findViewById<Button>(R.id.btnPaste).setOnClickListener { showPasteDialog() }
        findViewById<Button>(R.id.btnSubFetch).setOnClickListener { fetchFromInput() }
        findViewById<Button>(R.id.btnUpdateSub).setOnClickListener { updateSubscription() }
        findViewById<Button>(R.id.btnDelete).setOnClickListener { confirmDelete() }
        findViewById<Button>(R.id.btnClear).setOnClickListener { confirmClear() }
        btnLatency.setOnClickListener { startLatencyTest() }
        btnSiteTest.setOnClickListener { startSiteTest() }
        btnDiagRun.setOnClickListener { startDiag() }
        findViewById<Button>(R.id.btnDiagCopy).setOnClickListener { copyDiagReport() }
        findViewById<Button>(R.id.btnSortLatency).setOnClickListener {
            if (latencyTesting) {
                toast("延迟测试中，测完会自动排序")
            } else if (nodes.isEmpty()) {
                toast("还没有节点")
            } else {
                sortByLatency()
                toast("已按延迟排序")
            }
        }
        findViewById<Button>(R.id.btnCopyCrash).setOnClickListener { copyCrashLog() }
        findViewById<Button>(R.id.btnClearCrash).setOnClickListener {
            try {
                crashFile().delete()
            } catch (t: Throwable) {
                // ignore
            }
            refreshCrashUi()
            toast("崩溃日志已清除")
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY)
        }

        TrafficMeter.ensureHistoryLoaded(this)
        refreshSubUi()
        refreshCrashUi()
        updateModeUi()
        switchPage(0, animate = false)
        updateStatus()
        refreshTrafficUi()
        renderWave()
    }

    /**
     * Stored nodes freeze their outboundJson at import time. Re-parse each
     * raw link with the current parser so parser fixes (certificate
     * pinning, Reality field rename, removed transports) apply to nodes
     * imported by older versions without re-fetching the subscription.
     */
    private fun reparseStoredNodes() {
        try {
            var changed = false
            for (i in nodes.indices) {
                val old = nodes[i]
                val reparsed = try {
                    NodeParser.parse(old.rawLink)
                } catch (t: Throwable) {
                    null
                } ?: continue
                if (reparsed.outboundJson != old.outboundJson) {
                    nodes[i] = reparsed.copy(latencyTenthsMs = old.latencyTenthsMs)
                    changed = true
                }
            }
            if (changed) {
                try {
                    Store.saveNodes(this, nodes)
                } catch (t: Throwable) {
                    // in-memory nodes are already fixed for this session
                }
            }
        } catch (t: Throwable) {
            // reparse must never block startup
        }
    }

    // ---------- navigation ----------

    private fun setupNavGlass() {
        try {
            val navBar = findViewById<View>(R.id.navBar)
            navBar.post {
                try {
                    val pad = (6 * resources.displayMetrics.density).toInt()
                    val tabW = (navBar.width - pad * 2) / 4
                    if (tabW > 0) {
                        val lp = navIndicator.layoutParams
                        lp.width = tabW
                        navIndicator.layoutParams = lp
                        moveIndicator(currentPage, animate = false)
                    }
                } catch (t: Throwable) {
                    // indicator sizing is cosmetic
                }
            }
            if (Build.VERSION.SDK_INT >= 31) {
                try {
                    // Frost the glass background layer only; labels and the
                    // indicator stay sharp above it.
                    findViewById<View>(R.id.navBg).setRenderEffect(
                        RenderEffect.createBlurEffect(5f, 5f, Shader.TileMode.CLAMP)
                    )
                } catch (t: Throwable) {
                    // translucent gradient fallback already looks glassy
                }
            }
        } catch (t: Throwable) {
            // navigation glass must never block startup
        }
    }

    private fun moveIndicator(index: Int, animate: Boolean) {
        try {
            val navBar = findViewById<View>(R.id.navBar)
            val pad = (6 * resources.displayMetrics.density).toInt()
            val tabW = (navBar.width - pad * 2) / 4
            if (tabW <= 0) return
            val targetX = (index * tabW).toFloat()
            if (animate) {
                navIndicator.animate()
                    .translationX(targetX)
                    .setDuration(220)
                    .start()
            } else {
                navIndicator.translationX = targetX
            }
        } catch (t: Throwable) {
            // indicator animation is cosmetic
        }
    }

    private fun switchPage(index: Int, animate: Boolean = true) {
        try {
            currentPage = index
            pages.forEachIndexed { i, page ->
                page.visibility = if (i == index) View.VISIBLE else View.GONE
            }
            tabs.forEachIndexed { i, tab ->
                tab.setTextColor(if (i == index) 0xFFFFFFFF.toInt() else 0xFFB0B0C0.toInt())
            }
            moveIndicator(index, animate)
            if (index == 0) {
                refreshTrafficUi()
                renderWave()
            }
            if (index == 3) refreshCrashUi()
        } catch (t: Throwable) {
            // page switching must never crash the app
        }
    }

    // ---------- crash log ----------

    private fun crashFile(): File = File(filesDir, "crash.log")

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                val f = crashFile()
                if (f.length() > 256 * 1024) f.writeText("") // keep the log bounded
                f.appendText("==== $ts thread=${thread.name} ====\n$sw\n")
            } catch (t: Throwable) {
                // never let logging crash the crash handler
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
    }

    private fun refreshCrashUi() {
        try {
            val tv = findViewById<TextView>(R.id.tvCrash)
            val copyBtn = findViewById<Button>(R.id.btnCopyCrash)
            val clearBtn = findViewById<Button>(R.id.btnClearCrash)
            val f = crashFile()
            if (!f.exists() || f.length() == 0L) {
                tv.text = "暂无崩溃日志（应用上次正常运行）"
                copyBtn.isEnabled = false
                clearBtn.isEnabled = false
                return
            }
            val text = f.readText()
            val last = text.substringAfterLast("==== ").let { "==== $it" }
            val preview = last.lines().take(12).joinToString("\n")
            tv.text = "上次崩溃日志（发给开发者可定位问题）：\n$preview"
            copyBtn.isEnabled = true
            clearBtn.isEnabled = true
        } catch (t: Throwable) {
            // crash-log UI must never crash startup
        }
    }

    private fun copyCrashLog() {
        try {
            val f = crashFile()
            if (!f.exists() || f.length() == 0L) {
                toast("暂无崩溃日志")
                return
            }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE)
                as android.content.ClipboardManager
            cm.setPrimaryClip(
                android.content.ClipData.newPlainText("crash", f.readText())
            )
            toast("崩溃日志已复制")
        } catch (t: Throwable) {
            toast("复制失败：${t.message}")
        }
    }

    // ---------- lifecycle / pollers ----------

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(XyVpnService.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(stateReceiver, filter)
        }
        startPollers()
        updateStatus()
    }

    override fun onPause() {
        super.onPause()
        try {
            unregisterReceiver(stateReceiver)
        } catch (t: Throwable) {
            // already unregistered
        }
        stopPollers()
    }

    override fun onDestroy() {
        stopPollers()
        super.onDestroy()
    }

    /**
     * Foreground-only pollers: traffic every 1s, wave sampling every 3s
     * (sampled only while page 1 is visible). Stopped in onPause so no
     * thread outlives the visible UI; core counters accumulate while
     * paused, so traffic totals lose nothing.
     */
    private fun startPollers() {
        try {
            stopPollers()
            val executor = Executors.newScheduledThreadPool(2) { r ->
                Thread(r, "ui-poll").apply { isDaemon = true }
            }
            pollExecutor = executor
            executor.scheduleAtFixedRate({
                try {
                    TrafficMeter.poll(applicationContext)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        refreshTrafficUi()
                    }
                } catch (t: Throwable) {
                    // poller must never crash the app
                }
            }, 0, 1, TimeUnit.SECONDS)
            executor.scheduleWithFixedDelay({
                try {
                    if (currentPage == 0) sampleWaveOnce()
                } catch (t: Throwable) {
                    // sampler must never crash the app
                }
            }, 0, 3, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            // pollers are best-effort
        }
    }

    private fun stopPollers() {
        try {
            pollExecutor?.shutdownNow()
        } catch (t: Throwable) {
            // ignore
        }
        pollExecutor = null
        try {
            TrafficMeter.save(this)
        } catch (t: Throwable) {
            // ignore
        }
    }

    // ---------- mode ----------

    private fun onModeSelected(mode: XrayConfig.Mode) {
        try {
            if (mode == currentMode) return
            currentMode = mode
            Store.saveMode(this, mode)
            updateModeUi()
            when (XyVpnService.state) {
                XyVpnService.State.RUNNING -> {
                    toast("正在以「${mode.label}」重启连接…")
                    updateStatus() // triggers the serialized mode restart
                }
                XyVpnService.State.STARTING ->
                    toast("正在连接，连接完成后自动切换为「${mode.label}」")
                else -> toast("已切换为「${mode.label}」，连接时生效")
            }
        } catch (t: Throwable) {
            toast("切换模式失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun updateModeUi() {
        try {
            val buttons = listOf(
                btnModeRule to XrayConfig.Mode.RULE,
                btnModeGlobal to XrayConfig.Mode.GLOBAL,
                btnModeDirect to XrayConfig.Mode.DIRECT
            )
            for ((btn, mode) in buttons) {
                if (mode == currentMode) {
                    btn.setBackgroundResource(R.drawable.glass_segment_selected)
                    btn.setTextColor(0xFFFFFFFF.toInt())
                } else {
                    btn.setBackgroundResource(android.R.color.transparent)
                    btn.setTextColor(0xFFB0B0C0.toInt())
                }
            }
            tvModeHint.text = when (currentMode) {
                XrayConfig.Mode.RULE -> "常用国内域名与局域网直连，其余走节点"
                XrayConfig.Mode.GLOBAL -> "全部流量走节点（局域网除外）"
                XrayConfig.Mode.DIRECT -> "隧道保持开启，全部流量直连不经节点"
            }
        } catch (t: Throwable) {
            // mode UI must never crash the app
        }
    }

    /**
     * If the running core was launched with a different mode than the
     * persisted selection, restart it through the normal start path
     * (service executor serializes stop/start). Runs from updateStatus,
     * so it also covers a mode picked while STARTING.
     */
    private fun maybeRestartForMode() {
        try {
            if (XyVpnService.runningMode == currentMode) {
                modeRestarting = false
                return
            }
            if (XyVpnService.state != XyVpnService.State.RUNNING) return
            if (connecting || modeRestarting) return
            val runningName = XyVpnService.runningNodeName
            val node = nodes.firstOrNull { it.name == runningName }
                ?: nodes.getOrNull(selectedIndex)
                ?: return
            modeRestarting = true
            startVpn(node, keepSession = true)
        } catch (t: Throwable) {
            // mode restart must never break status updates
        }
    }

    // ---------- connect / disconnect ----------

    private fun onConnectClicked() {
        if (connecting || XyVpnService.state == XyVpnService.State.STARTING) {
            toast("正在连接中，请稍候")
            return
        }
        if (XyVpnService.isRunning) {
            startService(Intent(this, XyVpnService::class.java).setAction(XyVpnService.ACTION_STOP))
            tvStatusBig.text = "正在断开…"
            btnConnect.isEnabled = false
            TrafficMeter.save(this)
            return
        }
        val node = nodes.getOrNull(selectedIndex)
        if (node == null) {
            toast("先去「窝能连接的地方」选中一个节点")
            switchPage(1)
            return
        }
        val problem = XrayConfig.validateNode(node)
        if (problem != null) {
            toast(problem)
            return
        }
        val prepare = VpnService.prepare(this)
        if (prepare != null) {
            startActivityForResult(prepare, REQ_VPN)
        } else {
            startVpn(node)
        }
    }

    private fun startVpn(node: Node, keepSession: Boolean = false) {
        if (connecting) return
        connecting = true
        btnConnect.isEnabled = false
        btnConnect.text = "正在连接…"
        tvStatusBig.text = "正在连接…"
        tvStatusDetail.text = "正在连接 ${node.name}（${currentMode.label}）…"
        if (!keepSession && !XyVpnService.isRunning) {
            TrafficMeter.resetSession()
        }
        val mode = currentMode
        thread(name = "vpn-prepare") {
            try {
                // Nodes that asked to skip cert verification need a pin:
                // allowInsecure was removed from the core. Fetching is a
                // direct TLS handshake (our app bypasses the tunnel).
                val pin = try {
                    CertPin.pinFor(applicationContext, node)
                } catch (t: Throwable) {
                    null
                }
                val logDir = File(filesDir, "xray").apply { mkdirs() }.absolutePath
                val config = XrayConfig.build(node, logDir, pin, mode)
                runOnUiThread {
                    connecting = false
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    try {
                        val intent = Intent(this, XyVpnService::class.java)
                            .putExtra(XyVpnService.EXTRA_CONFIG, config)
                            .putExtra(XyVpnService.EXTRA_NODE_NAME, node.name)
                            .putExtra(XyVpnService.EXTRA_MODE, mode.prefValue)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            startForegroundService(intent)
                        } else {
                            startService(intent)
                        }
                        tvStatusDetail.text = "正在连接 ${node.name}（${mode.label}）…"
                    } catch (t: Throwable) {
                        modeRestarting = false
                        toast("启动 VPN 服务失败：${t.message ?: t.javaClass.simpleName}")
                        updateStatus()
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    connecting = false
                    modeRestarting = false
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    toast("生成配置失败：${t.message ?: t.javaClass.simpleName}")
                    updateStatus()
                }
            }
        }
    }

    // ---------- wave chart sampling ----------

    /**
     * One wave sample. Connected: real request through the running core
     * (measureDelay, integer ms). Not connected but a node is selected:
     * TCP direct connect to that node. No node: hint only. Blocking;
     * called from the sampler thread. Never throws.
     */
    private fun sampleWaveOnce() {
        try {
            val running = XyVpnService.isRunning
            val node = waveNode
            val sample: Int
            val label: String
            when {
                running -> {
                    label = if (XyVpnService.runningMode == XrayConfig.Mode.DIRECT) {
                        "直连延迟（隧道直连）"
                    } else {
                        "经节点延迟"
                    }
                    sample = try {
                        val ms = XyVpnService.measureDelay(
                            "https://www.google.com/generate_204"
                        )
                        if (ms >= 0) ms.toInt() else -1
                    } catch (t: Throwable) {
                        -1
                    }
                }
                node != null -> {
                    label = "到节点直连延迟（TCP）"
                    val tenths = Latency.measure(node.address, node.port)
                    sample = if (tenths >= 0) tenths / 10 else -1
                }
                else -> {
                    label = "还没有节点，去「窝能连接的地方」选一个吧"
                    sample = Int.MIN_VALUE
                }
            }
            waveLabel = label
            if (sample != Int.MIN_VALUE) {
                synchronized(waveSamples) {
                    waveSamples.addLast(sample)
                    while (waveSamples.size > WaveView.MAX_SAMPLES) {
                        waveSamples.removeFirst()
                    }
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                renderWave()
            }
        } catch (t: Throwable) {
            // sampling must never crash the app
        }
    }

    private fun renderWave() {
        try {
            val snapshot = synchronized(waveSamples) { waveSamples.toList() }
            waveView.setSamples(snapshot, waveLabel)
            tvWaveMode.text = "每 3 秒采样 · $waveLabel"
            val valid = snapshot.filter { it >= 0 }
            val timeouts = snapshot.count { it < 0 }
            tvWaveStats.text = if (valid.isEmpty()) {
                if (snapshot.isEmpty()) "" else "最近 ${snapshot.size} 个样本全部超时"
            } else {
                val last = valid.last()
                "当前 ${last} ms · 最小 ${valid.minOrNull()} ms · " +
                    "平均 ${valid.average().toInt()} ms · 最大 ${valid.maxOrNull()} ms" +
                    if (timeouts > 0) " · 超时 ${timeouts} 次" else ""
            }
        } catch (t: Throwable) {
            // rendering must never crash the app
        }
    }

    // ---------- traffic ----------

    private fun refreshTrafficUi() {
        try {
            if (TrafficMeter.source == TrafficMeter.Source.NONE && XyVpnService.isRunning) {
                tvRate.text = "流量统计不可用"
            } else {
                tvRate.text = "↓ ${TrafficMeter.formatRate(TrafficMeter.rateDown)}" +
                    "    ↑ ${TrafficMeter.formatRate(TrafficMeter.rateUp)}"
            }
            tvSessionTraffic.text = "本次连接：↓ ${TrafficMeter.formatBytes(TrafficMeter.sessionDown)}" +
                " · ↑ ${TrafficMeter.formatBytes(TrafficMeter.sessionUp)}"
            tvHistoryTraffic.text = "历史累计：↓ ${TrafficMeter.formatBytes(TrafficMeter.historyDown)}" +
                " · ↑ ${TrafficMeter.formatBytes(TrafficMeter.historyUp)}"
        } catch (t: Throwable) {
            // traffic UI must never crash the app
        }
    }

    // ---------- add nodes ----------

    private fun startScan() {
        if (checkSelfPermission(Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
            return
        }
        launchScanner()
    }

    private fun launchScanner() {
        IntentIntegrator(this)
            .setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
            .setPrompt("扫描节点或订阅二维码")
            .setBeepEnabled(false)
            .setOrientationLocked(true)
            .initiateScan()
    }

    private fun showPasteDialog() {
        val input = EditText(this).apply {
            hint = "vmess:// / vless:// / trojan:// / ss://"
            setSingleLine(false)
            minLines = 3
        }
        AlertDialog.Builder(this)
            .setTitle("粘贴节点链接")
            .setMessage("支持单个节点链接，也可以粘贴多行（每行一个）")
            .setView(input)
            .setPositiveButton("添加") { _, _ ->
                val text = input.text.toString().trim()
                if (text.isEmpty()) return@setPositiveButton
                if (text.startsWith("http://", true) || text.startsWith("https://", true)) {
                    Store.saveSubUrl(this, text)
                    refreshSubUi()
                    fetchSubscription(text)
                } else {
                    val parsed = NodeParser.parseMany(text)
                    if (parsed.isEmpty()) {
                        toast("没有识别到节点链接")
                        tvAddStatus.text = "没有识别到节点链接，检查一下格式再试～"
                    } else {
                        addNodes(parsed, replaceAll = false)
                        toast("已添加 ${parsed.size} 个节点")
                        tvAddStatus.text = "已添加 ${parsed.size} 个节点，去「窝能连接的地方」看看吧"
                        switchPage(1)
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun refreshSubUi() {
        try {
            val url = Store.loadSubUrl(this)
            tvSubCurrent.text = if (url.isEmpty()) {
                "当前订阅链接：未设置"
            } else {
                "当前订阅链接：$url"
            }
            if (etSubUrl.text.toString() != url) {
                etSubUrl.setText(url)
            }
        } catch (t: Throwable) {
            // subscription UI must never crash the app
        }
    }

    private fun fetchFromInput() {
        val url = etSubUrl.text.toString().trim()
        if (url.isEmpty()) {
            toast("先填写订阅链接")
            return
        }
        Store.saveSubUrl(this, url)
        refreshSubUi()
        fetchSubscription(url)
    }

    private fun updateSubscription() {
        val fromInput = etSubUrl.text.toString().trim()
        val url = fromInput.ifEmpty { Store.loadSubUrl(this) }
        if (url.isEmpty()) {
            toast("还没有保存订阅链接，先在上面填写")
            return
        }
        Store.saveSubUrl(this, url)
        refreshSubUi()
        fetchSubscription(url)
    }

    private fun fetchSubscription(url: String) {
        tvAddStatus.text = "正在拉取订阅…"
        thread(name = "sub-fetch") {
            try {
                val fetched = Subscription.fetch(url)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    try {
                        addNodes(fetched, replaceAll = true)
                        toast("订阅更新成功，共 ${fetched.size} 个节点")
                        tvAddStatus.text = "订阅更新成功，共 ${fetched.size} 个节点"
                        switchPage(1)
                    } catch (t: Throwable) {
                        toast("保存节点失败：${t.message ?: t.javaClass.simpleName}")
                        tvAddStatus.text = "保存节点失败：${t.message ?: t.javaClass.simpleName}"
                    }
                    updateStatus()
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    toast("订阅拉取失败：${t.message ?: t.javaClass.simpleName}")
                    tvAddStatus.text = "订阅拉取失败：${t.message ?: t.javaClass.simpleName}"
                    updateStatus()
                }
            }
        }
    }

    private fun addNodes(newNodes: List<Node>, replaceAll: Boolean) {
        try {
            if (replaceAll) {
                nodes.clear()
                nodes.addAll(newNodes)
                selectedIndex = if (nodes.isEmpty()) -1 else 0
            } else {
                val existingLinks = nodes.map { it.rawLink }.toHashSet()
                for (n in newNodes) {
                    if (n.rawLink !in existingLinks) nodes.add(n)
                }
                if (selectedIndex !in nodes.indices && nodes.isNotEmpty()) {
                    selectedIndex = nodes.size - 1
                }
            }
            waveNode = nodes.getOrNull(selectedIndex)
            try {
                Store.saveNodes(this, nodes)
                Store.saveSelected(this, selectedIndex)
            } catch (t: Throwable) {
                toast("保存节点失败：${t.message ?: t.javaClass.simpleName}")
            }
            adapter.notifyDataSetChanged()
            updateStatus()
        } catch (t: Throwable) {
            toast("添加节点失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    // ---------- website connectivity test ----------

    private fun startSiteTest() {
        if (siteTesting) return
        val node = nodes.getOrNull(selectedIndex)
        if (node == null) {
            toast("先选中一个节点再做网站测试")
            return
        }
        siteTesting = true
        val results = SiteTest.SITES.map { SiteTest.Result(it) }
        btnSiteTest.isEnabled = false
        btnSiteTest.text = "测试中 0/${results.size}"
        try {
            findViewById<View>(R.id.siteBox).visibility = View.VISIBLE
            findViewById<TextView>(R.id.tvSiteTitle).text =
                "网站连接测试（经节点「${node.name}」代理）"
        } catch (t: Throwable) {
            // result area is cosmetic; the test still runs
        }
        renderSiteResults(results)
        toast("开始网站测试，经节点「${node.name}」真实请求各站点…")
        thread(name = "site-test") {
            try {
                val config = try {
                    val pin = try {
                        CertPin.pinFor(applicationContext, node)
                    } catch (t: Throwable) {
                        null
                    }
                    XrayConfig.buildForMeasure(node, pin)
                } catch (t: Throwable) {
                    runOnUiThread {
                        siteTesting = false
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        btnSiteTest.isEnabled = true
                        btnSiteTest.text = "网站测试"
                        toast("生成测试配置失败：${t.message ?: t.javaClass.simpleName}")
                    }
                    return@thread
                }
                try {
                    val assetDir = File(filesDir, "xray").apply { mkdirs() }
                    libv2ray.Libv2ray.initCoreEnv(assetDir.absolutePath, "")
                } catch (t: Throwable) {
                    // core env may already be initialized by the VPN service
                }
                SiteTest.runAll(
                    config,
                    results,
                    onUpdate = { done, all ->
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            try {
                                btnSiteTest.text = "测试中 $done/$all"
                                renderSiteResults(results)
                            } catch (t: Throwable) {
                                // UI update must never crash the test
                            }
                        }
                    },
                    onDone = {
                        runOnUiThread {
                            siteTesting = false
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            try {
                                btnSiteTest.isEnabled = true
                                btnSiteTest.text = "网站测试"
                                renderSiteResults(results)
                                val okCount = results.count { it.state == SiteTest.State.OK }
                                val httpCount =
                                    results.count { it.state == SiteTest.State.HTTP_STATUS }
                                toast(
                                    "网站测试完成：$okCount 个站点正常打开" +
                                        if (httpCount > 0) "，$httpCount 个已连通但被站点拦截" else ""
                                )
                            } catch (t: Throwable) {
                                toast("网站测试出错：${t.message ?: t.javaClass.simpleName}")
                            }
                        }
                    }
                )
            } catch (t: Throwable) {
                runOnUiThread {
                    siteTesting = false
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    btnSiteTest.isEnabled = true
                    btnSiteTest.text = "网站测试"
                    toast("网站测试失败：${t.message ?: t.javaClass.simpleName}")
                }
            }
        }
    }

    private fun renderSiteResults(results: List<SiteTest.Result>) {
        try {
            val tv = findViewById<TextView>(R.id.tvSiteResults)
            val sb = android.text.SpannableStringBuilder()
            for ((i, r) in results.withIndex()) {
                val (line, color) = when (r.state) {
                    SiteTest.State.PENDING ->
                        "${r.site.name}：测试中…" to 0xFF808090.toInt()
                    SiteTest.State.OK ->
                        "✓ ${r.site.name}：${r.ms} ms" to
                            if (r.ms < 1000) 0xFF4CAF50.toInt() else 0xFFFFC107.toInt()
                    SiteTest.State.HTTP_STATUS ->
                        "⚠ ${r.site.name}：已连通，${r.detail}（站点拦截代理 IP 时常见）" to
                            0xFFFFC107.toInt()
                    SiteTest.State.TIMEOUT ->
                        "✗ ${r.site.name}：超时" to 0xFFF44336.toInt()
                    SiteTest.State.FAIL ->
                        "✗ ${r.site.name}：失败 ${r.detail}" to 0xFFF44336.toInt()
                }
                val start = sb.length
                sb.append(line)
                sb.setSpan(
                    ForegroundColorSpan(color), start, sb.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                if (i < results.size - 1) sb.append("\n")
            }
            tv.text = sb
        } catch (t: Throwable) {
            // rendering must never crash the app
        }
    }

    // ---------- latency test ----------

    private fun startLatencyTest() {
        if (latencyTesting) return
        if (nodes.isEmpty()) {
            toast("还没有节点，先添加节点再测延迟")
            return
        }
        latencyTesting = true
        val snapshot = nodes.toList()
        val total = snapshot.size
        btnLatency.isEnabled = false
        btnLatency.text = "测试中 0/$total"
        // reset so rows show 测试中… instead of stale values
        for (n in snapshot) n.latencyTenthsMs = -1
        adapter.notifyDataSetChanged()
        toast("开始延迟测试（TCP 直连近似值）…")
        thread(name = "latency-test") {
            try {
                Latency.measureAll(
                    snapshot,
                    onProgress = { done, all, _ ->
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            try {
                                btnLatency.text = "测试中 $done/$all"
                                adapter.notifyDataSetChanged()
                            } catch (t: Throwable) {
                                // UI update must never crash the test
                            }
                        }
                    },
                    onDone = {
                        // persist results even if the UI is gone
                        try {
                            Store.saveNodes(applicationContext, nodes)
                        } catch (t: Throwable) {
                            // ignore
                        }
                        runOnUiThread {
                            latencyTesting = false
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            try {
                                btnLatency.isEnabled = true
                                btnLatency.text = "延迟测试"
                                sortByLatency()
                                val ok = snapshot.filter { it.latencyTenthsMs >= 0 }
                                val failed = snapshot.size - ok.size
                                val fastest = ok.minByOrNull { it.latencyTenthsMs }
                                val msg = if (fastest != null) {
                                    "延迟测试完成：${ok.size} 个可用，最快 ${formatLatency(fastest.latencyTenthsMs)}" +
                                        "（${fastest.name}），$failed 个超时，已按延迟排序"
                                } else {
                                    "延迟测试完成：全部超时（${snapshot.size} 个），请检查网络或节点"
                                }
                                toast(msg)
                            } catch (t: Throwable) {
                                toast("延迟测试出错：${t.message ?: t.javaClass.simpleName}")
                            }
                        }
                    }
                )
            } catch (t: Throwable) {
                runOnUiThread {
                    latencyTesting = false
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    btnLatency.isEnabled = true
                    btnLatency.text = "延迟测试"
                    toast("延迟测试失败：${t.message ?: t.javaClass.simpleName}")
                }
            }
        }
    }

    /** Sort nodes by latency ascending; untested after measured, timeouts last. Keeps the selected node selected. */
    private fun sortByLatency() {
        try {
            val selected = nodes.getOrNull(selectedIndex)
            nodes.sortWith(
                compareBy { n: Node ->
                    when {
                        n.latencyTenthsMs >= 0 -> n.latencyTenthsMs
                        n.latencyTenthsMs == -1 -> Int.MAX_VALUE - 1
                        else -> Int.MAX_VALUE
                    }
                }
            )
            selectedIndex = if (selected != null) {
                nodes.indexOf(selected).let { if (it >= 0) it else 0 }
            } else {
                if (nodes.isEmpty()) -1 else 0
            }
            waveNode = nodes.getOrNull(selectedIndex)
            try {
                Store.saveNodes(this, nodes)
                Store.saveSelected(this, selectedIndex)
            } catch (t: Throwable) {
                toast("保存排序失败：${t.message ?: t.javaClass.simpleName}")
            }
            adapter.notifyDataSetChanged()
            updateStatus()
        } catch (t: Throwable) {
            toast("排序失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    /** Tenths of a millisecond -> "128.4 ms". */
    private fun formatLatency(tenths: Int): String = "${tenths / 10}.${tenths % 10} ms"

    private fun latencyText(node: Node): String = when {
        node.latencyTenthsMs >= 0 -> formatLatency(node.latencyTenthsMs)
        node.latencyTenthsMs == Latency.FAILED -> "超时"
        latencyTesting -> "测试中…"
        else -> "未测"
    }

    private fun latencyColor(node: Node): Int = when {
        node.latencyTenthsMs in 0 until 2000 -> 0xFF4CAF50.toInt()
        node.latencyTenthsMs in 2000 until 5000 -> 0xFFFFC107.toInt()
        node.latencyTenthsMs >= 5000 -> 0xFFF44336.toInt()
        else -> 0xFF808090.toInt()
    }

    private fun confirmDelete() {
        val node = nodes.getOrNull(selectedIndex)
        if (node == null) {
            toast("没有选中的节点")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("删除节点")
            .setMessage("删除「${node.name}」？")
            .setPositiveButton("删除") { _, _ ->
                nodes.removeAt(selectedIndex)
                if (selectedIndex >= nodes.size) selectedIndex = nodes.size - 1
                waveNode = nodes.getOrNull(selectedIndex)
                Store.saveNodes(this, nodes)
                Store.saveSelected(this, selectedIndex)
                adapter.notifyDataSetChanged()
                updateStatus()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmClear() {
        if (nodes.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("清空节点")
            .setMessage("删除全部 ${nodes.size} 个节点？")
            .setPositiveButton("清空") { _, _ ->
                nodes.clear()
                selectedIndex = -1
                waveNode = null
                Store.saveNodes(this, nodes)
                Store.saveSelected(this, -1)
                adapter.notifyDataSetChanged()
                updateStatus()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------- connection diagnostics ----------

    private fun startDiag() {
        if (diagRunning) return
        diagRunning = true
        btnDiagRun.isEnabled = false
        btnDiagRun.text = "测试中…"
        try {
            findViewById<View>(R.id.diagBox).visibility = View.VISIBLE
            findViewById<TextView>(R.id.tvDiag).text = "正在运行连通性测试（约需数秒）…"
        } catch (t: Throwable) {
            // result area is cosmetic; the test still runs
        }
        thread(name = "diag") {
            val report = try {
                Diag.fullReport(applicationContext)
            } catch (t: Throwable) {
                "诊断运行失败：${t.message ?: t.javaClass.simpleName}"
            }
            lastDiagReport = report
            runOnUiThread {
                diagRunning = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                try {
                    btnDiagRun.isEnabled = true
                    btnDiagRun.text = "连通性测试"
                    findViewById<TextView>(R.id.tvDiag).text = report
                    toast("诊断完成，可点「复制诊断报告」发给开发者")
                } catch (t: Throwable) {
                    toast("诊断显示出错：${t.message ?: t.javaClass.simpleName}")
                }
            }
        }
    }

    private fun copyDiagReport() {
        try {
            if (lastDiagReport.isEmpty()) {
                toast("先点「连通性测试」运行一次诊断")
                return
            }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE)
                as android.content.ClipboardManager
            cm.setPrimaryClip(
                android.content.ClipData.newPlainText("diag", lastDiagReport)
            )
            toast("诊断报告已复制，可粘贴发给开发者")
        } catch (t: Throwable) {
            toast("复制失败：${t.message}")
        }
    }

    /** One quick self-test per successful connect; result lands in the status line. */
    private fun maybeAutoQuickTest() {
        try {
            if (XyVpnService.state != XyVpnService.State.RUNNING) return
            val startedAt = XyVpnService.startedAtMs
            if (startedAt <= 0L || startedAt == autoTestedStartedAt) return
            autoTestedStartedAt = startedAt
            autoTestText = "已连接，正在自检连通性…"
            updateStatus()
            thread(name = "diag-auto") {
                try {
                    Thread.sleep(1500)
                } catch (t: Throwable) {
                    // ignore
                }
                val result = try {
                    Diag.quickTest()
                } catch (t: Throwable) {
                    Diag.QuickResult(false, "自检出错：${t.message ?: t.javaClass.simpleName}")
                }
                autoTestText = result.text
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    updateStatus()
                }
            }
        } catch (t: Throwable) {
            // auto test must never break status updates
        }
    }

    // ---------- results ----------

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) {
                nodes.getOrNull(selectedIndex)?.let { startVpn(it) }
            } else {
                toast("未授权 VPN，无法连接")
            }
            return
        }
        val scan = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (scan != null) {
            val content = scan.contents?.trim()
            if (content.isNullOrEmpty()) {
                toast("已取消扫码")
                return
            }
            when {
                content.startsWith("http://", true) ||
                    content.startsWith("https://", true) -> {
                    Store.saveSubUrl(this, content)
                    refreshSubUi()
                    fetchSubscription(content)
                }
                else -> {
                    val node = NodeParser.parse(content)
                    if (node == null) {
                        toast("二维码内容不是可识别的节点链接")
                    } else {
                        addNodes(listOf(node), replaceAll = false)
                        selectedIndex = nodes.indexOfLast { it.rawLink == node.rawLink }
                        waveNode = nodes.getOrNull(selectedIndex)
                        Store.saveSelected(this, selectedIndex)
                        adapter.notifyDataSetChanged()
                        toast("已添加节点：${node.name}")
                        switchPage(1)
                    }
                }
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                launchScanner()
            } else {
                toast("需要相机权限才能扫码")
            }
        }
    }

    // ---------- UI helpers ----------

    private fun updateStatus() {
        val state = XyVpnService.state
        val running = state == XyVpnService.State.RUNNING
        btnConnect.isEnabled = !connecting && state != XyVpnService.State.STARTING
        btnConnect.text = when {
            connecting || state == XyVpnService.State.STARTING -> "正在连接…"
            running -> "断开"
            else -> "连接"
        }
        tvStatusBig.text = when {
            running -> "已连接"
            connecting || state == XyVpnService.State.STARTING -> "正在连接…"
            state == XyVpnService.State.ERROR -> "连接失败"
            else -> "未连接"
        }
        tvStatusDetail.text = when {
            running -> {
                val sel = nodes.getOrNull(selectedIndex)
                val base = "已连接：${XyVpnService.runningNodeName ?: ""}" +
                    "（${XyVpnService.runningMode.label}）"
                val withSel = if (sel != null && sel.name != XyVpnService.runningNodeName) {
                    "$base · 已选 ${sel.name}，断开后连接生效"
                } else {
                    base
                }
                val auto = autoTestText
                if (auto != null) "$withSel · $auto" else withSel
            }
            state == XyVpnService.State.STARTING ->
                "正在连接 ${XyVpnService.runningNodeName ?: ""}…"
            state == XyVpnService.State.ERROR && XyVpnService.lastError != null ->
                "连接失败：${XyVpnService.lastError}"
            nodes.isEmpty() -> "还没有节点，去「链接才不是主人瞎填写的地方」添加吧"
            else -> {
                val sel = nodes.getOrNull(selectedIndex)
                if (sel != null) {
                    "已选节点：${sel.name}（${currentMode.label}）"
                } else {
                    "共 ${nodes.size} 个节点，去「窝能连接的地方」选一个"
                }
            }
        }
        tvHeaderSub.text = "${currentMode.label} · ${nodes.size} 个节点"
        tvNodeCount.text = "节点列表（${nodes.size} 个）"
        tvVersion.text = "小星野VPN v1.8（versionCode 9）\n" +
            "Xray 核心：${XyVpnService.coreVersion ?: "连接后显示"}"
        adapter.notifyDataSetChanged()
        maybeRestartForMode()
        maybeAutoQuickTest()
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private inner class NodeAdapter :
        ArrayAdapter<Node>(this, android.R.layout.simple_list_item_2, android.R.id.text1, nodes) {

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val node = nodes.getOrNull(position)
                ?: return convertView ?: View(this@MainActivity)
            val view = super.getView(position, convertView, parent)
            val title = view.findViewById<TextView>(android.R.id.text1)
            val sub = view.findViewById<TextView>(android.R.id.text2)
            val mark = if (position == selectedIndex) "● " else "○ "
            title.text = mark + node.name
            title.setTextColor(0xFFFFFFFF.toInt())
            title.textSize = 16f
            val base = "${node.protocol} · ${node.address}:${node.port} · "
            val lat = latencyText(node)
            val span = SpannableString(base + lat)
            span.setSpan(
                ForegroundColorSpan(latencyColor(node)),
                base.length, base.length + lat.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            sub.text = span
            sub.setTextColor(0xFF9A9AB0.toInt())
            sub.textSize = 13f
            view.setBackgroundResource(
                if (position == selectedIndex) {
                    R.drawable.glass_row_selected
                } else {
                    R.drawable.glass_row
                }
            )
            return view
        }
    }

    companion object {
        private const val REQ_VPN = 100
        private const val REQ_CAMERA = 101
        private const val REQ_NOTIFY = 102
    }
}

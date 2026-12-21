package com.xiaoxingye.vpn

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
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
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private lateinit var tvStatus: TextView
    private lateinit var btnConnect: Button
    private lateinit var btnLatency: Button
    private lateinit var btnSiteTest: Button
    private lateinit var listNodes: ListView

    private val nodes = mutableListOf<Node>()
    private var selectedIndex: Int = -1
    private lateinit var adapter: NodeAdapter

    @Volatile
    private var latencyTesting: Boolean = false

    @Volatile
    private var siteTesting: Boolean = false

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            updateStatus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installCrashHandler()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        btnConnect = findViewById(R.id.btnConnect)
        btnLatency = findViewById(R.id.btnLatency)
        btnSiteTest = findViewById(R.id.btnSiteTest)
        listNodes = findViewById(R.id.listNodes)

        nodes.addAll(Store.loadNodes(this))
        selectedIndex = Store.loadSelected(this)
        if (selectedIndex !in nodes.indices) selectedIndex = if (nodes.isEmpty()) -1 else 0

        adapter = NodeAdapter()
        listNodes.adapter = adapter
        listNodes.setOnItemClickListener { _, _, position, _ ->
            selectedIndex = position
            Store.saveSelected(this, position)
            adapter.notifyDataSetChanged()
            updateStatus()
        }
        listNodes.setOnItemLongClickListener { _, _, position, _ ->
            selectedIndex = position
            confirmDelete()
            true
        }

        btnConnect.setOnClickListener { onConnectClicked() }
        findViewById<Button>(R.id.btnScan).setOnClickListener { startScan() }
        findViewById<Button>(R.id.btnPaste).setOnClickListener { showPasteDialog() }
        findViewById<Button>(R.id.btnSub).setOnClickListener { showSubDialog() }
        findViewById<Button>(R.id.btnUpdateSub).setOnClickListener {
            val url = Store.loadSubUrl(this)
            if (url.isEmpty()) {
                toast("还没有保存订阅链接，先点「订阅链接」添加")
            } else {
                fetchSubscription(url)
            }
        }
        findViewById<Button>(R.id.btnDelete).setOnClickListener { confirmDelete() }
        findViewById<Button>(R.id.btnClear).setOnClickListener { confirmClear() }
        btnLatency.setOnClickListener { startLatencyTest() }
        btnSiteTest.setOnClickListener { startSiteTest() }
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

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY)
        }

        showCrashLogIfAny()
        updateStatus()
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

    private fun showCrashLogIfAny() {
        try {
            val f = crashFile()
            if (!f.exists() || f.length() == 0L) return
            val text = f.readText()
            val last = text.substringAfterLast("==== ").let { "==== $it" }
            val preview = last.lines().take(12).joinToString("\n")
            val box = findViewById<View>(R.id.crashBox)
            val tv = findViewById<TextView>(R.id.tvCrash)
            tv.text = "上次崩溃日志（发给开发者可定位问题）：\n$preview"
            box.visibility = View.VISIBLE
            findViewById<Button>(R.id.btnCopyCrash).setOnClickListener {
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    cm.setPrimaryClip(
                        android.content.ClipData.newPlainText("crash", text)
                    )
                    toast("崩溃日志已复制")
                } catch (t: Throwable) {
                    toast("复制失败：${t.message}")
                }
            }
            findViewById<Button>(R.id.btnClearCrash).setOnClickListener {
                try {
                    f.delete()
                } catch (t: Throwable) {
                    // ignore
                }
                box.visibility = View.GONE
            }
        } catch (t: Throwable) {
            // crash-log UI must never crash startup
        }
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(XyVpnService.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(stateReceiver, filter)
        }
        updateStatus()
    }

    override fun onPause() {
        super.onPause()
        try {
            unregisterReceiver(stateReceiver)
        } catch (t: Throwable) {
            // already unregistered
        }
    }

    // ---------- connect / disconnect ----------

    private fun onConnectClicked() {
        if (XyVpnService.isRunning) {
            startService(Intent(this, XyVpnService::class.java).setAction(XyVpnService.ACTION_STOP))
            tvStatus.text = "正在断开…"
            return
        }
        val node = nodes.getOrNull(selectedIndex)
        if (node == null) {
            toast("先添加并选中一个节点")
            return
        }
        val prepare = VpnService.prepare(this)
        if (prepare != null) {
            startActivityForResult(prepare, REQ_VPN)
        } else {
            startVpn(node)
        }
    }

    private fun startVpn(node: Node) {
        val config = try {
            XrayConfig.build(node)
        } catch (t: Throwable) {
            toast("生成配置失败：${t.message ?: t.javaClass.simpleName}")
            return
        }
        val intent = Intent(this, XyVpnService::class.java)
            .putExtra(XyVpnService.EXTRA_CONFIG, config)
            .putExtra(XyVpnService.EXTRA_NODE_NAME, node.name)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        tvStatus.text = "正在连接 ${node.name}…"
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
                    fetchSubscription(text)
                } else {
                    val parsed = NodeParser.parseMany(text)
                    if (parsed.isEmpty()) {
                        toast("没有识别到节点链接")
                    } else {
                        addNodes(parsed, replaceAll = false)
                        toast("已添加 ${parsed.size} 个节点")
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showSubDialog() {
        val input = EditText(this).apply {
            hint = "https://… 机场订阅链接"
            setText(Store.loadSubUrl(this@MainActivity))
            setSingleLine(false)
            minLines = 2
        }
        AlertDialog.Builder(this)
            .setTitle("订阅链接")
            .setMessage("粘贴机场订阅 URL，拉取后会替换当前节点列表")
            .setView(input)
            .setPositiveButton("拉取订阅") { _, _ ->
                val url = input.text.toString().trim()
                if (url.isEmpty()) return@setPositiveButton
                Store.saveSubUrl(this, url)
                fetchSubscription(url)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun fetchSubscription(url: String) {
        tvStatus.text = "正在拉取订阅…"
        thread(name = "sub-fetch") {
            try {
                val fetched = Subscription.fetch(url)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    try {
                        addNodes(fetched, replaceAll = true)
                        toast("订阅更新成功，共 ${fetched.size} 个节点")
                    } catch (t: Throwable) {
                        toast("保存节点失败：${t.message ?: t.javaClass.simpleName}")
                    }
                    updateStatus()
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    toast("订阅拉取失败：${t.message ?: t.javaClass.simpleName}")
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
        val config = try {
            XrayConfig.buildForMeasure(node)
        } catch (t: Throwable) {
            toast("生成测试配置失败：${t.message ?: t.javaClass.simpleName}")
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
                Store.saveNodes(this, nodes)
                Store.saveSelected(this, -1)
                adapter.notifyDataSetChanged()
                updateStatus()
            }
            .setNegativeButton("取消", null)
            .show()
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
                    fetchSubscription(content)
                }
                else -> {
                    val node = NodeParser.parse(content)
                    if (node == null) {
                        toast("二维码内容不是可识别的节点链接")
                    } else {
                        addNodes(listOf(node), replaceAll = false)
                        selectedIndex = nodes.indexOfLast { it.rawLink == node.rawLink }
                        Store.saveSelected(this, selectedIndex)
                        adapter.notifyDataSetChanged()
                        toast("已添加节点：${node.name}")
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
        val running = XyVpnService.isRunning
        btnConnect.text = if (running) "断开" else "连接"
        tvStatus.text = when {
            running -> "已连接：${XyVpnService.runningNodeName ?: ""}"
            XyVpnService.lastError != null -> "连接失败：${XyVpnService.lastError}"
            nodes.isEmpty() -> "未连接 · 还没有节点，扫码或粘贴订阅链接添加"
            else -> {
                val sel = nodes.getOrNull(selectedIndex)
                if (sel != null) "未连接 · 已选 ${sel.name}" else "未连接 · 共 ${nodes.size} 个节点"
            }
        }
        adapter.notifyDataSetChanged()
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
            view.setBackgroundColor(
                if (position == selectedIndex) 0xFF2A2A44.toInt() else 0x00000000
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

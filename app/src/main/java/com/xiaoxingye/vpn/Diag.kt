package com.xiaoxingye.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.net.ssl.SSLSocketFactory

/**
 * Connection self-test + copyable diagnostic report.
 *
 * Our own app is excluded from the VPN, so plain HTTP from here would bypass
 * the tunnel. Every through-tunnel check therefore goes via the core: the
 * lib's measureDelay, or manual SOCKS5 requests to the core's SOCKS inbound
 * (127.0.0.1:10808) which exercise routing + DNS + the node outbound exactly
 * like TUN traffic does after the packet stack. Blocking; call off the UI
 * thread. Never throws: each step records its own failure.
 */
object Diag {

    private const val SOCKS_HOST = "127.0.0.1"
    private const val TIMEOUT_MS = 8000

    data class QuickResult(val ok: Boolean, val text: String)

    /** Fast post-connect check: one measureDelay + one SOCKS domain request. */
    fun quickTest(): QuickResult {
        return try {
            if (!XyVpnService.isRunning) return QuickResult(false, "未连接")
            val delay = try {
                XyVpnService.measureDelay("https://www.google.com/generate_204")
            } catch (t: Throwable) {
                -1L
            }
            val socks = socksHttp(domain = "www.google.com", port = 80, path = "/generate_204")
            when {
                socks.ok && delay >= 0 ->
                    QuickResult(true, "连通性正常（核心延迟 ${delay} ms，网页请求 ${socks.ms} ms）")
                socks.ok ->
                    QuickResult(true, "连通性正常（网页请求 ${socks.ms} ms）")
                delay >= 0 ->
                    QuickResult(true, "核心可达（${delay} ms），但网页请求异常：${socks.detail}")
                else ->
                    QuickResult(false, "连通性异常：${socks.detail}，点「连通性测试」看详情")
            }
        } catch (t: Throwable) {
            QuickResult(false, "自检出错：${t.message ?: t.javaClass.simpleName}")
        }
    }

    /** Full report, plain text, safe to paste back to the developer. */
    fun fullReport(ctx: Context): String {
        val sb = StringBuilder()
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        sb.appendLine("小星野VPN 诊断报告 $ts")
        sb.appendLine("App 版本：1.9")
        try {
            sb.appendLine("核心版本：${XyVpnService.coreVersion ?: safeVersion()}")
            sb.appendLine("连接模式：${XyVpnService.runningMode.label}")
            sb.appendLine("TUN 地址：172.19.0.1/30 + fdfe:dcba:9876::1/126，DNS 172.19.0.2（网关同址模式）")
            sb.appendLine("服务状态：${XyVpnService.state}")
            sb.appendLine("核心运行中：${XyVpnService.coreIsRunning()}")
            sb.appendLine("当前节点：${XyVpnService.runningNodeName ?: "无"}")
            val started = XyVpnService.startedAtMs
            if (started > 0) {
                sb.appendLine("已运行：${(System.currentTimeMillis() - started) / 1000} 秒")
            }
            XyVpnService.lastError?.let { sb.appendLine("最近错误：$it") }
        } catch (t: Throwable) {
            sb.appendLine("状态读取失败：${t.message}")
        }

        sb.appendLine()
        sb.appendLine("—— 连通性 ——")
        if (XyVpnService.isRunning) {
            step(sb, "核心延迟测试 (Google 204)") {
                val ms = XyVpnService.measureDelay("https://www.google.com/generate_204")
                "正常，${ms} ms"
            }
            step(sb, "SOCKS IP 直连 (1.1.1.1:80，不经 DNS)") {
                val r = socksHttp(ip = "1.1.1.1", port = 80, path = "/", hostHeader = "one.one.one.one")
                if (r.ok) "正常，HTTP ${r.code}，${r.ms} ms" else "失败：${r.detail}"
            }
            step(sb, "SOCKS 域名请求 (www.google.com，经核心 DNS)") {
                val r = socksHttp(domain = "www.google.com", port = 80, path = "/generate_204")
                if (r.ok) "正常，HTTP ${r.code}，${r.ms} ms" else "失败：${r.detail}"
            }
            step(sb, "SOCKS HTTPS 请求 (www.google.com:443)") {
                val r = socksHttps("www.google.com", "/generate_204")
                if (r.ok) "正常，HTTP ${r.code}，${r.ms} ms" else "失败：${r.detail}"
            }
            step(sb, "流量统计") {
                // Read via TrafficMeter: core counters reset on read, and
                // the meter is the single consumer accumulating them.
                TrafficMeter.snapshotText(ctx)
            }
        } else {
            sb.appendLine("VPN 未连接，跳过隧道内测试。先连接节点再运行诊断。")
        }

        sb.appendLine()
        sb.appendLine("—— 本机网络对照（直连，不经隧道）——")
        step(sb, "系统 DNS 解析 www.google.com") {
            val addrs = InetAddress.getAllByName("www.google.com")
            "正常：${addrs.joinToString(", ") { it.hostAddress ?: "?" }}"
        }
        step(sb, "系统私有 DNS (DoT)") {
            privateDnsName(ctx)?.let {
                "已开启：$it。私有 DNS 不经过 VPN，若该域名被墙会导致所有域名打不开，建议在系统设置里关闭私有 DNS 或改自动"
            } ?: "未开启（正常）"
        }

        sb.appendLine()
        sb.appendLine("—— 核心状态回调（最近）——")
        try {
            val lines = XyVpnService.statusLogTail(15)
            if (lines.isEmpty()) sb.appendLine("（无）") else lines.forEach { sb.appendLine(it) }
        } catch (t: Throwable) {
            sb.appendLine("读取失败：${t.message}")
        }

        sb.appendLine()
        sb.appendLine("—— 核心错误日志尾部 ——")
        sb.appendLine(tailFile(File(ctx.filesDir, "xray/error.log"), 40))
        sb.appendLine()
        sb.appendLine("—— 核心访问日志尾部 ——")
        sb.appendLine(tailFile(File(ctx.filesDir, "xray/access.log"), 25))
        sb.appendLine()
        sb.appendLine("注：SOCKS 测试走核心入站，与 TUN 流量共用同一条路由/DNS/节点出站路径；若 SOCKS 正常而浏览器打不开，问题在 TUN 或系统 DNS 一侧。UDP/HTTP3 问题需结合核心日志判断。")
        return sb.toString()
    }

    private fun safeVersion(): String = try {
        libv2ray.Libv2ray.checkVersionX()
    } catch (t: Throwable) {
        "unknown"
    }

    private fun step(sb: StringBuilder, name: String, block: () -> String) {
        try {
            sb.appendLine("[$name] ${block()}")
        } catch (t: Throwable) {
            sb.appendLine("[$name] 失败：${short(t)}")
        }
    }

    private fun short(t: Throwable): String {
        val msg = (t.message ?: t.javaClass.simpleName).replace("\n", " ").trim()
        return if (msg.length > 160) msg.take(160) + "…" else msg
    }

    private fun privateDnsName(ctx: Context): String? {
        return try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
            val network = cm.activeNetwork ?: return null
            val props = cm.getLinkProperties(network) ?: return null
            props.privateDnsServerName?.takeIf { it.isNotEmpty() }
        } catch (t: Throwable) {
            null
        }
    }

    private fun tailFile(f: File, maxLines: Int): String {
        return try {
            if (!f.exists() || f.length() == 0L) return "（无日志文件）"
            val len = f.length()
            val readFrom = if (len > 64 * 1024) len - 64 * 1024 else 0L
            val text = f.inputStream().use { input ->
                if (readFrom > 0) input.skip(readFrom)
                String(input.readBytes(), Charsets.UTF_8)
            }
            val lines = text.lines().filter { it.isNotBlank() }
            if (lines.isEmpty()) "（日志为空）" else lines.takeLast(maxLines).joinToString("\n")
        } catch (t: Throwable) {
            "读取失败：${t.message}"
        }
    }

    // ---------- SOCKS5 probes ----------

    private data class SocksResult(val ok: Boolean, val code: Int, val ms: Long, val detail: String)

    private fun socksHttp(
        ip: String? = null,
        domain: String? = null,
        port: Int,
        path: String,
        hostHeader: String? = null
    ): SocksResult {
        var socket: Socket? = null
        return try {
            val start = System.nanoTime()
            socket = socksConnect(ip, domain, port)
            val host = hostHeader ?: domain ?: ip ?: ""
            val req = "GET $path HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
            socket.getOutputStream().flush()
            val statusLine = readLine(socket)
            val ms = (System.nanoTime() - start) / 1_000_000L
            val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: -1
            if (code in 200..399) {
                SocksResult(true, code, ms, statusLine)
            } else {
                SocksResult(false, code, ms, "HTTP $code（$statusLine）")
            }
        } catch (t: Throwable) {
            SocksResult(false, -1, -1, short(t))
        } finally {
            try {
                socket?.close()
            } catch (t: Throwable) {
                // ignore
            }
        }
    }

    private fun socksHttps(domain: String, path: String): SocksResult {
        var socket: Socket? = null
        return try {
            val start = System.nanoTime()
            val plain = socksConnect(null, domain, 443)
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(plain, domain, 443, true) as javax.net.ssl.SSLSocket
            socket = ssl
            ssl.soTimeout = TIMEOUT_MS
            ssl.startHandshake()
            val req = "GET $path HTTP/1.1\r\nHost: $domain\r\nConnection: close\r\n\r\n"
            ssl.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
            ssl.getOutputStream().flush()
            val statusLine = readLine(ssl)
            val ms = (System.nanoTime() - start) / 1_000_000L
            val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: -1
            if (code in 200..399) {
                SocksResult(true, code, ms, statusLine)
            } else {
                SocksResult(false, code, ms, "HTTP $code（$statusLine）")
            }
        } catch (t: Throwable) {
            SocksResult(false, -1, -1, short(t))
        } finally {
            try {
                socket?.close()
            } catch (t: Throwable) {
                // ignore
            }
        }
    }

    /** SOCKS5 no-auth CONNECT to ip (ATYP 1) or domain (ATYP 3, core resolves). */
    private fun socksConnect(ip: String?, domain: String?, port: Int): Socket {
        val socket = Socket()
        socket.connect(InetSocketAddress(SOCKS_HOST, XrayConfig.SOCKS_PORT), TIMEOUT_MS)
        socket.soTimeout = TIMEOUT_MS
        val out = socket.getOutputStream()
        val input = socket.getInputStream()
        // greeting: VER=5, 1 method, NO-AUTH
        out.write(byteArrayOf(0x05, 0x01, 0x00))
        out.flush()
        val greeting = ByteArray(2)
        readFully(input, greeting)
        if (greeting[0] != 0x05.toByte() || greeting[1] != 0x00.toByte()) {
            socket.close()
            throw IllegalStateException("SOCKS 握手被拒绝（核心 SOCKS 入站未就绪？）")
        }
        val request = mutableListOf<Byte>(0x05, 0x01, 0x00)
        if (domain != null) {
            val bytes = domain.toByteArray(Charsets.US_ASCII)
            request.add(0x03)
            request.add(bytes.size.toByte())
            bytes.forEach { request.add(it) }
        } else {
            val addr = InetAddress.getByName(ip).address
            request.add(if (addr.size == 16) 0x04 else 0x01)
            addr.forEach { request.add(it) }
        }
        request.add((port shr 8).toByte())
        request.add(port.toByte())
        out.write(request.toByteArray())
        out.flush()
        val head = ByteArray(4)
        readFully(input, head)
        if (head[1] != 0x00.toByte()) {
            socket.close()
            throw IllegalStateException("SOCKS 连接失败，核心返回代码 ${head[1].toInt() and 0xFF}")
        }
        // skip bound address + port
        val atyp = head[3].toInt() and 0xFF
        val skip = when (atyp) {
            0x01 -> 4
            0x04 -> 16
            0x03 -> {
                val lenByte = ByteArray(1)
                readFully(input, lenByte)
                lenByte[0].toInt() and 0xFF
            }
            else -> 0
        }
        if (skip > 0) readFully(input, ByteArray(skip))
        readFully(input, ByteArray(2))
        return socket
    }

    private fun readFully(input: java.io.InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw IllegalStateException("SOCKS 连接被核心关闭")
            off += n
        }
    }

    private fun readLine(socket: Socket): String {
        val input = socket.getInputStream()
        val bytes = mutableListOf<Byte>()
        while (bytes.size < 512) {
            val b = input.read()
            if (b < 0 || b == '\n'.code) break
            bytes.add(b.toByte())
        }
        return String(bytes.toByteArray(), Charsets.US_ASCII).trim()
    }
}

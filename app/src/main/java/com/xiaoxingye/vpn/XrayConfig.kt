package com.xiaoxingye.vpn

import org.json.JSONArray
import org.json.JSONObject

/**
 * Builds the full Xray config: TUN inbound + SOCKS inbound, node outbound,
 * DNS with a dedicated bootstrap path for the node server domain, routing
 * that hijacks app DNS without looping the DNS module's own upstream
 * queries back into the DNS outbound, stats, and file logging so connection
 * failures leave a log the user can send back.
 */
object XrayConfig {

    const val SOCKS_PORT = 10808

    /**
     * Connection mode, persisted by the UI.
     * - RULE: built-in common domestic domains + private IPs go direct,
     *   everything else through the node.
     * - GLOBAL: everything through the node (private IPs stay direct so
     *   LAN devices like the router admin page keep working).
     * - DIRECT: tunnel stays up but all traffic goes direct (freedom).
     */
    enum class Mode(val prefValue: String, val label: String) {
        RULE("rule", "规则连接"),
        GLOBAL("global", "全局连接"),
        DIRECT("direct", "直连");

        companion object {
            fun fromPref(value: String?): Mode =
                values().firstOrNull { it.prefValue == value } ?: RULE
        }
    }

    /** Private / LAN CIDRs that always stay direct (explicit list, no geoip.dat needed). */
    private val PRIVATE_CIDRS = listOf(
        "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "127.0.0.0/8",
        "169.254.0.0/16", "100.64.0.0/10", "fc00::/7", "fe80::/10", "::1/128"
    )

    /**
     * Built-in domestic domain suffixes for RULE mode. Deliberately a small
     * hand-picked list of common services, NOT a full geosite split: the
     * project ships no geoip.dat/geosite.dat, so rules must be literal.
     * Matched with Xray's "domain:" matcher (suffix + subdomains).
     */
    private val DIRECT_DOMAINS = listOf(
        "cn", "qq.com", "baidu.com", "taobao.com", "tmall.com", "jd.com",
        "bilibili.com", "weibo.com", "zhihu.com", "douyin.com", "bytedance.com",
        "163.com", "126.com", "aliyun.com", "xiaomi.com", "mi.com", "huawei.com",
        "alipay.com", "alibaba.com", "alicdn.com", "taobaocdn.com", "jdcdn.com",
        "bdstatic.com", "tencent.com", "netease.com", "sina.com", "sohu.com",
        "youku.com", "iqiyi.com", "csdn.net", "gitee.com", "pinduoduo.com",
        "yangkeduo.com", "meituan.com", "dianping.com", "ele.me", "ctrip.com",
        "douyincdn.com", "vivo.com", "oppo.com", "realme.com", "honor.com",
        "lenovo.com", "163.net", "126.net", "sina.cn", "huya.com", "douyu.com"
    )

    private val SUPPORTED_SS_METHODS = setOf(
        "aes-128-gcm", "aes-256-gcm", "chacha20-poly1305", "xchacha20-poly1305",
        "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm",
        "2022-blake3-chacha20-poly1305", "none"
    )

    /**
     * Pre-connect sanity check. Returns a plain-language problem string, or
     * null when the node looks connectable. Catches combinations the current
     * core rejects at load/dial time so the user gets a clear message
     * instead of a raw English core error. Never throws.
     */
    fun validateNode(node: Node): String? {
        return try {
            if (node.outboundJson.isBlank()) return "节点配置为空，请重新导入节点"
            val outbound = JSONObject(node.outboundJson)
            val stream = outbound.optJSONObject("streamSettings")
            val network = stream?.optString("network", "tcp")?.lowercase() ?: "tcp"
            val security = stream?.optString("security", "none")?.lowercase() ?: "none"

            if (security == "reality") {
                val reality = stream?.optJSONObject("realitySettings")
                val key = reality?.optString("password", "")?.ifEmpty {
                    reality?.optString("publicKey", "") ?: ""
                } ?: ""
                if (key.isEmpty()) {
                    return "该 Reality 节点缺少公钥（pbk），无法连接，请更新订阅后重试"
                }
                if (network !in setOf("tcp", "raw", "xhttp", "splithttp", "grpc")) {
                    return "该 Reality 节点传输方式为 $network，Reality 只支持 tcp/xhttp/grpc，无法连接"
                }
            }

            when (outbound.optString("protocol", "").lowercase()) {
                "vless" -> {
                    val users = outbound.optJSONObject("settings")
                        ?.optJSONArray("vnext")?.optJSONObject(0)
                        ?.optJSONArray("users")?.optJSONObject(0)
                    val flow = users?.optString("flow", "") ?: ""
                    if (flow.isNotEmpty() && network !in setOf("tcp", "raw", "xhttp", "splithttp")) {
                        return "该 VLESS 节点 flow=$flow 与传输 $network 不兼容，无法连接"
                    }
                }
                "vmess" -> {
                    val user = outbound.optJSONObject("settings")
                        ?.optJSONArray("vnext")?.optJSONObject(0)
                        ?.optJSONArray("users")?.optJSONObject(0)
                    val alterId = user?.optInt("alterId", 0) ?: 0
                    if (alterId > 0) {
                        return "该 VMess 节点 alterId=$alterId 使用旧版 MD5 认证，新版核心已移除支持，请换节点"
                    }
                }
                "shadowsocks" -> {
                    val method = outbound.optJSONObject("settings")
                        ?.optJSONArray("servers")?.optJSONObject(0)
                        ?.optString("method", "")?.lowercase() ?: ""
                    if (method.isNotEmpty() && method !in SUPPORTED_SS_METHODS) {
                        return "该 SS 节点加密方式 $method 已不被新版核心支持，请换节点"
                    }
                }
            }
            null
        } catch (t: Throwable) {
            "节点配置无法解析，请重新导入节点"
        }
    }

    /**
     * Full VPN config.
     *
     * [logDir] absolute path of the writable xray dir for error/access logs,
     * or null to keep console logging only. [pinnedCertSha256] hex cert pin
     * injected into tlsSettings when the node asked to skip verification
     * (allowInsecure was removed from the core; pinning is its replacement).
     * [mode] selects routing: RULE / GLOBAL / DIRECT (see [Mode]).
     */
    fun build(
        node: Node,
        logDir: String? = null,
        pinnedCertSha256: String? = null,
        mode: Mode = Mode.RULE
    ): String {
        // Gateway = the gVisor stack's interface addresses. They MUST
        // equal the VpnService.Builder addresses (see XyVpnService):
        // Android sources app packets from the Builder address, and
        // replies are delivered locally only when that address is the
        // stack's own. Android's DNS server is gateway+1
        // (172.19.0.2 / fdfe:dcba:9876::2), hijacked by routing below.
        val tunInbound = JSONObject()
            .put("tag", "tun-in")
            .put("port", 0)
            .put("protocol", "tun")
            .put(
                "settings", JSONObject()
                    .put("name", "xray0")
                    .put("mtu", 1500)
                    .put(
                        "gateway",
                        JSONArray().put("172.19.0.1/30").put("fdfe:dcba:9876::1/126")
                    )
            )
            .put(
                "sniffing", JSONObject()
                    .put("enabled", true)
                    .put("destOverride", JSONArray().put("http").put("tls").put("quic"))
                    .put("routeOnly", true)
            )

        val socksInbound = JSONObject()
            .put("tag", "socks-in")
            .put("listen", "127.0.0.1")
            .put("port", SOCKS_PORT)
            .put("protocol", "socks")
            .put(
                "settings", JSONObject()
                    .put("auth", "noauth")
                    .put("udp", true)
            )
            .put(
                "sniffing", JSONObject()
                    .put("enabled", true)
                    .put("destOverride", JSONArray().put("http").put("tls").put("quic"))
                    .put("routeOnly", true)
            )

        val proxyOutbound = prepareProxyOutbound(node, pinnedCertSha256)

        val directOutbound = JSONObject()
            .put("tag", "direct")
            .put("protocol", "freedom")
            .put("settings", JSONObject())

        val dnsOutbound = JSONObject()
            .put("tag", "dns-out")
            .put("protocol", "dns")
            .put("settings", JSONObject())

        val blockOutbound = JSONObject()
            .put("tag", "block")
            .put("protocol", "blackhole")
            .put("settings", JSONObject())

        val log = JSONObject()
            .put("loglevel", "info")
            .put("dnsLog", true)
        if (!logDir.isNullOrEmpty()) {
            log.put("error", "$logDir/error.log")
            log.put("access", "$logDir/access.log")
        }

        val config = JSONObject()
            .put("log", log)
            .put("stats", JSONObject())
            .put(
                "policy", JSONObject()
                    .put(
                        "levels", JSONObject().put(
                            "0", JSONObject()
                                .put("statsUserUplink", true)
                                .put("statsUserDownlink", true)
                        )
                    )
                    .put(
                        "system", JSONObject()
                            .put("statsInboundUplink", true)
                            .put("statsInboundDownlink", true)
                            .put("statsOutboundUplink", true)
                            .put("statsOutboundDownlink", true)
                    )
            )
            .put("dns", buildDns(node, mode))
            .put("inbounds", JSONArray().put(tunInbound).put(socksInbound))
            .put(
                "outbounds", JSONArray().apply {
                    // First outbound is the core's default (also what
                    // measureDelay dials through): in DIRECT mode the
                    // default must be direct so delay probes measure the
                    // direct path, not the node.
                    if (mode == Mode.DIRECT) {
                        put(directOutbound)
                        put(proxyOutbound)
                    } else {
                        put(proxyOutbound)
                        put(directOutbound)
                    }
                    put(dnsOutbound)
                    put(blockOutbound)
                }
            )
            .put(
                "routing", JSONObject()
                    .put("domainStrategy", "AsIs")
                    .put("rules", buildRules(mode))
            )

        return config.toString()
    }

    /**
     * Routing rules per mode. Rule order matters; the DNS anti-loop
     * structure from the v1.7 audit is preserved in every mode:
     * 1. DNS upstream to the domestic resolver (RULE mode) goes direct.
     * 2. Remaining DNS-module upstream queries (inboundTag "dns-in") go to
     *    the mode's default path — without this scoping, the port-53 rule
     *    below would catch upstream queries too and loop them into dns-out.
     * 3. App DNS (TUN + SOCKS port 53) is hijacked into the DNS module.
     * 4. Private/LAN CIDRs stay direct (router pages, NAS).
     * 5. RULE mode: built-in domestic domains go direct.
     * 6. Literal IPv6 fails fast (GLOBAL/RULE) so apps fall back to IPv4
     *    instead of leaking; sniffed domains still route by name. In
     *    DIRECT mode IPv6 simply goes direct like everything else.
     * 7. Explicit final rule: proxy for GLOBAL/RULE, direct for DIRECT.
     */
    private fun buildRules(mode: Mode): JSONArray {
        val rules = JSONArray()
        val defaultTag = if (mode == Mode.DIRECT) "direct" else "proxy"

        if (mode == Mode.RULE) {
            // Domestic-resolver upstream queries must not be proxied, or
            // domestic domains would resolve to foreign CDN nodes.
            rules.put(
                JSONObject()
                    .put("type", "field")
                    .put("inboundTag", JSONArray().put("dns-in"))
                    .put("ip", JSONArray().put("223.5.5.5/32"))
                    .put("outboundTag", "direct")
            )
        }
        rules.put(
            JSONObject()
                .put("type", "field")
                .put("inboundTag", JSONArray().put("dns-in"))
                .put("outboundTag", defaultTag)
        )
        // Android's DNS server is the TUN router address (gateway + 1);
        // hijack it explicitly, then any other port-53 traffic apps aim
        // at hardcoded resolvers.
        rules.put(
            JSONObject()
                .put("type", "field")
                .put(
                    "inboundTag",
                    JSONArray().put("tun-in").put("socks-in")
                )
                .put(
                    "ip",
                    JSONArray().put("172.19.0.2/32").put("fdfe:dcba:9876::2/128")
                )
                .put("port", "53")
                .put("outboundTag", "dns-out")
        )
        rules.put(
            JSONObject()
                .put("type", "field")
                .put(
                    "inboundTag",
                    JSONArray().put("tun-in").put("socks-in")
                )
                .put("port", "53")
                .put("outboundTag", "dns-out")
        )
        rules.put(
            JSONObject()
                .put("type", "field")
                .put("ip", JSONArray(PRIVATE_CIDRS))
                .put("outboundTag", "direct")
        )
        if (mode == Mode.RULE) {
            rules.put(
                JSONObject()
                    .put("type", "field")
                    .put(
                        "domain",
                        JSONArray(DIRECT_DOMAINS.map { "domain:$it" })
                    )
                    .put("outboundTag", "direct")
            )
        }
        if (mode != Mode.DIRECT) {
            rules.put(
                JSONObject()
                    .put("type", "field")
                    .put("ip", JSONArray().put("::/0"))
                    .put("outboundTag", "block")
            )
        }
        rules.put(
            JSONObject()
                .put("type", "field")
                .put(
                    "inboundTag",
                    JSONArray().put("tun-in").put("socks-in")
                )
                .put("outboundTag", defaultTag)
        )
        return rules
    }

    /**
     * DNS: remote resolvers through the proxy for normal names, plus a
     * bootstrap path for the node server's own domain. The proxy outbound
     * resolves its server domain through this module (sockopt UseIP), so
     * the node domain gets domestic TCP DNS direct (tcp+local bypasses
     * routing and UDP pollution) with the system resolver as fallback, and
     * never falls back to proxied DNS (which would need the node first).
     *
     * Per mode: RULE resolves built-in domestic domains via 223.5.5.5
     * (routed direct, see buildRules) so direct traffic gets domestic CDN
     * answers; DIRECT puts the domestic resolver first since everything
     * resolves on the local network anyway.
     */
    private fun buildDns(node: Node, mode: Mode): JSONObject {
        val servers = JSONArray()
        val host = node.address.trim()
        val isDomain = host.isNotEmpty() && !isIpLiteral(host)
        if (isDomain) {
            servers.put(
                JSONObject()
                    .put("address", "tcp+local://223.5.5.5:53")
                    .put("domains", JSONArray().put("full:$host"))
                    .put("skipFallback", true)
            )
            // Second domestic TCP bootstrap (DNSPod) so one resolver
            // outage cannot strand the node domain unresolved.
            servers.put(
                JSONObject()
                    .put("address", "tcp+local://119.29.29.29:53")
                    .put("domains", JSONArray().put("full:$host"))
                    .put("skipFallback", true)
            )
            servers.put(
                JSONObject()
                    .put("address", "localhost")
                    .put("domains", JSONArray().put("full:$host"))
                    .put("skipFallback", true)
            )
        }
        when (mode) {
            Mode.RULE -> {
                servers.put(
                    JSONObject()
                        .put("address", "223.5.5.5")
                        .put(
                            "domains",
                            JSONArray(DIRECT_DOMAINS.map { "domain:$it" })
                        )
                )
                servers.put("1.1.1.1")
                servers.put("8.8.8.8")
                servers.put("223.5.5.5")
            }
            Mode.DIRECT -> {
                servers.put("223.5.5.5")
                servers.put("1.1.1.1")
                servers.put("8.8.8.8")
            }
            Mode.GLOBAL -> {
                servers.put("1.1.1.1")
                servers.put("8.8.8.8")
                servers.put("223.5.5.5")
            }
        }

        val dns = JSONObject()
            .put("tag", "dns-in")
            .put("servers", servers)
            .put("queryStrategy", "UseIPv4")
        if (isDomain) dns.put("disableFallbackIfMatch", true)
        return dns
    }

    /**
     * Node outbound with two injections:
     * - streamSettings.sockopt.domainStrategy=UseIP so the server domain is
     *   resolved through the DNS module bootstrap path above.
     * - tlsSettings.pinnedPeerCertSha256 when a pin was fetched for a node
     *   that asked to skip certificate verification.
     * Also strips any legacy allowInsecure=true a stored node may still
     * carry (the current core refuses to start with it).
     */
    private fun prepareProxyOutbound(
        node: Node,
        pinnedCertSha256: String?,
        injectSockopt: Boolean = true
    ): JSONObject {
        val outbound = JSONObject(node.outboundJson)
        val stream = outbound.optJSONObject("streamSettings") ?: JSONObject().also {
            it.put("network", "tcp")
            it.put("security", "none")
            outbound.put("streamSettings", it)
        }
        if (injectSockopt) {
            val sockopt = stream.optJSONObject("sockopt") ?: JSONObject().also {
                stream.put("sockopt", it)
            }
            sockopt.put("domainStrategy", "UseIP")
        }

        val tls = stream.optJSONObject("tlsSettings")
        if (tls != null) {
            tls.remove("allowInsecure")
            if (!pinnedCertSha256.isNullOrEmpty() &&
                tls.optString("pinnedPeerCertSha256", "").isEmpty()
            ) {
                tls.put("pinnedPeerCertSha256", pinnedCertSha256)
            }
        }
        return outbound
    }

    private fun isIpLiteral(host: String): Boolean {
        val h = host.removeSurrounding("[", "]")
        if (h.contains(':')) return true // IPv6 literal
        val parts = h.split('.')
        return parts.size == 4 && parts.all { p ->
            p.isNotEmpty() && p.all { it.isDigit() } && (p.toIntOrNull() ?: -1) in 0..255
        }
    }

    /**
     * Minimal config for Libv2ray.measureOutboundDelay: the core strips
     * inbounds and keeps only Outbound/Dispatcher/Log apps, then dials the
     * target URL through the first outbound. So: node outbound first
     * (tag "proxy"), a freedom direct fallback, warning log. No inbounds,
     * no routing rules needed.
     */
    fun buildForMeasure(node: Node, pinnedCertSha256: String? = null): String {
        // No DNS module in the measure instance: keep the dialer's default
        // system resolution instead of sockopt UseIP.
        val proxyOutbound = prepareProxyOutbound(node, pinnedCertSha256, injectSockopt = false)
        val directOutbound = JSONObject()
            .put("tag", "direct")
            .put("protocol", "freedom")
            .put("settings", JSONObject())
        val config = JSONObject()
            .put("log", JSONObject().put("loglevel", "warning"))
            .put(
                "outbounds", JSONArray()
                    .put(proxyOutbound)
                    .put(directOutbound)
            )
        return config.toString()
    }
}

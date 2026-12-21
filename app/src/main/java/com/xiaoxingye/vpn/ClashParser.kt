package com.xiaoxingye.vpn

import android.util.Base64
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Parses Clash / Clash.Meta YAML subscriptions (the `proxies:` list) into Nodes.
 * Many airport panels return Clash YAML instead of base64 share links, which
 * v1.0 could not read. Each proxy is converted to an equivalent share link
 * and handed to NodeParser, so Xray outbound building stays in one place.
 * Supported types: vmess, vless, trojan, ss. Others are skipped.
 */
object ClashParser {

    fun looksLikeClash(text: String): Boolean =
        text.contains("proxies:") || text.trimStart().startsWith("port:")

    fun parse(text: String): List<Node> {
        val proxies = extractProxies(text)
        val out = mutableListOf<Node>()
        for (p in proxies) {
            val link = toShareLink(p) ?: continue
            NodeParser.parse(link)?.let { out.add(it) }
        }
        return out
    }

    // ---------- YAML extraction (block style, no external lib) ----------

    /**
     * Returns each proxy as a flat map. Nested maps use dotted keys,
     * e.g. "ws-opts.path", "ws-opts.headers.Host", "reality-opts.public-key".
     */
    private fun extractProxies(text: String): List<Map<String, String>> {
        val lines = text.lines()
        var inProxies = false
        var proxiesIndent = 0
        val result = mutableListOf<MutableMap<String, String>>()
        var current: MutableMap<String, String>? = null
        // stack of (indent, keyPrefix) for nested maps inside current proxy
        val stack = mutableListOf<Pair<Int, String>>()

        for (raw in lines) {
            if (raw.isBlank() || raw.trimStart().startsWith("#")) continue
            val indent = raw.length - raw.trimStart().length
            val line = raw.trim()

            if (!inProxies) {
                if (line == "proxies:" || line.startsWith("proxies:")) {
                    inProxies = true
                    proxiesIndent = indent
                }
                continue
            }

            // A new top-level key at or above proxies indent ends the list.
            val isItem = line.startsWith("- ") || line == "-"
            if (!isItem && indent <= proxiesIndent && line.contains(':')) break

            if (isItem && indent <= proxiesIndent + 2) {
                current = mutableMapOf()
                result.add(current)
                stack.clear()
                stack.add(indent to "")
                val rest = line.removePrefix("-").trim()
                if (rest.startsWith("{")) {
                    parseFlowMap(current, "", rest)
                } else if (rest.isNotEmpty()) {
                    putPair(current, stack, indent + 2, rest)
                }
                continue
            }

            val cur = current ?: continue
            // Block-style list item under a nested key (e.g. alpn: / - h2):
            // append to that key comma-joined instead of dropping it.
            if (isItem && indent > proxiesIndent + 2) {
                val listKey = stack.lastOrNull()?.second ?: ""
                val item = unquote(line.removePrefix("-").trim())
                if (listKey.isNotEmpty() && item.isNotEmpty()) {
                    val existing = cur[listKey]
                    cur[listKey] = if (existing.isNullOrEmpty()) item else "$existing,$item"
                }
                continue
            }
            putPair(cur, stack, indent, line)
        }
        return result
    }

    private fun putPair(
        map: MutableMap<String, String>,
        stack: MutableList<Pair<Int, String>>,
        indent: Int,
        line: String
    ) {
        val colon = line.indexOf(':')
        if (colon < 0) return
        val key = unquote(line.substring(0, colon).trim())
        var value = line.substring(colon + 1).trim()
        // strip trailing comment for plain scalars
        if (!value.startsWith("\"") && !value.startsWith("'") && !value.startsWith("{")) {
            val hash = value.indexOf(" #")
            if (hash >= 0) value = value.substring(0, hash).trim()
        }

        while (stack.isNotEmpty() && stack.last().first >= indent) stack.removeAt(stack.lastIndex)
        val prefix = stack.lastOrNull()?.second ?: ""
        val fullKey = if (prefix.isEmpty()) key else "$prefix.$key"

        when {
            value.isEmpty() -> stack.add(indent to fullKey) // nested map follows
            value.startsWith("{") -> parseFlowMap(map, fullKey, value)
            value.startsWith("[") -> map[fullKey] = parseFlowList(value)
            else -> map[fullKey] = unquote(value)
        }
    }

    private fun parseFlowMap(map: MutableMap<String, String>, prefix: String, value: String) {
        val inner = value.trim().removePrefix("{").removeSuffix("}").trim()
        if (inner.isEmpty()) return
        for (part in splitTopLevel(inner)) {
            val colon = part.indexOf(':')
            if (colon < 0) continue
            val k = unquote(part.substring(0, colon).trim())
            val v = part.substring(colon + 1).trim()
            val fullKey = if (prefix.isEmpty()) k else "$prefix.$k"
            when {
                v.startsWith("{") -> parseFlowMap(map, fullKey, v)
                v.startsWith("[") -> map[fullKey] = parseFlowList(v)
                else -> map[fullKey] = unquote(v)
            }
        }
    }

    private fun parseFlowList(value: String): String =
        value.trim().removePrefix("[").removeSuffix("]")
            .split(',').map { unquote(it.trim()) }.filter { it.isNotEmpty() }
            .joinToString(",")

    private fun splitTopLevel(s: String): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        var inSingle = false
        var inDouble = false
        var start = 0
        for (i in s.indices) {
            val c = s[i]
            when {
                inSingle -> if (c == '\'') inSingle = false
                inDouble -> if (c == '"') inDouble = false
                c == '\'' -> inSingle = true
                c == '"' -> inDouble = true
                c == '{' || c == '[' -> depth++
                c == '}' || c == ']' -> depth--
                c == ',' && depth == 0 -> {
                    out.add(s.substring(start, i).trim())
                    start = i + 1
                }
            }
        }
        out.add(s.substring(start).trim())
        return out
    }

    private fun unquote(s: String): String {
        val t = s.trim()
        return when {
            t.length >= 2 && t.startsWith("\"") && t.endsWith("\"") ->
                t.substring(1, t.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
            t.length >= 2 && t.startsWith("'") && t.endsWith("'") ->
                t.substring(1, t.length - 1).replace("''", "'")
            else -> t
        }
    }

    // ---------- proxy -> share link ----------

    private fun enc(s: String): String =
        URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun hostPort(server: String, port: String): String =
        if (server.contains(':') && !server.startsWith("[")) "[$server]:$port" else "$server:$port"

    private fun toShareLink(p: Map<String, String>): String? {
        val type = (p["type"] ?: "").lowercase()
        val server = p["server"] ?: return null
        val port = p["port"] ?: return null
        if (server.isEmpty() || port.toIntOrNull() == null) return null
        val name = p["name"]?.ifEmpty { "$server:$port" } ?: "$server:$port"
        val network = (p["network"] ?: "tcp").lowercase()
        val tls = p["tls"] == "true"
        val sni = p["servername"] ?: p["sni"] ?: ""
        val skipVerify = p["skip-cert-verify"] == "true"
        val alpn = p["alpn"] ?: ""
        val fp = p["client-fingerprint"] ?: p["fingerprint"] ?: ""
        val wsPath = p["ws-opts.path"] ?: "/"
        val wsHost = p["ws-opts.headers.Host"] ?: p["ws-opts.headers.host"] ?: ""
        val grpcService = p["grpc-opts.grpc-service-name"] ?: ""
        val realityPub = p["reality-opts.public-key"] ?: ""
        val realitySid = p["reality-opts.short-id"] ?: ""

        fun streamParams(): MutableList<String> {
            val q = mutableListOf<String>()
            q.add("type=${enc(network)}")
            when (network) {
                "ws" -> {
                    q.add("path=${enc(wsPath)}")
                    if (wsHost.isNotEmpty()) q.add("host=${enc(wsHost)}")
                }
                "grpc" -> if (grpcService.isNotEmpty()) q.add("serviceName=${enc(grpcService)}")
                "h2" -> {
                    val h2Path = p["h2-opts.path"] ?: "/"
                    val h2Host = p["h2-opts.host"] ?: ""
                    q.add("path=${enc(h2Path)}")
                    if (h2Host.isNotEmpty()) q.add("host=${enc(h2Host)}")
                }
                "httpupgrade", "xhttp" -> {
                    // Mihomo often carries httpupgrade/xhttp path+host in
                    // ws-opts instead of dedicated opts blocks.
                    val path = p["$network-opts.path"] ?: p["xhttp-opts.path"]
                        ?: p["ws-opts.path"] ?: "/"
                    val host = p["$network-opts.host"] ?: p["xhttp-opts.host"]
                        ?: p["ws-opts.headers.Host"] ?: p["ws-opts.headers.host"] ?: ""
                    q.add("path=${enc(path)}")
                    if (host.isNotEmpty()) q.add("host=${enc(host)}")
                }
            }
            if (sni.isNotEmpty()) q.add("sni=${enc(sni)}")
            if (alpn.isNotEmpty()) q.add("alpn=${enc(alpn)}")
            if (fp.isNotEmpty()) q.add("fp=${enc(fp)}")
            if (skipVerify) q.add("allowInsecure=1")
            // Clash "fingerprint" on trojan/ss/vless is the server cert
            // SHA-256 (not the uTLS client-fingerprint): carry it as pcs.
            val certFp = p["fingerprint"] ?: ""
            if (certFp.isNotEmpty() && NodeParser.normalizePin(certFp) != null) {
                q.add("pcs=${enc(certFp)}")
            }
            return q
        }

        return when (type) {
            "vmess" -> {
                val uuid = p["uuid"] ?: return null
                val o = JSONObject()
                    .put("v", "2")
                    .put("ps", name)
                    .put("add", server)
                    .put("port", port)
                    .put("id", uuid)
                    .put("aid", p["alterId"] ?: p["alterid"] ?: "0")
                    .put("scy", p["cipher"] ?: "auto")
                    .put("net", network)
                    .put("type", "none")
                    .put(
                        "host", when (network) {
                            "ws" -> wsHost
                            "h2" -> p["h2-opts.host"] ?: ""
                            else -> ""
                        }
                    )
                    .put(
                        "path", when (network) {
                            "grpc" -> grpcService
                            "h2" -> p["h2-opts.path"] ?: "/"
                            else -> wsPath
                        }
                    )
                    .put("tls", if (tls) "tls" else "")
                    .put("sni", sni)
                    .put("alpn", alpn)
                    .put("fp", fp)
                val b64 = Base64.encodeToString(o.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                "vmess://$b64"
            }
            "vless" -> {
                val uuid = p["uuid"] ?: return null
                val q = streamParams()
                q.add(0, "encryption=${enc(p["encryption"] ?: "none")}")
                val security = when {
                    realityPub.isNotEmpty() -> "reality"
                    tls -> "tls"
                    else -> "none"
                }
                q.add("security=$security")
                if (security == "reality") {
                    q.add("pbk=${enc(realityPub)}")
                    if (realitySid.isNotEmpty()) q.add("sid=${enc(realitySid)}")
                }
                val flow = p["flow"] ?: ""
                if (flow.isNotEmpty()) q.add("flow=${enc(flow)}")
                "vless://${enc(uuid)}@${hostPort(server, port)}?${q.joinToString("&")}#${enc(name)}"
            }
            "trojan" -> {
                val password = p["password"] ?: return null
                val q = streamParams()
                q.add("security=tls")
                "trojan://${enc(password)}@${hostPort(server, port)}?${q.joinToString("&")}#${enc(name)}"
            }
            "ss" -> {
                val cipher = p["cipher"] ?: return null
                val password = p["password"] ?: return null
                val user = Base64.encodeToString(
                    "$cipher:$password".toByteArray(Charsets.UTF_8), Base64.NO_WRAP
                )
                // Carry SIP003 plugin through as a link query; NodeParser
                // converts v2ray-plugin to ws transport and skips obfs.
                val pluginName = (p["plugin"] ?: "").lowercase()
                val pluginQuery = when {
                    pluginName.isEmpty() -> ""
                    pluginName.contains("v2ray-plugin") -> {
                        val parts = mutableListOf("v2ray-plugin", "mode=websocket")
                        val ph = p["plugin-opts.host"] ?: ""
                        val pp = p["plugin-opts.path"] ?: ""
                        if (ph.isNotEmpty()) parts.add("host=$ph")
                        if (pp.isNotEmpty()) parts.add("path=$pp")
                        if (p["plugin-opts.tls"] == "true" || tls) parts.add("tls")
                        "?plugin=${enc(parts.joinToString(";"))}"
                    }
                    pluginName.contains("obfs") -> {
                        val mode = p["plugin-opts.mode"] ?: "http"
                        val ph = p["plugin-opts.host"] ?: ""
                        val parts = mutableListOf("obfs-local", "obfs=$mode")
                        if (ph.isNotEmpty()) parts.add("obfs-host=$ph")
                        "?plugin=${enc(parts.joinToString(";"))}"
                    }
                    else -> return null
                }
                "ss://$user@${hostPort(server, port)}$pluginQuery#${enc(name)}"
            }
            else -> null
        }
    }
}

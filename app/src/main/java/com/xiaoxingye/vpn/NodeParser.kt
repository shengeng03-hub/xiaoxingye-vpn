package com.xiaoxingye.vpn

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder

/**
 * Parses vmess:// vless:// trojan:// ss:// share links into Xray outbound JSON.
 * Returns null for anything unrecognized or malformed.
 */
object NodeParser {

    fun parse(link: String): Node? {
        val s = link.trim()
        return try {
            when {
                s.startsWith("vmess://", true) -> parseVmess(s)
                s.startsWith("vless://", true) -> parseVlessTrojan(s, "vless")
                s.startsWith("trojan://", true) -> parseVlessTrojan(s, "trojan")
                s.startsWith("ss://", true) -> parseSs(s)
                else -> null
            }
        } catch (t: Throwable) {
            null
        }
    }

    /** Parse many lines (subscription body already decoded). */
    fun parseMany(text: String): List<Node> {
        val out = mutableListOf<Node>()
        try {
            for (line in text.lines()) {
                if (out.size >= 5000) break
                val t = line.trim()
                if (t.isEmpty() || t.length > 16384) continue
                try {
                    parse(t)?.let { out.add(it) }
                } catch (t2: Throwable) {
                    // skip malformed line, keep parsing the rest
                }
            }
        } catch (t: Throwable) {
            // return whatever parsed so far
        }
        return out
    }

    // ---------- helpers ----------

    fun b64Decode(s: String): String? {
        var t = s.trim().replace('-', '+').replace('_', '/')
        val pad = (4 - t.length % 4) % 4
        t += "=".repeat(pad)
        return try {
            String(Base64.decode(t, Base64.DEFAULT), Charsets.UTF_8)
        } catch (t: Throwable) {
            null
        }
    }

    private fun urlDecode(s: String): String = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (t: Throwable) {
        s
    }

    private class UriParts(
        val userInfo: String,
        val host: String,
        val port: Int,
        val query: Map<String, String>,
        val fragment: String
    )

    /** Manual URI split: scheme://userinfo@host:port?query#fragment (host may be [ipv6]). */
    private fun splitUri(link: String): UriParts? {
        var rest = link.substringAfter("://")
        var fragment = ""
        val hashIdx = rest.indexOf('#')
        if (hashIdx >= 0) {
            fragment = urlDecode(rest.substring(hashIdx + 1))
            rest = rest.substring(0, hashIdx)
        }
        var queryStr = ""
        val qIdx = rest.indexOf('?')
        if (qIdx >= 0) {
            queryStr = rest.substring(qIdx + 1)
            rest = rest.substring(0, qIdx)
        }
        // strip path if present
        val slashIdx = rest.indexOf('/')
        if (slashIdx >= 0) rest = rest.substring(0, slashIdx)

        val atIdx = rest.lastIndexOf('@')
        if (atIdx < 0) return null
        val userInfo = rest.substring(0, atIdx)
        val hostPort = rest.substring(atIdx + 1)

        val host: String
        val port: Int
        if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            if (close < 0) return null
            host = hostPort.substring(1, close)
            val p = hostPort.substring(close + 1).removePrefix(":")
            port = p.toIntOrNull() ?: return null
        } else {
            val colon = hostPort.lastIndexOf(':')
            if (colon < 0) return null
            host = hostPort.substring(0, colon)
            port = hostPort.substring(colon + 1).toIntOrNull() ?: return null
        }
        if (host.isEmpty() || port !in 1..65535) return null

        val query = mutableMapOf<String, String>()
        if (queryStr.isNotEmpty()) {
            for (pair in queryStr.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                if (eq >= 0) {
                    query[urlDecode(pair.substring(0, eq)).lowercase()] =
                        urlDecode(pair.substring(eq + 1))
                } else {
                    query[urlDecode(pair).lowercase()] = ""
                }
            }
        }
        return UriParts(userInfo, host, port, query, fragment)
    }

    /**
     * Build Xray streamSettings from common parameters.
     * Keys understood: type/network, security, sni, host, path, servicename,
     * fp/fingerprint, alpn, pbk, sid, spx, headertype, mode, authority.
     */
    private fun streamSettings(p: Map<String, String>, address: String): JSONObject {
        val network = (p["type"] ?: p["network"] ?: "tcp").lowercase()
        val security = (p["security"] ?: "none").lowercase()
        val ss = JSONObject()
        ss.put("network", network)
        ss.put("security", security)

        val host = p["host"] ?: ""
        val path = p["path"] ?: "/"
        val sni = p["sni"] ?: p["peer"] ?: host.ifEmpty { address }

        when (network) {
            "ws" -> {
                val ws = JSONObject().put("path", path)
                if (host.isNotEmpty()) ws.put("headers", JSONObject().put("Host", host))
                ss.put("wsSettings", ws)
            }
            "grpc" -> {
                val grpc = JSONObject()
                    .put("serviceName", p["servicename"] ?: p["serviceName"] ?: "")
                if (!p["authority"].isNullOrEmpty()) grpc.put("authority", p["authority"])
                if ((p["mode"] ?: "") == "multi") grpc.put("multiMode", true)
                ss.put("grpcSettings", grpc)
            }
            "httpupgrade" -> {
                val hu = JSONObject().put("path", path)
                if (host.isNotEmpty()) hu.put("host", host)
                ss.put("httpupgradeSettings", hu)
            }
            "xhttp", "splithttp" -> {
                val xh = JSONObject().put("path", path)
                if (host.isNotEmpty()) xh.put("host", host)
                if (!p["mode"].isNullOrEmpty()) xh.put("mode", p["mode"])
                ss.put("xhttpSettings", xh)
            }
            "h2", "http" -> {
                ss.put("network", "h2")
                val h2 = JSONObject().put("path", path)
                if (host.isNotEmpty()) {
                    h2.put("host", JSONArray(host.split(",").map { it.trim() }))
                }
                ss.put("httpSettings", h2)
            }
            "kcp" -> {
                val kcp = JSONObject()
                val headerType = p["headertype"] ?: p["headerType"] ?: "none"
                kcp.put("header", JSONObject().put("type", headerType))
                if (!p["seed"].isNullOrEmpty()) kcp.put("seed", p["seed"])
                ss.put("kcpSettings", kcp)
            }
            "quic" -> {
                val quic = JSONObject()
                    .put("security", p["quicsecurity"] ?: "none")
                    .put("key", p["key"] ?: "")
                    .put("header", JSONObject().put("type", p["headertype"] ?: "none"))
                ss.put("quicSettings", quic)
            }
            else -> {
                // tcp: optional http header camouflage
                if ((p["headertype"] ?: "") == "http") {
                    val req = JSONObject()
                        .put("version", "1.1")
                        .put("method", "GET")
                        .put("path", JSONArray().put(path))
                    if (host.isNotEmpty()) {
                        req.put(
                            "headers",
                            JSONObject().put("Host", JSONArray().put(host))
                        )
                    }
                    ss.put(
                        "tcpSettings",
                        JSONObject().put(
                            "header",
                            JSONObject().put("type", "http").put("request", req)
                        )
                    )
                }
            }
        }

        if (security == "tls") {
            val tls = JSONObject()
                .put("serverName", sni)
                .put("allowInsecure", (p["allowinsecure"] ?: p["insecure"] ?: "0") == "1")
            val fp = p["fp"] ?: p["fingerprint"] ?: ""
            if (fp.isNotEmpty()) tls.put("fingerprint", fp)
            val alpn = p["alpn"] ?: ""
            if (alpn.isNotEmpty()) {
                tls.put("alpn", JSONArray(alpn.split(",").map { it.trim() }))
            }
            ss.put("tlsSettings", tls)
        } else if (security == "reality") {
            val reality = JSONObject()
                .put("serverName", sni)
                .put("fingerprint", p["fp"] ?: p["fingerprint"] ?: "chrome")
                .put("publicKey", p["pbk"] ?: "")
                .put("shortId", p["sid"] ?: "")
                .put("spiderX", p["spx"] ?: "")
            ss.put("realitySettings", reality)
        }
        return ss
    }

    // ---------- vmess ----------

    private fun parseVmess(link: String): Node? {
        val body = link.substringAfter("://").substringBefore('#')
        val jsonStr = b64Decode(body) ?: return null
        val o = JSONObject(jsonStr)
        val address = o.optString("add")
        val port = o.optString("port").toIntOrNull() ?: o.optInt("port", 0)
        val id = o.optString("id")
        if (address.isEmpty() || port !in 1..65535 || id.isEmpty()) return null
        val name = o.optString("ps").ifEmpty { "$address:$port" }

        val params = mutableMapOf<String, String>()
        params["type"] = o.optString("net", "tcp").ifEmpty { "tcp" }
        params["security"] = o.optString("tls", "").ifEmpty { "none" }
        params["host"] = o.optString("host")
        params["path"] = o.optString("path", "/").ifEmpty { "/" }
        params["sni"] = o.optString("sni")
        params["alpn"] = o.optString("alpn")
        params["fp"] = o.optString("fp")
        params["headertype"] = o.optString("type")
        params["servicename"] = o.optString("path") // grpc serviceName lives in path for vmess

        val user = JSONObject()
            .put("id", id)
            .put("alterId", o.optString("aid").toIntOrNull() ?: o.optInt("aid", 0))
            .put("security", o.optString("scy", "auto").ifEmpty { "auto" })

        val outbound = JSONObject()
            .put("tag", "proxy")
            .put("protocol", "vmess")
            .put(
                "settings", JSONObject().put(
                    "vnext", JSONArray().put(
                        JSONObject()
                            .put("address", address)
                            .put("port", port)
                            .put("users", JSONArray().put(user))
                    )
                )
            )
            .put("streamSettings", streamSettings(params, address))

        return Node(name, "vmess", address, port, link, outbound.toString())
    }

    // ---------- vless / trojan ----------

    private fun parseVlessTrojan(link: String, protocol: String): Node? {
        val parts = splitUri(link) ?: return null
        val credential = urlDecode(parts.userInfo)
        if (credential.isEmpty()) return null
        val name = parts.fragment.ifEmpty { "${parts.host}:${parts.port}" }
        val q = parts.query

        val outbound = JSONObject()
            .put("tag", "proxy")
            .put("protocol", protocol)

        if (protocol == "vless") {
            val user = JSONObject()
                .put("id", credential)
                .put("encryption", q["encryption"] ?: "none")
            val flow = q["flow"] ?: ""
            if (flow.isNotEmpty()) user.put("flow", flow)
            outbound.put(
                "settings", JSONObject().put(
                    "vnext", JSONArray().put(
                        JSONObject()
                            .put("address", parts.host)
                            .put("port", parts.port)
                            .put("users", JSONArray().put(user))
                    )
                )
            )
        } else {
            outbound.put(
                "settings", JSONObject().put(
                    "servers", JSONArray().put(
                        JSONObject()
                            .put("address", parts.host)
                            .put("port", parts.port)
                            .put("password", credential)
                    )
                )
            )
        }

        // trojan defaults to tls when security not specified
        val params = q.toMutableMap()
        if (protocol == "trojan" && params["security"].isNullOrEmpty()) {
            params["security"] = "tls"
        }
        outbound.put("streamSettings", streamSettings(params, parts.host))

        return Node(name, protocol, parts.host, parts.port, link, outbound.toString())
    }

    // ---------- shadowsocks ----------

    private fun parseSs(link: String): Node? {
        var rest = link.substringAfter("://")
        var fragment = ""
        val hashIdx = rest.indexOf('#')
        if (hashIdx >= 0) {
            fragment = urlDecode(rest.substring(hashIdx + 1))
            rest = rest.substring(0, hashIdx)
        }
        // drop query (plugin params not supported)
        rest = rest.substringBefore('?')

        val method: String
        val password: String
        val host: String
        val port: Int

        if (rest.contains('@')) {
            // SIP002: ss://base64(method:password)@host:port  or  ss://method:password@host:port
            val atIdx = rest.lastIndexOf('@')
            val userPart = rest.substring(0, atIdx)
            val hostPort = rest.substring(atIdx + 1).substringBefore('/')
            val decoded = if (userPart.contains(':')) urlDecode(userPart) else b64Decode(userPart)
                ?: return null
            val colon = decoded.indexOf(':')
            if (colon < 0) return null
            method = decoded.substring(0, colon)
            password = decoded.substring(colon + 1)
            val hp = splitHostPort(hostPort) ?: return null
            host = hp.first
            port = hp.second
        } else {
            // legacy: ss://base64(method:password@host:port)
            val decoded = b64Decode(rest) ?: return null
            val atIdx = decoded.lastIndexOf('@')
            if (atIdx < 0) return null
            val userPart = decoded.substring(0, atIdx)
            val hostPort = decoded.substring(atIdx + 1)
            val colon = userPart.indexOf(':')
            if (colon < 0) return null
            method = userPart.substring(0, colon)
            password = userPart.substring(colon + 1)
            val hp = splitHostPort(hostPort) ?: return null
            host = hp.first
            port = hp.second
        }
        if (method.isEmpty() || host.isEmpty() || port !in 1..65535) return null
        val name = fragment.ifEmpty { "$host:$port" }

        val outbound = JSONObject()
            .put("tag", "proxy")
            .put("protocol", "shadowsocks")
            .put(
                "settings", JSONObject().put(
                    "servers", JSONArray().put(
                        JSONObject()
                            .put("address", host)
                            .put("port", port)
                            .put("method", method)
                            .put("password", password)
                    )
                )
            )

        return Node(name, "ss", host, port, link, outbound.toString())
    }

    private fun splitHostPort(hostPort: String): Pair<String, Int>? {
        val hp = hostPort.trim().removeSuffix("/")
        if (hp.startsWith("[")) {
            val close = hp.indexOf(']')
            if (close < 0) return null
            val host = hp.substring(1, close)
            val port = hp.substring(close + 1).removePrefix(":").toIntOrNull() ?: return null
            return host to port
        }
        val colon = hp.lastIndexOf(':')
        if (colon < 0) return null
        val host = hp.substring(0, colon)
        val port = hp.substring(colon + 1).toIntOrNull() ?: return null
        if (host.isEmpty()) return null
        return host to port
    }
}

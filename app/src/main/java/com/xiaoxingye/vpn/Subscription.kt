package com.xiaoxingye.vpn

import java.net.HttpURLConnection
import java.net.URL

/** Fetches an airport subscription URL and parses the nodes inside. */
object Subscription {

    /** Blocking call, run on a background thread. Returns nodes or throws. */
    fun fetch(url: String): List<Node> {
        val conn = URL(url.trim()).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 20000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "XiaoxingyeVPN/1.0 (Android)")
        conn.setRequestProperty("Accept", "*/*")
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw RuntimeException("订阅服务器返回 HTTP $code")
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).readText().trim()
            if (body.isEmpty()) throw RuntimeException("订阅内容为空")

            // Most subscriptions are base64 of newline-separated links.
            val direct = NodeParser.parseMany(body)
            if (direct.isNotEmpty()) return direct

            val decoded = NodeParser.b64Decode(body.replace("\n", "").replace("\r", ""))
                ?: throw RuntimeException("订阅内容无法解码")
            val nodes = NodeParser.parseMany(decoded)
            if (nodes.isEmpty()) throw RuntimeException("订阅里没有可识别的节点")
            return nodes
        } finally {
            conn.disconnect()
        }
    }
}

package com.xiaoxingye.vpn

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * Fetches an airport subscription URL and parses the nodes inside.
 *
 * Airport panels return different formats depending on the User-Agent:
 * base64 share links, plain share links, or Clash YAML. We try a few UAs
 * in turn and accept the first response that yields nodes. All fetching
 * goes through the same size-limited, gzip-aware, crash-proof read path.
 */
object Subscription {

    private const val MAX_BODY_BYTES = 8 * 1024 * 1024 // 8MB

    private val USER_AGENTS = listOf(
        "XiaoxingyeVPN/1.2 (Android)",
        "v2rayN/6.42",
        "ClashMetaForAndroid/2.0"
    )

    /** Blocking call, run on a background thread. Returns nodes or throws RuntimeException. */
    fun fetch(url: String): List<Node> {
        var lastError: String? = null
        for (ua in USER_AGENTS) {
            try {
                val body = fetchBody(url, ua)
                val nodes = parseBody(body)
                if (nodes.isNotEmpty()) return nodes
                lastError = "订阅里没有可识别的节点"
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
            }
        }
        throw RuntimeException(lastError ?: "拉取订阅失败")
    }

    /**
     * Parse order: plain share links -> base64 share links -> Clash YAML
     * (including base64-wrapped YAML). Returns empty when nothing parses;
     * throws RuntimeException with a plain-language reason for known shapes.
     */
    private fun parseBody(body: String): List<Node> {
        // 1) Plain newline-separated share links.
        val direct = NodeParser.parseMany(body)
        if (direct.isNotEmpty()) return direct

        // 2) Base64 of share links, or base64-wrapped Clash YAML.
        val decoded = NodeParser.b64Decode(body.replace("\n", "").replace("\r", ""))
        if (decoded != null) {
            val fromB64 = NodeParser.parseMany(decoded)
            if (fromB64.isNotEmpty()) return fromB64
            if (isClashYaml(decoded)) {
                val clash = parseClash(decoded)
                if (clash.isNotEmpty()) return clash
                throw RuntimeException("Clash YAML 订阅里没有可识别的节点（支持 vmess/vless/trojan/ss）")
            }
        }

        // 3) Raw Clash YAML.
        if (isClashYaml(body)) {
            val clash = parseClash(body)
            if (clash.isNotEmpty()) return clash
            throw RuntimeException("Clash YAML 订阅里没有可识别的节点（支持 vmess/vless/trojan/ss）")
        }

        if (decoded == null) {
            throw RuntimeException("订阅内容无法解码（可能不是支持的订阅格式）")
        }
        return emptyList()
    }

    private fun parseClash(text: String): List<Node> =
        try {
            ClashParser.parse(text)
        } catch (t: Throwable) {
            emptyList()
        }

    /** Fetch the raw body with one UA, using the size-limited gzip-aware reader. */
    private fun fetchBody(url: String, userAgent: String): String {
        var conn: HttpURLConnection? = null
        try {
            conn = URL(url.trim()).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", userAgent)
            conn.setRequestProperty("Accept", "*/*")
            conn.setRequestProperty("Accept-Encoding", "gzip")

            val code = try {
                conn.responseCode
            } catch (t: Throwable) {
                throw RuntimeException("连接订阅服务器失败：${t.message ?: t.javaClass.simpleName}", t)
            }
            if (code !in 200..299) {
                throw RuntimeException("订阅服务器返回 HTTP $code")
            }

            val rawStream: InputStream = try {
                conn.inputStream
            } catch (t: Throwable) {
                throw RuntimeException("读取订阅响应失败：${t.message ?: t.javaClass.simpleName}", t)
            }
            val stream: InputStream =
                if ((conn.contentEncoding ?: "").contains("gzip", ignoreCase = true)) {
                    try {
                        GZIPInputStream(rawStream)
                    } catch (t: Throwable) {
                        throw RuntimeException("订阅响应 gzip 解压失败：${t.message ?: t.javaClass.simpleName}", t)
                    }
                } else {
                    rawStream
                }

            val body = readBodyLimited(stream).trim()
            if (body.isEmpty()) throw RuntimeException("订阅内容为空")
            return body
        } catch (t: RuntimeException) {
            throw t
        } catch (t: Throwable) {
            throw RuntimeException("拉取订阅失败：${t.message ?: t.javaClass.simpleName}", t)
        } finally {
            try {
                conn?.disconnect()
            } catch (t: Throwable) {
                // ignore
            }
        }
    }

    /** Stream-read the body, refusing anything over MAX_BODY_BYTES. */
    private fun readBodyLimited(stream: InputStream): String {
        try {
            stream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16384)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_BODY_BYTES) {
                        throw RuntimeException("订阅内容超过 8MB 上限，已中止读取")
                    }
                    out.write(buf, 0, n)
                }
                return String(out.toByteArray(), Charsets.UTF_8)
            }
        } catch (t: RuntimeException) {
            throw t
        } catch (t: Throwable) {
            throw RuntimeException("读取订阅内容失败：${t.message ?: t.javaClass.simpleName}", t)
        }
    }

    /** Cheap text sniff for Clash YAML configs. */
    private fun isClashYaml(text: String): Boolean {
        val head = if (text.length > 8192) text.substring(0, 8192) else text
        return ClashParser.looksLikeClash(head) ||
            (head.contains("proxy-groups:") && head.contains("rules:"))
    }
}

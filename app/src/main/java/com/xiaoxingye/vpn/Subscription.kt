package com.xiaoxingye.vpn

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/** Fetches an airport subscription URL and parses the nodes inside. */
object Subscription {

    private const val MAX_BODY_BYTES = 8 * 1024 * 1024 // 8MB

    /** Blocking call, run on a background thread. Returns nodes or throws RuntimeException. */
    fun fetch(url: String): List<Node> {
        var conn: HttpURLConnection? = null
        try {
            conn = URL(url.trim()).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "XiaoxingyeVPN/1.1 (Android)")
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

            // Clash YAML subscriptions are not link-format; tell the user plainly.
            if (isClashYaml(body)) {
                throw RuntimeException(
                    "这是 Clash YAML 订阅，本应用只支持链接格式订阅，请在机场面板切换为 v2ray/通用订阅"
                )
            }

            // Most subscriptions are base64 of newline-separated links.
            val direct = NodeParser.parseMany(body)
            if (direct.isNotEmpty()) return direct

            val decoded = NodeParser.b64Decode(body.replace("\n", "").replace("\r", ""))
                ?: throw RuntimeException("订阅内容无法解码（可能不是链接格式订阅）")
            if (isClashYaml(decoded)) {
                throw RuntimeException(
                    "这是 Clash YAML 订阅，本应用只支持链接格式订阅，请在机场面板切换为 v2ray/通用订阅"
                )
            }
            val nodes = NodeParser.parseMany(decoded)
            if (nodes.isEmpty()) throw RuntimeException("订阅里没有可识别的节点")
            return nodes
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
        return head.contains("proxies:") ||
            (head.contains("proxy-groups:") && head.contains("rules:"))
    }
}

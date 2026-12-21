package com.xiaoxingye.vpn

import libv2ray.Libv2ray
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Real-proxy website connectivity test for one node.
 *
 * Uses Libv2ray.measureOutboundDelay(configJson, url) from
 * AndroidLibXrayLite: the core builds a temporary Xray instance from the
 * config (inbounds stripped, node outbound kept), issues a real HTTPS GET
 * to the URL through that outbound, and returns the round-trip time in
 * whole milliseconds. Internally it tries twice with a 12s client timeout
 * and only counts HTTP 200/204 as success; other HTTP statuses come back
 * as an exception whose message contains "invalid status: <code> ...",
 * which we surface as "reachable but the site answered HTTP <code>"
 * (common when a site blocks datacenter/proxy IPs) instead of a plain
 * failure.
 */
object SiteTest {

    data class Site(val name: String, val url: String)

    enum class State { PENDING, OK, HTTP_STATUS, TIMEOUT, FAIL }

    data class Result(
        val site: Site,
        var state: State = State.PENDING,
        var ms: Long = -1,
        var detail: String = ""
    )

    val SITES: List<Site> = listOf(
        Site("Google", "https://www.google.com/generate_204"),
        Site("YouTube", "https://www.youtube.com/generate_204"),
        Site("GitHub", "https://github.com"),
        Site("ChatGPT", "https://chatgpt.com"),
        Site("X", "https://x.com"),
        Site("Telegram", "https://web.telegram.org"),
        Site("Netflix", "https://www.netflix.com"),
        Site("Wikipedia", "https://www.wikipedia.org")
    )

    private const val THREADS = 4
    private val STATUS_REGEX = Regex("invalid status: (\\d+)")

    /**
     * Blocking: test every site through [configJson] (from
     * XrayConfig.buildForMeasure) on a small thread pool. [onUpdate] is
     * invoked from pool threads after each site finishes; [onDone] once on
     * the calling thread at the end. Call from a background thread.
     * Never throws.
     */
    fun runAll(
        configJson: String,
        results: List<Result>,
        onUpdate: (done: Int, total: Int) -> Unit,
        onDone: () -> Unit
    ) {
        val total = results.size
        val done = AtomicInteger(0)
        val latch = CountDownLatch(total)
        val pool = Executors.newFixedThreadPool(THREADS.coerceAtMost(total.coerceAtLeast(1)))
        try {
            for (result in results) {
                pool.execute {
                    try {
                        measureOne(configJson, result)
                    } catch (t: Throwable) {
                        result.state = State.FAIL
                        result.detail = shortReason(t)
                    } finally {
                        val d = done.incrementAndGet()
                        try {
                            onUpdate(d, total)
                        } catch (t: Throwable) {
                            // callback errors must not kill the pool thread
                        }
                        latch.countDown()
                    }
                }
            }
            latch.await()
        } catch (t: Throwable) {
            // fall through to onDone with whatever results we have
        } finally {
            try {
                pool.shutdownNow()
            } catch (t: Throwable) {
                // ignore
            }
        }
        try {
            onDone()
        } catch (t: Throwable) {
            // callback errors must not escape
        }
    }

    private fun measureOne(configJson: String, result: Result) {
        try {
            val ms = Libv2ray.measureOutboundDelay(configJson, result.site.url)
            if (ms >= 0) {
                result.state = State.OK
                result.ms = ms
            } else {
                result.state = State.FAIL
                result.detail = "核心返回失败"
            }
        } catch (t: Throwable) {
            val msg = t.message ?: ""
            val status = STATUS_REGEX.find(msg)?.groupValues?.getOrNull(1)
            when {
                status != null -> {
                    result.state = State.HTTP_STATUS
                    result.detail = "站点返回 HTTP $status"
                }
                msg.contains("timeout", true) || msg.contains("deadline", true) -> {
                    result.state = State.TIMEOUT
                    result.detail = "超时"
                }
                else -> {
                    result.state = State.FAIL
                    result.detail = shortReason(t)
                }
            }
        }
    }

    private fun shortReason(t: Throwable): String {
        val msg = (t.message ?: t.javaClass.simpleName).replace("\n", " ").trim()
        return if (msg.length > 60) msg.take(60) + "…" else msg
    }
}

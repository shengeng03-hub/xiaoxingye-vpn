package com.xiaoxingye.vpn

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * TCP latency test for nodes.
 *
 * This measures a plain TCP connect to the node's address:port (direct, not
 * through the proxy protocol), so it is an approximation of node reachability
 * and distance, not a full proxy-handshake latency. Our own app is excluded
 * from the VPN tunnel (addDisallowedApplication), so the test stays direct
 * even while the VPN is running.
 */
object Latency {

    /** Result marker for timeout / unreachable / DNS failure. */
    const val FAILED = -2

    private const val CONNECT_TIMEOUT_MS = 3000
    private const val ATTEMPTS = 2
    private const val THREADS = 8

    /**
     * Blocking: measure one node. Returns the smaller of [ATTEMPTS] TCP
     * connect times in ms, or [FAILED]. Never throws.
     */
    fun measure(address: String, port: Int): Int {
        return try {
            if (address.isBlank() || port !in 1..65535) return FAILED
            val ip = try {
                InetAddress.getByName(address.trim())
            } catch (t: Throwable) {
                return FAILED
            }
            var best = -1
            repeat(ATTEMPTS) {
                val ms = connectOnce(ip, port)
                if (ms >= 0 && (best < 0 || ms < best)) best = ms
            }
            if (best >= 0) best else FAILED
        } catch (t: Throwable) {
            FAILED
        }
    }

    private fun connectOnce(ip: InetAddress, port: Int): Int {
        var socket: Socket? = null
        return try {
            socket = Socket()
            val start = System.nanoTime()
            socket.connect(InetSocketAddress(ip, port), CONNECT_TIMEOUT_MS)
            // tenths of a millisecond, so the UI can show e.g. 128.4 ms
            val elapsed = (System.nanoTime() - start) / 100_000L
            elapsed.toInt().coerceAtLeast(0)
        } catch (t: Throwable) {
            -1
        } finally {
            try {
                socket?.close()
            } catch (t: Throwable) {
                // ignore
            }
        }
    }

    /**
     * Blocking: measure all [nodes] concurrently on a fixed thread pool,
     * writing each result into node.latencyTenthsMs as it completes.
     *
     * [onProgress] is invoked from pool threads after each node finishes
     * (done count, total, the node just measured); [onDone] is invoked once
     * on the calling thread after every node finished. Call this from a
     * background thread. Never throws.
     */
    fun measureAll(
        nodes: List<Node>,
        onProgress: (done: Int, total: Int, node: Node) -> Unit,
        onDone: () -> Unit
    ) {
        val total = nodes.size
        if (total == 0) {
            try {
                onDone()
            } catch (t: Throwable) {
                // callback errors must not escape
            }
            return
        }
        val done = AtomicInteger(0)
        val latch = CountDownLatch(total)
        val pool = Executors.newFixedThreadPool(THREADS.coerceAtMost(total))
        try {
            for (node in nodes) {
                pool.execute {
                    try {
                        node.latencyTenthsMs = measure(node.address, node.port)
                    } catch (t: Throwable) {
                        node.latencyTenthsMs = FAILED
                    } finally {
                        val d = done.incrementAndGet()
                        try {
                            onProgress(d, total, node)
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
}

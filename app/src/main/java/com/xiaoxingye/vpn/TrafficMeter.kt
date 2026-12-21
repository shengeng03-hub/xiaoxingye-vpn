package com.xiaoxingye.vpn

import android.content.Context
import android.net.TrafficStats
import android.os.Process

/**
 * Traffic usage meter for the status page.
 *
 * Primary source: the Xray core's outbound counters. AndroidLibXrayLite's
 * CoreController exposes queryAllOutboundTrafficStats() (verified in
 * libv2ray_main.go: it visits the stats manager counters and resets each
 * one, returning "tag,direction,value;..."). The config enables stats +
 * policy outbound uplink/downlink counting, and StartLoop extracts the
 * stats manager from the core instance in-process, so no gRPC StatsService
 * inbound is needed. We sum the "proxy" and "direct" outbounds; each read
 * returns the delta since the previous read, so polling cadence never
 * loses bytes.
 *
 * Fallback (older lib without the method): TrafficStats UID byte counters
 * diffed between polls. The core runs in our process/uid, so its outbound
 * connections count toward our UID; the app's own direct traffic
 * (subscription fetches etc.) is included too. If UID counters are
 * unsupported (-1), totals freeze and the UI says so.
 *
 * Session totals reset on a fresh user connect (kept across mode
 * restarts); history totals persist in SharedPreferences. All entry
 * points are thread-safe enough for a single poller thread plus UI reads
 * and never throw.
 */
object TrafficMeter {

    private const val PREF = "traffic_stats"
    private const val KEY_HIST_UP = "hist_up"
    private const val KEY_HIST_DOWN = "hist_down"

    enum class Source { CORE, UID, NONE }

    @Volatile
    var sessionUp: Long = 0L
        private set

    @Volatile
    var sessionDown: Long = 0L
        private set

    @Volatile
    var historyUp: Long = 0L
        private set

    @Volatile
    var historyDown: Long = 0L
        private set

    /** Smoothed bytes/second. */
    @Volatile
    var rateUp: Double = 0.0
        private set

    @Volatile
    var rateDown: Double = 0.0
        private set

    @Volatile
    var source: Source = Source.CORE
        private set

    @Volatile
    private var historyLoaded = false

    @Volatile
    private var lastPollMs = 0L

    @Volatile
    private var lastUidRx = -1L

    @Volatile
    private var lastUidTx = -1L

    @Volatile
    private var pollsSinceSave = 0

    fun ensureHistoryLoaded(ctx: Context) {
        if (historyLoaded) return
        try {
            val prefs = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            historyUp = prefs.getLong(KEY_HIST_UP, 0L)
            historyDown = prefs.getLong(KEY_HIST_DOWN, 0L)
        } catch (t: Throwable) {
            // history is best-effort
        }
        historyLoaded = true
    }

    fun save(ctx: Context) {
        try {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_HIST_UP, historyUp)
                .putLong(KEY_HIST_DOWN, historyDown)
                .apply()
            pollsSinceSave = 0
        } catch (t: Throwable) {
            // persistence must never crash the poller
        }
    }

    fun resetSession() {
        sessionUp = 0L
        sessionDown = 0L
        rateUp = 0.0
        rateDown = 0.0
        lastPollMs = 0L
        lastUidRx = -1L
        lastUidTx = -1L
    }

    /**
     * One poll tick. Call roughly every second from a background thread
     * while the UI is in the foreground. Never throws.
     */
    fun poll(ctx: Context) {
        try {
            ensureHistoryLoaded(ctx)
            val now = System.currentTimeMillis()
            if (!XyVpnService.isRunning) {
                rateUp = 0.0
                rateDown = 0.0
                lastPollMs = now
                lastUidRx = -1L
                lastUidTx = -1L
                return
            }
            val dtSec = if (lastPollMs > 0L) {
                ((now - lastPollMs) / 1000.0).coerceIn(0.2, 10.0)
            } else {
                1.0
            }
            lastPollMs = now

            val delta = coreDelta() ?: uidDelta()
            if (delta == null) {
                source = Source.NONE
                rateUp = 0.0
                rateDown = 0.0
                return
            }
            val (up, down) = delta
            sessionUp += up
            sessionDown += down
            historyUp += up
            historyDown += down
            // Exponential smoothing so the displayed rate does not jitter.
            rateUp = rateUp * 0.6 + (up / dtSec) * 0.4
            rateDown = rateDown * 0.6 + (down / dtSec) * 0.4

            pollsSinceSave++
            if (pollsSinceSave >= 10) save(ctx)
        } catch (t: Throwable) {
            // metering must never crash the app
        }
    }

    /**
     * Delta from core counters, or null when the core stats API is
     * unavailable (caller falls back to UID counters). An empty string
     * means "API present, no traffic yet" and yields a zero delta.
     */
    private fun coreDelta(): Pair<Long, Long>? {
        val raw = XyVpnService.trafficStatsRaw() ?: return null
        source = Source.CORE
        var up = 0L
        var down = 0L
        try {
            for (part in raw.split(';')) {
                if (part.isBlank()) continue
                val f = part.split(',')
                if (f.size != 3) continue
                val tag = f[0].trim()
                if (tag != "proxy" && tag != "direct") continue
                val value = f[2].trim().toLongOrNull() ?: continue
                when (f[1].trim()) {
                    "uplink" -> up += value
                    "downlink" -> down += value
                }
            }
        } catch (t: Throwable) {
            // malformed stats string: treat as zero delta this tick
        }
        return up to down
    }

    /** Delta from UID byte counters, or null when unsupported. */
    private fun uidDelta(): Pair<Long, Long>? {
        return try {
            val uid = Process.myUid()
            val rx = TrafficStats.getUidRxBytes(uid)
            val tx = TrafficStats.getUidTxBytes(uid)
            if (rx < 0 || tx < 0) return null
            source = Source.UID
            val up = if (lastUidTx >= 0 && tx >= lastUidTx) tx - lastUidTx else 0L
            val down = if (lastUidRx >= 0 && rx >= lastUidRx) rx - lastUidRx else 0L
            lastUidTx = tx
            lastUidRx = rx
            up to down
        } catch (t: Throwable) {
            null
        }
    }

    /** One-line snapshot for the diagnostic report. Never throws. */
    fun snapshotText(ctx: Context): String {
        return try {
            ensureHistoryLoaded(ctx)
            val src = when (source) {
                Source.CORE -> "核心出站统计"
                Source.UID -> "系统 UID 统计（核心统计不可用时兜底）"
                Source.NONE -> "不可用"
            }
            "本次连接 ↑${formatBytes(sessionUp)} ↓${formatBytes(sessionDown)}；" +
                "历史累计 ↑${formatBytes(historyUp)} ↓${formatBytes(historyDown)}（来源：$src）"
        } catch (t: Throwable) {
            "流量统计读取失败"
        }
    }

    fun formatBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L)
        return when {
            b >= 1024L * 1024 * 1024 -> "%.2f GB".format(b / 1024.0 / 1024.0 / 1024.0)
            b >= 1024L * 1024 -> "%.2f MB".format(b / 1024.0 / 1024.0)
            b >= 1024L -> "%.1f KB".format(b / 1024.0)
            else -> "$b B"
        }
    }

    fun formatRate(bytesPerSec: Double): String =
        formatBytes(bytesPerSec.toLong()) + "/s"
}

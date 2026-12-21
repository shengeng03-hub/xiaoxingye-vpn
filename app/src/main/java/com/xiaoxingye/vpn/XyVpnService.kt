package com.xiaoxingye.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * VpnService that creates the TUN interface and hands its fd to the Xray core
 * (AndroidLibXrayLite). Our own app is excluded from the VPN so the core's
 * outbound connections do not loop back into the tunnel.
 *
 * All start/stop work is serialized on a single-thread executor guarded by a
 * lock: a rapid disconnect->reconnect or a double tap on "connect" can never
 * run two core starts at once, and a stale stop can never kill a fresh core.
 * (v2rayNG guards the same race with an AtomicBoolean start lock; without it
 * the second core reports "port in use" or the old stop closes the new TUN.)
 */
class XyVpnService : VpnService() {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "xy-vpn-core").apply { isDaemon = true }
    }
    private val coreLock = ReentrantLock()

    private var tunInterface: ParcelFileDescriptor? = null
    private var controller: CoreController? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                executor.execute {
                    coreLock.withLock { stopCoreLocked() }
                    try {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                    } catch (t: Throwable) {
                        // already stopped
                    }
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            else -> {
                val nodeName = intent?.getStringExtra(EXTRA_NODE_NAME) ?: "节点"
                val config = intent?.getStringExtra(EXTRA_CONFIG)
                if (config.isNullOrEmpty()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                // Mode switches while connected arrive here as a fresh
                // start intent; the single-thread executor + core lock
                // serialize the stop-old/start-new sequence, so a mode
                // restart can never race a manual connect/disconnect.
                val mode = XrayConfig.Mode.fromPref(intent?.getStringExtra(EXTRA_MODE))
                runningMode = mode
                startForegroundWithNotification(nodeName, connecting = true)
                setState(State.STARTING, nodeName, null)
                executor.execute {
                    coreLock.withLock { startCoreLocked(config, nodeName) }
                }
            }
        }
        return START_STICKY
    }

    private fun startCoreLocked(config: String, nodeName: String) {
        try {
            stopCoreLocked(keepState = true)
            // Give the previous core a moment to release the SOCKS port
            // before the new instance binds it (v2rayNG does the same).
            try {
                Thread.sleep(150)
            } catch (t: Throwable) {
                // interrupted sleep is harmless here
            }

            // TUN addressing follows the proven Xray/sing-box Android
            // pattern: the Builder address equals the Xray TUN stack's
            // gateway address (172.19.0.1/30, fdfe:dcba:9876::1/126), and
            // the DNS server handed to Android is the next address
            // (172.19.0.2 / fdfe:dcba:9876::2), which routing hijacks into
            // the DNS module. v1.8 used Builder 10.0.0.2 with gateway
            // 10.0.0.1: return packets then target a neighbor address the
            // gVisor stack cannot resolve over the L3 TUN fd, blackholing
            // app traffic while core-side dials (website test) still work.
            val builder = Builder()
                .setSession("小星野VPN")
                .setMtu(1500)
                .addAddress("172.19.0.1", 30)
                .addAddress("fdfe:dcba:9876::1", 126)
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0)
                .addDnsServer("172.19.0.2")
                .addDnsServer("fdfe:dcba:9876::2")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    builder.setMetered(false)
                } catch (t: Throwable) {
                    Log.w(TAG, "setMetered failed", t)
                }
            }
            try {
                builder.setConfigureIntent(
                    PendingIntent.getActivity(
                        this, 0,
                        Intent(this, MainActivity::class.java),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )
            } catch (t: Throwable) {
                Log.w(TAG, "setConfigureIntent failed", t)
            }
            try {
                builder.addDisallowedApplication(packageName)
            } catch (t: Throwable) {
                // Without this exclusion the core's own traffic would loop
                // back into the TUN. Refuse to start instead of looping.
                throw IllegalStateException("无法把本应用排除出隧道，为避免流量回环已中止连接", t)
            }

            val pfd = builder.establish()
                ?: throw IllegalStateException("无法建立 VPN 接口（可能未授权或被其他 VPN 占用）")
            tunInterface = pfd

            // Xray needs a writable dir for assets/certs and its log files.
            val assetDir = File(filesDir, "xray").apply { mkdirs() }
            trimLogFile(File(assetDir, "error.log"))
            trimLogFile(File(assetDir, "access.log"))
            Libv2ray.initCoreEnv(assetDir.absolutePath, "")

            val ctrl = Libv2ray.newCoreController(object : CoreCallbackHandler {
                override fun startup(): Long {
                    recordStatus("core startup")
                    return 0L
                }

                override fun shutdown(): Long {
                    recordStatus("core shutdown")
                    return 0L
                }

                override fun onEmitStatus(code: Long, message: String?): Long {
                    recordStatus("core status $code: $message")
                    return 0L
                }
            })
            controller = ctrl
            activeController = ctrl
            // gomobile: Go StartLoop(string, int32) -> startLoop(String, Int).
            // Non-blocking; throws on config/startup errors.
            ctrl.startLoop(config, pfd.fd)

            val coreUp = try {
                ctrl.getIsRunning()
            } catch (t: Throwable) {
                true // older libs without getIsRunning: startLoop success is enough
            }
            if (!coreUp) {
                throw IllegalStateException("Xray 核心启动后未处于运行状态")
            }

            coreVersion = safeCoreVersion()
            startedAtMs = System.currentTimeMillis()
            setState(State.RUNNING, nodeName, null)
            startForegroundWithNotification(nodeName, connecting = false)
            recordStatus("VPN started node=$nodeName mode=${runningMode.prefValue} core=$coreVersion")
            Log.i(TAG, "VPN started, node=$nodeName, core=$coreVersion")
        } catch (t: Throwable) {
            Log.e(TAG, "start VPN failed", t)
            recordStatus("start failed: ${t.message ?: t.toString()}")
            stopCoreLocked(keepState = true)
            setState(State.ERROR, null, friendlyError(t))
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (t2: Throwable) {
                // ignore
            }
            stopSelf()
        }
    }

    private fun stopCoreLocked(keepState: Boolean = false) {
        try {
            controller?.stopLoop()
        } catch (t: Throwable) {
            Log.w(TAG, "stopLoop failed", t)
        }
        controller = null
        activeController = null
        try {
            tunInterface?.close()
        } catch (t: Throwable) {
            Log.w(TAG, "close tun failed", t)
        }
        tunInterface = null
        startedAtMs = 0L
        if (!keepState) {
            setState(State.STOPPED, null, null)
        }
    }

    private fun setState(newState: State, nodeName: String?, error: String?) {
        state = newState
        isRunning = newState == State.RUNNING
        runningNodeName = if (newState == State.RUNNING || newState == State.STARTING) {
            nodeName ?: runningNodeName
        } else {
            null
        }
        lastError = error
        notifyStateChanged()
    }

    override fun onRevoke() {
        executor.execute {
            coreLock.withLock { stopCoreLocked() }
            stopSelf()
        }
        super.onRevoke()
    }

    override fun onDestroy() {
        try {
            coreLock.withLock { stopCoreLocked() }
        } catch (t: Throwable) {
            Log.w(TAG, "onDestroy stop failed", t)
        }
        try {
            executor.shutdownNow()
        } catch (t: Throwable) {
            // ignore
        }
        super.onDestroy()
    }

    private fun trimLogFile(f: File) {
        try {
            if (f.exists() && f.length() > 512 * 1024) f.writeText("")
        } catch (t: Throwable) {
            // log trimming must never block startup
        }
    }

    private fun safeCoreVersion(): String = try {
        Libv2ray.checkVersionX()
    } catch (t: Throwable) {
        "unknown"
    }

    /** Map known core errors to a plain-language reason, raw text appended. */
    private fun friendlyError(t: Throwable): String {
        val raw = (t.message ?: t.toString()).trim()
        val hint = when {
            raw.contains("allowInsecure", true) ->
                "节点证书设置与新版核心不兼容（allowInsecure 已移除），请更新订阅后重试"
            raw.contains("already in use", true) || raw.contains("bind", true) ->
                "本地端口 10808 被占用，请关闭其他代理软件后重试"
            raw.contains("tun", true) && raw.contains("fd", true) ->
                "VPN 接口句柄失效，请断开后重新连接"
            raw.contains("password", true) && raw.contains("reality", true) ->
                "Reality 节点缺少公钥，请更新订阅后重试"
            raw.contains("removed", true) ->
                "节点传输方式已被新版核心移除，请更新订阅后重试"
            else -> null
        }
        val shortRaw = if (raw.length > 220) raw.take(220) + "…" else raw
        return if (hint != null) "$hint（$shortRaw）" else shortRaw
    }

    private fun startForegroundWithNotification(nodeName: String, connecting: Boolean) {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "VPN 连接", NotificationManager.IMPORTANCE_LOW
            )
            nm?.createNotificationChannel(channel)
        }
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, XyVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(if (connecting) "小星野VPN 正在连接" else "小星野VPN 已连接")
            .setContentText("$nodeName · ${runningMode.label}")
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(
                    null as android.graphics.drawable.Icon?, "断开", stopIntent
                ).build()
            )
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun notifyStateChanged() {
        sendBroadcast(Intent(ACTION_STATE_CHANGED).setPackage(packageName))
    }

    enum class State { STOPPED, STARTING, RUNNING, ERROR }

    companion object {
        private const val TAG = "XyVpnService"
        private const val CHANNEL_ID = "vpn"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_STOP = "com.xiaoxingye.vpn.STOP"
        const val ACTION_STATE_CHANGED = "com.xiaoxingye.vpn.STATE_CHANGED"
        const val EXTRA_CONFIG = "config"
        const val EXTRA_NODE_NAME = "node_name"
        const val EXTRA_MODE = "mode"

        @Volatile
        var state: State = State.STOPPED

        @Volatile
        var isRunning: Boolean = false

        @Volatile
        var runningNodeName: String? = null

        @Volatile
        var lastError: String? = null

        @Volatile
        var coreVersion: String? = null

        @Volatile
        var startedAtMs: Long = 0L

        /** Mode the running (or starting) core was launched with. */
        @Volatile
        var runningMode: XrayConfig.Mode = XrayConfig.Mode.RULE

        @Volatile
        private var activeController: CoreController? = null

        private val statusLog = ArrayDeque<String>()

        fun recordStatus(line: String) {
            try {
                synchronized(statusLog) {
                    statusLog.addLast(line)
                    while (statusLog.size > 60) statusLog.removeFirst()
                }
            } catch (t: Throwable) {
                // status logging must never crash the service
            }
            Log.i(TAG, line)
        }

        fun statusLogTail(maxLines: Int = 20): List<String> = try {
            synchronized(statusLog) { statusLog.takeLast(maxLines) }
        } catch (t: Throwable) {
            emptyList()
        }

        /** True when the Go core reports a started instance. Never throws. */
        fun coreIsRunning(): Boolean = try {
            activeController?.getIsRunning() ?: false
        } catch (t: Throwable) {
            isRunning
        }

        /**
         * Real request through the running core (12s internal timeout).
         * Returns round-trip ms; throws on failure. Blocking: call off UI.
         */
        fun measureDelay(url: String): Long {
            val ctrl = activeController
                ?: throw IllegalStateException("核心未运行")
            return ctrl.measureDelay(url)
        }

        /**
         * Outbound traffic counters via reflection so older libv2ray builds
         * without queryAllOutboundTrafficStats still compile and degrade to
         * null. Format: "tag,direction,value;..." (counters reset on read).
         */
        fun trafficStatsRaw(): String? = try {
            val ctrl = activeController ?: return null
            val m = ctrl.javaClass.getMethod("queryAllOutboundTrafficStats")
            m.invoke(ctrl) as? String
        } catch (t: Throwable) {
            null
        }
    }
}

package com.xiaoxingye.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import java.io.File
import kotlin.concurrent.thread

/**
 * VpnService that creates the TUN interface and hands its fd to the Xray core
 * (AndroidLibXrayLite). Our own app is excluded from the VPN so the core's
 * outbound connections do not loop back into the tunnel.
 */
class XyVpnService : VpnService() {

    private var tunInterface: ParcelFileDescriptor? = null
    private var controller: CoreController? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopVpn()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                val nodeName = intent?.getStringExtra(EXTRA_NODE_NAME) ?: "节点"
                val config = intent?.getStringExtra(EXTRA_CONFIG)
                if (config.isNullOrEmpty()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForegroundWithNotification(nodeName)
                thread(name = "xy-vpn-start") { startVpn(config, nodeName) }
            }
        }
        return START_STICKY
    }

    private fun startVpn(config: String, nodeName: String) {
        try {
            stopCoreOnly()

            val builder = Builder()
                .setSession("小星野VPN")
                .setMtu(1500)
                .addAddress("10.0.0.2", 32)
                .addRoute("0.0.0.0", 0)
                .addDnsServer("1.1.1.1")
                .addDnsServer("8.8.8.8")
            try {
                builder.addDisallowedApplication(packageName)
            } catch (e: PackageManager.NameNotFoundException) {
                Log.w(TAG, "addDisallowedApplication failed", e)
            }

            val pfd = builder.establish()
                ?: throw IllegalStateException("无法建立 VPN 接口（可能未授权或被其他 VPN 占用）")
            tunInterface = pfd

            // Xray needs a writable dir for assets/certs.
            val assetDir = File(filesDir, "xray").apply { mkdirs() }
            Libv2ray.initCoreEnv(assetDir.absolutePath, "")

            val ctrl = Libv2ray.newCoreController(object : CoreCallbackHandler {
                override fun startup(): Long {
                    Log.i(TAG, "core startup")
                    return 0L
                }

                override fun shutdown(): Long {
                    Log.i(TAG, "core shutdown")
                    return 0L
                }

                override fun onEmitStatus(code: Long, message: String?): Long {
                    Log.i(TAG, "core status $code: $message")
                    return 0L
                }
            })
            controller = ctrl
            // gomobile: Go StartLoop(string, int32) -> startLoop(String, Int)
            ctrl.startLoop(config, pfd.fd)

            isRunning = true
            runningNodeName = nodeName
            lastError = null
            notifyStateChanged()
            Log.i(TAG, "VPN started, node=$nodeName, core=${safeCoreVersion()}")
        } catch (e: Exception) {
            Log.e(TAG, "start VPN failed", e)
            lastError = e.message ?: e.toString()
            isRunning = false
            runningNodeName = null
            stopCoreOnly()
            notifyStateChanged()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun safeCoreVersion(): String = try {
        Libv2ray.checkVersionX()
    } catch (e: Exception) {
        "unknown"
    }

    private fun stopCoreOnly() {
        try {
            controller?.stopLoop()
        } catch (e: Exception) {
            Log.w(TAG, "stopLoop failed", e)
        }
        controller = null
        try {
            tunInterface?.close()
        } catch (e: Exception) {
            Log.w(TAG, "close tun failed", e)
        }
        tunInterface = null
    }

    private fun stopVpn() {
        thread(name = "xy-vpn-stop") { stopCoreOnly() }
        isRunning = false
        runningNodeName = null
        notifyStateChanged()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onRevoke() {
        stopVpn()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopCoreOnly()
        isRunning = false
        runningNodeName = null
        notifyStateChanged()
        super.onDestroy()
    }

    private fun startForegroundWithNotification(nodeName: String) {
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
            .setContentTitle("小星野VPN 已连接")
            .setContentText(nodeName)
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

    companion object {
        private const val TAG = "XyVpnService"
        private const val CHANNEL_ID = "vpn"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_STOP = "com.xiaoxingye.vpn.STOP"
        const val ACTION_STATE_CHANGED = "com.xiaoxingye.vpn.STATE_CHANGED"
        const val EXTRA_CONFIG = "config"
        const val EXTRA_NODE_NAME = "node_name"

        @Volatile
        var isRunning: Boolean = false

        @Volatile
        var runningNodeName: String? = null

        @Volatile
        var lastError: String? = null
    }
}

package com.xiaoxingye.vpn

import android.content.Context
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Certificate pin fetching for nodes that asked to skip TLS verification.
 *
 * Xray removed allowInsecure: the core refuses to start with it. The
 * replacement is pinnedPeerCertSha256. When a link carries no pin, we fetch
 * the server certificate directly (trust-all handshake, we only read the
 * presented cert), hash it, and cache the pin per address:port:SNI. This is
 * trust-on-first-use, the same trust level allowInsecure gave, in a form
 * the current core accepts. All calls are blocking and never throw.
 */
object CertPin {

    private const val PREF = "cert_pins"
    private const val TIMEOUT_MS = 5000

    /**
     * Blocking: return the hex SHA-256 pin for [node], from cache or by
     * fetching. Null when the node does not need a pin or fetching failed
     * (caller then connects without a pin; a server with a valid public
     * certificate still connects fine).
     */
    fun pinFor(ctx: Context, node: Node): String? {
        return try {
            // Link already carries a pin: parser put it in tlsSettings.
            val existing = try {
                org.json.JSONObject(node.outboundJson)
                    .optJSONObject("streamSettings")
                    ?.optJSONObject("tlsSettings")
                    ?.optString("pinnedPeerCertSha256", "") ?: ""
            } catch (t: Throwable) {
                ""
            }
            if (existing.isNotEmpty()) return existing
            if (!NodeParser.wantsInsecure(node.rawLink)) return null

            val sni = sniOf(node)
            val key = "${node.address}:${node.port}:$sni"
            val prefs = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            prefs.getString(key, null)?.let { return it }

            val pin = fetch(node.address, node.port, sni) ?: return null
            try {
                prefs.edit().putString(key, pin).apply()
            } catch (t: Throwable) {
                // cache write failure is fine; pin still used this time
            }
            pin
        } catch (t: Throwable) {
            null
        }
    }

    private fun sniOf(node: Node): String = try {
        org.json.JSONObject(node.outboundJson)
            .optJSONObject("streamSettings")
            ?.optJSONObject("tlsSettings")
            ?.optString("serverName", "")?.ifEmpty { node.address } ?: node.address
    } catch (t: Throwable) {
        node.address
    }

    /** Direct TLS handshake (app is excluded from the VPN, so this stays direct). */
    fun fetch(address: String, port: Int, sni: String): String? {
        var socket: SSLSocket? = null
        return try {
            val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            })
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, trustAll, null)
            val raw = java.net.Socket()
            raw.connect(InetSocketAddress(address, port), TIMEOUT_MS)
            socket = ctx.socketFactory.createSocket(raw, address, port, true) as SSLSocket
            socket.soTimeout = TIMEOUT_MS
            try {
                val params = socket.sslParameters
                if (sni.isNotEmpty() && !isIpLiteral(sni)) {
                    params.serverNames = listOf(SNIHostName(sni))
                }
                params.endpointIdentificationAlgorithm = null
                socket.sslParameters = params
            } catch (t: Throwable) {
                // SNI setup failure: handshake without SNI still yields a cert
            }
            socket.startHandshake()
            val certs = socket.session.peerCertificates
            if (certs.isEmpty()) return null
            val der = certs[0].encoded
            val hash = MessageDigest.getInstance("SHA-256").digest(der)
            hash.joinToString("") { "%02x".format(it) }
        } catch (t: Throwable) {
            null
        } finally {
            try {
                socket?.close()
            } catch (t: Throwable) {
                // ignore
            }
        }
    }

    private fun isIpLiteral(host: String): Boolean {
        val h = host.removeSurrounding("[", "]")
        if (h.contains(':')) return true
        val parts = h.split('.')
        return parts.size == 4 && parts.all { p ->
            p.isNotEmpty() && p.all { it.isDigit() } && (p.toIntOrNull() ?: -1) in 0..255
        }
    }
}

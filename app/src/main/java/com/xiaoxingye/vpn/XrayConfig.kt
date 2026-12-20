package com.xiaoxingye.vpn

import org.json.JSONArray
import org.json.JSONObject

/** Builds the full Xray config: TUN inbound + optional SOCKS inbound, node outbound, DNS. */
object XrayConfig {

    fun build(node: Node): String {
        val tunInbound = JSONObject()
            .put("tag", "tun-in")
            .put("port", 0)
            .put("protocol", "tun")
            .put(
                "settings", JSONObject()
                    .put("name", "xray0")
                    .put("mtu", 1500)
            )
            .put(
                "sniffing", JSONObject()
                    .put("enabled", true)
                    .put("destOverride", JSONArray().put("http").put("tls").put("quic"))
                    .put("routeOnly", false)
            )

        val socksInbound = JSONObject()
            .put("tag", "socks-in")
            .put("listen", "127.0.0.1")
            .put("port", 10808)
            .put("protocol", "socks")
            .put(
                "settings", JSONObject()
                    .put("auth", "noauth")
                    .put("udp", true)
            )
            .put(
                "sniffing", JSONObject()
                    .put("enabled", true)
                    .put("destOverride", JSONArray().put("http").put("tls"))
            )

        val proxyOutbound = JSONObject(node.outboundJson)

        val directOutbound = JSONObject()
            .put("tag", "direct")
            .put("protocol", "freedom")
            .put("settings", JSONObject())

        val dnsOutbound = JSONObject()
            .put("tag", "dns-out")
            .put("protocol", "dns")
            .put("settings", JSONObject())

        val blockOutbound = JSONObject()
            .put("tag", "block")
            .put("protocol", "blackhole")
            .put("settings", JSONObject())

        val config = JSONObject()
            .put("log", JSONObject().put("loglevel", "warning"))
            .put(
                "dns", JSONObject()
                    .put(
                        "servers", JSONArray()
                            .put("1.1.1.1")
                            .put("8.8.8.8")
                    )
                    .put("queryStrategy", "UseIPv4")
            )
            .put("inbounds", JSONArray().put(tunInbound).put(socksInbound))
            .put(
                "outbounds", JSONArray()
                    .put(proxyOutbound)
                    .put(directOutbound)
                    .put(dnsOutbound)
                    .put(blockOutbound)
            )
            .put(
                "routing", JSONObject()
                    .put("domainStrategy", "AsIs")
                    .put(
                        "rules", JSONArray()
                            .put(
                                JSONObject()
                                    .put("type", "field")
                                    .put("port", "53")
                                    .put("outboundTag", "dns-out")
                            )
                    )
            )

        return config.toString()
    }
}

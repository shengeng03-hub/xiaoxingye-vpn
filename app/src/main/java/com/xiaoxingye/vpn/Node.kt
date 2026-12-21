package com.xiaoxingye.vpn

import org.json.JSONArray
import org.json.JSONObject

/** One proxy node parsed from a share link. outboundJson is a ready Xray outbound object. */
data class Node(
    val name: String,
    val protocol: String,
    val address: String,
    val port: Int,
    val rawLink: String,
    val outboundJson: String,
    /** TCP latency in ms: -1 = not tested yet, -2 = timeout/failed, >= 0 = measured. */
    var latencyTenthsMs: Int = -1
) {
    fun toJson(): JSONObject = JSONObject()
        .put("name", name)
        .put("protocol", protocol)
        .put("address", address)
        .put("port", port)
        .put("rawLink", rawLink)
        .put("outboundJson", outboundJson)
        .put("latencyTenthsMs", latencyTenthsMs)

    companion object {
        fun fromJson(o: JSONObject): Node = Node(
            name = o.optString("name", "节点"),
            protocol = o.optString("protocol", ""),
            address = o.optString("address", ""),
            port = o.optInt("port", 0),
            rawLink = o.optString("rawLink", ""),
            outboundJson = o.optString("outboundJson", ""),
            latencyTenthsMs = if (o.has("latencyTenthsMs")) o.optInt("latencyTenthsMs", -1)
            else o.optInt("latencyMs", -1).let { if (it >= 0) it * 10 else it }
        )
    }
}

/** Local persistence in SharedPreferences. */
object Store {
    private const val PREF = "xiaoxingye_vpn"
    private const val KEY_NODES = "nodes"
    private const val KEY_SELECTED = "selected"
    private const val KEY_SUB_URL = "sub_url"
    private const val KEY_MODE = "conn_mode"

    fun loadNodes(ctx: android.content.Context): MutableList<Node> {
        val prefs = ctx.getSharedPreferences(PREF, android.content.Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_NODES, "[]") ?: "[]"
        val list = mutableListOf<Node>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                list.add(Node.fromJson(arr.getJSONObject(i)))
            }
        } catch (t: Throwable) {
            // corrupted store: start empty
        }
        return list
    }

    fun saveNodes(ctx: android.content.Context, nodes: List<Node>) {
        val arr = JSONArray()
        for (n in nodes) arr.put(n.toJson())
        ctx.getSharedPreferences(PREF, android.content.Context.MODE_PRIVATE)
            .edit().putString(KEY_NODES, arr.toString()).apply()
    }

    fun loadSelected(ctx: android.content.Context): Int =
        ctx.getSharedPreferences(PREF, android.content.Context.MODE_PRIVATE)
            .getInt(KEY_SELECTED, -1)

    fun saveSelected(ctx: android.content.Context, index: Int) {
        ctx.getSharedPreferences(PREF, android.content.Context.MODE_PRIVATE)
            .edit().putInt(KEY_SELECTED, index).apply()
    }

    fun loadSubUrl(ctx: android.content.Context): String =
        ctx.getSharedPreferences(PREF, android.content.Context.MODE_PRIVATE)
            .getString(KEY_SUB_URL, "") ?: ""

    fun saveSubUrl(ctx: android.content.Context, url: String) {
        ctx.getSharedPreferences(PREF, android.content.Context.MODE_PRIVATE)
            .edit().putString(KEY_SUB_URL, url).apply()
    }

    fun loadMode(ctx: android.content.Context): XrayConfig.Mode =
        XrayConfig.Mode.fromPref(
            ctx.getSharedPreferences(PREF, android.content.Context.MODE_PRIVATE)
                .getString(KEY_MODE, XrayConfig.Mode.RULE.prefValue)
        )

    fun saveMode(ctx: android.content.Context, mode: XrayConfig.Mode) {
        ctx.getSharedPreferences(PREF, android.content.Context.MODE_PRIVATE)
            .edit().putString(KEY_MODE, mode.prefValue).apply()
    }
}

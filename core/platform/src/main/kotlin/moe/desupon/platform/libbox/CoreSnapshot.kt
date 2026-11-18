package moe.desupon.platform.libbox

import moe.desupon.model.status.ConnInfo
import moe.desupon.model.status.GroupInfo
import moe.desupon.model.status.GroupItem
import moe.desupon.model.status.TrafficStatus
import org.json.JSONArray
import org.json.JSONObject

/** Stable JSON boundary between gomobile and the app; credentials never appear here. */
internal data class CoreSnapshot(
    val status: TrafficStatus,
    val groups: List<GroupInfo>,
    val connections: List<ConnInfo>,
) {
    companion object {
        fun parse(json: String): CoreSnapshot {
            val root = JSONObject(json)
            val status = root.getJSONObject("status")
            return CoreSnapshot(
                status = TrafficStatus(
                    status.optLong("uplinkRate"), status.optLong("downlinkRate"),
                    status.optLong("uplinkTotal"), status.optLong("downlinkTotal"),
                    status.optInt("connectionsIn"), status.optInt("connectionsOut"),
                ),
                groups = root.optJSONArray("groups").objects().map { group ->
                    GroupInfo(
                        group.getString("tag"), group.getString("type"), group.optString("selected"), group.optBoolean("selectable"),
                        group.optJSONArray("items").objects().map {
                            GroupItem(it.getString("tag"), it.optString("type"), it.optInt("delayMs").takeIf { delay -> delay > 0 })
                        },
                    )
                },
                connections = root.optJSONArray("connections").objects().map {
                    ConnInfo(
                        id = it.getString("id"),
                        network = it.optString("network"),
                        destination = it.optString("destination"),
                        domain = it.optString("domain").takeIf { domain -> domain.isNotEmpty() && domain != "null" },
                        outbound = it.optString("outbound"),
                        chain = it.optJSONArray("chain").strings(),
                        uplinkTotal = it.optLong("uplinkTotal"),
                        downlinkTotal = it.optLong("downlinkTotal"),
                        createdAtMs = it.optLong("createdAtMs"),
                        closed = it.optBoolean("closed"),
                    )
                },
            )
        }

        private fun JSONArray?.objects(): List<JSONObject> =
            if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }

        private fun JSONArray?.strings(): List<String> =
            if (this == null) emptyList() else (0 until length()).map { getString(it) }
    }
}

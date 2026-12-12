package io.github.lengsukq.opalcast.net

import org.json.JSONObject

internal data class RemoteDeviceStatus(val battery: Int, val charging: Int, val network: String,
                                       val storageFree: Long, val storageTotal: Long) {
    companion object {
        fun decode(obj: JSONObject): RemoteDeviceStatus? {
            if (!obj.has("chargingState")) return null // Do not display placeholder battery from older peers.
            val free = obj.optLong("storageFreeBytes", -1)
            val total = obj.optLong("storageTotalBytes", -1)
            val storageValid = free >= 0 && total >= free
            return RemoteDeviceStatus(obj.optInt("batteryPct", -1).takeIf { it in 0..100 } ?: -1,
                obj.optInt("chargingState", -1).takeIf { it in 0..1 } ?: -1,
                obj.optString("networkType").takeIf { it in setOf("wifi", "ethernet", "cellular", "vpn", "other") } ?: "unknown",
                if (storageValid) free else -1, if (storageValid) total else -1)
        }
    }
}

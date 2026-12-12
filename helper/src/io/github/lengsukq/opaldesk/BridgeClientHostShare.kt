package io.github.lengsukq.opaldesk

import android.os.ParcelFileDescriptor
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import org.json.JSONArray
import java.io.File

internal data class HostShareTarget(val id: String, val name: String, val remoteLinksAllowed: Boolean = false)

internal fun BridgeClient.setHostRemoteLinksAllowed(target: HostShareTarget, allowed: Boolean): Boolean {
    val svc = getService() ?: return false
    return transact(svc, BridgeProtocol.Tx.HOST_LINK_PERMISSION, false, {
        it.writeString(target.id); it.writeInt(if (allowed) 1 else 0)
    }) { it.readInt() == 1 } ?: false
}

internal fun BridgeClient.offerHostLink(target: HostShareTarget, url: String): Boolean {
    val svc = getService() ?: return false
    return transact(svc, BridgeProtocol.Tx.HOST_SHARE_LINK, false, {
        it.writeString(target.id); it.writeString(url)
    }) { it.readInt() == 1 } ?: false
}

internal fun BridgeClient.hostShareTargets(): List<HostShareTarget> {
    val svc = getService() ?: return emptyList()
    val raw = transact(svc, BridgeProtocol.Tx.HOST_SHARE_TARGETS, false, {}) { it.readString() } ?: return emptyList()
    return runCatching {
        val array = JSONArray(raw)
        (0 until minOf(array.length(), 8)).mapNotNull { i ->
            val obj = array.optJSONObject(i) ?: return@mapNotNull null
            val id = obj.optString("id")
            if (!id.matches(Regex("[0-9a-f-]{36}"))) null else HostShareTarget(id, obj.optString("name").take(100), obj.optBoolean("remoteLinksAllowed"))
        }
    }.getOrDefault(emptyList())
}

internal fun BridgeClient.offerHostFile(target: HostShareTarget, name: String, file: File): Boolean {
    val svc = getService() ?: return false
    return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
        transact(svc, BridgeProtocol.Tx.HOST_SHARE_FILE, false, {
            it.writeString(target.id); it.writeString(name); it.writeFileDescriptor(descriptor.fileDescriptor)
        }) { it.readInt() == 1 } ?: false
    }
}

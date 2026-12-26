package dev.mishakov.pockethub.wear

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable

internal data class MediaPcPhone(val id: String, val name: String)

/** Ephemeral foreground RPC transport. No DataItems, persistent queue, listener service or retries. */
internal interface MediaPcLink {
    fun phones(done: (List<MediaPcPhone>?) -> Unit)
    fun request(phone: String, request: MediaPcRequest, active: () -> Boolean, done: (MediaPcReply?) -> Unit)
}

internal class PlayMediaPcLink(context: Context) : MediaPcLink {
    private val app by lazy { context.applicationContext }
    private val main = Handler(Looper.getMainLooper())
    private fun deliver(action: () -> Unit) {
        if (Looper.myLooper() == main.looper) action() else main.post(action)
    }
    override fun phones(done: (List<MediaPcPhone>?) -> Unit) {
        try {
            Wearable.getCapabilityClient(app).getCapability(MediaPcProtocol.CAPABILITY, CapabilityClient.FILTER_REACHABLE)
                .addOnCompleteListener { result ->
                    val nodes = runCatching {
                        if (!result.isSuccessful) null else result.result.nodes.filter { it.isNearby && it.id.isNotBlank() }
                            .map { MediaPcPhone(it.id, MediaPcProtocol.deviceLabel(it.displayName)) }
                            .distinctBy { it.id }.sortedBy { it.name }.take(16)
                    }.getOrNull()
                    deliver { done(nodes) }
                }
        } catch (_: Exception) { deliver { done(null) } }
    }
    override fun request(phone: String, request: MediaPcRequest, active: () -> Boolean, done: (MediaPcReply?) -> Unit) {
        // Resolve the same selected nearby, currently capable node again. A late capability
        // callback after pause, timeout, screen-off or device change must not dispatch a mutation.
        phones { nodes ->
            if (!active() || nodes?.none { it.id == phone } != false) {
                request.bytes.fill(0)
                done(null)
                return@phones
            }
            try {
                Wearable.getMessageClient(app).sendRequest(phone, MediaPcProtocol.PATH, request.bytes)
                    .addOnCompleteListener { result ->
                        request.bytes.fill(0)
                        val reply = if (result.isSuccessful) {
                            val bytes = result.result
                            try { if (active()) MediaPcProtocol.parse(request, bytes) else null }
                            finally { bytes.fill(0) }
                        } else null
                        deliver { done(reply) }
                    }
            } catch (_: Exception) {
                request.bytes.fill(0)
                deliver { done(null) }
            }
        }
    }
}

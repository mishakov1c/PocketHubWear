package dev.mishakov.pockethub.wear

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable

internal class NearbyPhone(val id: String, val label: String)

internal typealias WalletRequest = (String, String, ByteArray, (ByteArray) -> Unit) -> Unit

/** All callbacks run on the main thread. A cancelled registration must not become live later. */
internal interface PhoneLink {
    fun nearby(done: (NearbyPhone?) -> Unit)
    fun subscribe(phoneId: String, receive: WalletRequest, ready: (Boolean) -> Unit): () -> Unit
}

/** No background service. Do not touch Play services until the user asks to receive cards. */
internal class PlayPhoneLink(context: Context) : PhoneLink {
    private val app by lazy { context.applicationContext }
    private val main = Handler(Looper.getMainLooper())

    override fun nearby(done: (NearbyPhone?) -> Unit) {
        try {
            Wearable.getNodeClient(app).connectedNodes.addOnCompleteListener { task ->
                val node = if (task.isSuccessful) task.result.filter { it.isNearby }.singleOrNull() else null
                done(node?.takeIf { it.id.isNotBlank() }?.let {
                    // A device name is untrusted display text, never a trusted key or an instruction.
                    val name = it.displayName.filterNot { c ->
                        c.isISOControl() || c.category == CharCategory.FORMAT
                    }.trim().take(32).trimEnd { c -> c.isHighSurrogate() }
                    NearbyPhone(it.id, name)
                })
            }
        } catch (_: Exception) {
            done(null)
        }
    }

    override fun subscribe(phoneId: String, receive: WalletRequest, ready: (Boolean) -> Unit): () -> Unit {
        val client = Wearable.getMessageClient(app)
        var closed = false
        val listener = MessageClient.RpcService { from, path, body ->
            val result = TaskCompletionSource<ByteArray>()
            if (from != phoneId || !WalletReceiver.allowed(path, body.size)) {
                result.setResult(byteArrayOf())
            } else {
                // Do not retain the caller-owned array across the asynchronous proximity check.
                val copy = body.copyOf()
                val reply = { bytes: ByteArray ->
                    copy.fill(0)
                    result.trySetResult(bytes)
                    Unit
                }
                if (!main.post {
                    try {
                        if (closed) reply(byteArrayOf()) else receive(from, path, copy, reply)
                    } catch (_: Exception) {
                        reply(byteArrayOf())
                    }
                }) reply(byteArrayOf())
            }
            result.task
        }
        fun remove() {
            // Even if Play services disappears, the closed guard rejects late callbacks.
            runCatching { client.removeRpcService(listener) }
        }
        try {
            client.addRpcService(listener, WalletReceiver.PREFIX, phoneId).addOnCompleteListener { task ->
                if (closed) remove() else ready(task.isSuccessful)
            }
        } catch (_: Exception) {
            closed = true
            remove()
            ready(false)
        }
        return {
            closed = true
            remove()
        }
    }
}

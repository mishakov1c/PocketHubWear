package dev.mishakov.pockethub.wear

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** A single foreground authorization lets a specific phone replace the complete list once. */
internal class WalletReceiver(
    private val link: PhoneLink,
    private val visible: () -> Boolean,
    private val changed: () -> Unit,
    private val received: (Int) -> Unit,
    private val storageProvider: () -> WalletReplica,
    private val execute: (() -> Unit) -> Unit,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    companion object {
        const val PREFIX = "/pockethub-wallet/v1/"
        const val STATE = PREFIX + "state"
        const val REPLACE = PREFIX + "replace"
        const val WINDOW_MS = 120_000L
        private const val QUERY_MS = 12_000L
        fun allowed(path: String, size: Int) =
            (path == STATE && size == 0) || (path == REPLACE && size in 1..65_536)
    }

    enum class Stage { IDLE, LOOKING, CONFIRM, CONNECTING, READY, UNAVAILABLE, EXPIRED }
    var stage = Stage.IDLE
        private set
    private var phone: NearbyPhone? = null
    val phoneLabel: String get() = phone?.label.orEmpty()
    private val storage by lazy(storageProvider)
    private var replica = WalletReplicaState()
    val inbox get() = replica.inbox
    val localUnavailable get() = replica.unreadable
    private var restoreToken = Any()
    private var loaded = false
    private val main = Handler(Looper.getMainLooper())
    private var token = Any()
    private var until = 0L
    private var unsubscribe: (() -> Unit)? = null
    private class Request(val respond: (ByteArray) -> Unit) {
        // A queued write must not begin after the user cancels, leaves or times out.
        private val writeGate = AtomicBoolean()
        fun beginWrite() = writeGate.compareAndSet(false, true)
        fun cancelWrite() { writeGate.set(true) }
    }
    private var pending: Request? = null
    private var requested: WalletReplicaState? = null
    private val timeout = Runnable { fail(if (stage == Stage.READY) Stage.EXPIRED else Stage.UNAVAILABLE) }
    private val stalled = Runnable { finishRequest(byteArrayOf()) }

    private fun deliver(block: () -> Unit) {
        if (Looper.myLooper() == main.looper) block() else main.post(block)
    }

    fun restore() {
        val read = Any().also { restoreToken = it }
        execute {
            val saved = readStorage()
            deliver {
                if (restoreToken === read) {
                    replica = saved
                    loaded = true
                    if (stage == Stage.IDLE) changed()
                }
            }
        }
    }

    fun restoreIfUnloaded() {
        if (!loaded) restore()
    }

    fun cancelRestore() {
        restoreToken = Any()
    }

    private fun readStorage() = try {
        storage.restore()
    } catch (_: Exception) {
        WalletReplicaState(unreadable = true)
    }

    // Rendering fixtures must not be saved by or confused with the authenticated receive path.
    fun acceptTestSnapshot(bytes: ByteArray): Boolean {
        cancelRestore()
        loaded = true
        return inbox.accept(bytes)
    }

    private fun display(next: Stage, limit: Long) {
        main.removeCallbacks(timeout)
        stage = next
        until = now() + limit
        main.postDelayed(timeout, limit)
        changed()
    }

    private fun active(attempt: Any, expected: Stage): Boolean =
        token === attempt && stage == expected && visible() && now() < until

    fun discover() {
        if (!visible()) return
        close()
        val attempt = token
        display(Stage.LOOKING, QUERY_MS)
        link.nearby { found ->
            if (!active(attempt, Stage.LOOKING)) return@nearby
            if (found == null || found.id.isBlank()) {
                fail(Stage.UNAVAILABLE)
            } else {
                phone = found
                display(Stage.CONFIRM, WINDOW_MS)
            }
        }
    }

    fun confirm() {
        val attempt = token
        if (!active(attempt, Stage.CONFIRM)) return
        val selected = phone ?: return
        display(Stage.CONNECTING, QUERY_MS)
        link.nearby { found ->
            if (!active(attempt, Stage.CONNECTING)) return@nearby
            if (found?.id != selected.id) {
                fail(Stage.UNAVAILABLE)
                return@nearby
            }
            try {
                val remove = link.subscribe(selected.id, { from, path, data, respond ->
                    request(attempt, from, path, data, respond)
                }) { ok ->
                    if (active(attempt, Stage.CONNECTING)) {
                        if (ok) display(Stage.READY, WINDOW_MS) else fail(Stage.UNAVAILABLE)
                    }
                }
                if (attempt === token) unsubscribe = remove else remove()
            } catch (_: Exception) {
                if (attempt === token) fail(Stage.UNAVAILABLE)
            }
        }
    }

    private fun request(
        attempt: Any, from: String, path: String, data: ByteArray, respond: (ByteArray) -> Unit,
    ) {
        if (!active(attempt, Stage.READY) || from != phone?.id ||
            !allowed(path, data.size) || pending != null
        ) {
            respond(byteArrayOf())
            return
        }
        val request = Request(respond)
        pending = request
        main.postDelayed(stalled, QUERY_MS)
        // A node's proximity may change between discovery, reading the revision and sending.
        link.nearby { found ->
            if (pending !== request || attempt !== token) return@nearby
            if (!active(attempt, Stage.READY) || found?.id != from) {
                finishRequest(byteArrayOf())
                fail(Stage.UNAVAILABLE)
                return@nearby
            }
            if (path == STATE) {
                requested = null
                execute {
                    val saved = readStorage()
                    deliver {
                        if (pending === request && active(attempt, Stage.READY)) {
                            requested = saved
                            finishRequest(receipt(saved.revisionFor(from)))
                        }
                    }
                }
                return@nearby
            }
            val heard = requested
            if (heard == null) {
                finishRequest(byteArrayOf())
                return@nearby
            }
            // PlayPhoneLink wipes its own copy on reply. The worker owns this one, even if
            // the user cancels while storage is busy, and clears it in all cases.
            val payload = data.copyOf()
            val deadline = until
            execute {
                val saved = try {
                    if (now() < deadline && request.beginWrite()) storage.replace(from, heard, payload) else null
                } catch (_: Exception) {
                    null
                } finally {
                    payload.fill(0)
                }
                deliver {
                    if (pending === request && active(attempt, Stage.READY)) {
                        if (saved == null) {
                            finishRequest(byteArrayOf())
                        } else {
                            cancelRestore()
                            replica = saved
                            loaded = true
                            // Never acknowledge an uncommitted replacement or imply delivery when
                            // the user has already left this foreground authorization.
                            finishRequest(receipt(saved.inbox.currentRevision()))
                            close()
                            changed()
                            received(saved.inbox.rows().size)
                        }
                    } else if (saved != null && stage == Stage.IDLE) {
                        // A commit already started before the window closed. Refresh the local
                        // display if still present, without reopening a gate or sending anything.
                        cancelRestore()
                        replica = saved
                        changed()
                    }
                }
            }
        }
    }

    private fun receipt(revision: Long) = ByteBuffer.allocate(8).putLong(revision).array()

    private fun finishRequest(bytes: ByteArray) {
        val response = pending
        pending = null
        main.removeCallbacks(stalled)
        response?.let { it.cancelWrite(); it.respond(bytes) }
    }

    private fun fail(reason: Stage) {
        close()
        if (visible()) {
            stage = reason
            changed()
        }
    }

    fun close() {
        token = Any()
        stage = Stage.IDLE
        until = 0
        phone = null
        requested = null
        main.removeCallbacks(timeout)
        finishRequest(byteArrayOf())
        unsubscribe?.invoke()
        unsubscribe = null
    }
}

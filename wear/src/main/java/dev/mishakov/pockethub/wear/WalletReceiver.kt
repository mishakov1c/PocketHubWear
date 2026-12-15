package dev.mishakov.pockethub.wear

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.nio.ByteBuffer

/** A single foreground authorization lets a specific phone replace the complete list once. */
internal class WalletReceiver(
    private val link: PhoneLink,
    private val visible: () -> Boolean,
    private val changed: () -> Unit,
    private val received: (Int) -> Unit,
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
    var inbox = FavoritesInbox()
        private set
    private var owner: String? = null
    private val main = Handler(Looper.getMainLooper())
    private var token = Any()
    private var until = 0L
    private var unsubscribe: (() -> Unit)? = null
    private var pending: ((ByteArray) -> Unit)? = null
    private var requested: Long? = null
    private val timeout = Runnable { fail(if (stage == Stage.READY) Stage.EXPIRED else Stage.UNAVAILABLE) }
    private val stalled = Runnable { finishRequest(byteArrayOf()) }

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
        pending = respond
        main.postDelayed(stalled, QUERY_MS)
        // A node's proximity may change between discovery, reading the revision and sending.
        link.nearby { found ->
            if (pending !== respond || attempt !== token) return@nearby
            if (!active(attempt, Stage.READY) || found?.id != from) {
                finishRequest(byteArrayOf())
                fail(Stage.UNAVAILABLE)
                return@nearby
            }
            val samePhone = owner == from
            val revision = if (samePhone) inbox.currentRevision() else 0L
            if (path == STATE) {
                requested = revision
                finishRequest(receipt(revision))
                return@nearby
            }
            val candidate = if (samePhone) inbox else FavoritesInbox()
            if (requested != revision || revision == Long.MAX_VALUE ||
                !candidate.accept(data, expectedRevision = revision + 1)
            ) {
                finishRequest(byteArrayOf())
                return@nearby
            }
            // Only a completely valid replacement can switch the bound source or clear the list.
            owner = from
            inbox = candidate
            finishRequest(receipt(candidate.currentRevision()))
            close()
            changed()
            received(candidate.rows().size)
        }
    }

    private fun receipt(revision: Long) = ByteBuffer.allocate(8).putLong(revision).array()

    private fun finishRequest(bytes: ByteArray) {
        val response = pending
        pending = null
        main.removeCallbacks(stalled)
        response?.invoke(bytes)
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

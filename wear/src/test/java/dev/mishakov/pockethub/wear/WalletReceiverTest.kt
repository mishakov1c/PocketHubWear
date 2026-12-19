package dev.mishakov.pockethub.wear

import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.nio.ByteBuffer
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "ru-rRU-sw160dp-w160dp-h160dp-round-watch-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class WalletReceiverTest {
    private class FakeLink : PhoneLink {
        var peer: NearbyPhone? = NearbyPhone("A", "Test phone")
        var waiting = false
        var pending: ((NearbyPhone?) -> Unit)? = null
        var calls = 0
        var unsubscribed = 0
        var registration = true
        var service: WalletRequest? = null
        override fun nearby(done: (NearbyPhone?) -> Unit) {
            calls++
            if (waiting) pending = done else done(peer)
        }
        override fun subscribe(phoneId: String, receive: WalletRequest, ready: (Boolean) -> Unit): () -> Unit {
            assertEquals(peer?.id, phoneId)
            service = receive
            ready(registration)
            return { unsubscribed++ }
        }
    }

    private val link = FakeLink()
    private var active = true
    private var now = 4L
    private var count = -1
    private val storage = TestWalletReplica()
    private val receiver = WalletReceiver(link, { active }, {}, { count = it }, { storage }, { it() }) { now }
    private val state = "/pockethub-wallet/v1/state"
    private val replace = "/pockethub-wallet/v1/replace"
    private val card = """{"id":"00000000-0000-4000-8000-000000000001","name":"Test","format":"QR","payload":" 00🚗 "}"""

    @After fun cleanup() { receiver.close() }

    private fun packet(revision: Long, cards: String = card) =
        """{"schemaVersion":1,"revision":$revision,"cards":[$cards]}""".encodeToByteArray()

    private fun call(path: String, body: ByteArray = byteArrayOf(), from: String = "A"): ByteArray {
        var result: ByteArray? = null
        requireNotNull(link.service).invoke(from, path, body) { result = it }
        return requireNotNull(result)
    }

    private fun arm() {
        receiver.discover()
        assertEquals(WalletReceiver.Stage.CONFIRM, receiver.stage)
        receiver.confirm()
        assertEquals(WalletReceiver.Stage.READY, receiver.stage)
    }

    @Test fun startsClosedAndRechecksSourceBeforeRegistration() {
        assertNull(link.service)
        assertEquals(0, link.calls)
        receiver.confirm()
        assertNull(link.service)
        receiver.discover()
        assertEquals("Test phone", receiver.phoneLabel)
        assertNull(link.service)
        link.peer = NearbyPhone("B", "Test phone")
        receiver.confirm()
        assertEquals(WalletReceiver.Stage.UNAVAILABLE, receiver.stage)
        assertNull(link.service)
        link.peer = null
        receiver.discover()
        assertEquals(WalletReceiver.Stage.UNAVAILABLE, receiver.stage)
    }

    @Test fun oneAcknowledgedReplacementThenAnotherSessionToClear() {
        arm()
        assertArrayEquals(ByteArray(8), call(state))
        assertArrayEquals(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 1), call(replace, packet(1)))
        assertEquals(1, count)
        assertEquals("Test", receiver.inbox.rows().single().title)
        assertEquals(WalletReceiver.Stage.IDLE, receiver.stage)
        assertEquals(1, link.unsubscribed)
        assertTrue(call(state).isEmpty())
        assertTrue(call(replace, packet(2, "")).isEmpty())
        arm()
        assertEquals(1L, ByteBuffer.wrap(call(state)).long)
        assertTrue(call(replace, packet(1, "")).isEmpty())
        assertEquals(1, receiver.inbox.rows().size)
        assertEquals(2L, ByteBuffer.wrap(call(replace, packet(2, ""))).long)
        assertEquals(0, count)
        assertEquals(0, receiver.inbox.rows().size)
        assertEquals(2, link.unsubscribed)
    }

    @Test fun invalidFramesAndUnsolicitedOrWrongNodeUpdatesFailClosed() {
        arm()
        assertTrue(call(replace, packet(1)).isEmpty())
        assertTrue(call(state, from = "B").isEmpty())
        assertTrue(call(state, byteArrayOf(1)).isEmpty())
        assertTrue(call(state + "/").isEmpty())
        assertTrue(call(replace + "?account=3", packet(1)).isEmpty())
        assertEquals(0L, ByteBuffer.wrap(call(state)).long)
        assertTrue(call(replace, from = "B", body = packet(1)).isEmpty())
        assertTrue(call(replace, byteArrayOf()).isEmpty())
        assertTrue(call(replace, ByteArray(65_537)).isEmpty())
        assertTrue(call(replace, packet(Long.MAX_VALUE)).isEmpty())
        assertTrue(call(replace, packet(1, "null")).isEmpty())
        assertTrue(call(replace, packet(1, "$card,$card")).isEmpty())
        assertEquals(0L, receiver.inbox.currentRevision())
        assertEquals(-1, count)
    }

    @Test fun disconnectAfterHandshakeAndExpiredOrHiddenWindowReject() {
        arm()
        assertEquals(8, call(state).size)
        link.peer = null
        assertTrue(call(replace, packet(1)).isEmpty())
        link.peer = NearbyPhone("A", "Test")
        arm()
        assertEquals(8, call(state).size)
        now += WalletReceiver.WINDOW_MS
        assertTrue(call(replace, packet(1)).isEmpty())
        arm()
        active = false
        assertTrue(call(state).isEmpty())
        active = true
        receiver.close()
        assertTrue(call(state).isEmpty())
        assertEquals(-1, count)
    }

    @Test fun cancellingInFlightRequestRejectsLateCompletionAndRetiredListener() {
        arm()
        assertEquals(8, call(state).size)
        link.waiting = true
        val replies = mutableListOf<ByteArray>()
        val old = requireNotNull(link.service)
        old("A", replace, packet(1)) { replies.add(it) }
        assertTrue(replies.isEmpty())
        assertTrue(call(state).isEmpty())
        receiver.close()
        assertTrue(replies.single().isEmpty())
        link.waiting = false
        arm()
        link.pending?.invoke(link.peer)
        assertEquals(1, replies.size)
        old("A", state, byteArrayOf()) { assertTrue(it.isEmpty()) }
        assertEquals(-1, count)
        assertEquals(0L, ByteBuffer.wrap(call(state)).long)
    }

    @Test fun changingPhoneDoesNotInheritOrDestroyPreviousCardsUntilValidReplacement() {
        arm()
        call(state)
        call(replace, packet(1))
        val original = receiver.inbox
        link.peer = NearbyPhone("B", "Test phone")
        arm()
        assertEquals(0L, ByteBuffer.wrap(call(state, from = "B")).long)
        assertTrue(call(replace, packet(2, "null"), "B").isEmpty())
        assertSame(original, receiver.inbox)
        assertEquals(1, receiver.inbox.rows().size)
        assertEquals(1L, ByteBuffer.wrap(call(replace, packet(1, ""), "B")).long)
        assertNotSame(original, receiver.inbox)
        assertEquals(0, receiver.inbox.rows().size)
    }

    @Test fun phoneWithPersistedAttemptCounterRecoversAfterOldWatchLosesItsList() {
        // Released phone semantics: max(prior reserved number, last accepted number) + 1.
        var phone = 1L // First transfer was already acknowledged by the previous process.
        arm()
        val watch = ByteBuffer.wrap(call(state)).long
        assertEquals(0L, watch) // Old beta.2 never saved the list.
        phone = maxOf(phone, watch) + 1
        assertEquals(2L, ByteBuffer.wrap(call(replace, packet(phone))).long)
        assertEquals(1, receiver.inbox.rows().size)

        arm()
        assertEquals(phone, ByteBuffer.wrap(call(state)).long)
        assertTrue(call(replace, packet(2, "")).isEmpty()) // replay
        assertTrue(call(replace, packet(1, "")).isEmpty()) // stale
        repeat(3) { phone++ } // reserves that did not reach the watch
        assertEquals(phone, ByteBuffer.wrap(call(replace, packet(phone, ""))).long)
        assertTrue(receiver.inbox.rows().isEmpty())
        assertEquals(phone, storage.restore().revisionFor("A"))
    }

    @Test fun queuedWriteCannotStartAfterForegroundConsentWasRevoked() {
        val tasks = ArrayDeque<() -> Unit>()
        val delayed = WalletReceiver(link, { active }, {}, {}, { storage }, { tasks.addLast(it) }) { now }
        try {
            delayed.discover()
            delayed.confirm()
            val receipts = mutableListOf<ByteArray>()
            requireNotNull(link.service)("A", state, byteArrayOf()) { receipts.add(it) }
            assertTrue(receipts.isEmpty())
            tasks.removeFirst()()
            assertEquals(0L, ByteBuffer.wrap(receipts.single()).long)
            requireNotNull(link.service)("A", replace, packet(2)) { receipts.add(it) }
            assertEquals(1, receipts.size)
            delayed.close()
            tasks.removeFirst()()
            assertEquals(2, receipts.size)
            assertTrue(receipts.last().isEmpty())
            assertEquals(0L, storage.restore().revisionFor("A"))
        } finally {
            delayed.close()
        }
    }

    @Test fun rejectedWriteCanNeverEmitASuccessReceiptOrReplaceTheList() {
        arm()
        assertEquals(8, call(state).size)
        assertEquals(1L, ByteBuffer.wrap(call(replace, packet(1))).long)
        assertEquals(1, count)
        arm()
        assertEquals(1L, ByteBuffer.wrap(call(state)).long)
        storage.fail = true
        assertTrue(call(replace, packet(2, "")).isEmpty())
        assertEquals("Test", receiver.inbox.rows().single().title)
        assertEquals(1L, storage.restore().revisionFor("A"))
        assertEquals(1, count)
    }

    @Test fun registrationFailureAndTimeoutNeverLeaveAnOpenReceiver() {
        link.registration = false
        receiver.discover()
        receiver.confirm()
        assertEquals(WalletReceiver.Stage.UNAVAILABLE, receiver.stage)
        assertEquals(1, link.unsubscribed)
        assertTrue(call(state).isEmpty())
        link.registration = true
        arm()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(2))
        assertEquals(WalletReceiver.Stage.EXPIRED, receiver.stage)
        assertEquals(2, link.unsubscribed)
        assertTrue(call(state).isEmpty())
    }

    @Test fun walletButtonsConfirmConsentListReplacementCancellationAndPause() {
        enableWatchBack()
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        controller.windowFocusChanged(true)
        val activity = controller.get()
        val screens = WalletScreens(activity, link, { storage }, { it() })
        try {
            screens.open()
            assertEquals(0, link.calls)
            assertTrue(activity.requireViewById<TextView>(R.id.wallet_status).performClick())
            val warning = activity.requireViewById<TextView>(R.id.receive_message).text
            assertTrue(warning.contains("Google") && warning.contains("Test phone"))
            assertNull(link.service)
            assertTrue(activity.requireViewById<Button>(R.id.receive_action).performClick())
            assertTrue(activity.requireViewById<TextView>(R.id.receive_message).keepScreenOn)
            assertTrue((activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0)
            assertEquals(0L, ByteBuffer.wrap(call(state)).long)
            assertEquals(1L, ByteBuffer.wrap(call(replace, packet(1))).long)
            val rows = activity.requireViewById<LinearLayout>(R.id.wallet_rows)
            assertEquals("Test", (rows.getChildAt(0) as Button).text)
            assertNull(activity.findViewById<View>(R.id.receive_action))
            activity.requireViewById<TextView>(R.id.title).performClick()
            activity.requireViewById<Button>(R.id.receive_cancel).performClick()
            assertNotNull(activity.findViewById<View>(R.id.wallet_rows))
            screens.receive()
            activity.requireViewById<Button>(R.id.receive_action).performClick()
            screens.focusLost()
            assertTrue(call(state).isEmpty())
            screens.receive()
            activity.requireViewById<Button>(R.id.receive_action).performClick()
            screens.onPause()
            assertTrue(call(state).isEmpty())
            screens.onResume()
            assertEquals(1, activity.requireViewById<LinearLayout>(R.id.wallet_rows).childCount)
        } finally {
            screens.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test fun actualHomeRoutesToReceiveAndCancelRestoresTheWallet() {
        enableWatchBack()
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        controller.windowFocusChanged(true)
        val activity = controller.get()
        try {
            assertTrue(activity.requireViewById<Button>(R.id.wallet).performClick())
            assertNull(activity.findViewById<View>(R.id.receive_message))
            assertTrue(activity.requireViewById<TextView>(R.id.wallet_status).performClick())
            assertNotNull(activity.findViewById<View>(R.id.receive_message))
            assertTrue(activity.requireViewById<Button>(R.id.receive_cancel).performClick())
            assertNotNull(activity.findViewById<View>(R.id.wallet_status))
            activity.onWindowFocusChanged(false)
            assertTrue(activity.wallet.active)
            controller.pause()
            assertNull(activity.findViewById<View>(R.id.receive_message))
            controller.resume()
            assertNotNull(activity.findViewById<View>(R.id.wallet_status))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun lateDiscoveryOrStalledProximityCheckCanNeverReplaceACard() {
        link.waiting = true
        receiver.discover()
        val delayed = requireNotNull(link.pending)
        receiver.close()
        delayed(link.peer)
        assertEquals(WalletReceiver.Stage.IDLE, receiver.stage)
        assertNull(link.service)
        link.waiting = false
        arm()
        assertEquals(8, call(state).size)
        link.waiting = true
        val replies = mutableListOf<ByteArray>()
        requireNotNull(link.service)("A", replace, packet(1)) { replies.add(it) }
        val late = requireNotNull(link.pending)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(13))
        assertTrue(replies.single().isEmpty())
        late(link.peer)
        assertTrue(replies.single().isEmpty())
        assertEquals(0L, receiver.inbox.currentRevision())
        assertEquals(-1, count)
    }
}

private class TestWalletReplica : WalletReplica {
    private var data = WalletReplicaState()
    var fail = false
    override fun restore() = data
    override fun replace(phoneId: String, heard: WalletReplicaState, snapshot: ByteArray): WalletReplicaState? {
        if (fail || !data.sameRevisionAs(heard)) return null
        val parsed = FavoritesInbox()
        if (!parsed.accept(snapshot) || parsed.currentRevision() <= data.revisionFor(phoneId) ||
            parsed.currentRevision() == Long.MAX_VALUE
        ) return null
        return WalletReplicaState(phoneId, parsed).also { data = it }
    }
}

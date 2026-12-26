package dev.mishakov.pockethub.wear

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Switch
import android.widget.TextView
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 36], qualifiers = "ru-rRU-sw192dp-w192dp-h192dp-round-watch-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class MediaPcTest {
    private val a = "11111111-1111-4111-8111-111111111111"
    private val b = "22222222-2222-4222-8222-222222222222"
    private val instance = "33333333-3333-4333-8333-333333333333"
    private val token = "A".repeat(43)
    // Construct exact wire independently from parser.
    private fun wireState(playing: Boolean = false) = JSONObject().put("pcId", a).put("pcName", "Ноутбук")
        .put("instanceId", instance).put("available", true).put("sessionId", b).put("revision", "9")
        .put("stateToken", token).put("playing", playing).put("title", "Тестовая песня").put("artist", "Исполнитель")
        .put("capabilities", JSONObject().put("playPause", true).put("previous", true).put("next", true)).put("status", "ready")
    private val prefs get() = RuntimeEnvironment.getApplication().getSharedPreferences(MediaPcScreen.FILE, Context.MODE_PRIVATE)
    @Before fun setup() {
        enableWatchBack()
        cleanup()
    }
    @After fun cleanup() {
        prefs.edit().clear().commit()
        RuntimeEnvironment.getApplication().getSharedPreferences(WatchModules.FILE, Context.MODE_PRIVATE).edit().clear().commit()
        TimerKind.entries.forEach { TimerService.timers.reset(it) }
    }
    private class FakeLink(val sample: MediaPcState, var nodes: List<MediaPcPhone> = listOf(MediaPcPhone("phone-a", "Телефон"))) : MediaPcLink {
        val requests = mutableListOf<Pair<String, String>>()
        var commandCallback: ((MediaPcReply?) -> Unit)? = null
        var commandGate: (() -> Boolean)? = null
        var delayState = false
        var phoneLookups = 0
        var stateGate: (() -> Boolean)? = null
        var stateCallback: ((MediaPcReply?) -> Unit)? = null
        var requested: MediaPcRequest? = null
        override fun phones(done: (List<MediaPcPhone>?) -> Unit) { phoneLookups++; done(nodes) }
        override fun request(phone: String, request: MediaPcRequest, active: () -> Boolean, done: (MediaPcReply?) -> Unit) {
            check(active())
            requests += phone to request.operation
            when (request.operation) {
                "list" -> done(MediaPcReply("ok", listOf(MediaPcDevice(sample.pcId, sample.pcName))))
                "state" -> { stateGate = active; if (delayState) stateCallback = done else done(MediaPcReply("ok", state = sample)) }
                "command" -> { requested = request; commandCallback = done; commandGate = active }
            }
        }
    }

    @Test fun requestIsBoundToActualStateAndStrictCorrelatedReply() {
        val r = MediaPcProtocol.request("state", a)
        fun body(value: JSONObject = wireState()) = JSONObject().put("v", 1).put("requestId", r.id)
            .put("status", "ok").put("state", value).toString().encodeToByteArray()
        val response = requireNotNull(MediaPcProtocol.parse(r, body()))
        val sample = requireNotNull(response.state)
        val cmd = MediaPcProtocol.request("command", a, sample, "setPlaying")
        val raw = JSONObject(cmd.bytes.decodeToString()).getJSONObject("command")
        assertTrue(raw.getBoolean("playing"))
        assertEquals(cmd.id, raw.getString("requestId"))
        assertEquals(token, raw.getString("stateToken"))
        assertNull(MediaPcProtocol.parse(r, body(wireState().put("pcId", b))))
        assertNull(MediaPcProtocol.parse(r, body(wireState().put("playing", "false"))))
        assertNull(MediaPcProtocol.parse(r, body(wireState().put("stateToken", "short"))))
        assertNull(MediaPcProtocol.parse(r, body(wireState().put("stateToken", "a".repeat(43)))))
        assertNull(MediaPcProtocol.parse(r, body(wireState().put("revision", "0"))))
        assertNull(MediaPcProtocol.parse(r, body(wireState().put("revision", "9999999999999999999"))))
        assertNull(MediaPcProtocol.parse(r, body(wireState().put("instanceId", "00000000-0000-0000-0000-000000000000"))))
        assertNull(MediaPcProtocol.parse(r, body(wireState().put("status", "busy"))))
        assertNull(MediaPcProtocol.parse(r, body(wireState().put("unexpected", "field"))))
        assertNull(MediaPcProtocol.parse(r, body(wireState().put("title", "x".repeat(129)))))
        assertNull(MediaPcProtocol.parse(r, body().decodeToString().replace("\"v\":1", "\"v\":1,\"v\":1").encodeToByteArray()))
        assertNull(MediaPcProtocol.parse(r, ByteArray(MediaPcProtocol.MAX_REPLY + 1)))
        assertNull(MediaPcProtocol.parse(r, body().decodeToString().replace(r.id, b).encodeToByteArray()))
        assertTrue(runCatching { MediaPcProtocol.request("command", b, sample, "next") }.isFailure)
        val previous = MediaPcProtocol.request("command", a, sample, "previous")
        assertFalse(JSONObject(previous.bytes.decodeToString()).getJSONObject("command").has("playing"))
    }

    @Test fun exactSharedPcFixtureStateCommandAndResponseAgree() {
        val bytes = requireNotNull(javaClass.classLoader?.getResourceAsStream("pw010-wire.json")).use { it.readBytes() }
        // Git blob object digest of the exact PC fixture, not a manually recreated schema.
        val blob = ("blob " + bytes.size + "\u0000").encodeToByteArray() + bytes
        val hash = java.security.MessageDigest.getInstance("SHA-1").digest(blob).joinToString("") { "%02x".format(it) }
        assertEquals("84a8dd0bd59ca630635bf95725e4fdf77c6974fd", hash)
        val fixture = JSONObject(bytes.decodeToString())
        val expected = fixture.getJSONObject("command")
        val pcId = expected.getString("pcId")
        val read = MediaPcProtocol.request("state", pcId)
        fun envelope(request: MediaPcRequest) = JSONObject().put("v", 1).put("requestId", request.id).put("status", "ok")
        val initial = requireNotNull(MediaPcProtocol.parse(read, envelope(read).put("state", fixture.getJSONObject("state"))
            .toString().encodeToByteArray())?.state)
        assertFalse(initial.previous)
        val request = MediaPcProtocol.request("command", pcId, initial, "setPlaying")
        val command = JSONObject(request.bytes.decodeToString()).getJSONObject("command")
        val keys = expected.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            assertEquals(if (key == "requestId") request.id else expected.get(key), command.get(key))
        }
        val response = fixture.getJSONObject("response")
        val confirmed = requireNotNull(MediaPcProtocol.parse(request, envelope(request)
            .put("result", response.getString("result")).put("state", response.getJSONObject("state"))
            .toString().encodeToByteArray()))
        assertEquals("accepted", confirmed.result)
        assertTrue(confirmed.state!!.playing)
        assertEquals("8", confirmed.state.revision)
    }

    private fun WearActivity.click(id: Int) = assertTrue(requireViewById<View>(id).performClick())
    private fun WearActivity.enableMedia() {
        assertFalse(requireViewById<View>(R.id.media_pc).isShown)
        click(R.id.watch_settings)
        click(R.id.modules)
        val media = requireViewById<Switch>(R.id.module_media_pc)
        assertFalse(media.isChecked)
        // Android CompoundButton toggles OnCheckedChangeListener even when
        // performClick() reports false because there is no OnClickListener.
        assertTrue(media.isEnabled && media.isShown)
        media.performClick()
        assertTrue(media.isChecked)
        assertEquals(15, getSharedPreferences(WatchModules.FILE, Context.MODE_PRIVATE).getInt(WatchModules.KEY, 0))
        watchBack()
        watchBack()
        assertTrue(requireViewById<View>(R.id.media_pc).isShown)
    }

    @Test fun moduleEntryNoOptimisticMutationAndLateCallbackAfterLeavingIgnored() {
        val activity = Robolectric.buildActivity(WearActivity::class.java).setup()
        val fake = FakeLink(MediaPcState(a, "Ноутбук", instance, true, b, "9", token, false,
            "Тестовая песня", "Исполнитель", "", true, true, true, "ready"))
        with(activity.get()) {
            mediaPc = MediaPcScreen(this, fake, now = { 1000 }, interactive = { true })
            enableMedia()
            click(R.id.media_pc)
            assertEquals("Ноутбук", requireViewById<TextView>(R.id.media_pc_name).text.toString())
            assertEquals("Тестовая песня", requireViewById<TextView>(R.id.media_pc_title).text.toString())
            assertTrue(requireViewById<View>(R.id.media_pc_play).isEnabled)
            click(R.id.media_pc_play)
            assertFalse(requireViewById<View>(R.id.media_pc_play).isEnabled)
            assertEquals(getString(R.string.media_pc_play), requireViewById<View>(R.id.media_pc_play).contentDescription)
            fake.commandCallback?.invoke(MediaPcReply("ok", state = fake.sample.copy(playing = true), result = "accepted"))
            assertEquals(getString(R.string.media_pc_pause), requireViewById<View>(R.id.media_pc_play).contentDescription)
            click(R.id.media_pc_next)
            val requests = fake.requests.size
            watchBack()
            assertFalse(requireNotNull(fake.commandGate).invoke())
            fake.commandCallback?.invoke(MediaPcReply("ok", state = fake.sample, result = "accepted"))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))
            assertEquals(requests, fake.requests.size)
            assertFalse(mediaPc.active)
            assertTrue(requireViewById<View>(R.id.media_pc).isShown)
        }
        activity.pause().stop().destroy()
    }

    @Test fun expiredTapRefreshesLeaseFromRequestStartAndExecutesExactlyOneIntent() {
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        val fake = FakeLink(MediaPcState(a, "Ноутбук", instance, true, b, "9", token, false,
            "Тест", "", "", true, true, true, "ready")).apply { delayState = true }
        var clock = 1000L
        with(controller.get()) {
            mediaPc = MediaPcScreen(this, fake, now = { clock }, interactive = { true })
            enableMedia()
            click(R.id.media_pc)
            clock = 3900 // 2.9 seconds spent in the relay.
            requireNotNull(fake.stateCallback).invoke(MediaPcReply("ok", state = fake.sample))
            assertTrue(requireViewById<View>(R.id.media_pc_next).isEnabled)
            clock = 6200 // lease older than 5s from request, but not from response.
            click(R.id.media_pc_next)
            assertEquals(0, fake.requests.count { it.second == "command" })
            assertEquals(2, fake.requests.count { it.second == "state" })
            // Same state, but a newly minted token. No second user tap is required.
            val fresh = fake.sample.copy(stateToken = "B".repeat(42) + "A")
            clock = 7100
            val callback = requireNotNull(fake.stateCallback)
            callback(MediaPcReply("ok", state = fresh))
            assertEquals(1, fake.requests.count { it.second == "command" })
            assertEquals(fresh.stateToken, JSONObject(fake.requested!!.bytes.decodeToString()).getJSONObject("command").getString("stateToken"))
            callback(MediaPcReply("ok", state = fresh)) // stale duplicate reply cannot replay
            requireViewById<View>(R.id.media_pc_next).performClick()
            assertEquals(1, fake.requests.count { it.second == "command" })
        }
        controller.pause().stop().destroy()
    }

    private fun readyState() = MediaPcState(a, "Ноутбук", instance, true, b, "9", token, false,
        "Тест", "Исполнитель", "", true, true, true, "ready")

    @Test fun silentPollKeepsControlsAndTextStableAndCoalescesOneTap() {
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        val fake = FakeLink(readyState())
        with(controller.get()) {
            mediaPc = MediaPcScreen(this, fake, now = SystemClock::elapsedRealtime, interactive = { true })
            enableMedia()
            click(R.id.media_pc)
            val status = requireViewById<TextView>(R.id.media_pc_status)
            val title = requireViewById<TextView>(R.id.media_pc_title)
            val artist = requireViewById<TextView>(R.id.media_pc_artist)
            val stableStatus = status.text.toString()
            var redraws = 0
            val watcher = object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { redraws++ }
                override fun afterTextChanged(s: Editable?) = Unit
            }
            listOf(status, title, artist).forEach { it.addTextChangedListener(watcher) }
            fake.delayState = true
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
            assertEquals(2, fake.requests.count { it.second == "state" })
            assertTrue(requireViewById<View>(R.id.media_pc_play).isEnabled)
            assertTrue(requireViewById<View>(R.id.media_pc_previous).isEnabled)
            assertTrue(requireViewById<View>(R.id.media_pc_next).isEnabled)
            assertEquals(stableStatus, status.text.toString())
            assertEquals(0, redraws)
            requireNotNull(fake.stateCallback)(MediaPcReply("ok", state = fake.sample))
            assertEquals(0, redraws) // routine unchanged response must not rewrite text
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
            assertEquals(3, fake.requests.count { it.second == "state" })
            click(R.id.media_pc_next)
            requireViewById<View>(R.id.media_pc_next).performClick()
            requireViewById<View>(R.id.media_pc_previous).performClick()
            assertEquals(3, fake.requests.count { it.second == "state" })
            assertEquals(0, fake.requests.count { it.second == "command" })
            requireNotNull(fake.stateCallback)(MediaPcReply("ok", state = fake.sample))
            assertEquals(1, fake.requests.count { it.second == "command" })
            assertEquals("next", JSONObject(fake.requested!!.bytes.decodeToString()).getJSONObject("command").getString("action"))
        }
        controller.pause().stop().destroy()
    }

    @Test fun pendingIntentCannotCrossRevisionCapabilitySessionPcOrPlayingChange() {
        val original = readyState()
        val changed = listOf(original.copy(revision = "10"), original.copy(next = false),
            original.copy(sessionId = a), original.copy(instanceId = b), original.copy(pcId = b),
            original.copy(playing = true))
        for (value in changed) {
            val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
            val fake = FakeLink(original)
            var clock = 1000L
            with(controller.get()) {
                mediaPc = MediaPcScreen(this, fake, now = { clock }, interactive = { true })
                enableMedia()
                click(R.id.media_pc)
                fake.delayState = true
                clock = 4000
                click(R.id.media_pc_next)
                assertEquals(2, fake.requests.count { it.second == "state" })
                requireNotNull(fake.stateCallback)(MediaPcReply("ok", state = value))
                assertEquals("must not send command on changed state: $value", 0,
                    fake.requests.count { it.second == "command" })
                watchBack()
            }
            controller.pause().stop().destroy()
            cleanup()
        }
    }

    @Test fun sleepWakeAndCloseCancelPendingIntentWithoutDiscoveryOrReplay() {
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        val fake = FakeLink(readyState())
        var awake = true
        var clock = 1000L
        with(controller.get()) {
            mediaPc = MediaPcScreen(this, fake, now = { clock }, interactive = { awake })
            enableMedia()
            click(R.id.media_pc)
            val initialLookups = fake.phoneLookups
            val initialLists = fake.requests.count { it.second == "list" }
            fake.delayState = true
            clock = 4000
            click(R.id.media_pc_next)
            val oldReply = requireNotNull(fake.stateCallback)
            val oldGate = requireNotNull(fake.stateGate)
            val beforeSleep = fake.requests.size
            awake = false
            mediaPc.powerChanged()
            assertFalse(oldGate())
            oldReply(MediaPcReply("ok", state = fake.sample))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
            assertEquals(beforeSleep, fake.requests.size)
            assertEquals(0, fake.requests.count { it.second == "command" })
            awake = true
            mediaPc.powerChanged()
            assertEquals(beforeSleep + 1, fake.requests.size)
            assertEquals("state", fake.requests.last().second)
            assertEquals(initialLookups, fake.phoneLookups)
            assertEquals(initialLists, fake.requests.count { it.second == "list" })
            requireNotNull(fake.stateCallback)(MediaPcReply("ok", state = fake.sample))
            assertEquals(0, fake.requests.count { it.second == "command" })
            clock = 7000
            click(R.id.media_pc_next)
            val beforeClose = fake.requests.size
            val closeReply = requireNotNull(fake.stateCallback)
            val closeGate = requireNotNull(fake.stateGate)
            watchBack()
            assertFalse(closeGate())
            closeReply(MediaPcReply("ok", state = fake.sample))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
            assertEquals(beforeClose, fake.requests.size)
            assertEquals(0, fake.requests.count { it.second == "command" })
        }
        controller.pause().stop().destroy()
    }

    @Test fun expiredIntentTimeoutIgnoresLateRefreshAndNeverRetriesMutation() {
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        val fake = FakeLink(readyState())
        with(controller.get()) {
            mediaPc = MediaPcScreen(this, fake, now = SystemClock::elapsedRealtime, interactive = { true })
            enableMedia()
            click(R.id.media_pc)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2200))
            fake.delayState = true
            click(R.id.media_pc_next)
            assertEquals(2, fake.requests.count { it.second == "state" })
            val delayed = requireNotNull(fake.stateCallback)
            val oldGate = requireNotNull(fake.stateGate)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(3100))
            assertFalse(oldGate())
            delayed(MediaPcReply("ok", state = fake.sample))
            assertEquals(0, fake.requests.count { it.second == "command" })
        }
        controller.pause().stop().destroy()
    }

    @Test fun oneMinuteQuietPollCountUsesThirteenReadsInsteadOfTwentySix() {
        fun count(interval: Long): Int {
            val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
            val fake = FakeLink(readyState())
            with(controller.get()) {
                mediaPc = MediaPcScreen(this, fake, now = SystemClock::elapsedRealtime,
                    interactive = { true }, pollIntervalMs = interval)
                enableMedia()
                click(R.id.media_pc)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(60))
                assertEquals(0, fake.requests.count { it.second == "command" })
                watchBack()
            }
            controller.pause().stop().destroy()
            cleanup()
            return fake.requests.count { it.second == "state" }
        }
        assertEquals(26, count(2400))
        assertEquals(13, count(5000))
    }

    @Test fun offlineReadStopsPollingAndExplicitRetryRestarts() {
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        val fake = FakeLink(readyState())
        with(controller.get()) {
            mediaPc = MediaPcScreen(this, fake, now = SystemClock::elapsedRealtime, interactive = { true })
            enableMedia()
            click(R.id.media_pc)
            fake.delayState = true
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
            requireNotNull(fake.stateCallback)(MediaPcReply("offline"))
            assertFalse(requireViewById<View>(R.id.media_pc_next).isEnabled)
            assertEquals(getString(R.string.media_pc_offline), requireViewById<TextView>(R.id.media_pc_status).text)
            val count = fake.requests.size
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
            assertEquals(count, fake.requests.size)
            fake.delayState = false
            click(R.id.media_pc_retry)
            assertTrue(requireViewById<View>(R.id.media_pc_next).isEnabled)
        }
        controller.pause().stop().destroy()
    }

    @Test fun lostFocusCancelsReadThenExactlyOneStateOnReturn() {
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        val fake = FakeLink(readyState())
        with(controller.get()) {
            mediaPc = MediaPcScreen(this, fake, now = SystemClock::elapsedRealtime, interactive = { true })
            enableMedia()
            click(R.id.media_pc)
            val count = fake.requests.size
            controller.windowFocusChanged(false)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
            assertEquals(count, fake.requests.size)
            controller.windowFocusChanged(true)
            controller.windowFocusChanged(true)
            assertEquals(count + 1, fake.requests.size)
            assertEquals("state", fake.requests.last().second)
        }
        controller.pause().stop().destroy()
    }

    @Test fun unknownOutcomeNeverResendsAndMissingSelectedPhoneNeverSwitches() {
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        val fake = FakeLink(MediaPcState(a, "Ноутбук", instance, true, b, "9", token, false,
            "Тест", "", "", true, true, true, "ready"))
        with(controller.get()) {
            mediaPc = MediaPcScreen(this, fake, now = { 1000 }, interactive = { true })
            enableMedia()
            click(R.id.media_pc)
            click(R.id.media_pc_next)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
            assertEquals(1, fake.requests.count { it.second == "command" })
            assertEquals(getString(R.string.media_pc_unknown), requireViewById<TextView>(R.id.media_pc_status).text)
            assertFalse(requireViewById<View>(R.id.media_pc_next).isEnabled)
            fake.commandCallback?.invoke(MediaPcReply("ok", state = fake.sample, result = "accepted"))
            assertFalse(requireViewById<View>(R.id.media_pc_next).isEnabled)
            fake.nodes = listOf(MediaPcPhone("phone-b", "Другой телефон"))
            click(R.id.media_pc_retry)
            assertEquals("phone-a", prefs.getString(MediaPcScreen.PHONE, null))
            assertFalse(fake.requests.any { it.first == "phone-b" })
        }
        controller.pause().stop().destroy()
    }
}

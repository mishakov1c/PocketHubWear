package dev.mishakov.pockethub.wear

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

/** Foreground-only read polling; one bounded, explicit tap may await fresh state, never a queued command. */
internal class MediaPcScreen(
    private val activity: WearActivity,
    private val link: MediaPcLink = PlayMediaPcLink(activity),
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val interactive: () -> Boolean = {
        activity.getSystemService(PowerManager::class.java).isInteractive &&
            activity.display?.state == Display.STATE_ON
    },
    private val pollIntervalMs: Long = POLL_MS
) {
    companion object {
        const val FILE = "media_pc_selection"
        const val PHONE = "phone_node"
        const val PC = "pc_id"
        private const val PC_NAME = "pc_name"
        private const val POLL_MS = 5_000L
        private const val RPC_TIMEOUT = 3_000L
        // A direct command gets the whole existing RPC budget before our conservative lease age.
        private const val DIRECT_TOKEN_AGE_MS = MediaPcProtocol.TOKEN_AGE_MS - RPC_TIMEOUT
    }
    private val prefs by lazy { activity.getSharedPreferences(FILE, Context.MODE_PRIVATE) }
    private val main = Handler(Looper.getMainLooper())
    private enum class Work { DISCOVER, LIST, STATE, COMMAND }
    private data class PendingTap(
        val phone: String, val pc: String, val instance: String, val session: String,
        val revision: String, val playing: Boolean, val title: String, val artist: String,
        val action: String, val at: Long
    )
    private data class ControlUi(val enabled: Boolean, val label: Int, val drawable: Int)
    private data class DetailsUi(
        val name: String, val message: Int, val title: String, val artist: String,
        val previous: ControlUi, val play: ControlUi, val next: ControlUi,
        val retryVisible: Boolean, val retryEnabled: Boolean, val devicesEnabled: Boolean
    )
    private var generation = 0L
    private var work: Work? = null
    private val pending get() = work != null
    private var tap: PendingTap? = null
    private var rendered: DetailsUi? = null
    private var foreground = false
    private var screenAwake = false
    private var screenOffSignal = false
    private var displayManager: DisplayManager? = null
    private var screenReceiverRegistered = false
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) {
            if (activity.display?.displayId == displayId) powerChanged()
        }
        override fun onDisplayChanged(displayId: Int) {
            if (activity.display?.displayId == displayId) powerChanged()
        }
    }
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOffSignal = true
                    powerChanged()
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenOffSignal = false
                    powerChanged()
                }
            }
        }
    }
    private var choosing = false
    private var devices = emptyList<MediaPcDevice>()
    private var phones = emptyList<MediaPcPhone>()
    private var sample: MediaPcState? = null
    private var sampledAt = 0L
    private var requestStartedAt = 0L
    private var message = R.string.media_pc_connecting
    private var timeout: Runnable? = null
    private val poll = Runnable {
        if (usable() && !choosing) refresh()
        else powerChanged()
    }
    var active = false
        private set
    private var phone: String?
        get() = prefs.getString(PHONE, null)
        set(value) { prefs.edit().putString(PHONE, value).apply() }
    private var pc: String?
        get() = prefs.getString(PC, null)
        set(value) { prefs.edit().putString(PC, value).apply() }

    private var pcName: String?
        get() = prefs.getString(PC_NAME, null)
        set(value) { prefs.edit().putString(PC_NAME, value).apply() }

    private fun usable() = active && foreground && screenAwake && !screenOffSignal && interactive()
    private fun current(attempt: Long) = attempt == generation && usable()
    private fun invalidate() {
        generation++
        work = null
        tap = null
        timeout?.let(main::removeCallbacks)
        timeout = null
        main.removeCallbacks(poll)
        sample = null
        sampledAt = 0
        requestStartedAt = 0
    }

    fun open() {
        close()
        active = true
        foreground = true // Called only by a user tap on this foreground activity.
        screenOffSignal = false
        screenAwake = interactive()
        choosing = false
        rendered = null
        message = R.string.media_pc_connecting
        activity.setContentView(R.layout.media_pc)
        val width = (activity.resources.configuration.screenWidthDp * activity.resources.displayMetrics.density * .75f).toInt()
        for (id in listOf(R.id.media_pc_name, R.id.media_pc_status, R.id.media_pc_title, R.id.media_pc_artist,
            R.id.media_pc_retry, R.id.media_pc_devices)) {
            val view = activity.requireViewById<View>(id)
            view.layoutParams = view.layoutParams.apply { this.width = width }
        }
        activity.requireViewById<ImageButton>(R.id.media_pc_previous).setOnClickListener { command("previous") }
        activity.requireViewById<ImageButton>(R.id.media_pc_play).setOnClickListener { command("setPlaying") }
        activity.requireViewById<ImageButton>(R.id.media_pc_next).setOnClickListener { command("next") }
        activity.requireViewById<Button>(R.id.media_pc_retry).setOnClickListener { discover() }
        activity.requireViewById<Button>(R.id.media_pc_devices).setOnClickListener { showChooser() }
        observeDisplay()
        paint()
        if (screenAwake) discover()
    }

    private fun observeDisplay() {
        runCatching {
            activity.getSystemService(DisplayManager::class.java)?.let {
                it.registerDisplayListener(displayListener, main)
                displayManager = it
            }
        }
        runCatching {
            ContextCompat.registerReceiver(activity, screenReceiver,
                IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_SCREEN_ON) },
                ContextCompat.RECEIVER_NOT_EXPORTED)
            screenReceiverRegistered = true
        }
    }

    private fun stopObservingDisplay() {
        displayManager?.let { runCatching { it.unregisterDisplayListener(displayListener) } }
        displayManager = null
        if (screenReceiverRegistered) runCatching { activity.unregisterReceiver(screenReceiver) }
        screenReceiverRegistered = false
    }

    fun close() {
        invalidate()
        active = false
        foreground = false
        screenAwake = false
        screenOffSignal = false
        stopObservingDisplay()
        rendered = null
        choosing = false
        devices = emptyList()
        phones = emptyList()
    }

    fun back(): Boolean {
        if (!active || !choosing) return false
        choosing = false
        invalidate()
        paint()
        discover()
        return true
    }

    private fun suspendForDisplay() {
        screenAwake = false
        invalidate()
        devices = emptyList()
        phones = emptyList()
        message = R.string.media_pc_offline
        // If the display is actually sleeping, leave its last pixels alone.
        if (interactive() && !screenOffSignal) paint()
    }

    fun suspendScreen() {
        if (!active) return
        foreground = false
        suspendForDisplay()
    }

    fun resumeScreen() {
        if (!active) return
        foreground = true
        // Focus/lifecycle can also confirm a genuine interactive wake if a broadcast was missed.
        if (interactive()) screenOffSignal = false
        powerChanged()
    }

    /** Screen broadcasts + display state changes catch same-Activity AOD/wrist-down transitions.
     *  Multiple wake/focus callbacks collapse into one selected-peer state GET.
     */
    internal fun powerChanged() {
        if (!active || !foreground) return
        val awake = !screenOffSignal && interactive()
        if (!awake) {
            if (screenAwake) suspendForDisplay()
            return
        }
        if (screenAwake) return
        screenAwake = true
        if (!choosing && phone != null && pc != null) {
            message = R.string.media_pc_connecting
            refresh()
        } else discover()
    }

    private fun begin(kind: Work, onTimeout: () -> Unit): Long {
        val attempt = ++generation
        work = kind
        requestStartedAt = now()
        timeout?.let(main::removeCallbacks)
        timeout = Runnable {
            if (current(attempt) && pending) {
                invalidate()
                onTimeout()
            } else if (attempt == generation) powerChanged()
        }
        main.postDelayed(timeout!!, RPC_TIMEOUT)
        paint()
        return attempt
    }

    private fun end(attempt: Long): Boolean {
        if (!current(attempt) || !pending) return false
        work = null
        timeout?.let(main::removeCallbacks)
        timeout = null
        return true
    }

    private fun fail(reason: Int) {
        invalidate()
        message = reason
        paint()
    }

    private fun discover() {
        if (!usable()) return
        invalidate()
        phones = emptyList()
        devices = emptyList()
        message = R.string.media_pc_connecting
        val attempt = begin(Work.DISCOVER) { fail(R.string.media_pc_offline) }
        link.phones { found ->
            if (!end(attempt)) return@phones
            phones = found.orEmpty()
            if (phone == null && phones.size == 1) phone = phones.single().id
            val selected = phones.firstOrNull { it.id == phone }
            if (selected == null) {
                // Never silently replace a previously chosen phone. Multiple phones require a choice.
                if (phones.isNotEmpty()) choosing = true
                message = if (phones.isEmpty()) R.string.media_pc_phone_missing else R.string.media_pc_choose_phone
                paint()
            } else listPcs()
        }
    }

    private fun listPcs() {
        val selected = phone ?: return
        if (!usable()) return
        val request = MediaPcProtocol.request("list")
        val attempt = begin(Work.LIST) { fail(R.string.media_pc_offline) }
        link.request(selected, request, { current(attempt) && pending }) { reply ->
            if (!end(attempt)) return@request
            if (reply?.status != "ok") {
                fail(relayMessage(reply?.status))
                return@request
            }
            devices = reply.pcs
            if (pc == null && devices.size == 1) {
                pc = devices.single().id
                pcName = devices.single().name
            }
            devices.firstOrNull { it.id == pc }?.let { pcName = it.name }
            if (devices.none { it.id == pc }) {
                choosing = devices.isNotEmpty()
                message = if (devices.isEmpty()) R.string.media_pc_no_pc else R.string.media_pc_choose_pc
                paint()
            } else if (choosing) {
                message = R.string.media_pc_choose_pc
                paint()
            } else refresh()
        }
    }

    private fun showChooser() {
        if (!usable()) return
        choosing = true
        discover()
    }

    private fun selectPhone(item: MediaPcPhone) {
        if (!usable() || pending || phones.none { it.id == item.id }) return
        if (phone != item.id) {
            phone = item.id
            pc = null
            pcName = null
        }
        invalidate()
        devices = emptyList()
        message = R.string.media_pc_choose_pc
        listPcs()
    }

    private fun selectPc(item: MediaPcDevice) {
        if (!usable() || pending || devices.none { it.id == item.id }) return
        pc = item.id
        pcName = item.name
        choosing = false
        invalidate()
        message = R.string.media_pc_connecting
        refresh()
    }

    private fun schedulePoll() {
        main.removeCallbacks(poll)
        if (usable() && !choosing && !pending && tap == null &&
            sample?.status in setOf("ready", "noSession")) {
            main.postDelayed(poll, pollIntervalMs)
        }
    }

    private fun refresh() {
        val selectedPc = pc ?: return
        val selectedPhone = phone ?: return
        if (!usable() || pending || choosing) return
        main.removeCallbacks(poll)
        // A read of an unchanged track is silent: retain controls, text and icons.
        val request = MediaPcProtocol.request("state", selectedPc)
        val attempt = begin(Work.STATE) { fail(R.string.media_pc_offline) }
        link.request(selectedPhone, request, { current(attempt) && pending }) { reply ->
            if (!end(attempt)) return@request
            if (!acceptState(reply)) return@request
            val waiting = tap
            if (waiting != null) {
                val fresh = sample
                if (fresh != null && matchesTap(waiting, fresh) &&
                    now() - sampledAt in 0L until MediaPcProtocol.TOKEN_AGE_MS &&
                    now() - waiting.at in 0L until RPC_TIMEOUT) {
                    sendCommand(waiting, fresh)
                    return@request
                }
                tap = null
                message = R.string.media_pc_changed
            }
            paint()
            schedulePoll()
        }
    }

    private fun supports(state: MediaPcState, action: String) =
        state.ready && when (action) {
            "previous" -> state.previous
            "next" -> state.next
            "setPlaying" -> state.playPause
            else -> false
        }

    private fun matchesTap(wanted: PendingTap, state: MediaPcState): Boolean =
        usable() && !choosing && phone == wanted.phone && pc == wanted.pc &&
            state.pcId == wanted.pc && state.instanceId == wanted.instance &&
            state.sessionId == wanted.session && state.revision == wanted.revision &&
            state.playing == wanted.playing && state.title == wanted.title && state.artist == wanted.artist &&
            supports(state, wanted.action)

    private fun command(action: String) {
        val selectedPhone = phone ?: return
        val state = sample ?: return
        if (!usable() || choosing || tap != null || (pending && work != Work.STATE) ||
            state.pcId != pc || !supports(state, action)) return
        val wanted = PendingTap(selectedPhone, state.pcId, state.instanceId, state.sessionId,
            state.revision, state.playing, state.title, state.artist, action, now())
        tap = wanted
        main.removeCallbacks(poll)
        message = R.string.media_pc_waiting
        if (!pending && now() - sampledAt in 0L until DIRECT_TOKEN_AGE_MS) {
            sendCommand(wanted, state)
        } else {
            // An explicit tap can await exactly one read. Revalidate the original target
            // and absolute playback intent; never dispatch a stale tap to a different track.
            paint()
            if (!pending) refresh()
        }
    }

    private fun sendCommand(wanted: PendingTap, state: MediaPcState) {
        if (tap !== wanted || pending || !matchesTap(wanted, state) ||
            now() - wanted.at !in 0L until RPC_TIMEOUT ||
            now() - sampledAt !in 0L until MediaPcProtocol.TOKEN_AGE_MS) {
            tap = null
            message = R.string.media_pc_changed
            paint()
            schedulePoll()
            return
        }
        val rpc = runCatching {
            // Same playing state as the tapped snapshot means setPlaying encodes the same absolute intent.
            MediaPcProtocol.request("command", state.pcId, state, wanted.action)
        }.getOrNull()
        tap = null // No replay queue remains once dispatch is attempted.
        if (rpc == null) {
            fail(R.string.media_pc_failed)
            return
        }
        main.removeCallbacks(poll)
        message = R.string.media_pc_waiting
        val attempt = begin(Work.COMMAND) { fail(R.string.media_pc_unknown) }
        // Once dispatch is attempted, lifecycle—not token age—guards the reply.
        // PC independently checks the lease at execution, and a late result must
        // not be discarded simply because the token expired after a valid command.
        link.request(wanted.phone, rpc, { current(attempt) && pending }) { reply ->
            if (!end(attempt)) return@request
            if (reply == null || reply.status == "unknown") {
                // May have executed; never retry a mutation.
                fail(R.string.media_pc_unknown)
                return@request
            }
            if (!acceptState(reply)) return@request
            if (reply.result !in setOf("accepted", "already")) {
                message = when (reply.result) {
                    "stale" -> R.string.media_pc_changed
                    "busy" -> R.string.media_pc_busy
                    "denied" -> R.string.media_pc_denied
                    else -> R.string.media_pc_failed
                }
            }
            // The command result already contains a fresh, confirmed snapshot.
            paint()
            schedulePoll()
        }
    }

    private fun relayMessage(status: String?) = when (status) {
        "disabled" -> R.string.media_pc_disabled
        "denied" -> R.string.media_pc_denied
        "busy" -> R.string.media_pc_busy
        "unknown" -> R.string.media_pc_unknown
        else -> R.string.media_pc_offline
    }

    private fun acceptState(reply: MediaPcReply?): Boolean {
        val incoming = reply?.state
        if (reply?.status != "ok" || incoming == null || incoming.pcId != pc) {
            fail(relayMessage(reply?.status))
            return false
        }
        sample = incoming
        if (pcName != incoming.pcName) pcName = incoming.pcName
        sampledAt = requestStartedAt
        message = when (incoming.status) {
            "ready" -> if (incoming.playing) R.string.media_pc_playing else R.string.media_pc_paused
            "noSession" -> R.string.media_pc_no_session
            "disabled" -> R.string.media_pc_disabled
            "busy" -> R.string.media_pc_busy
            else -> R.string.media_pc_offline
        }
        return true
    }

    private fun paint() {
        if (!active || activity.findViewById<View>(R.id.media_pc_details) == null) return
        val details = activity.requireViewById<View>(R.id.media_pc_details)
        val choices = activity.requireViewById<LinearLayout>(R.id.media_pc_choices)
        if (choosing) {
            rendered = null
            choices.visibility = View.VISIBLE
            details.visibility = View.GONE
            choices.removeAllViews()
            fun label(text: CharSequence) {
                choices.addView(TextView(activity).apply {
                    this.text = text
                    gravity = android.view.Gravity.CENTER
                    setTextColor(activity.getColor(R.color.neutral))
                    textSize = 13f
                })
            }
            fun item(text: String, checked: Boolean, act: () -> Unit) {
                choices.addView(Button(activity, null, 0, R.style.MenuButton).apply {
                    this.text = if (checked) "✓ $text" else text
                    isEnabled = !pending
                    contentDescription = this.text
                    setOnClickListener { act() }
                }, LinearLayout.LayoutParams((activity.resources.configuration.screenWidthDp *
                    activity.resources.displayMetrics.density * .72f).toInt(), (48 * activity.resources.displayMetrics.density).toInt()))
            }
            label(activity.getString(message))
            label(activity.getString(R.string.media_pc_phone))
            phones.forEach { node -> item(node.name.ifEmpty { activity.getString(R.string.media_pc_phone) }, phone == node.id) { selectPhone(node) } }
            label(activity.getString(R.string.media_pc_devices))
            devices.forEach { device -> item(device.name, pc == device.id) { selectPc(device) } }
            item(activity.getString(R.string.media_pc_retry), false) { discover() }
            item(activity.getString(R.string.media_pc_back), false) { back() }
            return
        }
        val state = sample
        val connected = state?.ready == true
        val name = state?.pcName ?: devices.firstOrNull { it.id == pc }?.name ?: pcName
        // A background state read does not invalidate the displayed snapshot; an expired
        // button tap performs a read-only preflight instead of requiring a second tap.
        val busy = tap != null || (pending && (work != Work.STATE || state == null))
        val valid = usable() && !busy && connected
        val ui = DetailsUi(
            name ?: activity.getString(R.string.media_pc),
            message, if (connected) state?.title.orEmpty() else "",
            if (connected) state?.artist.orEmpty() else "",
            ControlUi(valid && state?.previous == true, R.string.media_pc_previous, R.drawable.media_previous),
            ControlUi(valid && state?.playPause == true,
                if (state?.playing == true) R.string.media_pc_pause else R.string.media_pc_play,
                if (state?.playing == true) R.drawable.pause else R.drawable.play),
            ControlUi(valid && state?.next == true, R.string.media_pc_next, R.drawable.media_next),
            !connected && !busy, usable() && !busy, usable() && !busy
        )
        val old = rendered
        if (ui == old) return
        rendered = ui
        if (old == null) {
            choices.visibility = View.GONE
            details.visibility = View.VISIBLE
        }
        if (old?.name != ui.name) activity.requireViewById<TextView>(R.id.media_pc_name).text = ui.name
        if (old?.message != ui.message) activity.requireViewById<TextView>(R.id.media_pc_status).setText(ui.message)
        fun text(id: Int, before: String?, value: String) {
            if (before == value) return
            activity.requireViewById<TextView>(id).apply {
                text = value
                visibility = if (value.isNotEmpty()) View.VISIBLE else View.GONE
            }
        }
        text(R.id.media_pc_title, old?.title, ui.title)
        text(R.id.media_pc_artist, old?.artist, ui.artist)
        fun control(id: Int, before: ControlUi?, value: ControlUi) {
            if (before == value) return
            activity.requireViewById<ImageButton>(id).apply {
                isEnabled = value.enabled
                alpha = if (value.enabled) 1f else .42f
                if (before?.label != value.label) contentDescription = activity.getString(value.label)
                if (before?.drawable != value.drawable) setImageResource(value.drawable)
            }
        }
        control(R.id.media_pc_previous, old?.previous, ui.previous)
        control(R.id.media_pc_play, old?.play, ui.play)
        control(R.id.media_pc_next, old?.next, ui.next)
        activity.requireViewById<Button>(R.id.media_pc_retry).apply {
            if (old?.retryVisible != ui.retryVisible) visibility = if (ui.retryVisible) View.VISIBLE else View.GONE
            if (old?.retryEnabled != ui.retryEnabled) isEnabled = ui.retryEnabled
        }
        if (old?.devicesEnabled != ui.devicesEnabled)
            activity.requireViewById<Button>(R.id.media_pc_devices).isEnabled = ui.devicesEnabled
    }
}

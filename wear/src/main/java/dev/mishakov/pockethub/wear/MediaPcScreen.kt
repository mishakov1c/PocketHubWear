package dev.mishakov.pockethub.wear

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView

/** The watch neither receives PC credentials nor keeps a background session or pending command. */
internal class MediaPcScreen(
    private val activity: WearActivity,
    private val link: MediaPcLink = PlayMediaPcLink(activity),
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val interactive: () -> Boolean = { activity.getSystemService(PowerManager::class.java).isInteractive }
) {
    companion object {
        const val FILE = "media_pc_selection"
        const val PHONE = "phone_node"
        const val PC = "pc_id"
        private const val PC_NAME = "pc_name"
        private const val POLL_MS = 2_400L
        private const val RPC_TIMEOUT = 3_000L
    }
    private val prefs by lazy { activity.getSharedPreferences(FILE, Context.MODE_PRIVATE) }
    private val main = Handler(Looper.getMainLooper())
    private var generation = 0L
    private var pending = false
    private var foreground = false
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
        else if (active && foreground && !interactive()) suspendScreen()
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

    private fun usable() = active && foreground && interactive()
    private fun current(attempt: Long) = attempt == generation && usable()
    private fun invalidate() {
        generation++
        pending = false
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
        choosing = false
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
        paint()
        discover()
    }

    fun close() {
        invalidate()
        active = false
        foreground = false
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

    fun suspendScreen() {
        if (!active) return
        invalidate()
        foreground = false
        devices = emptyList()
        phones = emptyList()
        message = R.string.media_pc_offline
        paint()
    }

    fun resumeScreen() {
        if (!active || foreground) return
        foreground = true
        discover()
    }

    private fun begin(onTimeout: () -> Unit): Long {
        val attempt = ++generation
        pending = true
        requestStartedAt = now()
        timeout?.let(main::removeCallbacks)
        timeout = Runnable {
            if (current(attempt) && pending) {
                invalidate()
                onTimeout()
            } else if (attempt == generation && active && foreground && !interactive()) suspendScreen()
        }
        main.postDelayed(timeout!!, RPC_TIMEOUT)
        paint()
        return attempt
    }

    private fun end(attempt: Long): Boolean {
        if (!current(attempt) || !pending) return false
        pending = false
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
        val attempt = begin { fail(R.string.media_pc_offline) }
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
        val attempt = begin { fail(R.string.media_pc_offline) }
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

    private fun refresh() {
        val selectedPc = pc ?: return
        val selectedPhone = phone ?: return
        if (!usable() || pending || choosing) return
        // The previous metadata remains visible and clearly marked as updating. Pending disables actions.
        if (sample != null) message = R.string.media_pc_updating
        val request = MediaPcProtocol.request("state", selectedPc)
        val attempt = begin { fail(R.string.media_pc_offline) }
        link.request(selectedPhone, request, { current(attempt) && pending }) { reply ->
            if (!end(attempt)) return@request
            if (!acceptState(reply)) return@request
            main.postDelayed(poll, POLL_MS)
        }
    }

    private fun command(action: String) {
        val selectedPhone = phone ?: return
        val state = sample ?: return
        if (!usable() || pending || choosing || !state.ready || state.pcId != pc) return
        if (now() - sampledAt !in 0L until MediaPcProtocol.TOKEN_AGE_MS) {
            refresh() // User must tap once more on fresh confirmed state, never replay automatically.
            return
        }
        val rpc = runCatching { MediaPcProtocol.request("command", state.pcId, state, action) }.getOrNull() ?: return
        main.removeCallbacks(poll)
        message = R.string.media_pc_waiting
        val attempt = begin {
            // A mutation may have executed. A read-only refresh is safe; no mutation retry.
            fail(R.string.media_pc_unknown)
            paint()
        }
        link.request(selectedPhone, rpc, { current(attempt) && pending }) { reply ->
            if (!end(attempt)) return@request
            if (reply == null || reply.status == "unknown") {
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
                paint()
            }
            main.postDelayed(poll, POLL_MS)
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
        paint()
        return true
    }

    private fun paint() {
        if (!active || activity.findViewById<View>(R.id.media_pc_details) == null) return
        val details = activity.requireViewById<View>(R.id.media_pc_details)
        val choices = activity.requireViewById<LinearLayout>(R.id.media_pc_choices)
        choices.visibility = if (choosing) View.VISIBLE else View.GONE
        details.visibility = if (choosing) View.GONE else View.VISIBLE
        if (choosing) {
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
        activity.requireViewById<TextView>(R.id.media_pc_name).text = name ?: activity.getString(R.string.media_pc)
        activity.requireViewById<TextView>(R.id.media_pc_status).setText(message)
        activity.requireViewById<TextView>(R.id.media_pc_title).apply {
            text = if (connected) state?.title.orEmpty() else ""
            visibility = if (text.isNotEmpty()) View.VISIBLE else View.GONE
        }
        activity.requireViewById<TextView>(R.id.media_pc_artist).apply {
            text = if (connected) state?.artist.orEmpty() else ""
            visibility = if (text.isNotEmpty()) View.VISIBLE else View.GONE
        }
        val valid = usable() && !pending && connected && now() - sampledAt in 0L until MediaPcProtocol.TOKEN_AGE_MS
        fun control(id: Int, enabled: Boolean, label: Int, drawable: Int) {
            activity.requireViewById<ImageButton>(id).apply {
                isEnabled = enabled
                alpha = if (enabled) 1f else .42f
                contentDescription = activity.getString(label)
                setImageResource(drawable)
            }
        }
        control(R.id.media_pc_previous, valid && state?.previous == true, R.string.media_pc_previous, R.drawable.media_previous)
        control(R.id.media_pc_play, valid && state?.playPause == true,
            if (state?.playing == true) R.string.media_pc_pause else R.string.media_pc_play,
            if (state?.playing == true) R.drawable.pause else R.drawable.play)
        control(R.id.media_pc_next, valid && state?.next == true, R.string.media_pc_next, R.drawable.media_next)
        activity.requireViewById<Button>(R.id.media_pc_retry).apply {
            visibility = if (!connected && !pending) View.VISIBLE else View.GONE
            isEnabled = usable() && !pending
        }
        activity.requireViewById<Button>(R.id.media_pc_devices).isEnabled = usable() && !pending
    }
}

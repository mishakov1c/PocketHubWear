package dev.mishakov.pockethub.wear

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

class WearActivity : Activity() {
    private companion object {
        const val SELECTED_MODE = "selected_mode"
        // Returning through the launcher in the same process does not reset a timer.
        val timers get() = TimerService.timers
    }

    // A pending view traversal must not delay the phase transition by an extra frame.
    private val handler = Handler.createAsync(Looper.getMainLooper())
    private val tick = Runnable { render() }
    private var mode: TimerKind? = null
    private enum class Panel { HOME, SETTINGS, MODULES }
    private var panel = Panel.HOME
    private val modules = WatchModules(this)
    internal val wallet = WalletScreens(this)
    internal var mediaPc = MediaPcScreen(this)
    private val customEditor = CustomTimerEditor(this, ::show, ::startPlan)
    internal val about = AboutWatchScreen(this, unfinishedTimer = {
        val now = SystemClock.elapsedRealtime()
        TimerKind.entries.any { timers[it]?.read(now)?.finished == false }
    })
    private var visible = false
    private var dim: Dim? = null
    private val ambient = TimerAmbient(this, ::updateAmbient)
    private val previous = mutableMapOf<TimerKind, Reading>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) {
            val callback = if (Build.VERSION.SDK_INT >= 34) {
                object : android.window.OnBackAnimationCallback {
                    // A cancelled gesture must never navigate or reveal another card.
                    override fun onBackInvoked() = navigateBack()
                }
            } else {
                android.window.OnBackInvokedCallback { navigateBack() }
            }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback
            )
        }
        val initial = if (savedInstanceState == null)
            TimerNotice.activeTarget(intent, timers, SystemClock.elapsedRealtime())
            else TimerKind.entries.find { it.name == savedInstanceState.getString(SELECTED_MODE) }
        show(initial)
        if (initial == null && savedInstanceState != null) {
            when (savedInstanceState.getString("watch_panel")) {
                Panel.SETTINGS.name -> showSettings()
                Panel.MODULES.name -> showModules()
            }
        }
        if (savedInstanceState != null && initial != null && timers[initial] == null)
            customEditor.restoreState(savedInstanceState, initial)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val target = TimerNotice.activeTarget(intent, timers, SystemClock.elapsedRealtime()) ?: return
        wallet.homeShown()
        show(target)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(SELECTED_MODE, mode?.name)
        outState.putString("watch_panel", panel.name)
        customEditor.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    // The platform dispatcher does not exist on API 30–32. On newer systems the
    // callbacks above handle gestures; Lint flags any override, including this fallback.
    @Deprecated("Compatibility with Wear OS below API 33")
    @android.annotation.SuppressLint("GestureBackNavigation")
    override fun onBackPressed() {
        if (Build.VERSION.SDK_INT < 33) navigateBack() else super.onBackPressed()
    }

    private fun navigateBack() {
        if (mediaPc.active) {
            if (!mediaPc.back()) show(null)
            return
        }
        if (customEditor.back()) return
        if (about.active || panel == Panel.MODULES) {
            showSettings()
            return
        }
        if (panel == Panel.SETTINGS) {
            show(null)
            return
        }
        if (wallet.back()) return
        if (mode == null && !wallet.active) finish() else show(null)
    }

    override fun onResume() {
        if (TimerTrace.enabled(this)) TimerTrace.record(this, TimerTrace.Event.ACTIVITY, "resume mode=$mode")
        super.onResume()
        visible = true
        ambient.moveTo(Lifecycle.State.RESUMED)
        wallet.onResume()
        about.onResume()
        if (hasWindowFocus()) mediaPc.resumeScreen()
        previous.clear()
        render()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            cancelReset()
            wallet.focusLost()
            mediaPc.suspendScreen()
        } else if (visible) mediaPc.resumeScreen()
    }

    private fun cancelReset() {
        findViewById<TimerResetButton>(R.id.reset)?.cancelHold()
    }

    override fun onPause() {
        cancelReset()
        if (TimerTrace.enabled(this)) TimerTrace.record(this, TimerTrace.Event.ACTIVITY, "pause mode=$mode")
        visible = false
        handler.removeCallbacks(tick)
        ambient.moveTo(Lifecycle.State.STARTED)
        wallet.onPause()
        about.onPause()
        mediaPc.suspendScreen()
        super.onPause()
    }

    override fun onStop() {
        if (TimerTrace.enabled(this)) TimerTrace.record(this, TimerTrace.Event.ACTIVITY, "stop mode=$mode")
        about.onStop()
        ambient.moveTo(Lifecycle.State.CREATED)
        super.onStop()
    }

    override fun onDestroy() {
        customEditor.close()
        ambient.follow(false)
        about.destroy()
        wallet.destroy()
        mediaPc.close()
        super.onDestroy()
    }

    @Deprecated("Android PackageInstaller confirmation")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        about.onInstallerResult(requestCode)
    }

    private fun showSettings() {
        mediaPc.close()
        if (about.active) about.close()
        panel = Panel.SETTINGS
        setContentView(R.layout.watch_settings)
        requireViewById<Button>(R.id.modules).setOnClickListener { showModules() }
        requireViewById<Button>(R.id.about).setOnClickListener { about.open() }
        requireViewById<Button>(R.id.watch_back).setOnClickListener { show(null) }
    }

    private fun showModules() {
        panel = Panel.MODULES
        setContentView(R.layout.watch_modules)
        modules.bindEditor()
    }

    private fun show(kind: TimerKind?) {
        mediaPc.close()
        cancelReset()
        panel = Panel.HOME
        customEditor.close()
        if (about.active) about.close()
        ambient.follow(false)
        dim = null
        mode = kind
        when {
            kind == null -> {
                setContentView(R.layout.wear_home)
                wallet.homeShown()
                requireViewById<Button>(R.id.first).setOnClickListener { show(TimerKind.TABATA) }
                requireViewById<Button>(R.id.second).setOnClickListener { show(TimerKind.POMODORO) }
                modules.bindHome()
                requireViewById<Button>(R.id.watch_settings).setOnClickListener { showSettings() }
                requireViewById<Button>(R.id.media_pc).setOnClickListener {
                    wallet.homeShown()
                    mediaPc.open()
                }
                requireViewById<Button>(R.id.wallet).apply {
                    setOnClickListener { wallet.open() }
                    setOnLongClickListener {
                        wallet.open()
                        wallet.receive()
                        true
                    }
                }
            }
            timers[kind] == null -> {
                setContentView(R.layout.wear_start)
                requireViewById<TextView>(R.id.title).setText(kind.label())
                val presets = Preset.entries.filter { it.kind == kind }
                val compact = resources.configuration.screenWidthDp < 192
                if (compact) compactPresetRow()
                signalButtons(kind)
                presetButton(R.id.first, presets[0], compact)
                presetButton(R.id.second, presets[1], compact)
                requireViewById<Button>(R.id.custom).setOnClickListener {
                    if (timers[kind] == null) customEditor.open(kind) else show(kind)
                }
            }
            else -> {
                setContentView(R.layout.timer)
                requireViewById<TextView>(R.id.title).setText(kind.label())
                requireViewById<ImageButton>(R.id.toggle).setOnClickListener {
                    cancelReset()
                    if (TimerTrace.enabled(this)) TimerTrace.record(this, TimerTrace.Event.PAUSE,
                        "toggle kind=$kind wasPaused=${timers[kind]?.paused} restart=${previous[kind]?.finished == true}")
                    timers.toggle(kind, SystemClock.elapsedRealtime(), restart = previous[kind]?.finished == true)
                    TimerService.sync(this, kind)
                    render()
                }
                requireViewById<TimerResetButton>(R.id.reset).setOnClickListener {
                    if (!visible || dim != null || mode != kind || timers[kind] == null ||
                        findViewById<View>(R.id.reset) !== it) return@setOnClickListener
                    if (TimerTrace.enabled(this)) TimerTrace.record(this, TimerTrace.Event.RESET, "kind=$kind")
                    timers.reset(kind)
                    it.performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM)
                    TimerService.sync(this, kind)
                    previous.remove(kind)
                    show(kind)
                }
            }
        }
        render()
    }

    private fun signalButtons(kind: TimerKind) {
        var options = SignalOptions.read(this, kind)
        fun bind(id: Int, enabled: Boolean, icon: Int, description: Int, change: () -> Unit) {
            requireViewById<ImageButton>(id).apply {
                setImageResource(icon)
                backgroundTintList = ColorStateList.valueOf(getColor(
                    if (!enabled) R.color.outline
                    else if (kind == TimerKind.TABATA) R.color.tabata else R.color.pomodoro))
                imageTintList = ColorStateList.valueOf(getColor(
                    if (enabled) android.R.color.black else R.color.neutral))
                contentDescription = getString(description)
                stateDescription = getString(if (enabled) R.string.signal_enabled else R.string.signal_disabled)
                setOnClickListener {
                    change()
                    options.save(context, kind)
                    signalButtons(kind)
                }
            }
        }
        bind(R.id.sound, options.sound, if (options.sound) R.drawable.sound else R.drawable.mute,
            R.string.sound) { options = options.copy(sound = !options.sound) }
        bind(R.id.vibration, options.vibration, if (options.vibration) R.drawable.buzz else R.drawable.no_buzz,
            R.string.vibration) { options = options.copy(vibration = !options.vibration) }
        requireViewById<Button>(R.id.voice_phases).apply {
            visibility = if (kind == TimerKind.TABATA && resources.configuration.locales[0]?.language == "ru")
                View.VISIBLE else View.GONE
            text = getString(if (options.voice) R.string.voice_phases_on else R.string.voice_phases_off)
            contentDescription = getString(R.string.voice_phases)
            stateDescription = getString(if (options.voice) R.string.signal_enabled else R.string.signal_disabled)
            isEnabled = options.sound
            setOnClickListener {
                SignalOptions.read(context, kind).let { it.copy(voice = !it.voice).save(context, kind) }
                signalButtons(kind)
            }
        }
    }

    private fun requestTimerNotification() {
        if (Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        val prefs = getSharedPreferences(SignalOptions.FILE, MODE_PRIVATE)
        if (prefs.getBoolean("asked", false)) return
        prefs.edit().putBoolean("asked", true).apply()
        // Permission affects the return shortcut, not the actual timer or alarm outputs.
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
    }

    private fun compactPresetRow() {
        val row = requireViewById<LinearLayout>(R.id.factory_presets)
        row.orientation = LinearLayout.HORIZONTAL
        for (id in listOf(R.id.first, R.id.second)) {
            requireViewById<Button>(id).apply {
                val params = layoutParams as LinearLayout.LayoutParams
                params.width = 0
                params.weight = 1f
                layoutParams = params
                setPadding(2, paddingTop / 2, 2, paddingBottom / 2)
            }
        }
    }

    private fun presetButton(id: Int, preset: Preset, compact: Boolean) {
        requireViewById<Button>(id).apply {
            val label = when (preset) {
                Preset.TABATA_8 -> R.string.tabata_8
                Preset.TABATA_4 -> R.string.tabata_4
                Preset.POMODORO_25 -> R.string.pomodoro_25
                Preset.POMODORO_10 -> R.string.pomodoro_10
            }
            setText(label)
            if (!compact) setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.play, 0, 0, 0)
            contentDescription = getString(R.string.start, getString(label))
            setOnClickListener { startPlan(preset.plan) }
        }
    }

    private fun startPlan(plan: TimerPlan) {
        if (TimerTrace.enabled(this)) TimerTrace.record(this, TimerTrace.Event.START,
            "kind=${plan.kind} rounds=${plan.rounds} prep=${plan.prepareSeconds} work=${plan.workSeconds} rest=${plan.restSeconds}")
        val previous = timers[plan.kind]
        timers.start(plan, SystemClock.elapsedRealtime())
        TimerService.sync(this, plan.kind, explicitStart = previous !== timers[plan.kind])
        show(plan.kind)
        requestTimerNotification()
    }

    private fun render() {
        handler.removeCallbacks(tick)
        val sampledAt = SystemClock.uptimeMillis()
        val now = SystemClock.elapsedRealtime()
        var delay = Long.MAX_VALUE
        for (kind in TimerKind.entries) {
            val session = timers[kind]
            val sample = session?.read(now)
            if (session != null && sample != null) {
                previous[kind] = sample
                if (!session.paused) sample.nextTickMs?.let { delay = minOf(delay, it) }
                if (kind == mode && !customEditor.active) {
                    ambient.follow(!sample.finished)
                    if (sample.finished) dim = null
                    paintTimer(session, sample, now)
                }
            }
            if (mode == null && panel == Panel.HOME && !wallet.active && !about.active && !mediaPc.active) {
                val id = if (kind == TimerKind.TABATA) R.id.first else R.id.second
                val name = getString(kind.label())
                val suffix = when {
                    sample == null -> null
                    sample.finished -> getString(R.string.finished)
                    session?.paused == true -> getString(R.string.paused)
                    else -> sample.clock()
                }
                requireViewById<Button>(id).text =
                    if (suffix == null) name else getString(R.string.overview, name, suffix)
            }
        }
        if (panel == Panel.MODULES) modules.refreshEditor()
        if (!visible || dim != null) return
        if (delay != Long.MAX_VALUE) handler.postAtTime(tick, sampledAt + delay)
    }

    internal fun updateAmbient(state: Dim?) {
        if (state != null) cancelReset()
        if (mode?.let { timers[it] } == null) return
        dim = state
        render()
    }

    private fun paintTimer(session: Session, sample: Reading, now: Long) {
        val face = requireViewById<TimerFace>(R.id.timer_face)
        val wall = System.currentTimeMillis()
        face.dim(dim, wall / 60_000L)
        if (dim != null) {
            // Updates are only guaranteed roughly once per minute. Show a target time,
            // never a frozen running countdown or an already obsolete Tabata round.
            val tabata = session.plan.kind == TimerKind.TABATA
            requireViewById<TextView>(R.id.phase).setText(when {
                session.paused -> R.string.paused
                tabata -> R.string.finish_at
                else -> R.string.phase_until
            })
            val left = if (tabata) session.tabataLeft(now) else sample.remainingMs
            requireViewById<TextView>(R.id.clock).text = if (session.paused) sample.clock()
                else Instant.ofEpochMilli(wall + left).atZone(ZoneId.systemDefault())
                    .format(DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT))
            requireViewById<TextView>(R.id.round).text = ""
            return
        }
        val phaseName = getString(sample.phase.label())
        val color = getColor(if (session.plan.kind == TimerKind.TABATA) R.color.tabata else R.color.pomodoro)
        face.display(sample, color)
        requireViewById<TimerResetButton>(R.id.reset).display(sample.finished)
        requireViewById<TextView>(R.id.phase).apply {
            text = if (session.paused) getString(R.string.paused) else phaseName
            setTextColor(color)
        }
        requireViewById<TextView>(R.id.clock).text = sample.clock()
        val caption = when {
            session.paused -> phaseName
            session.plan.kind == TimerKind.TABATA -> getString(R.string.round)
            else -> getString(R.string.cycle)
        }
        requireViewById<TextView>(R.id.round).text =
            getString(R.string.counter, caption, sample.round, session.plan.rounds)
        requireViewById<ImageButton>(R.id.toggle).apply {
            if (backgroundTintList?.defaultColor != color) backgroundTintList = ColorStateList.valueOf(color)
            val action = when {
                sample.finished -> R.string.restart
                session.paused -> R.string.resume
                else -> R.string.pause
            }
            setImageResource(if (session.paused || sample.finished) R.drawable.play else R.drawable.pause)
            contentDescription = getString(action)
        }
    }
}

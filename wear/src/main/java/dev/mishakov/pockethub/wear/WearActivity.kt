package dev.mishakov.pockethub.wear

import android.app.Activity
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import java.util.Locale

class WearActivity : Activity() {
    private companion object {
        const val SELECTED_MODE = "selected_mode"
        // Returning through the launcher in the same process does not reset a timer.
        val timers = TimerBank()
    }

    private val handler = Handler(Looper.getMainLooper())
    private val tick = Runnable { render() }
    private var mode: TimerKind? = null
    private var walletOpen = false
    private var visible = false
    private val previous = mutableMapOf<TimerKind, Reading>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) { navigateBack() }
        }
        show(TimerKind.entries.find { it.name == savedInstanceState?.getString(SELECTED_MODE) })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(SELECTED_MODE, mode?.name)
        super.onSaveInstanceState(outState)
    }

    @Deprecated("Compatibility with Wear OS below API 33")
    override fun onBackPressed() = navigateBack()

    private fun navigateBack() {
        if (mode == null && !walletOpen) finish() else show(null)
    }

    override fun onResume() {
        super.onResume()
        visible = true
        previous.clear()
        render()
    }

    override fun onPause() {
        visible = false
        handler.removeCallbacks(tick)
        super.onPause()
    }

    private fun show(kind: TimerKind?) {
        mode = kind
        walletOpen = false
        when {
            kind == null -> {
                setContentView(R.layout.wear_home)
                requireViewById<Button>(R.id.first).setOnClickListener { show(TimerKind.TABATA) }
                requireViewById<Button>(R.id.second).setOnClickListener { show(TimerKind.POMODORO) }
                requireViewById<Button>(R.id.wallet).setOnClickListener {
                    walletOpen = true
                    setContentView(R.layout.wallet_empty)
                }
            }
            timers[kind] == null -> {
                setContentView(R.layout.wear_start)
                requireViewById<TextView>(R.id.title).setText(kind.label())
                val presets = Preset.entries.filter { it.kind == kind }
                presetButton(R.id.first, presets[0])
                presetButton(R.id.second, presets[1])
            }
            else -> {
                setContentView(R.layout.timer)
                requireViewById<TextView>(R.id.title).setText(kind.label())
                requireViewById<ImageButton>(R.id.toggle).setOnClickListener {
                    timers.toggle(kind, SystemClock.elapsedRealtime(), restart = previous[kind]?.finished == true)
                    render()
                }
                requireViewById<ImageButton>(R.id.reset).setOnClickListener {
                    timers.reset(kind)
                    previous.remove(kind)
                    show(kind)
                }
            }
        }
        render()
    }

    private fun presetButton(id: Int, preset: Preset) {
        requireViewById<Button>(id).apply {
            val label = when (preset) {
                Preset.TABATA_8 -> R.string.tabata_8
                Preset.TABATA_4 -> R.string.tabata_4
                Preset.POMODORO_25 -> R.string.pomodoro_25
                Preset.POMODORO_10 -> R.string.pomodoro_10
            }
            setText(label)
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.play, 0, 0, 0)
            contentDescription = getString(R.string.start, getString(label))
            setOnClickListener {
                timers.start(preset, SystemClock.elapsedRealtime())
                show(preset.kind)
            }
        }
    }

    private fun render() {
        handler.removeCallbacks(tick)
        val now = SystemClock.elapsedRealtime()
        var delay = Long.MAX_VALUE
        var signal = false
        for (kind in TimerKind.entries) {
            val session = timers[kind]
            val sample = session?.read(now)
            if (session != null && sample != null) {
                val last = previous.put(kind, sample)
                if (sample.signalAfter(last)) signal = true
                if (!session.paused) sample.nextTickMs?.let { delay = minOf(delay, it) }
                if (kind == mode) paintTimer(session, sample)
            }
            if (mode == null && !walletOpen) {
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
        if (!visible) return
        if (signal && hasWindowFocus()) {
            // Foreground only; respect the watch's haptics settings. Never replay a queue.
            window.decorView.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        }
        if (delay != Long.MAX_VALUE) handler.postDelayed(tick, delay)
    }

    private fun paintTimer(session: Session, sample: Reading) {
        val phaseName = getString(when (sample.phase) {
            Phase.PREPARE -> R.string.prepare
            Phase.WORK -> R.string.work
            Phase.REST -> R.string.rest
            Phase.LONG_REST -> R.string.long_rest
            Phase.FINISHED -> R.string.finished
        })
        val color = getColor(if (session.preset.kind == TimerKind.TABATA) R.color.tabata else R.color.pomodoro)
        requireViewById<TimerFace>(R.id.timer_face).display(sample, color)
        requireViewById<TextView>(R.id.phase).apply {
            text = if (session.paused) getString(R.string.paused) else phaseName
            setTextColor(color)
        }
        requireViewById<TextView>(R.id.clock).text = sample.clock()
        val caption = when {
            session.paused -> phaseName
            session.preset.kind == TimerKind.TABATA -> getString(R.string.round)
            else -> getString(R.string.cycle)
        }
        requireViewById<TextView>(R.id.round).text =
            getString(R.string.counter, caption, sample.round, session.preset.rounds)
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

    private fun Reading.clock() = String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)

    private fun TimerKind.label() = if (this == TimerKind.TABATA) R.string.tabata else R.string.pomodoro
}

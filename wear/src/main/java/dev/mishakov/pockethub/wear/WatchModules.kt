package dev.mishakov.pockethub.wear

import android.content.Context
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.Switch
import android.widget.TextView
import kotlin.math.roundToInt

internal enum class WatchModule(val bit: Int, val button: Int, val toggle: Int, val timer: TimerKind?) {
    TABATA(1, R.id.first, R.id.module_tabata, TimerKind.TABATA),
    POMODORO(2, R.id.second, R.id.module_pomodoro, TimerKind.POMODORO),
    WALLET(4, R.id.wallet, R.id.module_wallet, null),
    MEDIA_PC(8, R.id.media_pc, R.id.module_media_pc, null)
}

/** Visibility preferences only. Timer state and the wallet's encrypted replica have separate owners. */
internal class WatchModules(private val activity: WearActivity) {
    companion object {
        const val FILE = "watch_modules"
        const val KEY = "visible"
        const val ALL = 7 // Default legacy selection, Media PC is explicit opt-in.
        private const val EXTENDED = "media_mask_v1"
    }

    private val store by lazy { activity.getSharedPreferences(FILE, Context.MODE_PRIVATE) }

    private fun lockedMask(): Int {
        val now = SystemClock.elapsedRealtime()
        return WatchModule.entries.sumOf { module ->
            val session = module.timer?.let { TimerService.timers[it] }
            if (session != null && !session.read(now).finished) module.bit else 0
        }
    }

    private fun visible(locked: Int): Int {
        val saved = store.getInt(KEY, ALL)
        val allowed = if (store.getBoolean(EXTENDED, false)) 15 else ALL
        return (saved.takeIf { it in 1..allowed } ?: ALL) or locked
    }

    fun bindHome() {
        val mask = visible(lockedMask())
        val count = Integer.bitCount(mask)
        val density = activity.resources.displayMetrics.density
        val screenWidth = activity.resources.configuration.screenWidthDp * density
        val full = mask == ALL // Preserve the original layout when only the three old modules are visible.
        activity.requireViewById<View>(R.id.title).visibility = if (full) View.GONE else View.VISIBLE
        for (module in WatchModule.entries) {
            val button = activity.requireViewById<Button>(module.button)
            val shown = mask and module.bit != 0
            button.visibility = if (shown) View.VISIBLE else View.GONE
            button.isEnabled = shown
            val first = full && module == WatchModule.TABATA
            button.layoutParams = button.layoutParams.apply {
                this.width = (screenWidth * if (first) 0.54f else 0.77f).roundToInt()
                if (count == 1) height = (64 * density).roundToInt()
            }
            if (first) button.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.module_tabata, 0, 0, 0)
        }
        val settings = activity.requireViewById<View>(R.id.watch_settings)
        settings.layoutParams = settings.layoutParams.apply { this.width = (screenWidth * if (full) 0.64f else 0.69f).roundToInt() }
    }

    fun bindEditor() {
        for (module in WatchModule.entries) {
            val toggle = activity.requireViewById<Switch>(module.toggle)
            val config = activity.resources.configuration
            if (config.screenWidthDp < 192 && config.fontScale > 1.1f) {
                toggle.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
            }
            // The switch thumb can change state by dragging without producing a click.
            toggle.setOnCheckedChangeListener { _, checked ->
                val locked = lockedMask()
                val mask = visible(locked)
                if (checked == (mask and module.bit != 0)) return@setOnCheckedChangeListener
                val next = if (checked) mask or module.bit else mask and module.bit.inv()
                if (next != 0 && (next and locked) == locked) {
                    store.edit().putInt(KEY, next).putBoolean(EXTENDED, true).apply()
                }
                refreshEditor()
            }
        }
        refreshEditor()
    }

    fun refreshEditor() {
        val locked = lockedMask()
        val mask = visible(locked)
        val count = Integer.bitCount(mask)
        val remaining = activity.getString(R.string.module_minimum)
        val active = activity.getString(R.string.module_active)
        for (module in WatchModule.entries) {
            val toggle = activity.requireViewById<Switch>(module.toggle)
            toggle.isChecked = mask and module.bit != 0
            val reason = when {
                locked and module.bit != 0 -> active
                mask == module.bit -> remaining
                else -> null
            }
            toggle.isEnabled = reason == null
            toggle.stateDescription = reason
        }
        activity.requireViewById<TextView>(R.id.modules_hint).text = when {
            count == 1 -> remaining
            locked != 0 -> active
            else -> activity.getString(R.string.module_count, count)
        }
    }
}

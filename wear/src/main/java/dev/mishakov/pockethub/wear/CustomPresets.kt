package dev.mishakov.pockethub.wear

import android.content.Context
import androidx.annotation.IdRes
import androidx.annotation.StringRes

internal object CustomPresets {
    internal const val FILE = "custom-timer-presets"

    fun read(context: Context, kind: TimerKind): TimerPlan {
        val source = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val stored = try {
            source.getString(kind.name, null)
        } catch (_: ClassCastException) {
            null
        }
        return decode(kind, stored) ?: default(kind)
    }

    fun save(context: Context, plan: TimerPlan) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(plan.kind.name, encode(plan)).apply()
    }

    private fun default(kind: TimerKind) =
        if (kind == TimerKind.TABATA) Preset.TABATA_8.plan else Preset.POMODORO_25.plan

    fun encode(plan: TimerPlan): String =
        listOf("1", plan.kind.name, plan.prepareSeconds, plan.workSeconds, plan.restSeconds,
            plan.rounds, plan.longRestSeconds).joinToString(":")

    fun decode(kind: TimerKind, value: String?): TimerPlan? {
        if (value == null || value.length > 64) return null
        val fields = value.split(':', limit = 8)
        if (fields.size != 7 || fields[0] != "1" || fields[1] != kind.name) return null
        val parsed = fields.drop(2).map { field ->
            if (field.length !in 1..4 || field.any { it !in '0'..'9' }) return null
            field.toInt()
        }
        return try {
            TimerPlan(kind, parsed[0], parsed[1], parsed[2], parsed[3], parsed[4])
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

internal enum class CustomTimerField(
    @IdRes val id: Int,
    @StringRes val label: Int,
    @StringRes val unit: Int,
    val range: IntRange,
    val optional: Boolean = false
) {
    PREPARE(R.id.custom_prepare, R.string.custom_prepare, R.string.custom_seconds, TimerPlan.TABATA_PREPARE, true),
    WORK(R.id.custom_work, R.string.custom_work, R.string.custom_seconds, TimerPlan.TABATA_PHASE),
    REST(R.id.custom_rest, R.string.rest, R.string.custom_seconds, TimerPlan.TABATA_PHASE, true),
    ROUNDS(R.id.custom_rounds, R.string.custom_rounds, R.string.custom_count, TimerPlan.TABATA_ROUNDS),
    FOCUS(R.id.custom_focus, R.string.custom_focus, R.string.custom_minutes, TimerPlan.POMODORO_WORK_MINUTES),
    SHORT_BREAK(R.id.custom_short, R.string.custom_short, R.string.custom_minutes, TimerPlan.POMODORO_REST_MINUTES),
    LONG_BREAK(R.id.custom_long, R.string.long_rest, R.string.custom_minutes, TimerPlan.POMODORO_REST_MINUTES);

    fun valid(value: Int): Boolean = optional && value == 0 || value in range

    // Step across the unsupported interval, never introduce an invalid draft.
    fun step(value: Int, direction: Int): Int {
        require(valid(value) && (direction == -1 || direction == 1))
        if (optional && value == 0) return if (direction > 0) range.first else 0
        if (optional && value == range.first && direction < 0) return 0
        return (value + direction).coerceIn(range)
    }

    fun value(plan: TimerPlan): Int = when (this) {
        PREPARE -> plan.prepareSeconds
        WORK -> plan.workSeconds
        REST -> plan.restSeconds
        ROUNDS -> plan.rounds
        FOCUS -> plan.workSeconds / 60
        SHORT_BREAK -> plan.restSeconds / 60
        LONG_BREAK -> plan.longRestSeconds / 60
    }

    fun set(plan: TimerPlan, value: Int): TimerPlan {
        require(valid(value) && this in fields(plan.kind))
        return when (this) {
            PREPARE -> plan.copy(prepareSeconds = value)
            WORK -> plan.copy(workSeconds = value)
            REST -> plan.copy(restSeconds = value)
            ROUNDS -> plan.copy(rounds = value)
            FOCUS -> plan.copy(workSeconds = value * 60)
            SHORT_BREAK -> plan.copy(restSeconds = value * 60)
            LONG_BREAK -> plan.copy(longRestSeconds = value * 60)
        }
    }

    companion object {
        fun fields(kind: TimerKind): List<CustomTimerField> = when (kind) {
            TimerKind.TABATA -> listOf(PREPARE, WORK, REST, ROUNDS)
            TimerKind.POMODORO -> listOf(FOCUS, SHORT_BREAK, LONG_BREAK)
        }
    }
}

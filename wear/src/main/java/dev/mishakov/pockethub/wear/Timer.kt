package dev.mishakov.pockethub.wear

internal enum class TimerKind { TABATA, POMODORO }
internal enum class Phase { PREPARE, WORK, REST, LONG_REST, FINISHED }

private data class Step(val phase: Phase, val round: Int, val lengthMs: Long)

/** A fixed, short sequence. Only Pomodoro repeats. No tick counter or wall clock. */
internal enum class Preset(
    val kind: TimerKind,
    val rounds: Int,
    workSeconds: Int,
    restSeconds: Int,
    longRestSeconds: Int = 0
) {
    TABATA_8(TimerKind.TABATA, 8, 20, 10),
    TABATA_4(TimerKind.TABATA, 4, 20, 10),
    POMODORO_25(TimerKind.POMODORO, 4, 25 * 60, 5 * 60, 15 * 60),
    POMODORO_10(TimerKind.POMODORO, 4, 10 * 60, 2 * 60, 5 * 60);

    private val steps = buildList {
        if (kind == TimerKind.TABATA) add(Step(Phase.PREPARE, 1, 10_000))
        for (round in 1..rounds) {
            add(Step(Phase.WORK, round, workSeconds * 1_000L))
            if (round < rounds) {
                add(Step(Phase.REST, round, restSeconds * 1_000L))
            } else if (kind == TimerKind.POMODORO) {
                add(Step(Phase.LONG_REST, round, longRestSeconds * 1_000L))
            }
        }
    }
    private val cycleMs = steps.sumOf { it.lengthMs }

    fun sample(activeMs: Long): Reading {
        require(activeMs >= 0L)
        var offset = if (kind == TimerKind.POMODORO) activeMs % cycleMs else activeMs
        for (step in steps) {
            if (offset < step.lengthMs) {
                return Reading(step.phase, step.round, step.lengthMs - offset, activeMs - offset, offset)
            }
            offset -= step.lengthMs
        }
        // No recovery interval after the last Tabata work phase.
        return Reading(Phase.FINISHED, rounds, 0, cycleMs, offset)
    }
}

internal data class Reading(
    val phase: Phase,
    val round: Int,
    val remainingMs: Long,
    val phaseStartMs: Long,
    val phaseAgeMs: Long
) {
    val finished get() = phase == Phase.FINISHED
    val seconds get() = (remainingMs + 999L) / 1_000L
    val nextTickMs get() = if (finished) null else (remainingMs - 1L) % 1_000L + 1L

    // A resumed screen or a delayed frame must not replay old vibrations.
    fun signalAfter(previous: Reading?): Boolean =
        previous != null && phaseStartMs > previous.phaseStartMs && phaseAgeMs < 1_000L
}

internal data class Session(
    val preset: Preset,
    private val anchorMs: Long,
    private val accumulatedMs: Long = 0L,
    val paused: Boolean = false
) {
    private fun activeMs(nowMs: Long): Long =
        if (paused) accumulatedMs else accumulatedMs + (nowMs - anchorMs).coerceAtLeast(0L)

    fun read(nowMs: Long): Reading = preset.sample(activeMs(nowMs))

    fun pause(nowMs: Long): Session =
        if (paused || read(nowMs).finished) this
        else copy(accumulatedMs = activeMs(nowMs), paused = true)

    fun resume(nowMs: Long): Session =
        if (paused) copy(anchorMs = nowMs, paused = false) else this
}

/** Process lifetime only. No Activity, wakelock, service or persistent data is retained. */
internal class TimerBank {
    private val sessions = mutableMapOf<TimerKind, Session>()

    operator fun get(kind: TimerKind): Session? = sessions[kind]

    fun start(preset: Preset, nowMs: Long) {
        if (sessions[preset.kind] == null) sessions[preset.kind] = Session(preset, nowMs)
    }

    fun toggle(kind: TimerKind, nowMs: Long, restart: Boolean) {
        val session = sessions[kind] ?: return
        sessions[kind] = when {
            // A tap on Pause just as the last interval ends must not start another session.
            restart && session.read(nowMs).finished -> Session(session.preset, nowMs)
            restart -> session
            session.paused -> session.resume(nowMs)
            else -> session.pause(nowMs)
        }
    }

    fun reset(kind: TimerKind) {
        sessions.remove(kind)
    }
}

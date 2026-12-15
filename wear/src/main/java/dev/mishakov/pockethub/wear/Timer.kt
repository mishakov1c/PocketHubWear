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

    val tabataLengthMs: Long get() {
        check(kind == TimerKind.TABATA)
        return cycleMs
    }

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

    // A late callback must not replay old alerts.
    fun signalAfter(previous: Reading?, graceMs: Long = 1_000L): Boolean =
        previous != null && phaseStartMs > previous.phaseStartMs && phaseAgeMs < graceMs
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

    fun tabataLeft(nowMs: Long) = (preset.tabataLengthMs - activeMs(nowMs)).coerceAtLeast(0L)

    fun pause(nowMs: Long): Session =
        if (paused || read(nowMs).finished) this
        else copy(accumulatedMs = activeMs(nowMs), paused = true)

    fun resume(nowMs: Long): Session =
        if (paused) copy(anchorMs = nowMs, paused = false) else this
}

internal enum class Chime { THREE, TWO, ONE, START, ZERO, CHANGE, FINISH }
internal data class Running(val session: Session, val reading: Reading) {
    val kind get() = session.preset.kind
    val untilCueMs get() = when {
        kind == TimerKind.POMODORO -> reading.remainingMs
        reading.remainingMs > 3_000L -> reading.remainingMs - 3_000L
        else -> checkNotNull(reading.nextTickMs)
    }
}
internal data class Pulse(val running: List<Running>, val cues: Map<TimerKind, Chime>)

/** Main-thread only. Rendering is read-only: only the foreground service drains the cue cursor. */
internal class TimerBank {
    private val sessions = mutableMapOf<TimerKind, Session>()

    private val previous = mutableMapOf<TimerKind, Reading>()
    operator fun get(kind: TimerKind): Session? = sessions[kind]

    fun isRunning(nowMs: Long) = sessions.values.any { !it.paused && !it.read(nowMs).finished }

    fun drain(nowMs: Long): Pulse {
        val running = mutableListOf<Running>()
        val cues = mutableMapOf<TimerKind, Chime>()
        for ((kind, session) in sessions) {
            if (session.paused) continue
            val sample = session.read(nowMs)
            if (!sample.finished) running.add(Running(session, sample))
            val last = previous.put(kind, sample)
            // Coalesce late callbacks to the current phase or beat, never replay a queue.
            val newPhase = sample.phaseStartMs > (last?.phaseStartMs ?: 0L)
            val cue = when {
                last == null && sample.phaseStartMs == 0L && sample.phaseAgeMs < 1_000L -> Chime.START
                kind == TimerKind.POMODORO ->
                    if (sample.signalAfter(last, 60_000L)) Chime.CHANGE else null
                sample.signalAfter(last, 3_000L) ->
                    if (sample.finished) Chime.FINISH else Chime.ZERO
                sample.finished || (sample.seconds == last?.seconds && !newPhase) -> null
                sample.seconds == 3L -> Chime.THREE
                sample.seconds == 2L -> Chime.TWO
                sample.seconds == 1L -> Chime.ONE
                else -> null
            }
            if (cue != null) cues[kind] = cue
        }
        return Pulse(running, cues)
    }

    fun start(preset: Preset, nowMs: Long) {
        if (sessions[preset.kind] == null) sessions[preset.kind] = Session(preset, nowMs)
    }

    fun toggle(kind: TimerKind, nowMs: Long, restart: Boolean) {
        val session = sessions[kind] ?: return
        val next = when {
            // A tap on Pause just as the last interval ends must not start another session.
            restart && session.read(nowMs).finished -> Session(session.preset, nowMs)
            restart -> session
            session.paused -> session.resume(nowMs)
            else -> session.pause(nowMs)
        }
        if (next === session) return
        sessions[kind] = next
        if (restart) previous.remove(kind) else previous[kind] = next.read(nowMs)
    }

    fun reset(kind: TimerKind) {
        previous.remove(kind)
        sessions.remove(kind)
    }
}

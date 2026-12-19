package dev.mishakov.pockethub.wear

/** An immutable, bounded plan for one run. Durations are always seconds. */
internal data class TimerPlan(
    val kind: TimerKind,
    val prepareSeconds: Int,
    val workSeconds: Int,
    val restSeconds: Int,
    val rounds: Int,
    val longRestSeconds: Int = 0
) {
    init {
        when (kind) {
            TimerKind.TABATA -> {
                require(prepareSeconds == 0 || prepareSeconds in TABATA_PREPARE)
                require(workSeconds in TABATA_PHASE)
                require(restSeconds == 0 || restSeconds in TABATA_PHASE)
                require(rounds in TABATA_ROUNDS)
                require(longRestSeconds == 0)
            }
            TimerKind.POMODORO -> {
                require(prepareSeconds == 0 && rounds == POMODORO_ROUNDS)
                require(pomodoroDuration(workSeconds, POMODORO_WORK_MINUTES))
                require(pomodoroDuration(restSeconds, POMODORO_REST_MINUTES))
                require(pomodoroDuration(longRestSeconds, POMODORO_REST_MINUTES))
            }
        }
    }

    private data class Step(val phase: Phase, val round: Int, val lengthMs: Long)

    private val steps = buildList {
        if (prepareSeconds > 0) add(Step(Phase.PREPARE, 1, prepareSeconds * 1_000L))
        for (round in 1..rounds) {
            add(Step(Phase.WORK, round, workSeconds * 1_000L))
            if (round < rounds && restSeconds > 0) {
                add(Step(Phase.REST, round, restSeconds * 1_000L))
            } else if (round == rounds && kind == TimerKind.POMODORO) {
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

    companion object {
        // Active Tabata phases must leave room for the watch's three-second warning.
        val TABATA_PREPARE = 10..60
        val TABATA_PHASE = 10..600
        val TABATA_ROUNDS = 1..64
        const val POMODORO_ROUNDS = 4
        val POMODORO_WORK_MINUTES = 1..120
        val POMODORO_REST_MINUTES = 1..60

        private fun pomodoroDuration(seconds: Int, minutes: IntRange) =
            seconds % 60 == 0 && seconds / 60 in minutes
    }
}

package dev.mishakov.pockethub.wear

internal enum class TimerKind { TABATA, POMODORO }
internal enum class Phase { PREPARE, WORK, REST, LONG_REST, FINISHED }

/** Factory presets retain their labels and exact timing. */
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

    val plan = TimerPlan(kind, if (kind == TimerKind.TABATA) 10 else 0,
        workSeconds, restSeconds, rounds, longRestSeconds)
    val tabataLengthMs: Long get() = plan.tabataLengthMs
    fun sample(activeMs: Long): Reading = plan.sample(activeMs)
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
    val plan: TimerPlan,
    internal val anchorMs: Long,
    internal val accumulatedMs: Long = 0L,
    val paused: Boolean = false
) {
    constructor(preset: Preset, anchorMs: Long, accumulatedMs: Long = 0L, paused: Boolean = false) :
        this(preset.plan, anchorMs, accumulatedMs, paused)

    val preset: Preset? get() = Preset.entries.firstOrNull { it.plan == plan }

    private fun activeMs(nowMs: Long): Long =
        if (paused) accumulatedMs else accumulatedMs + (nowMs - anchorMs).coerceAtLeast(0L)

    fun read(nowMs: Long): Reading = plan.sample(activeMs(nowMs))

    fun tabataLeft(nowMs: Long) = (plan.tabataLengthMs - activeMs(nowMs)).coerceAtLeast(0L)

    fun pause(nowMs: Long): Session =
        if (paused || read(nowMs).finished) this
        else copy(accumulatedMs = activeMs(nowMs), paused = true)

    fun resume(nowMs: Long): Session =
        if (paused) copy(anchorMs = nowMs, paused = false) else this
}

internal enum class Chime { THREE, TWO, ONE, START, ZERO, CHANGE, FINISH }
internal data class Running(val session: Session, val reading: Reading) {
    val kind get() = session.plan.kind
    val untilCueMs get() = when {
        kind == TimerKind.POMODORO -> reading.remainingMs
        reading.remainingMs > 3_000L -> reading.remainingMs - 3_000L
        else -> checkNotNull(reading.nextTickMs)
    }
}
internal data class Pulse(val running: List<Running>, val cues: Map<TimerKind, Chime>) {
    val tabataVoicePhase: Phase?
        get() {
            if (cues[TimerKind.TABATA] != Chime.ONE) return null
            val item = running.firstOrNull { it.kind == TimerKind.TABATA } ?: return null
            val reading = item.reading
            // Speak once in a fresh final-second slot, never replay at or after the edge.
            if (reading.remainingMs !in 700L..1_000L) return null
            val next = item.session.plan.sample(reading.phaseStartMs + reading.phaseAgeMs + reading.remainingMs)
            return next.phase.takeIf { it == Phase.WORK || it == Phase.REST }
        }
}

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
                    if (sample.signalAfter(last, 8_000L)) Chime.CHANGE else null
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

    fun restore(active: List<Session>, sampledAt: Long) {
        sessions.clear()
        previous.clear()
        for (session in active) {
            val kind = session.plan.kind
            sessions[kind] = session
            previous[kind] = session.read(sampledAt)
        }
    }

    fun start(preset: Preset, nowMs: Long) = start(preset.plan, nowMs)

    fun start(plan: TimerPlan, nowMs: Long) {
        if (sessions[plan.kind] == null) sessions[plan.kind] = Session(plan, nowMs)
    }

    fun toggle(kind: TimerKind, nowMs: Long, restart: Boolean) {
        val session = sessions[kind] ?: return
        val next = when {
            // A tap on Pause just as the last interval ends must not start another session.
            restart && session.read(nowMs).finished -> Session(session.plan, nowMs)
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

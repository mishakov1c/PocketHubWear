package dev.mishakov.pockethub.wear

import android.content.Context
import java.util.UUID

/** Read-only shadow of the immutable Tabata plan; never participates in cue decisions. */
internal object WorkoutTimerDiagnostics {
    internal data class Slot(val activeMs: Long, val cue: String, val chime: Chime)
    internal data class Dispatch(
        val source: String, val elapsedLate: Long, val uptimeLate: Long,
        val uptime: Long, val display: Int, val interactive: Boolean, val idle: Boolean,
        val savePower: Boolean, val held: Boolean, val leaseDeadline: Long?
    )
    internal data class Frame(val id: String, val cue: String?, val finish: Boolean) {
        fun audio(context: Context): ((TimerKind, Chime, String) -> Unit)? =
            cue?.let { originalCue ->
                // Both identifiers are fixed now, including for delayed playback callbacks.
                { kind, _, fields ->
                    if (kind == TimerKind.TABATA && TimerTrace.enabled(context))
                        WorkoutTrace.record(context, id, "AUDIO", "cue=$originalCue " + fields.take(166))
                }
            }
    }
    private data class Run(
        val id: String, val slots: List<Slot>, var session: Session,
        var next: Int, var planned: Int = -1
    )

    private var run: Run? = null
    private const val SLOT_BUDGET = 20

    internal fun slots(plan: TimerPlan): List<Slot> = buildList {
        require(plan.kind == TimerKind.TABATA)
        add(Slot(0, code(plan.sample(0), "start"), Chime.START))
        var start = 0L
        while (start < plan.tabataLengthMs) {
            val phase = plan.sample(start)
            val edge = start + phase.remainingMs
            add(Slot(edge - 3_000L, code(phase, "3"), Chime.THREE))
            add(Slot(edge - 2_000L, code(phase, "2"), Chime.TWO))
            add(Slot(edge - 1_000L, code(phase, "1"), Chime.ONE))
            add(Slot(edge, code(phase, "edge"), if (edge == plan.tabataLengthMs) Chime.FINISH else Chime.ZERO))
            start = edge
        }
    }

    private fun code(reading: Reading, beat: String) = reading.phase.name + reading.round + "_" + beat
    private fun active(session: Session, now: Long): Long =
        session.accumulatedMs + (if (session.paused) 0 else (now - session.anchorMs).coerceAtLeast(0L))
    private fun Slot.due(session: Session) = session.anchorMs + activeMs - session.accumulatedMs
    private fun newId(): String = UUID.randomUUID().toString().replace("-", "")
    internal fun currentId(): String? = run?.id

    /** IDs come only from the accepted same-boot checkpoint; never inferred by timing. */
    fun restore(context: Context, session: Session?, sampledAt: Long?, id: String?) {
        run = null
        if (session == null || id == null || sampledAt == null) return
        val steps = slots(session.plan)
        run = Run(id, steps, session, cursor(steps, active(session, sampledAt)))
        event(context, "CONTROL", "result=cold_restore pid=" + android.os.Process.myPid())
    }

    fun event(context: Context, stage: String, fields: String) {
        run?.id?.let { WorkoutTrace.record(context, it, stage, fields) }
    }

    private fun close(context: Context, value: Run, reason: String) {
        WorkoutTrace.close(context, value.id, reason)
        if (run === value) run = null
    }

    fun finish(context: Context, frame: Frame?) {
        if (frame?.finish != true) return
        run?.takeIf { it.id == frame.id }?.let { close(context, it, "completed") }
    }

    fun explicitStart(context: Context) {
        run?.let { previous ->
            event(context, "CONTROL", "result=restart")
            cancelPlanned(context, previous, "reset_cancel")
            close(context, previous, "restart")
        }
    }

    fun observe(context: Context, session: Session?, pulse: Pulse, now: Long, dispatch: Dispatch): Frame? {
        if (session == null) {
            run?.let { current ->
                event(context, "CONTROL", "result=reset")
                cancelPlanned(context, current, "reset_cancel")
                close(context, current, "reset")
            }
            return null
        }
        var previous = run
        if (previous != null && !previous.session.paused && session.anchorMs != previous.session.anchorMs &&
            session.accumulatedMs == 0L) {
            event(context, "CONTROL", "result=restart")
            cancelPlanned(context, previous, "reset_cancel")
            close(context, previous, "restart")
            previous = null
        }
        val reading = session.read(now)
        val current = previous ?: kotlin.run {
            if (session.paused || reading.finished) return null
            val plan = session.plan
            val steps = slots(plan)
            val position = active(session, now)
            val linked = session.accumulatedMs == 0L && position < 1_000L &&
                dispatch.source != "alarm" && dispatch.source != "cold_alarm"
            val value = Run(newId(), steps, session, if (linked) 0 else cursor(steps, position))
            run = value
            val options = SignalOptions.read(context, TimerKind.TABATA)
            WorkoutTrace.open(context, value.id,
                "kind=TABATA version=" + BuildConfig.VERSION_NAME + " prep=" + plan.prepareSeconds + " work=" + plan.workSeconds +
                    " rest=" + plan.restSeconds + " rounds=" + plan.rounds + " linked=" + linked.flag() +
                    " sound=" + options.sound.flag() + " vibration=" + options.vibration.flag() + " voice=" + options.voice.flag())
            if (!linked) event(context, "CONTROL", "result=unlinked_prefix")
            value
        }
        val old = current.session
        current.session = session
        if (session.paused) {
            if (!old.paused) {
                event(context, "CONTROL", "result=pause")
                val stoppedAt = active(session, now)
                val first = current.next
                while (current.next < current.slots.size && current.slots[current.next].activeMs <= stoppedAt)
                    current.next++
                val cancelled = current.next - first
                if (cancelled > SLOT_BUDGET) event(context, "GAP", "result=pause_cancel first=" +
                    current.slots[first].cue + " last=" + current.slots[current.next - 1].cue + " count=$cancelled")
                else for (index in first until current.next) {
                    val slot = current.slots[index]
                    event(context, "DECIDE", "cue=" + slot.cue + " result=pause_cancel")
                }
                cancelPlanned(context, current, "pause_cancel")
            }
            return Frame(current.id, null, false)
        }
        if (old.paused) event(context, "CONTROL", "result=resume")
        val position = active(session, now)
        val begin = current.next
        while (current.next < current.slots.size && current.slots[current.next].activeMs <= position) current.next++
        val selected = selectedIndex(current.slots, begin, current.next, reading, pulse.cues[TimerKind.TABATA])
        val due = current.next - begin
        if (due > 0 || dispatch.source != "handler" || dispatch.elapsedLate > 150L) {
            event(context, "DISPATCH", "src=" + dispatch.source + " e=$now u=" + dispatch.uptime +
                " de=" + dispatch.elapsedLate + " du=" + dispatch.uptimeLate + " held=" + dispatch.held.flag() +
                " lease=" + (dispatch.leaseDeadline ?: -1) + " display=" + dispatch.display +
                " interactive=" + dispatch.interactive.flag() + " idle=" + dispatch.idle.flag() +
                " save=" + dispatch.savePower.flag())
        }
        if (due > SLOT_BUDGET) {
            val first = current.slots[begin]
            val last = current.slots[current.next - 1]
            event(context, "GAP", "first=" + first.cue + " last=" + last.cue + " count=$due selected=" +
                (selected?.let { current.slots[it].cue } ?: "none"))
        } else for (index in begin until current.next) {
            val slot = current.slots[index]
            if (current.planned != index) plan(context, session, slot)
            val result = when {
                index == selected -> "selected"
                due > 1 -> "coalesced"
                else -> "missed"
            }
            event(context, "DECIDE", "cue=" + slot.cue + " result=$result late=" + (now - slot.due(session)))
        }
        val selectedCue = selected?.let { current.slots[it].cue } ?: pulse.cues[TimerKind.TABATA]?.let { cue ->
            val unlinked = code(reading, cue.name.lowercase(java.util.Locale.ROOT))
            event(context, "DECIDE", "cue=$unlinked result=unlinked")
            unlinked
        }
        if (reading.finished) return Frame(current.id, selectedCue, true)
        val next = current.slots.getOrNull(current.next)
        if (next != null && current.planned != current.next) {
            plan(context, session, next)
            current.planned = current.next
        }
        return Frame(current.id, selectedCue, false)
    }

    private fun cursor(slots: List<Slot>, position: Long) =
        slots.indexOfFirst { it.activeMs > position }.let { if (it < 0) slots.size else it }
    private fun Boolean.flag() = if (this) 1 else 0
    private fun plan(context: Context, session: Session, slot: Slot) =
        event(context, "PLAN", "cue=" + slot.cue + " due=" + slot.due(session))

    private fun cancelPlanned(context: Context, value: Run, reason: String) {
        val index = value.planned
        if (index >= value.next) value.slots.getOrNull(index)?.let {
            event(context, "DECIDE", "cue=" + it.cue + " result=$reason")
        }
        value.planned = -1
    }

    internal fun selectedIndex(
        slots: List<Slot>, from: Int, toExclusive: Int, current: Reading, cue: Chime?
    ): Int? {
        if (cue == null) return null
        return (from until toExclusive).lastOrNull { i ->
            val slot = slots[i]
            slot.chime == cue && when (cue) {
                Chime.ZERO, Chime.FINISH -> slot.activeMs == current.phaseStartMs
                Chime.THREE, Chime.TWO, Chime.ONE ->
                    slot.activeMs in current.phaseStartMs..(current.phaseStartMs + current.phaseAgeMs)
                Chime.START -> slot.activeMs == 0L
                else -> false
            }
        }
    }

    fun absent(context: Context) {
        run?.let {
            event(context, "CONTROL", "result=reset")
            cancelPlanned(context, it, "reset_cancel")
            close(context, it, "reset")
        }
    }

    fun duration(context: Context, stage: String, milliseconds: Long) {
        if (milliseconds >= 20L) event(context, "STAGE", "name=$stage ms=$milliseconds")
    }

    fun disabled() { run = null }
}

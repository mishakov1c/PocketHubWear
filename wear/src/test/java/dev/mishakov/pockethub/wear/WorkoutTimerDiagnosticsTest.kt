package dev.mishakov.pockethub.wear

import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class WorkoutTimerDiagnosticsTest {
    @Test fun diagnosticsEnumeratePrepWorkRestAndDoNotInventFinalRest() {
        val plan = TimerPlan(TimerKind.TABATA, 10, 10, 10, 2)
        val slots = WorkoutTimerDiagnostics.slots(plan)
        assertEquals(listOf("PREPARE1_edge", "WORK1_edge", "REST1_edge", "WORK2_edge"),
            slots.filter { it.chime == Chime.ZERO || it.chime == Chime.FINISH }.map { it.cue })
        assertEquals(40_000L, slots.last().activeMs)
        assertEquals(Chime.FINISH, slots.last().chime)
    }

    @Test fun delayedDispatchLinksOnlyTheActualCurrentBeat() {
        val plan = TimerPlan(TimerKind.TABATA, 10, 10, 10, 2)
        val slots = WorkoutTimerDiagnostics.slots(plan)
        val from = slots.indexOfFirst { it.activeMs == 7_000L }
        assertEquals(9, slots.size)
        val end = slots.indexOfFirst { it.activeMs > 10_300L }
        val selected = requireNotNull(WorkoutTimerDiagnostics.selectedIndex(slots, from, end, plan.sample(10_300L), Chime.ZERO))
        assertEquals("PREPARE1_edge", slots[selected].cue)
        assertEquals(listOf("PREPARE1_3"), slots.subList(from, selected).map { it.cue })
        assertNull(WorkoutTimerDiagnostics.selectedIndex(slots, from, end, plan.sample(9_300L), null))
    }

    @Test fun resumeKeepsRunButNewPlanWhilePausedClosesItAndCreatesAnother() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val timer = TimerBank()
        val plan = TimerPlan(TimerKind.TABATA, 10, 10, 10, 2)
        fun observe(now: Long) = WorkoutTimerDiagnostics.observe(app, timer[TimerKind.TABATA],
            timer.drain(now), now, WorkoutTimerDiagnostics.Dispatch(
                "user", -1, -1, now, 0, true, false, false, false, null))
        WorkoutTimerDiagnostics.disabled()
        try {
            timer.start(plan, 10_000L)
            val firstId = requireNotNull(observe(10_000L)).id
            timer.toggle(TimerKind.TABATA, 12_000L, restart = false)
            assertEquals(firstId, observe(12_000L)?.id)
            timer.toggle(TimerKind.TABATA, 13_000L, restart = false)
            assertEquals(firstId, observe(13_000L)?.id)
            timer.toggle(TimerKind.TABATA, 14_000L, restart = false)
            assertEquals(firstId, observe(14_000L)?.id)

            timer.reset(TimerKind.TABATA)
            val nextPlan = TimerPlan(TimerKind.TABATA, 15, 15, 10, 3)
            timer.start(nextPlan, 15_000L)
            assertEquals(nextPlan, timer[TimerKind.TABATA]?.plan)
            WorkoutTimerDiagnostics.explicitStart(app)
            assertNull(WorkoutTimerDiagnostics.currentId())
            assertNotEquals(firstId, requireNotNull(observe(15_000L)).id)
        } finally {
            WorkoutTimerDiagnostics.disabled()
        }
    }
}

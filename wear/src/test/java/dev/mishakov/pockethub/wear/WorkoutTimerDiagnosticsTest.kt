package dev.mishakov.pockethub.wear

import org.junit.Assert.*
import org.junit.Test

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
        val end = slots.indexOfFirst { it.activeMs > 9_300L }
        val selected = requireNotNull(WorkoutTimerDiagnostics.selectedIndex(slots, from, end, plan.sample(9_300L), Chime.ONE))
        assertEquals("PREPARE1_1", slots[selected].cue)
        assertEquals(listOf("PREPARE1_3", "PREPARE1_2"), slots.subList(from, selected).map { it.cue })
        assertNull(WorkoutTimerDiagnostics.selectedIndex(slots, from, end, plan.sample(9_300L), null))
    }
}

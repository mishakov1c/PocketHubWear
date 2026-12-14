package dev.mishakov.pockethub.wear

import org.junit.Assert.*
import org.junit.Test

class TimerTest {
    private val t = Preset.TABATA_8
    private val p = Preset.POMODORO_25

    @Test fun tabataStartsAfterPreparationAndEndsWithoutExtraRest() {
        for (preset in listOf(t, Preset.TABATA_4)) {
            assertEquals(Phase.PREPARE, preset.sample(9_999L).phase)
            assertEquals(1L, preset.sample(9_999L).seconds)
            repeat(preset.rounds) { index ->
                val workStart = 10_000L + index * 30_000L
                val work = preset.sample(workStart)
                assertEquals(Phase.WORK, work.phase)
                assertEquals(index + 1, work.round)
                assertEquals(20_000L, work.remainingMs)
                assertEquals(1L, preset.sample(workStart + 19_999L).remainingMs)
                val next = preset.sample(workStart + 20_000L)
                if (index + 1 < preset.rounds) {
                    assertEquals(Phase.REST, next.phase)
                    assertEquals(10L, next.seconds)
                } else {
                    assertTrue(next.finished)
                    assertEquals(0L, next.seconds)
                    assertNull(next.nextTickMs)
                    assertTrue(preset.sample(Long.MAX_VALUE).finished)
                }
            }
        }
    }

    @Test fun pomodoroUsesLongRestInsteadOfShortRestAfterFourthInterval() {
        fun checkPreset(preset: Preset, work: Int, rest: Int, longRest: Int) {
            var elapsed = 0L
            repeat(8) { i ->
                val start = preset.sample(elapsed)
                assertEquals(Phase.WORK, start.phase)
                assertEquals(1 + i % 4, start.round)
                assertEquals(work * 60L, start.seconds)
                elapsed += work * 60_000L
                val end = preset.sample(elapsed)
                assertEquals(if (i % 4 == 3) Phase.LONG_REST else Phase.REST, end.phase)
                val minutes = if (i % 4 == 3) longRest else rest
                assertEquals(minutes * 60L, end.seconds)
                elapsed += minutes * 60_000L
            }
        }
        checkPreset(p, 25, 5, 15)
        checkPreset(Preset.POMODORO_10, 10, 2, 5)
    }

    @Test fun longSleepAndLateFramesDoNotShiftDeadlines() {
        val cycle = (25 * 4 + 5 * 3 + 15) * 60_000L
        val delayed = p.sample(50_000 * cycle + 25 * 60_000L + 1_234L)
        assertEquals(Phase.REST, delayed.phase)
        assertEquals(5 * 60_000L - 1_234L, delayed.remainingMs)
        assertEquals(766L, delayed.nextTickMs)
        assertEquals(1_000L, t.sample(1_000L).nextTickMs)
        assertEquals(1L, t.sample(9_999L).nextTickMs)
    }

    @Test fun pauseResumeFreezesMillisecondRemainderAcrossMultiplePauses() {
        val original = Session(t, 12_345L)
        val paused = original.pause(22_346L)
        assertTrue(paused.paused)
        assertEquals(19_999L, paused.read(60_000L).remainingMs)
        assertSame(paused, paused.pause(70_000L))
        val resumed = paused.resume(100_000L)
        assertSame(resumed, resumed.resume(110_000L))
        val secondPause = resumed.pause(119_998L)
        assertEquals(1L, secondPause.read(130_000L).remainingMs)
        val final = secondPause.resume(180_000L)
        assertEquals(Phase.WORK, final.read(180_000L).phase)
        assertEquals(Phase.REST, final.read(180_001L).phase)
    }

    @Test fun pauseAtBoundarySelectsNextPhaseAndCannotRestartCompletedTimer() {
        val paused = Session(t, 0).pause(10_000)
        assertEquals(Phase.WORK, paused.read(50_000).phase)
        assertEquals(20_000L, paused.read(50_000).remainingMs)
        val bank = TimerBank()
        bank.start(t, 0)
        bank.toggle(t.kind, 240_000, restart = false)
        val done = requireNotNull(bank[t.kind])
        assertTrue(done.read(240_000).finished)
        assertFalse(done.paused)
        bank.toggle(t.kind, 240_050, restart = true)
        assertEquals(Phase.PREPARE, bank[t.kind]?.read(240_050)?.phase)
    }

    @Test fun noVibrationOnFirstFrameSamePhaseOrStaleTransition() {
        val before = t.sample(9_900L)
        val next = t.sample(10_002L)
        assertFalse(next.signalAfter(null))
        assertTrue(next.signalAfter(before))
        assertFalse(t.sample(10_500).signalAfter(next))
        assertFalse(t.sample(11_000).signalAfter(before))
        assertTrue(t.sample(240_000L).signalAfter(t.sample(239_990L)))
        assertFalse(t.sample(250_000L).signalAfter(t.sample(239_990L)))
    }

    @Test fun resetAndPauseDoNotAffectOtherModeOrSilentlyReplacePreset() {
        val bank = TimerBank()
        bank.start(t, 0)
        bank.start(p, 5_000)
        bank.start(Preset.TABATA_4, 10_000)
        assertSame(t, bank[t.kind]?.preset)
        bank.toggle(t.kind, 15_000, restart = false)
        assertTrue(requireNotNull(bank[t.kind]).paused)
        bank.reset(t.kind)
        assertNull(bank[t.kind])
        val other = requireNotNull(bank[p.kind])
        assertFalse(other.paused)
        assertEquals(25 * 60_000L - 15_000, other.read(20_000).remainingMs)
        bank.start(Preset.TABATA_4, 21_000)
        assertSame(Preset.TABATA_4, bank[t.kind]?.preset)
    }
}

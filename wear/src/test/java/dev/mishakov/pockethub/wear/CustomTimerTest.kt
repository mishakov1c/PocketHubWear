package dev.mishakov.pockethub.wear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomTimerTest {
    @Test fun tabataWithOptionalStagesSkippedStillCountsEveryRound() {
        val plan = TimerPlan(TimerKind.TABATA, 0, 13, 0, 3)
        assertEquals(39_000L, plan.tabataLengthMs)
        for (round in 1..3) {
            val start = (round - 1) * 13_000L
            val reading = plan.sample(start)
            assertEquals(Phase.WORK, reading.phase)
            assertEquals(round, reading.round)
            assertEquals(13_000L, reading.remainingMs)
            assertEquals(1L, plan.sample(start + 12_999L).remainingMs)
        }
        assertEquals(Phase.FINISHED, plan.sample(39_000L).phase)
        val withRest = plan.copy(prepareSeconds = 11, restSeconds = 17)
        assertEquals(Phase.PREPARE, withRest.sample(0).phase)
        assertEquals(Phase.WORK, withRest.sample(11_000L).phase)
        assertEquals(Phase.REST, withRest.sample(24_000L).phase)
        assertEquals(84_000L, withRest.tabataLengthMs)
        assertEquals(Phase.FINISHED, withRest.sample(84_000L).phase)
    }

    @Test fun pomodoroCustomMinutesAndFourthLongBreakRepeat() {
        val plan = TimerPlan(TimerKind.POMODORO, 0, 60, 120, 4, 180)
        assertEquals(Phase.REST, plan.sample(60_000L).phase)
        assertEquals(2, plan.sample(180_000L).round)
        assertEquals(Phase.LONG_REST, plan.sample(600_000L).phase)
        assertEquals(4, plan.sample(779_999L).round)
        assertEquals(Phase.WORK, plan.sample(780_000L).phase)
        assertEquals(1, plan.sample(99_000_000_001L * 780L).round)
    }

    @Test fun planRangesAndPreferencesValidationRejectUnsupportedValues() {
        val t = TimerPlan(TimerKind.TABATA, 60, 600, 600, 64)
        assertEquals(76_260_000L, t.tabataLengthMs)
        for (invalid in listOf(
            { t.copy(prepareSeconds = 1) }, { t.copy(prepareSeconds = 61) },
            { t.copy(workSeconds = 0) }, { t.copy(workSeconds = 9) }, { t.copy(workSeconds = 601) },
            { t.copy(restSeconds = 9) }, { t.copy(rounds = 0) }, { t.copy(rounds = 65) },
            { t.copy(longRestSeconds = 1) },
            { Preset.POMODORO_25.plan.copy(restSeconds = 0) },
            { Preset.POMODORO_25.plan.copy(longRestSeconds = 61) },
            { Preset.POMODORO_25.plan.copy(workSeconds = 7_260) },
            { Preset.POMODORO_25.plan.copy(rounds = 5) }
        )) {
            assertThrows(IllegalArgumentException::class.java) { invalid() }
        }
        val encoded = CustomPresets.encode(t)
        assertEquals(t, CustomPresets.decode(TimerKind.TABATA, encoded))
        assertNull(CustomPresets.decode(TimerKind.POMODORO, encoded))
        for (invalid in listOf(null, "", "2:TABATA:60:600:600:64:0", "1:TABATA:60:600:600:64:0:x",
            "1:TABATA:60:99999:600:64:0", "1:TABATA:60:+600:600:64:0", "1:TABATA:60:9:600:64:0")) {
            assertNull(CustomPresets.decode(TimerKind.TABATA, invalid))
        }
        assertEquals(10, CustomTimerField.PREPARE.step(0, 1))
        assertEquals(0, CustomTimerField.PREPARE.step(10, -1))
        assertEquals(10, CustomTimerField.WORK.step(10, -1))
        assertEquals(64, CustomTimerField.ROUNDS.step(64, 1))
    }

    @Test fun runKeepsAPlanAcrossPauseResumeAndFinishRestart() {
        val bank = TimerBank()
        val first = TimerPlan(TimerKind.TABATA, 0, 19, 0, 1)
        val customPomodoro = TimerPlan(TimerKind.POMODORO, 0, 360, 120, 4, 240)
        bank.start(first, 1_000L)
        bank.start(customPomodoro, 2_000L)
        bank.start(first.copy(workSeconds = 200), 3_000L)
        bank.toggle(TimerKind.TABATA, 2_000L, restart = false)
        val paused = requireNotNull(bank[TimerKind.TABATA])
        assertSame(first, paused.plan)
        assertTrue(paused.paused)
        assertEquals(18_000L, paused.read(100_000L).remainingMs)
        bank.toggle(TimerKind.TABATA, 100_000L, restart = false)
        assertTrue(requireNotNull(bank[TimerKind.TABATA]).read(118_000L).finished)
        bank.toggle(TimerKind.TABATA, 119_000L, restart = true)
        assertSame(first, bank[TimerKind.TABATA]?.plan)
        assertNotEquals(Preset.TABATA_8.plan, first)
        assertSame(customPomodoro, bank[TimerKind.POMODORO]?.plan)
        bank.reset(TimerKind.TABATA)
        assertNull(bank[TimerKind.TABATA])
        assertFalse(requireNotNull(bank[TimerKind.POMODORO]).read(119_001L).finished)
    }
}

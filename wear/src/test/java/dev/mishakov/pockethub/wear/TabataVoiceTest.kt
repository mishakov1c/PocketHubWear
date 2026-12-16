package dev.mishakov.pockethub.wear

import android.app.Application
import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class TabataVoiceTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val kind = TimerKind.TABATA

    @Test fun allEightRoundsAnnounceOnlyTheNextRealPhaseAtFinalSecond() {
        val bank = TimerBank()
        bank.start(Preset.TABATA_8, 0L)
        val trace = (0L..240L).associateWith { bank.drain(it * 1_000L) }
        val expected = ((0L..7L).associate { 9L + it * 30L to Phase.WORK } +
            (0L..6L).associate { 29L + it * 30L to Phase.REST }).toSortedMap()
        assertEquals(expected, trace.mapNotNull { (t, pulse) ->
            pulse.tabataVoicePhase?.let { t to it }
        }.toMap())
        for (t in expected.keys) {
            assertEquals(Chime.THREE, trace.getValue(t - 2).cues[kind])
            assertEquals(Chime.TWO, trace.getValue(t - 1).cues[kind])
            assertEquals(Chime.ONE, trace.getValue(t).cues[kind])
            assertEquals(Chime.ZERO, trace.getValue(t + 1).cues[kind])
            assertNull(trace.getValue(t + 1).tabataVoicePhase)
        }
        assertEquals(Chime.ONE, trace.getValue(239).cues[kind])
        assertEquals(Chime.FINISH, trace.getValue(240).cues[kind])
        assertNull(trace.getValue(240).tabataVoicePhase)
        // A no-recovery plan never pretends there is a rest interval.
        val noRest = TimerBank()
        noRest.start(TimerPlan(kind, 0, 10, 0, 2), 0L)
        assertNull(noRest.drain(0).tabataVoicePhase)
        assertEquals(Phase.WORK, noRest.drain(9_000).tabataVoicePhase)
        assertNull(noRest.drain(19_000).tabataVoicePhase)
    }

    @Test fun lateWakePauseResumeAndResetNeverRepeatASpokenCue() {
        val bank = TimerBank()
        bank.start(Preset.TABATA_4, 0L)
        assertNull(bank.drain(0).tabataVoicePhase)
        assertNull(bank.drain(9_900L).tabataVoicePhase)
        assertNull(bank.drain(10_000L).tabataVoicePhase)
        assertEquals(Phase.REST, bank.drain(29_000L).tabataVoicePhase)
        assertNull(bank.drain(29_100L).tabataVoicePhase)
        bank.toggle(kind, 29_200L, restart = false)
        assertNull(bank.drain(39_000L).tabataVoicePhase)
        bank.toggle(kind, 39_000L, restart = false)
        assertNull(bank.drain(39_000L).tabataVoicePhase)
        bank.reset(kind)
        assertNull(bank.drain(41_000L).tabataVoicePhase)
    }

    @Test fun legacySoundAndVibrationPersistAndOnlyTabataCanOptIn() {
        app.getSharedPreferences(SignalOptions.FILE, Context.MODE_PRIVATE).edit()
            .putBoolean("TABATA_sound", false).putBoolean("TABATA_buzz", true).commit()
        assertEquals(SignalOptions(false, true, false), SignalOptions.read(app, kind))
        SignalOptions(false, true, true).save(app, kind)
        assertEquals(SignalOptions(false, true, true), SignalOptions.read(app, kind))
        SignalOptions(true, false, true).save(app, TimerKind.POMODORO)
        assertEquals(SignalOptions(true, false, false), SignalOptions.read(app, TimerKind.POMODORO))
    }
}

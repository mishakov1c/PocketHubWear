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

    @Test fun allEightRoundsAnnounceOnlyTheNewPhaseAtTheBoundary() {
        val bank = TimerBank()
        bank.start(Preset.TABATA_8, 0L)
        val trace = (0L..240L).associateWith { bank.drain(it * 1_000L) }
        val expected = ((0L..7L).associate { 10L + it * 30L to Phase.WORK } +
            (0L..6L).associate { 30L + it * 30L to Phase.REST }).toSortedMap()
        assertEquals(expected, trace.mapNotNull { (t, pulse) ->
            pulse.tabataVoicePhase?.let { t to it }
        }.toMap())
        for (t in expected.keys) {
            assertEquals(Chime.THREE, trace.getValue(t - 3).cues[kind])
            assertTrue(trace.getValue(t - 2).cues.isEmpty())
            assertTrue(trace.getValue(t - 1).cues.isEmpty())
            assertEquals(Chime.ZERO, trace.getValue(t).cues[kind])
            assertTrue(trace.getValue(t + 1).cues.isEmpty())
        }
        assertEquals(Chime.THREE, trace.getValue(237).cues[kind])
        assertTrue(trace.getValue(238).cues.isEmpty())
        assertTrue(trace.getValue(239).cues.isEmpty())
        assertEquals(Chime.FINISH, trace.getValue(240).cues[kind])
        assertNull(trace.getValue(240).tabataVoicePhase)
        // A no-recovery plan never pretends there is a rest interval.
        val noRest = TimerBank()
        noRest.start(TimerPlan(kind, 0, 10, 0, 2), 0L)
        assertNull(noRest.drain(0).tabataVoicePhase)
        assertNull(noRest.drain(9_000).tabataVoicePhase)
        assertEquals(Phase.WORK, noRest.drain(10_000).tabataVoicePhase)
        assertNull(noRest.drain(19_000).tabataVoicePhase)
    }

    @Test fun lateWakePauseResumeAndResetNeverRepeatASpokenCue() {
        val bank = TimerBank()
        bank.start(Preset.TABATA_4, 0L)
        assertNull(bank.drain(0).tabataVoicePhase)
        assertNull(bank.drain(9_900L).tabataVoicePhase)
        assertEquals(Phase.WORK, bank.drain(10_000L).tabataVoicePhase)
        assertNull(bank.drain(29_000L).tabataVoicePhase)
        bank.toggle(kind, 29_200L, restart = false)
        assertNull(bank.drain(39_000L).tabataVoicePhase)
        bank.toggle(kind, 39_000L, restart = false)
        assertNull(bank.drain(39_000L).tabataVoicePhase)
        assertEquals(Phase.REST, bank.drain(39_800L).tabataVoicePhase)
        assertNull(bank.drain(39_800L).tabataVoicePhase)
        bank.toggle(kind, 39_900L, restart = false)
        bank.toggle(kind, 40_900L, restart = false)
        assertNull(bank.drain(40_900L).tabataVoicePhase)
        bank.reset(kind)
        assertNull(bank.drain(41_000L).tabataVoicePhase)
    }

    @Test fun checkpointAndDelayedWakeOnlyAnnounceTheCurrentFreshPhase() {
        val session = Session(Preset.TABATA_4, 0L)
        val bank = TimerBank()
        bank.restore(listOf(session), 7_000L)
        assertNull(bank.drain(7_400L).tabataVoicePhase)
        assertEquals(Phase.WORK, bank.drain(11_300L).tabataVoicePhase)
        bank.restore(listOf(session), 11_300L)
        assertTrue(bank.drain(11_400L).cues.isEmpty())
        assertEquals(Phase.REST, bank.drain(60_300L).tabataVoicePhase)
        assertTrue(bank.drain(60_350L).cues.isEmpty())
        assertTrue(bank.drain(73_000L).cues.isEmpty())
        val finish = bank.drain(120_400L)
        assertEquals(Chime.FINISH, finish.cues[kind])
        assertNull(finish.tabataVoicePhase)
        assertTrue(bank.drain(120_500L).cues.isEmpty())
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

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

    @Test fun voiceOnlyAtCurrentWorkAndRestBoundary() {
        val bank = TimerBank()
        bank.start(Preset.TABATA_4, 10_000L)
        assertNull(bank.drain(10_000L).tabataVoicePhase)
        assertEquals(Chime.THREE, bank.drain(17_000L).cues[kind])
        assertNull(bank.drain(17_250L).tabataVoicePhase)
        assertEquals(Phase.WORK, bank.drain(20_000L).tabataVoicePhase)
        assertNull(bank.drain(20_250L).tabataVoicePhase)
        assertEquals(Phase.REST, bank.drain(40_000L).tabataVoicePhase)
        assertNull(bank.drain(51_500L).tabataVoicePhase)
        bank.toggle(kind, 51_700L, restart = false)
        assertNull(bank.drain(70_000L).tabataVoicePhase)
        bank.toggle(kind, 70_000L, restart = false)
        assertNull(bank.drain(70_000L).tabataVoicePhase)
        bank.reset(kind)
        assertNull(bank.drain(71_000L).tabataVoicePhase)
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

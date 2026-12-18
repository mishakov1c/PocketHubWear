package dev.mishakov.pockethub.wear

import android.media.AudioAttributes
import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAudioTrack
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "ru-rRU-sw192dp-w192dp-h192dp-round-watch-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class TimerAudioDiagnosticTest {
    @Test fun suppressedAndCoalescedCuesKeepTheirOwnOrigin() {
        val app = RuntimeEnvironment.getApplication()
        val routes = mutableListOf<Triple<TimerKind, Chime, String>>()
        val record: (TimerKind, Chime, String) -> Unit = { kind, cue, fields ->
            routes += Triple(kind, cue, fields)
        }
        val alerts = TimerAlerts(app)
        SignalOptions(sound = false, vibration = false).save(app, TimerKind.TABATA)
        alerts.play(mapOf(TimerKind.TABATA to Chime.ONE), Phase.REST, record)
        assertEquals(listOf(Triple(TimerKind.TABATA, Chime.ONE, "result=muted")), routes)
        routes.clear()
        SignalOptions(sound = true, vibration = false, voice = true).save(app, TimerKind.TABATA)
        alerts.play(mapOf(TimerKind.TABATA to Chime.ZERO), Phase.REST, record)
        assertEquals(listOf(Triple(TimerKind.TABATA, Chime.ZERO, "result=voice-zero")), routes)
        routes.clear()
        SignalOptions(sound = true, vibration = false).save(app, TimerKind.POMODORO)
        val pcm = mutableListOf<Pair<Int, Int>>()
        val tap = ShadowAudioTrack.OnAudioDataWrittenListener { track, bytes, _ ->
            pcm += track.audioAttributes.usage to bytes.size
        }
        ShadowAudioTrack.addAudioDataListener(tap)
        try {
            alerts.play(linkedMapOf(TimerKind.TABATA to Chime.TWO, TimerKind.POMODORO to Chime.CHANGE), null, record)
            assertEquals(listOf(Triple(TimerKind.TABATA, Chime.TWO, "result=coalesced winner=POMODORO")),
                routes.filter { it.first == TimerKind.TABATA })
            val expected = Chime.CHANGE.pattern.pcm().size
            assertEquals(listOf(AudioAttributes.USAGE_ALARM to expected), pcm)
            val output = routes.filter { it.first == TimerKind.POMODORO && it.second == Chime.CHANGE }
            val attempt = output.single { it.third.startsWith("result=attempt") }.third.substringAfter("a=").substringBefore(" ")
            assertTrue(output.any { it.third == "result=write a=$attempt n=$expected want=$expected" })
            assertTrue(output.any { it.third == "result=submitted a=$attempt frames=${expected / 2}" })
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
            assertTrue(routes.any { (kind, cue, fields) ->
                kind == TimerKind.POMODORO && cue == Chime.CHANGE &&
                    (fields.startsWith("result=short-head a=$attempt ") || fields.startsWith("result=frames-consumed a=$attempt "))
            })
        } finally { ShadowAudioTrack.removeAudioDataListener(tap) }
    }

    @Test fun diagnosticsAreExceptionSafeAndNeverCopyExceptionText() {
        val safe = AudioCueDiagnostic(TimerKind.TABATA, Chime.ONE) { _, _, _ -> throw IllegalStateException("observer") }
        assertTrue(safe.attempt("voice") > 0)
        safe.result("marker")
        safe.failure("play", IllegalArgumentException("do not export this"), 17)

        val values = mutableListOf<String>()
        val observed = AudioCueDiagnostic(TimerKind.POMODORO, Chime.CHANGE) { kind, cue, fields ->
            assertEquals(TimerKind.POMODORO, kind)
            assertEquals(Chime.CHANGE, cue)
            values += fields
        }
        val voice = observed.attempt("voice")
        val tone = observed.attempt("tone")
        val fallback = observed.attempt("fallback")
        observed.failure("play", IllegalStateException("secret source path"), fallback)
        assertNotEquals(voice, tone)
        assertNotEquals(tone, fallback)
        assertEquals("result=exception a=$fallback at=play type=IllegalStateException", values.last())
        assertFalse(values.any { it.contains("secret") })
    }
}

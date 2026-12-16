package dev.mishakov.pockethub.wear

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TimerTraceTest {
    @Test fun defaultOffBoundedOnlyWhenOptedInAndCanBeErased() {
        val ctx = RuntimeEnvironment.getApplication()
        TimerTrace.clear(ctx)
        assertFalse(TimerTrace.enabled(ctx))
        TimerTrace.record(ctx, TimerTrace.Event.TICK, "never-captured")
        assertTrue(TimerTrace.report(ctx).isBlank())
        TimerTrace.begin(ctx)
        assertTrue(TimerTrace.enabled(ctx))
        assertTrue(TimerTrace.report(ctx).contains("tts=none"))
        repeat(820) {
            TimerTrace.record(ctx, TimerTrace.Event.TICK, "r=$it left=990")
        }
        TimerTrace.record(ctx, TimerTrace.Event.AUDIO, "rejected\nmultiline")
        val snapshot = TimerTrace.report(ctx)
        assertEquals(560, snapshot.lineSequence().count { it.isNotBlank() })
        assertFalse(snapshot.contains("r=0 "))
        assertTrue(snapshot.contains("r=819 left=990"))
        assertFalse(snapshot.contains("multiline"))
        TimerTrace.stop(ctx)
        TimerTrace.record(ctx, TimerTrace.Event.TICK, "after-stop")
        assertEquals(snapshot, TimerTrace.report(ctx))
        TimerTrace.clear(ctx)
        assertTrue(TimerTrace.report(ctx).isBlank())
    }
}

package dev.mishakov.pockethub.wear

import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration

private fun advanceHold(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

private fun View.sendTouch(action: Int, x: Float = 4f) {
    val now = SystemClock.uptimeMillis()
    val event = MotionEvent.obtain(now, now, action, x, 4f, 0)
    try {
        assertTrue(dispatchTouchEvent(event))
    } finally {
        event.recycle()
    }
}

internal fun WearActivity.holdReset() {
    val button = requireViewById<View>(R.id.reset)
    button.sendTouch(MotionEvent.ACTION_DOWN)
    advanceHold(1_000)
    button.sendTouch(MotionEvent.ACTION_UP)
    assertNull(findViewById<View>(R.id.reset))
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 36], qualifiers = "ru-rRU-sw192dp-w192dp-h192dp-round-watch-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class TimerResetTest {
    private val bank get() = TimerService.timers

    @Before fun setup() {
        enableWatchBack()
        clear()
    }

    @After fun clear() { TimerKind.entries.forEach { bank.reset(it) } }

    private fun WearActivity.resetButton() = requireViewById<View>(R.id.reset)
    private fun WearActivity.open(kind: TimerKind) {
        val id = if (kind == TimerKind.TABATA) R.id.first else R.id.second
        assertTrue(requireViewById<View>(id).performClick())
    }

    @Test fun runningAndPausedRequireAFullSecondAndLeaveOtherTimerAlone() {
        for (kind in TimerKind.entries) for (paused in listOf(false, true)) {
            val now = SystemClock.elapsedRealtime()
            bank.start(Preset.TABATA_8, now)
            bank.start(Preset.POMODORO_25, now)
            val other = TimerKind.entries.single { it != kind }
            val otherSession = bank[other]
            val ui = Robolectric.buildActivity(WearActivity::class.java).setup()
            with(ui.get()) {
                open(kind)
                if (paused) assertTrue(requireViewById<View>(R.id.toggle).performClick())
                val session = requireNotNull(bank[kind])
                assertEquals(paused, session.paused)
                val button = resetButton()
                assertEquals(getString(R.string.hold_reset), button.contentDescription)
                assertTrue(button.performClick())
                button.sendTouch(MotionEvent.ACTION_DOWN)
                advanceHold(999)
                assertSame(session, bank[kind])
                button.sendTouch(MotionEvent.ACTION_UP)
                advanceHold(20)
                assertSame(session, bank[kind])
                button.sendTouch(MotionEvent.ACTION_DOWN)
                advanceHold(999)
                assertSame(session, bank[kind])
                advanceHold(1)
                assertNull(bank[kind])
                assertSame(otherSession, bank[other])
                assertNull(findViewById<View>(R.id.reset))
                button.sendTouch(MotionEvent.ACTION_UP)
                assertNull(bank[kind])
            }
            ui.pause().stop().destroy()
            clear()
        }
    }

    @Test fun leavingButtonOrLosingTheScreenCancelsWithoutResetting() {
        bank.start(Preset.TABATA_8, SystemClock.elapsedRealtime())
        val before = requireNotNull(bank[TimerKind.TABATA])
        val ui = Robolectric.buildActivity(WearActivity::class.java).setup()
        with(ui.get()) {
            open(TimerKind.TABATA)
            fun interrupted(cancel: () -> Unit) {
                resetButton().sendTouch(MotionEvent.ACTION_DOWN)
                advanceHold(800)
                cancel()
                advanceHold(300)
                assertSame(before, bank[TimerKind.TABATA])
            }
            interrupted { resetButton().sendTouch(MotionEvent.ACTION_CANCEL) }
            interrupted { resetButton().sendTouch(MotionEvent.ACTION_MOVE, -1f) }
            interrupted { onWindowFocusChanged(false) }
            onWindowFocusChanged(true)
            interrupted { updateAmbient(Dim(true, true)) }
            updateAmbient(null)
            interrupted { ui.pause() }
            ui.resume()
            interrupted { watchBack() }
            open(TimerKind.TABATA)
            holdReset()
            assertNull(bank[TimerKind.TABATA])
        }
        ui.pause().stop().destroy()
    }

    @Test fun finishedSessionResetsWithASingleTap() {
        bank.start(Preset.TABATA_4, SystemClock.elapsedRealtime() - Preset.TABATA_4.plan.tabataLengthMs - 1)
        val ui = Robolectric.buildActivity(WearActivity::class.java).setup()
        with(ui.get()) {
            open(TimerKind.TABATA)
            assertEquals(getString(R.string.reset), resetButton().contentDescription)
            assertTrue(resetButton().performClick())
            assertNull(bank[TimerKind.TABATA])
            assertNotNull(findViewById<View>(R.id.custom))
        }
        ui.pause().stop().destroy()
    }
}

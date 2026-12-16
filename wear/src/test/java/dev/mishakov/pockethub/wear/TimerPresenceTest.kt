package dev.mishakov.pockethub.wear

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlarmManager
import java.time.Duration
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35, 36], qualifiers = "ru-rRU-sw192dp-w192dp-h192dp-round-watch-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class TimerPresenceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val timers get() = TimerService.timers

    @Before fun prepare() {
        enableWatchBack()
        if (Build.VERSION.SDK_INT >= 33) shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app).grantPermissions(app.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        TimerKind.entries.forEach { timers.reset(it) }
        TimerService.sync(app, TimerKind.TABATA)
    }

    @After fun cleanup() {
        TimerKind.entries.forEach { timers.reset(it) }
        TimerService.sync(app, TimerKind.TABATA)
        manager.cancelAll()
    }

    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun WearActivity.press(id: Int) = assertTrue(requireViewById<View>(id).performClick())
    private fun WearActivity.label(id: Int) = requireViewById<TextView>(id).text.toString()
    private fun nextCommand() = checkNotNull(shadowOf(app).nextStartedService).also {
        assertEquals(TimerService::class.java.name, it.component?.className)
    }
    private fun current() = requireNotNull(OngoingActivity.recoverOngoingActivity(app))

    @Test fun systemCountdownSurvivesHomeAndReturnsOnlyByExplicitTap() {
        val ui = Robolectric.buildActivity(WearActivity::class.java).setup()
        val activity = ui.get()
        activity.press(R.id.second)
        activity.press(R.id.second)
        val service = Robolectric.buildService(TimerService::class.java).create()
        service.get().onStartCommand(nextCommand(), 0, 1)
        val ongoing = current()
        assertEquals(TimerNotice.ID, ongoing.notificationId)
        assertEquals(app.getString(R.string.pomodoro), ongoing.title)
        val text = requireNotNull(ongoing.status)
        val part = text.getPart("left") as Status.TimerPart
        assertTrue(part.isCountDown)
        assertFalse(part.isPaused)
        val start = SystemClock.elapsedRealtime()
        assertEquals(timers[TimerKind.POMODORO]!!.read(start).remainingMs, part.timeZeroMillis - start)
        val intent = shadowOf(ongoing.touchIntent).savedIntent
        assertEquals(WearActivity::class.java.name, intent.component?.className)
        assertEquals(TimerKind.POMODORO, TimerNotice.target(intent))
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
        assertNull(manager.activeNotifications.single().notification.fullScreenIntent)
        activity.watchBack()
        assertNotNull(activity.findViewById<View>(R.id.wallet))
        ui.pause().stop()
        advance(3_000)
        assertNull(shadowOf(app).nextStartedActivity)
        assertNotEquals(text.getText(app, start), text.getText(app, start + 3_000))
        ui.restart().start().newIntent(intent).resume()
        assertEquals("09:57", activity.label(R.id.clock))
        assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        activity.press(R.id.reset)
        service.destroy()
        assertNull(OngoingActivity.recoverOngoingActivity(app))
        assertTrue(manager.activeNotifications.isEmpty())
        ui.pause().stop().destroy()
    }

    @Test fun pausedOngoingHasFrozenStatusAndNeverResumesWithoutTheUser() {
        val ui = Robolectric.buildActivity(WearActivity::class.java).setup()
        val activity = ui.get()
        activity.press(R.id.first)
        activity.press(R.id.first)
        val service = Robolectric.buildService(TimerService::class.java).create()
        service.get().onStartCommand(nextCommand(), 0, 1)
        advance(2_000)
        activity.press(R.id.toggle)
        service.destroy()
        val pausedId = TimerNotice.pausedId(TimerKind.TABATA)
        val ongoing = requireNotNull(OngoingActivity.recoverOngoingActivity(app, pausedId))
        assertEquals(pausedId, ongoing.notificationId)
        val timestamp = SystemClock.elapsedRealtime()
        assertEquals("На паузе · 00:08", ongoing.status!!.getText(app, timestamp).toString())
        assertEquals(ongoing.status!!.getText(app, timestamp).toString(),
            ongoing.status!!.getText(app, timestamp + 12_000).toString())
        val paused = manager.activeNotifications.single().notification
        assertNotEquals(0, paused.flags and Notification.FLAG_ONGOING_EVENT)
        assertNull(paused.fullScreenIntent)
        assertEquals(0, paused.flags and Notification.FLAG_AUTO_CANCEL)
        assertEquals("На паузе · 00:08", paused.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        ui.pause().stop().destroy()
        advance(12_000)
        assertNull(shadowOf(app).nextStartedActivity)
        val reopen = shadowOf(ongoing.touchIntent).savedIntent
        val ui2 = Robolectric.buildActivity(WearActivity::class.java, reopen).setup()
        assertEquals("00:08", ui2.get().label(R.id.clock))
        assertTrue(timers[TimerKind.TABATA]!!.paused)
        assertNull(shadowOf(app).nextStartedService)
        ui2.get().press(R.id.toggle)
        assertTrue(manager.activeNotifications.isEmpty())
        val second = Robolectric.buildService(TimerService::class.java).create()
        second.get().onStartCommand(nextCommand(), 0, 1)
        assertEquals(TimerKind.TABATA, TimerNotice.target(shadowOf(current().touchIntent).savedIntent))
        advance(238_000)
        assertNull(OngoingActivity.recoverOngoingActivity(app))
        assertTrue(manager.activeNotifications.isEmpty())
        second.destroy()
        ui2.pause().stop().destroy()
    }

    @Test fun nearestPhaseUsesOneOngoingAndSwitchesBackOnReset() {
        val ui = Robolectric.buildActivity(WearActivity::class.java).setup()
        val activity = ui.get()
        activity.press(R.id.second)
        activity.press(R.id.first)
        val service = Robolectric.buildService(TimerService::class.java).create()
        service.get().onStartCommand(nextCommand(), 0, 1)
        assertEquals(TimerKind.POMODORO, TimerNotice.target(shadowOf(current().touchIntent).savedIntent))
        activity.watchBack()
        activity.press(R.id.first)
        activity.press(R.id.second)
        assertNull(shadowOf(app).nextStartedService) // A live service advances atomically with the UI action.
        assertEquals(1, manager.activeNotifications.size)
        assertEquals(TimerKind.TABATA, TimerNotice.target(shadowOf(current().touchIntent).savedIntent))
        advance(10_000)
        assertEquals(TimerKind.TABATA, TimerNotice.target(shadowOf(current().touchIntent).savedIntent))
        assertTrue(current().status!!.getText(app, SystemClock.elapsedRealtime()).contains(app.getString(R.string.work)))
        activity.press(R.id.reset)
        assertNull(shadowOf(app).nextStartedService)
        assertEquals(1, manager.activeNotifications.size)
        assertEquals(TimerKind.POMODORO, TimerNotice.target(shadowOf(current().touchIntent).savedIntent))
        timers.reset(TimerKind.POMODORO)
        TimerService.sync(app, TimerKind.POMODORO)
        service.destroy()
        ui.pause().stop().destroy()
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-sw160dp-w160dp-h160dp-round-watch-xhdpi")
    fun lowPowerUsesAnAbsoluteTargetAndRestoresTheRealPhaseOnWake() {
        val ui = Robolectric.buildActivity(WearActivity::class.java).setup()
        val activity = ui.get()
        with(activity) {
            press(R.id.first)
            press(R.id.second)
            updateAmbient(Dim(lowBit = true, burnIn = true))
            assertEquals("Finish at", label(R.id.phase))
            assertEquals(View.INVISIBLE, requireViewById<View>(R.id.actions).visibility)
            val clock = requireViewById<TextView>(R.id.clock)
            val face = requireViewById<TimerFace>(R.id.timer_face)
            val size = (resources.configuration.screenWidthDp * resources.displayMetrics.density).roundToInt()
            val spec = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
            face.measure(spec, spec)
            face.layout(0, 0, size, size)
            assertEquals(8, clock.text.length)
            assertEquals(clock.text.length, clock.layout.getLineEnd(0))
            assertNotEquals(0f, clock.translationX)
            assertFalse(clock.paint.isAntiAlias)
            assertEquals(Color.WHITE, clock.currentTextColor)
            val target = clock.text
            advance(12_000)
            assertEquals(target, clock.text)
            updateAmbient(null)
            assertEquals("Work", label(R.id.phase))
            assertEquals("00:18", label(R.id.clock))
            assertEquals(View.VISIBLE, requireViewById<View>(R.id.actions).visibility)
            assertTrue(clock.paint.isAntiAlias)
            assertEquals(0f, clock.translationX)
            advance(1_000)
            assertEquals("00:17", label(R.id.clock))
        }
        ui.pause().stop().destroy()
    }

    @Test fun dimPausedShowsFrozenTimeAndNeitherHomeNorResetInheritsAmbient() {
        val ui = Robolectric.buildActivity(WearActivity::class.java).setup()
        with(ui.get()) {
            press(R.id.second)
            press(R.id.second)
            updateAmbient(Dim(false, false))
            assertEquals("Этап до", label(R.id.phase))
            updateAmbient(null)
            press(R.id.toggle)
            updateAmbient(Dim(false, false))
            advance(21_000)
            assertEquals("На паузе", label(R.id.phase))
            assertEquals("10:00", label(R.id.clock))
            watchBack()
            updateAmbient(Dim(true, true))
            assertNotNull(findViewById<View>(R.id.wallet))
            press(R.id.second)
            assertEquals(View.VISIBLE, requireViewById<View>(R.id.actions).visibility)
            assertEquals("10:00", label(R.id.clock))
            press(R.id.reset)
            updateAmbient(Dim(true, true))
            assertNotNull(findViewById<View>(R.id.sound))
        }
        ui.pause().stop().destroy()
    }
}

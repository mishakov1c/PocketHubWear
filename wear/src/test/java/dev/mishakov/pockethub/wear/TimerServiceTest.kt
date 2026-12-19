package dev.mishakov.pockethub.wear

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.media.AudioAttributes
import android.os.Build
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.widget.ImageButton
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
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35, 36], qualifiers = "ru-rRU-sw192dp-w192dp-h192dp-round-watch-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class TimerServiceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val alarms get() = app.getSystemService(AlarmManager::class.java)
    private val power get() = app.getSystemService(PowerManager::class.java)
    private val bank get() = TimerService.timers
    private val audio = mutableListOf<Pair<Int, Long>>()
    private val tap = ShadowAudioTrack.OnAudioDataWrittenListener { track, pcm, _ ->
        audio += track.audioAttributes.usage to pcm.size / 48L
    }

    @Suppress("DEPRECATION")
    private val motor get() = shadowOf(if (Build.VERSION.SDK_INT >= 31) {
        app.getSystemService(VibratorManager::class.java).defaultVibrator
    } else app.getSystemService(Vibrator::class.java))

    @Before fun prepare() {
        enableWatchBack()
        ShadowPowerManager.clearWakeLocks()
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 31)
        TimerCheckpointStore(app).clear()
        if (Build.VERSION.SDK_INT >= 33) shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        // Android grants the app's own manifest signature permission; Robolectric API 30 does not.
        shadowOf(app).grantPermissions(app.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        motor.setHasVibrator(true)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        ShadowAudioTrack.addAudioDataListener(tap)
        TimerKind.entries.forEach { bank.reset(it) }
        TimerService.sync(app, TimerKind.TABATA)
    }

    @After fun cleanup() {
        TimerKind.entries.forEach { bank.reset(it) }
        TimerService.sync(app, TimerKind.TABATA)
        ShadowAudioTrack.removeAudioDataListener(tap)
    }

    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun deliver(operation: PendingIntent) {
        TimerWakeReceiver().onReceive(app, shadowOf(operation).savedIntent)
    }
    private fun WearActivity.click(id: Int) = assertTrue(requireViewById<android.view.View>(id).performClick())

    private fun startedService() = Robolectric.buildService(TimerService::class.java).create().also {
        val intent = checkNotNull(shadowOf(app).nextStartedService)
        assertEquals(TimerService::class.java.name, intent.component?.className)
        it.get().onStartCommand(intent, 0, 1)
        assertEquals(TimerNotice.ID, shadowOf(it.get()).lastForegroundNotificationId)
    }

    @Test fun phoneFreeTabataContinuesAfterHomeAndActivityDestructionThenStops() {
        val ui = Robolectric.buildActivity(WearActivity::class.java).setup()
        ui.get().click(R.id.first)
        ui.get().click(R.id.second)
        val service = startedService()
        ui.pause().stop().destroy()
        // Task dismissal and lack of interactivity are not a user reset or a force-stop.
        service.get().onTaskRemoved(Intent(Intent.ACTION_MAIN))
        shadowOf(power).turnScreenOn(false)
        assertTrue(service.get().isTabataWakeLockHeld)
        advance(7_000)
        assertTrue(service.get().isTabataWakeLockHeld)
        assertTrue(motor.isVibrating)
        advance(3_000)
        assertTrue(service.get().isTabataWakeLockHeld)
        assertTrue(motor.isVibrating)
        assertEquals(listOf(180L, 285L, 330L), audio.map { it.second })
        assertTrue(audio.all { it.first == AudioAttributes.USAGE_ALARM })
        assertEquals(1, shadowOf(alarms).scheduledAlarms.size)
        assertNotNull(shadowOf(alarms).scheduledAlarms.single().alarmClockInfo)
        advance(110_000)
        assertFalse(service.get().isTabataWakeLockHeld)
        assertEquals(17, audio.size) // start + 8 stages with one warning and one boundary each
        assertEquals(Chime.FINISH.pattern.duration, audio.last().second)
        assertTrue(shadowOf(service.get()).isStoppedBySelf)
        assertTrue(shadowOf(service.get()).isForegroundStopped)
        assertTrue(requireNotNull(bank[TimerKind.TABATA]).read(SystemClock.elapsedRealtime()).finished)
        service.destroy()
    }

    @Test fun pomodoroDeepSleepWakesExactlyOnceAndReschedulesWithoutUi() {
        val ui = Robolectric.buildActivity(WearActivity::class.java).setup()
        ui.get().click(R.id.second)
        ui.get().click(R.id.second)
        val armedAt = System.currentTimeMillis()
        val service = startedService()
        val armedBy = System.currentTimeMillis()
        val foreground = shadowOf(service.get()).lastForegroundNotification
        assertTrue(foreground.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(TimerKind.POMODORO, TimerNotice.target(shadowOf(foreground.contentIntent).savedIntent))
        ui.pause().stop().destroy()
        shadowOf(power).turnScreenOn(false)
        advance(1_000)
        assertFalse(service.get().isTabataWakeLockHeld)
        val first = shadowOf(alarms).scheduledAlarms.single()
        assertNotNull(first.alarmClockInfo)
        assertTrue(first.triggerAtMs - 600_000L in armedAt..armedBy)
        assertEquals(599_000L, bank[TimerKind.POMODORO]!!.read(SystemClock.elapsedRealtime()).remainingMs)
        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(599))
        // Robolectric records rather than launches a service. Dispatch the actual pending intent.
        val op = checkNotNull(first.operation)
        assertTrue(shadowOf(op).isBroadcast)
        val wake = shadowOf(op).savedIntent
        assertEquals(TimerWakeReceiver::class.java.name, wake.component?.className)
        val firstWake = System.currentTimeMillis()
        deliver(op)
        assertTrue(motor.isVibrating)
        if (Build.VERSION.SDK_INT >= 33) {
            val attrs = motor.vibrationAttributesFromLastVibration as VibrationAttributes
            assertEquals(VibrationAttributes.USAGE_ALARM, attrs.usage)
        } else {
            assertEquals(AudioAttributes.USAGE_ALARM, requireNotNull(motor.audioAttributesFromLastVibration).usage)
        }
        assertEquals(Chime.CHANGE.pattern.duration, audio.last().second)
        assertTrue(shadowOf(alarms).scheduledAlarms.single().triggerAtMs - 120_000L in firstWake..System.currentTimeMillis())
        assertEquals(120_000L, bank[TimerKind.POMODORO]!!.read(SystemClock.elapsedRealtime()).remainingMs)
        TimerWakeReceiver().onReceive(app, wake)
        assertEquals(2, audio.size)
        assertEquals(1, shadowOf(alarms).scheduledAlarms.size)
        val secondWake = System.currentTimeMillis()
        advance(120_000)
        assertEquals(2, audio.size) // No Pomodoro deadline driven by an uptime Handler.
        deliver(checkNotNull(shadowOf(alarms).scheduledAlarms.single().operation))
        assertEquals(3, audio.size)
        assertTrue(shadowOf(alarms).scheduledAlarms.single().triggerAtMs - 600_000L in secondWake..System.currentTimeMillis())
        assertEquals(600_000L, bank[TimerKind.POMODORO]!!.read(SystemClock.elapsedRealtime()).remainingMs)
        bank.reset(TimerKind.POMODORO)
        TimerService.sync(app, TimerKind.POMODORO)
        service.destroy()
        assertTrue(shadowOf(alarms).scheduledAlarms.isEmpty())
    }

    @Test fun tabataAcceptsTheWakeOnlyOnceAndKeepsTheSessionLease() {
        val ui = Robolectric.buildActivity(WearActivity::class.java).setup()
        ui.get().click(R.id.first)
        ui.get().click(R.id.second)
        val service = startedService()
        val first = shadowOf(alarms).scheduledAlarms.single()
        val pending = checkNotNull(first.operation)
        val scheduled = checkNotNull(TimerWake.read(shadowOf(pending).savedIntent))
        assertEquals(TimerKind.TABATA, scheduled.kind)
        // The OS scheduler is anchored to session start, not test fixture setup duration.
        assertEquals(5_500L, scheduled.atMs - requireNotNull(bank[TimerKind.TABATA]).anchorMs)
        advance(1_000)
        assertTrue(service.get().isTabataWakeLockHeld)
        ui.pause().stop().destroy()
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(scheduled.atMs - SystemClock.elapsedRealtime()))
        deliver(pending)
        deliver(pending)
        assertTrue(service.get().isTabataWakeLockHeld)
        advance(4_500)
        assertEquals(listOf(180L, 285L, 330L), audio.map { it.second })
        advance(2_000)
        assertTrue(service.get().isTabataWakeLockHeld)
        bank.reset(TimerKind.TABATA)
        TimerService.sync(app, TimerKind.TABATA)
        assertFalse(service.get().isTabataWakeLockHeld)
        service.destroy()
        assertTrue(shadowOf(alarms).scheduledAlarms.isEmpty())
        assertNull(TimerCheckpointStore(app).load(SystemClock.elapsedRealtime()))
    }

    @Test fun tabataLeaseFollowsPauseResumeResetAndDestroyWithPomodoroRunning() {
        bank.start(Preset.POMODORO_10, SystemClock.elapsedRealtime())
        TimerService.sync(app, TimerKind.POMODORO)
        val service = startedService()
        assertFalse(service.get().isTabataWakeLockHeld)

        bank.start(Preset.TABATA_4, SystemClock.elapsedRealtime())
        TimerService.sync(app, TimerKind.TABATA)
        assertTrue(service.get().isTabataWakeLockHeld)
        advance(11_000)
        assertEquals(Phase.WORK, bank[TimerKind.TABATA]?.read(SystemClock.elapsedRealtime())?.phase)
        assertTrue(service.get().isTabataWakeLockHeld)
        bank.toggle(TimerKind.TABATA, SystemClock.elapsedRealtime(), restart = false)
        TimerService.sync(app, TimerKind.TABATA)
        assertFalse(service.get().isTabataWakeLockHeld)
        advance(2_000)
        assertFalse(service.get().isTabataWakeLockHeld)
        bank.toggle(TimerKind.TABATA, SystemClock.elapsedRealtime(), restart = false)
        TimerService.sync(app, TimerKind.TABATA)
        assertTrue(service.get().isTabataWakeLockHeld)
        advance(20_000)
        assertEquals(Phase.REST, bank[TimerKind.TABATA]?.read(SystemClock.elapsedRealtime())?.phase)
        assertTrue(service.get().isTabataWakeLockHeld)
        bank.reset(TimerKind.TABATA)
        TimerService.sync(app, TimerKind.TABATA)
        assertFalse(service.get().isTabataWakeLockHeld)
        assertFalse(requireNotNull(bank[TimerKind.POMODORO]).paused)
        assertEquals(Phase.WORK, bank[TimerKind.POMODORO]?.read(SystemClock.elapsedRealtime())?.phase)

        bank.start(Preset.TABATA_4, SystemClock.elapsedRealtime())
        TimerService.sync(app, TimerKind.TABATA)
        assertTrue(service.get().isTabataWakeLockHeld)
        service.destroy()
        assertFalse(service.get().isTabataWakeLockHeld)
    }

    @Test fun scheduledReceiverRestoresMonotonicPhaseAfterProcessStateLoss() {
        val ui = Robolectric.buildActivity(WearActivity::class.java).setup()
        ui.get().click(R.id.second)
        ui.get().click(R.id.second)
        val service = startedService()
        val original = checkNotNull(shadowOf(alarms).scheduledAlarms.single().operation)
        val due = checkNotNull(TimerWake.read(shadowOf(original).savedIntent)).atMs
        assertNotNull(TimerCheckpointStore(app).load(SystemClock.elapsedRealtime()))
        ui.pause().stop().destroy()
        service.destroy()
        bank.reset(TimerKind.POMODORO)
        assertEquals(1, shadowOf(alarms).scheduledAlarms.size)
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(due - SystemClock.elapsedRealtime()))
        deliver(original)
        val recovered = startedService()
        assertEquals(Phase.REST, bank[TimerKind.POMODORO]?.read(SystemClock.elapsedRealtime())?.phase)
        assertEquals(listOf(180L, Chime.CHANGE.pattern.duration), audio.map { it.second })
        deliver(original)
        assertEquals(2, audio.size)
        bank.reset(TimerKind.POMODORO)
        TimerService.sync(app, TimerKind.POMODORO)
        recovered.destroy()
        assertTrue(shadowOf(alarms).scheduledAlarms.isEmpty())
    }

    @Test fun modeSpecificSwitchesSurviveRecreationAndSilenceOnlyTheirOwnChannel() {
        val first = Robolectric.buildActivity(WearActivity::class.java).setup()
        first.get().click(R.id.first)
        first.get().click(R.id.sound)
        first.get().watchBack()
        first.get().click(R.id.second)
        first.get().click(R.id.vibration)
        first.pause().stop().destroy()
        val ui = Robolectric.buildActivity(WearActivity::class.java).setup()
        ui.get().click(R.id.first)
        assertEquals("Выкл.", ui.get().requireViewById<ImageButton>(R.id.sound).stateDescription.toString())
        ui.get().click(R.id.first)
        val service = startedService()
        assertTrue(motor.isVibrating)
        assertTrue(audio.isEmpty())
        advance(600)
        ui.get().click(R.id.reset)
        service.destroy()
        ui.get().watchBack()
        ui.get().click(R.id.second)
        ui.get().click(R.id.first)
        val next = startedService()
        assertFalse(motor.isVibrating)
        assertEquals(listOf(AudioAttributes.USAGE_ALARM to 180L), audio)
        ui.get().click(R.id.toggle)
        next.destroy()
        assertTrue(shadowOf(alarms).scheduledAlarms.isEmpty())
        val notifications = shadowOf(app.getSystemService(NotificationManager::class.java))
        val paused = notifications.getNotification(TimerNotice.ID + 1 + TimerKind.POMODORO.ordinal)
        assertNotNull(paused)
        assertEquals(TimerKind.POMODORO, TimerNotice.target(shadowOf(paused.contentIntent).savedIntent))
        advance(1_600_000)
        assertEquals(1, audio.size)
        ui.get().click(R.id.reset)
        assertNull(notifications.getNotification(TimerNotice.ID + 1 + TimerKind.POMODORO.ordinal))
        ui.pause().stop().destroy()
    }

    @Test fun bothMutedAndMissingMotorNeverCreateExtraSignals() {
        val alerts = TimerAlerts(app)
        val cue = mapOf(TimerKind.TABATA to Chime.ZERO)
        SignalOptions(false, false).save(app, TimerKind.TABATA)
        alerts.play(cue)
        assertFalse(motor.isVibrating)
        assertTrue(audio.isEmpty())
        SignalOptions(true, true).save(app, TimerKind.TABATA)
        motor.setHasVibrator(false)
        alerts.play(cue)
        assertFalse(motor.isVibrating)
        assertEquals(listOf(AudioAttributes.USAGE_ALARM to 330L), audio)
        advance(1_000)
    }

    @Test
    @Config(sdk = [35, 36])
    fun deniedPermissionsKeepTimersAliveWithAnInexactFallback() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val ui = Robolectric.buildActivity(WearActivity::class.java).setup()
        ui.get().click(R.id.second)
        ui.get().click(R.id.second)
        val service = startedService()
        assertNotNull(shadowOf(ui.get()).lastRequestedPermission)
        val alarm = shadowOf(alarms).scheduledAlarms.single()
        assertNull(alarm.alarmClockInfo)
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, alarm.getType())
        assertTrue(alarm.isAllowWhileIdle)
        ui.pause().stop().destroy()
        advance(600_000)
        assertEquals(2, audio.size)
        service.destroy()
    }
}

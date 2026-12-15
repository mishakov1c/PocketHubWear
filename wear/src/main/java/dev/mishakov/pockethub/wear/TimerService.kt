package dev.mishakov.pockethub.wear

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.widget.Toast
import androidx.core.content.ContextCompat

/**
 * User-started, watch-local timer. Only the service advances the cue cursor. Home, wrist-down,
 * a dismissed task and activity recreation do not own or cancel the running session.
 */
class TimerService : Service() {
    internal companion object {
        val timers = TimerBank()
        private const val WAKE = "dev.mishakov.pockethub.wear.PHASE"

        fun sync(context: Context, kind: TimerKind) {
            val now = SystemClock.elapsedRealtime()
            val intent = Intent(context, TimerService::class.java)
            TimerNotice(context).paused(kind, timers[kind], now)
            if (!timers.isRunning(now)) {
                context.stopService(intent)
                return
            }
            try {
                context.startForegroundService(intent)
            } catch (_: IllegalStateException) {
                // Do not pretend an interval is supervised if the OS disallows foreground start.
                pauseOnFailure(context)
            }
        }

        private fun pauseOnFailure(context: Context) {
            val now = SystemClock.elapsedRealtime()
            for (kind in TimerKind.entries) {
                val session = timers[kind] ?: continue
                if (!session.paused && !session.read(now).finished) {
                    timers.toggle(kind, now, restart = false)
                    TimerNotice(context).paused(kind, timers[kind], now)
                }
            }
            Toast.makeText(context, R.string.timer_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    private val handler = Handler.createAsync(Looper.getMainLooper())
    private val step = Runnable { advance() }
    private val alerts by lazy { TimerAlerts(applicationContext) }
    private val notices by lazy { TimerNotice(applicationContext) }
    private val alarms by lazy { getSystemService(AlarmManager::class.java) }
    private val wake by lazy {
        PendingIntent.getForegroundService(
            this, 0, Intent(this, TimerService::class.java).setAction(WAKE), PendingIntent.FLAG_IMMUTABLE
        )
    }
    private val tabataLock by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketHubWear:tabata")
            .apply { setReferenceCounted(false) }
    }
    private var heldFor: Session? = null
    private var alarmAt: Long? = null
    private var warned = false
    private var showing: Pair<Session, Long>? = null
    private val timeChange = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // AlarmClockInfo uses wall time; all actual durations use elapsedRealtime.
            if (intent.action == Intent.ACTION_TIME_CHANGED) {
                cancelPomodoro()
                showing = null
                advance()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(this, timeChange, IntentFilter(Intent.ACTION_TIME_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == WAKE) alarmAt = null
        advance()
        return START_NOT_STICKY
    }

    private fun advance() {
        handler.removeCallbacks(step)
        val sampledAt = SystemClock.uptimeMillis()
        val now = SystemClock.elapsedRealtime()
        val pulse = timers.drain(now)
        val current = pulse.running.minByOrNull { it.reading.remainingMs }
        if (current != null) {
            val next = current.session to current.reading.phaseStartMs
            if (showing != next) {
                try {
                    startForeground(TimerNotice.ID, notices.running(current, now))
                    showing = next
                } catch (_: IllegalStateException) {
                    pauseOnFailure(this)
                    stopSelf()
                    return
                }
            }
        }

        holdTabata(pulse.running.find { it.kind == TimerKind.TABATA }?.session, now)
        armPomodoro(pulse.running.find { it.kind == TimerKind.POMODORO }, now)
        alerts.play(pulse.cues)
        if (current == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            showing = null
            stopSelf()
        } else {
            handler.postAtTime(step, sampledAt + pulse.running.minOf { it.untilCueMs })
        }
    }

    private fun holdTabata(session: Session?, now: Long) {
        // One short finite session (120/240 s). Per-second idle alarms would be coalesced.
        // Never hold a display lock or keep a lock throughout a Pomodoro or a pause.
        if (session === heldFor && (session == null || tabataLock.isHeld)) return
        if (heldFor != null && tabataLock.isHeld) tabataLock.release()
        heldFor = session
        if (session != null) tabataLock.acquire(session.tabataLeft(now) + 1_000L)
    }

    private fun armPomodoro(current: Running?, now: Long) {
        if (current == null) {
            cancelPomodoro()
            return
        }
        val due = now + current.reading.remainingMs
        if (alarmAt == due) return
        cancelPomodoro()
        val remaining = (due - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
        // A visible user timer alarm, not a periodic poll. Two-minute breaks are shorter than
        // Android's idle quota for setExactAndAllowWhileIdle.
        if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) {
            try {
                alarms.setAlarmClock(AlarmManager.AlarmClockInfo(
                    System.currentTimeMillis() + remaining, TimerNotice.open(this, current.kind)
                ), wake)
                alarmAt = due
                return
            } catch (_: SecurityException) {
                // A revocation can race with canScheduleExactAlarms().
            }
        }
        alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, due, wake)
        alarmAt = due
        if (!warned) {
            warned = true
            Toast.makeText(this, R.string.timer_inexact, Toast.LENGTH_LONG).show()
        }
    }

    private fun cancelPomodoro() {
        if (alarmAt != null) alarms.cancel(wake)
        alarmAt = null
    }

    override fun onDestroy() {
        handler.removeCallbacks(step)
        if (showing != null) stopForeground(STOP_FOREGROUND_REMOVE)
        unregisterReceiver(timeChange)
        cancelPomodoro()
        holdTabata(null, SystemClock.elapsedRealtime())
        super.onDestroy()
    }
}

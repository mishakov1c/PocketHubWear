package dev.mishakov.pockethub.wear

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import java.util.Locale

internal fun TimerKind.label() = if (this == TimerKind.TABATA) R.string.tabata else R.string.pomodoro
internal fun Reading.clock() = String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
internal fun Phase.label() = when (this) {
    Phase.PREPARE -> R.string.prepare
    Phase.WORK -> R.string.work
    Phase.REST -> R.string.rest
    Phase.LONG_REST -> R.string.long_rest
    Phase.FINISHED -> R.string.finished
}

/** Ongoing surfaces for running or paused timers; only a user tap opens the timer. */
internal class TimerNotice(private val app: Context) {
    private val manager = app.getSystemService(NotificationManager::class.java)

    companion object {
        const val ID = 710
        private const val CHANNEL = "timer_status"
        private const val OPEN = "dev.mishakov.pockethub.wear.OPEN_TIMER."
        fun target(intent: Intent?) = TimerKind.entries.find { intent?.action == OPEN + it.name }

        fun activeTarget(intent: Intent?, timers: TimerBank, now: Long) =
            target(intent)?.takeIf { kind -> timers[kind]?.read(now)?.finished == false }

        fun pausedId(kind: TimerKind) = ID + 1 + kind.ordinal

        fun open(context: Context, kind: TimerKind): PendingIntent =
            PendingIntent.getActivity(context, ID + kind.ordinal,
                Intent(context, WearActivity::class.java)
                    .setAction(OPEN + kind.name)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun builder(kind: TimerKind, text: String): NotificationCompat.Builder {
        manager.createNotificationChannel(NotificationChannel(
            CHANNEL, app.getString(R.string.timer_signals), NotificationManager.IMPORTANCE_LOW
        ).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        })
        return NotificationCompat.Builder(app, CHANNEL)
            .setContentIntent(open(app, kind))
            .setContentTitle(app.getString(kind.label()))
            .setContentText(text)
            .setSmallIcon(R.drawable.timer_status)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setOnlyAlertOnce(true)
            .setLocalOnly(true)
            .setSilent(true)
    }

    fun running(item: Running, sampledAt: Long): Notification {
        val label = app.getString(item.reading.phase.label())
        val end = sampledAt + item.reading.remainingMs
        val notification = builder(item.kind, label)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOngoing(true)
            .setWhen(System.currentTimeMillis() + (end - SystemClock.elapsedRealtime()))
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
        // System surfaces count down against elapsedRealtime, even when our view is asleep.
        // The user, never the service, opens this intent. No fullscreen or wake-screen intent.
        OngoingActivity.Builder(app, ID, notification)
            .setOngoingActivityId(ID)
            .setStaticIcon(R.drawable.timer_status)
            .setTouchIntent(open(app, item.kind))
            .setTitle(app.getString(item.kind.label()))
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setStatus(Status.Builder()
                .addTemplate("$label · #left#")
                .addPart("left", Status.TimerPart(end))
                .build())
            .build().apply(app)
        return notification.build()
    }

    fun finishing(): Notification = builder(TimerKind.TABATA, app.getString(R.string.finished))
        .setContentIntent(null)
        .build()

    fun paused(kind: TimerKind, session: Session?, now: Long) {
        val id = pausedId(kind)
        if (session?.paused != true || session.read(now).finished || !manager.areNotificationsEnabled()) {
            manager.cancel(id)
            return
        }
        val text = app.getString(R.string.paused) + " · " + session.read(now).clock()
        val notification = builder(kind, text).setShowWhen(false).setOngoing(true)
        OngoingActivity.Builder(app, id, notification)
            .setOngoingActivityId(id)
            .setStaticIcon(R.drawable.timer_status)
            .setTouchIntent(open(app, kind))
            .setTitle(app.getString(kind.label()))
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setStatus(Status.Builder().addTemplate(text).build())
            .build().apply(app)
        manager.notify(id, notification.build())
    }
}

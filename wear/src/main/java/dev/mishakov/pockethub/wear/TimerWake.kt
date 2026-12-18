package dev.mishakov.pockethub.wear

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject

internal const val COUNTDOWN_WAKE_LEAD_MS = 4_500L

internal data class WakePlan(val kind: TimerKind, val atMs: Long) {
    init { require(atMs > 0L) }

    companion object {
        fun next(running: List<Running>, now: Long): WakePlan? =
            running.map {
                // Start the short countdown while still in the alarm's temporary power
                // exemption. The second alarm is a backup for the actual phase transition.
                val delay = if (it.kind == TimerKind.TABATA && it.reading.remainingMs > COUNTDOWN_WAKE_LEAD_MS)
                    it.reading.remainingMs - COUNTDOWN_WAKE_LEAD_MS else it.reading.remainingMs
                WakePlan(it.kind, now + delay)
            }.minWithOrNull(compareBy<WakePlan> { it.atMs }.thenBy { it.kind.ordinal })
    }
}

/** System wakeup for a running user's timer; no full-screen or UI-launching intent is sent. */
internal class TimerWake(private val context: Context) {
    private val alarms = context.getSystemService(AlarmManager::class.java)

    companion object {
        private const val WAKE = "dev.mishakov.pockethub.wear.TIMER_WAKE"
        internal fun read(intent: Intent): WakePlan? {
            if (intent.action != WAKE) return null
            val uri = intent.data ?: return null
            if (uri.scheme != "pockethubwear" || uri.host != "timer" || uri.pathSegments.size != 2) return null
            val kind = TimerKind.entries.find { it.name == uri.pathSegments[0] } ?: return null
            val time = uri.pathSegments[1].toLongOrNull()?.takeIf { it > 0L } ?: return null
            return WakePlan(kind, time)
        }
    }

    private fun intent(plan: WakePlan) = Intent(context, TimerWakeReceiver::class.java)
        .setAction(WAKE)
        .setData(Uri.Builder().scheme("pockethubwear").authority("timer")
            .appendPath(plan.kind.name).appendPath(plan.atMs.toString()).build())

    private fun pending(plan: WakePlan, flags: Int) = PendingIntent.getBroadcast(
        context, 0, intent(plan), flags or PendingIntent.FLAG_IMMUTABLE
    )

    fun arm(plan: WakePlan): Boolean {
        val operation = checkNotNull(pending(plan, 0))
        val remaining = (plan.atMs - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
        // Ordinary exact-while-idle alarms have per-app quotas. This is an actual
        // user-started, time-critical timer, with the system show-alarm link.
        if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) {
            try {
                alarms.setAlarmClock(AlarmManager.AlarmClockInfo(
                    System.currentTimeMillis() + remaining, TimerNotice.open(context, plan.kind)
                ), operation)
                return true
            } catch (_: SecurityException) {
                // Exact alarm access can change between checking and scheduling.
            }
        }
        alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, plan.atMs, operation)
        return false
    }

    fun cancel(plan: WakePlan) {
        pending(plan, PendingIntent.FLAG_NO_CREATE)?.let {
            alarms.cancel(it)
            it.cancel()
        }
    }
}

class TimerWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        TimerWake.read(intent)?.let { TimerService.receiveWake(context.applicationContext, it) }
    }
}

internal data class TimerCheckpoint(val alarm: WakePlan, val sampledAt: Long, val sessions: List<Session>,
    val tabataTraceId: String? = null)

/** A small same-boot checkpoint to recover only after the app's own scheduled wake. */
internal class TimerCheckpointStore(private val context: Context) {
    private val prefs get() = context.getSharedPreferences("active_timer_bell", Context.MODE_PRIVATE)
    private fun boot() = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    fun save(alarm: WakePlan, sampledAt: Long, sessions: List<Session>, tabataTraceId: String? = null) {
        val boot = boot()
        if (boot < 0) return
        val active = sessions.filter { !it.paused && !it.read(sampledAt).finished }
        val encoded = JSONArray()
        for (session in active) {
            val plan = session.plan
            encoded.put(JSONObject().apply {
                put("kind", plan.kind.name)
                put("prepare", plan.prepareSeconds)
                put("work", plan.workSeconds)
                put("rest", plan.restSeconds)
                put("rounds", plan.rounds)
                put("longRest", plan.longRestSeconds)
                put("anchor", session.anchorMs)
                put("accumulated", session.accumulatedMs)
            })
        }
        val content = JSONObject().apply {
            put("version", 1)
            put("boot", boot)
            put("sample", sampledAt)
            put("alarmKind", alarm.kind.name)
            put("alarmAt", alarm.atMs)
            put("sessions", encoded)
            if (tabataTraceId != null && active.any { it.plan.kind == TimerKind.TABATA })
                put("tabataTraceId", tabataTraceId)
        }
        // Commit before scheduling or playing. In the unlikely crash-between-write-and-effect
        // interval, miss one cue instead of replaying a previously submitted signal.
        prefs.edit().putString("state", content.toString()).commit()
    }

    fun clear() {
        if (prefs.contains("state")) prefs.edit().remove("state").commit()
    }

    fun load(now: Long): TimerCheckpoint? {
        val boot = boot()
        if (boot < 0) return null
        val raw = prefs.getString("state", null)?.takeIf { it.length <= 2_048 } ?: return null
        return try {
            val state = JSONObject(raw)
            val sampledAt = state.getLong("sample")
            val due = state.getLong("alarmAt")
            val alarm = WakePlan(TimerKind.valueOf(state.getString("alarmKind")), due)
            if (state.getInt("version") != 1 || state.getInt("boot") != boot || sampledAt !in 0L..now ||
                due <= sampledAt || now - due > 120_000L) return null
            val stored = state.getJSONArray("sessions")
            if (stored.length() !in 1..TimerKind.entries.size) return null
            val sessions = (0 until stored.length()).map { i ->
                val row = stored.getJSONObject(i)
                val plan = TimerPlan(
                    TimerKind.valueOf(row.getString("kind")), row.getInt("prepare"), row.getInt("work"),
                    row.getInt("rest"), row.getInt("rounds"), row.getInt("longRest")
                )
                val anchor = row.getLong("anchor")
                val accumulated = row.getLong("accumulated")
                require(anchor in 0L..sampledAt && accumulated in 0L..anchor)
                Session(plan, anchor, accumulated)
            }
            if (sessions.map { it.plan.kind }.distinct().size != sessions.size) return null
            val atSample = sessions.map { Running(it, it.read(sampledAt)) }
            if (atSample.any { it.reading.finished } || WakePlan.next(atSample, sampledAt) != alarm) null
            else TimerCheckpoint(alarm, sampledAt, sessions, state.optString("tabataTraceId")
                .takeIf { it.length == 32 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } })
        } catch (_: Exception) {
            // Malformed or out-of-range local data must not produce an unexpected alarm.
            null
        }
    }
}

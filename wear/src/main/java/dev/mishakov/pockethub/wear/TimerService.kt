package dev.mishakov.pockethub.wear

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.widget.Toast
import androidx.core.content.ContextCompat

/**
 * User-started, watch-local timer. The main-thread service drains one elapsed-time cue cursor.
 * A system alarm, not the timer screen, wakes it before the next critical phase.
 */
class TimerService : Service() {
    internal companion object {
        val timers = TimerBank()
        private var live: TimerService? = null
        private var handoff: PowerManager.WakeLock? = null

        fun sync(context: Context, kind: TimerKind) {
            val now = SystemClock.elapsedRealtime()
            if (TimerTrace.enabled(context)) {
                val view = timers[kind]?.read(now)
                TimerTrace.record(context, TimerTrace.Event.SERVICE,
                    "sync kind=$kind paused=${timers[kind]?.paused} phase=${view?.phase} round=${view?.round}")
            }
            TimerNotice(context).paused(kind, timers[kind], now)
            live?.let { service ->
                // User actions and alarm deliveries share the main thread.
                service.advance(source = "user")
                return
            }
            val intent = Intent(context, TimerService::class.java)
            // Discard a previous process's wake on an explicit new user command.
            val store = TimerCheckpointStore(context)
            store.load(now)?.let { TimerWake(context).cancel(it.alarm) }
            store.clear()
            if (!timers.isRunning(now)) {
                if (timers[TimerKind.TABATA] == null && TimerTrace.enabled(context)) WorkoutTimerDiagnostics.absent(context)
                context.stopService(intent)
                return
            }
            try {
                context.startForegroundService(intent)
            } catch (_: IllegalStateException) {
                pauseOnFailure(context)
            }
        }

        fun receiveWake(context: Context, plan: WakePlan) {
            val trace = TimerTrace.enabled(context)
            if (trace) TimerTrace.record(context, TimerTrace.Event.WAKE,
                "kind=${plan.kind} lateMs=${SystemClock.elapsedRealtime() - plan.atMs} live=${live != null}")
            live?.let { service ->
                if (service.alarm != plan) {
                    if (trace) {
                        TimerTrace.record(context, TimerTrace.Event.SKIP, "wake stale")
                        WorkoutTimerDiagnostics.event(context, "WAKE", "result=stale due=" + plan.atMs)
                    }
                    return
                }
                if (trace) WorkoutTimerDiagnostics.event(context, "WAKE",
                    "result=received due=" + plan.atMs + " late=" + (SystemClock.elapsedRealtime() - plan.atMs))
                service.wake.cancel(plan)
                service.alarm = null
                service.advance(source = "alarm")
                return
            }
            val now = SystemClock.elapsedRealtime()
            val store = TimerCheckpointStore(context)
            val saved = store.load(now)?.takeIf { it.alarm == plan } ?: run {
                if (trace) TimerTrace.record(context, TimerTrace.Event.SKIP, "wake checkpoint-rejected")
                return
            }
            // Checkpoint recovery is possible only from our non-exported scheduled receiver.
            TimerWake(context).cancel(plan)
            timers.restore(saved.sessions, saved.sampledAt)
            if (trace) {
                WorkoutTimerDiagnostics.restore(context, timers[TimerKind.TABATA], saved.sampledAt, saved.tabataTraceId)
                if (saved.tabataTraceId == null) TimerTrace.record(context, TimerTrace.Event.WAKE, "workoutLink=missing")
                else WorkoutTimerDiagnostics.event(context, "WAKE", "result=cold_received due=" + plan.atMs + " late=" + (now - plan.atMs))
            }
            if (trace) TimerTrace.record(context, TimerTrace.Event.SERVICE, "restore sessions=${saved.sessions.size}")
            if (!timers.isRunning(now)) {
                val pulse = timers.drain(now)
                store.clear()
                if (trace) {
                    val frame = WorkoutTimerDiagnostics.observe(context, timers[TimerKind.TABATA], pulse, now,
                        workoutDispatch(context, "cold_alarm", now - plan.atMs, -1L, SystemClock.uptimeMillis()))
                    TimerAlerts(context).play(pulse.cues, pulse.tabataVoicePhase, frame?.audio(context))
                    WorkoutTimerDiagnostics.finish(context, frame)
                } else TimerAlerts(context).play(pulse.cues, pulse.tabataVoicePhase)
                return
            }
            releaseHandoff()
            handoff = context.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketHubWear:timer-handoff")
                .apply { acquire(5_000L) }
            try {
                context.startForegroundService(Intent(context, TimerService::class.java))
            } catch (_: IllegalStateException) {
                releaseHandoff()
                store.clear()
                pauseOnFailure(context)
            }
        }

        private fun workoutDispatch(context: Context, source: String, elapsedLate: Long, uptimeLate: Long,
            uptime: Long, held: Boolean = false, lease: Long? = null): WorkoutTimerDiagnostics.Dispatch {
            val power = context.getSystemService(PowerManager::class.java)
            val display = context.getSystemService(android.hardware.display.DisplayManager::class.java)
                ?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.state ?: -1
            return WorkoutTimerDiagnostics.Dispatch(source, elapsedLate, uptimeLate, uptime, display,
                power.isInteractive, power.isDeviceIdleMode, power.isPowerSaveMode, held, lease)
        }

        private fun releaseHandoff() {
            handoff?.let { if (it.isHeld) it.release() }
            handoff = null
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
    private val step = Runnable { advance(fromHandler = true, source = "handler") }
    private var handlerDueElapsed = 0L
    private var handlerDueUptime = 0L
    private val tracedSlot = mutableMapOf<TimerKind, String>()
    private val alerts by lazy { TimerAlerts(applicationContext) }
    private val notices by lazy { TimerNotice(applicationContext) }
    private val wake by lazy { TimerWake(applicationContext) }
    private val store by lazy { TimerCheckpointStore(applicationContext) }
    private val phaseLock by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketHubWear:timer-countdown")
            .apply { setReferenceCounted(false) }
    }
    private var heldUntil: Long? = null
    private val tabataLock by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketHubWear:timer-tabata")
            .apply { setReferenceCounted(false) }
    }
    private var tabataHeldUntil: Long? = null
    internal val isTabataWakeLockHeld: Boolean get() = tabataLock.isHeld
    private var alarm: WakePlan? = null
    private var exactWake = false
    private var warned = false
    private var workoutTraceWasEnabled = false
    private var showing: Pair<Session, Long>? = null

    private val timeChange = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // AlarmClockInfo uses wall time; all actual durations use elapsedRealtime.
            if (intent.action == Intent.ACTION_TIME_CHANGED) {
                cancelWake()
                showing = null
                advance(source = "clock")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (TimerTrace.enabled(this)) {
            TimerTrace.record(this, TimerTrace.Event.SERVICE, "create")
            WorkoutTimerDiagnostics.event(this, "CONTROL", "result=service_create pid=" + android.os.Process.myPid())
        }
        live = this
        ContextCompat.registerReceiver(this, timeChange, IntentFilter(Intent.ACTION_TIME_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        live = this
        try {
            advance(startedForeground = true, source = "start")
        } finally {
            releaseHandoff()
        }
        return START_NOT_STICKY
    }

    private fun advance(startedForeground: Boolean = false, fromHandler: Boolean = false, source: String = "user") {
        handler.removeCallbacks(step)
        val sampledAt = SystemClock.uptimeMillis()
        val now = SystemClock.elapsedRealtime()
        val pulse = timers.drain(now)
        val trace = TimerTrace.enabled(this)
        val workout = if (trace) {
            workoutTraceWasEnabled = true
            val de = if (fromHandler) now - handlerDueElapsed else -1L
            val du = if (fromHandler) sampledAt - handlerDueUptime else -1L
            WorkoutTimerDiagnostics.observe(this, timers[TimerKind.TABATA], pulse, now,
                workoutDispatch(this, source, de, du, sampledAt, tabataLock.isHeld, tabataHeldUntil))
        } else {
            if (workoutTraceWasEnabled) WorkoutTimerDiagnostics.disabled()
            workoutTraceWasEnabled = false
            null
        }
        if (trace) workoutStage("sample", sampledAt)
        if (trace) {
            val power = getSystemService(PowerManager::class.java)
            val screenState = getSystemService(android.hardware.display.DisplayManager::class.java)
                ?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.state ?: -1
            for (kind in TimerKind.entries) {
                val session = timers[kind] ?: continue
                if (session.paused) continue
                val reading = session.read(now)
                val cue = pulse.cues[kind]
                val key = "${reading.round}:${reading.phase}:${reading.seconds}"
                val previous = tracedSlot.put(kind, key)
                if (cue != null || (key != previous && (reading.seconds <= 3 ||
                        previous?.substringBeforeLast(':') != key.substringBeforeLast(':')))) {
                    val elapsedLate = if (fromHandler) now - handlerDueElapsed else -1L
                    val uptimeLate = if (fromHandler) sampledAt - handlerDueUptime else -1L
                    TimerTrace.record(this, TimerTrace.Event.TICK,
                        "kind=$kind r=${reading.round} phase=${reading.phase} left=${reading.remainingMs} cue=$cue vo=${pulse.tabataVoicePhase} late=$elapsedLate cpuLate=$uptimeLate screen=${power.isInteractive}/$screenState idle=${power.isDeviceIdleMode}")
                }
            }
        }
        val current = pulse.running.minByOrNull { it.reading.remainingMs }
        val foregroundStarted = if (trace) SystemClock.uptimeMillis() else 0L
        try {
            if (current != null) {
                val next = current.session to current.reading.phaseStartMs
                if (showing != next) {
                    startForeground(TimerNotice.ID, notices.running(current, now))
                    showing = next
                }
            } else if (startedForeground && showing == null) {
                // A legitimate phase can finish while Android starts a cold service.
                startForeground(TimerNotice.ID, notices.finishing())
            }
        } catch (_: IllegalStateException) {
            if (trace) WorkoutTimerDiagnostics.event(this, "CONTROL", "result=foreground_failure")
            holdTabata(emptyList(), now)
            holdBriefly(emptyList(), now)
            pauseOnFailure(this)
            cancelWake()
            store.clear()
            if (live === this) live = null
            stopSelf()
            return
        }

        if (trace) workoutStage("foreground", foregroundStarted)
        holdTabata(pulse.running, now)
        holdBriefly(pulse.running, now)
        val nextAlarm = WakePlan.next(pulse.running, now)
        if (nextAlarm == null) {
            cancelWake()
            store.clear()
        } else {
            val replaced = nextAlarm != alarm
            if (replaced || pulse.cues.isNotEmpty()) {
                val checkpointStarted = if (trace) SystemClock.uptimeMillis() else 0L
                store.save(nextAlarm, now, TimerKind.entries.mapNotNull(timers::get),
                    if (trace) WorkoutTimerDiagnostics.currentId() else null)
                if (trace) workoutStage("checkpoint", checkpointStarted)
            }
            if (replaced) {
                val armStarted = if (trace) SystemClock.uptimeMillis() else 0L
                cancelWake()
                exactWake = wake.arm(nextAlarm)
                alarm = nextAlarm
                if (trace) WorkoutTimerDiagnostics.event(this, "WAKE",
                    "result=armed kind=" + nextAlarm.kind.name + " due=" + nextAlarm.atMs + " exact=" + exactWake)
                if (trace) workoutStage("arm", armStarted)
                if (TimerTrace.enabled(this)) TimerTrace.record(this, TimerTrace.Event.ARMED,
                    "kind=${nextAlarm.kind} inMs=${nextAlarm.atMs - now} exact=$exactWake")
                if (!exactWake && !warned) {
                    warned = true
                    Toast.makeText(this, R.string.timer_inexact, Toast.LENGTH_LONG).show()
                }
            }
        }
        val audioStarted = if (trace) SystemClock.uptimeMillis() else 0L
        if (trace) {
            alerts.play(pulse.cues, pulse.tabataVoicePhase, workout?.audio(applicationContext))
            workoutStage("audio", audioStarted)
            WorkoutTimerDiagnostics.finish(this, workout)
        } else alerts.play(pulse.cues, pulse.tabataVoicePhase)
        if (current == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            showing = null
            if (live === this) live = null
            stopSelf()
        } else {
            // A normally long Pomodoro waits for its actual wakeup alarm, not an uptime
            // callback. The countdown and short manual resumes still use the local clock
            // for precision; denied exact access gets an awake fallback.
            pulse.running.filter {
                !exactWake || it.kind == TimerKind.TABATA || it.reading.remainingMs <= COUNTDOWN_WAKE_LEAD_MS
            }.minOfOrNull { it.untilCueMs }?.let {
                handlerDueElapsed = now + it
                handlerDueUptime = sampledAt + it
                handler.postAtTime(step, handlerDueUptime)
                if (trace && workout?.cue != null) WorkoutTimerDiagnostics.event(this, "HANDLER_PLAN",
                    "e=$handlerDueElapsed u=$handlerDueUptime")
            }
        }
    }

    private fun workoutStage(stage: String, started: Long) {
        WorkoutTimerDiagnostics.duration(this, stage, SystemClock.uptimeMillis() - started)
    }

    private fun holdTabata(running: List<Running>, now: Long) {
        // Experimental: keep the CPU (not the display) awake for this active Tabata.
        // The monotonic session deadline is stable across phases; never renew on every tick.
        val end = running.firstOrNull { it.kind == TimerKind.TABATA }
            ?.let { now + it.session.tabataLeft(now) }
        if (end == tabataHeldUntil && (end == null || tabataLock.isHeld)) return
        val previousLease = tabataHeldUntil
        if (tabataHeldUntil != null && tabataLock.isHeld) tabataLock.release()
        tabataHeldUntil = end
        // Bounded even if callbacks stop; normal finish releases immediately.
        if (end != null) tabataLock.acquire(end - now + 1_000L)
        if (TimerTrace.enabled(this)) {
            WorkoutTimerDiagnostics.event(this, "LEASE", "result=" +
                when { end == null -> "release"; previousLease == end -> "reacquire"; else -> "acquire" } +
                " due=" + (end ?: -1) + " held=" + (end != null && tabataLock.isHeld))
            TimerTrace.record(this, TimerTrace.Event.LEASE,
                "tabata inMs=${end?.let { it - now + 1_000L } ?: 0L} held=${end != null && tabataLock.isHeld}")
        }
    }

    private fun holdBriefly(running: List<Running>, now: Long) {
        // Preserve Pomodoro's alarm-driven idle gaps and short boundary lease.
        val end = running.filter { it.kind == TimerKind.POMODORO && it.reading.remainingMs <= COUNTDOWN_WAKE_LEAD_MS }
            .maxOfOrNull { now + it.reading.remainingMs }
        if (end == heldUntil && (end == null || phaseLock.isHeld)) return
        if (heldUntil != null && phaseLock.isHeld) phaseLock.release()
        heldUntil = end
        if (end != null) phaseLock.acquire(end - now + 1_000L)
        if (TimerTrace.enabled(this)) TimerTrace.record(this, TimerTrace.Event.LEASE,
            "countdown inMs=${end?.let { it - now + 1_000L } ?: 0L} held=${end != null && phaseLock.isHeld}")
    }

    private fun cancelWake() {
        alarm?.let {
            if (TimerTrace.enabled(this)) WorkoutTimerDiagnostics.event(this, "WAKE", "result=cancelled due=" + it.atMs)
            wake.cancel(it)
        }
        alarm = null
    }

    override fun onDestroy() {
        if (TimerTrace.enabled(this)) {
            TimerTrace.record(this, TimerTrace.Event.SERVICE, "destroy")
            WorkoutTimerDiagnostics.event(this, "CONTROL", "result=service_destroy")
        }
        handler.removeCallbacks(step)
        if (showing != null) stopForeground(STOP_FOREGROUND_REMOVE)
        unregisterReceiver(timeChange)
        val now = SystemClock.elapsedRealtime()
        if (!timers.isRunning(now)) {
            cancelWake()
            store.clear()
        }
        // Android may remove the service independently of a user's timer. Keep only the
        // already-armed wake so its non-exported receiver can restore the same running clock.
        holdTabata(emptyList(), now)
        holdBriefly(emptyList(), now)
        if (live === this) live = null
        super.onDestroy()
    }
}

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
                service.advance()
                return
            }
            val intent = Intent(context, TimerService::class.java)
            // Discard a previous process's wake on an explicit new user command.
            val store = TimerCheckpointStore(context)
            store.load(now)?.let { TimerWake(context).cancel(it.alarm) }
            store.clear()
            if (!timers.isRunning(now)) {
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
                    if (trace) TimerTrace.record(context, TimerTrace.Event.SKIP, "wake stale")
                    return
                }
                service.wake.cancel(plan)
                service.alarm = null
                service.advance()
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
            if (trace) TimerTrace.record(context, TimerTrace.Event.SERVICE, "restore sessions=${saved.sessions.size}")
            if (!timers.isRunning(now)) {
                val pulse = timers.drain(now)
                store.clear()
                TimerAlerts(context).play(pulse.cues, pulse.tabataVoicePhase)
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
    private val step = Runnable { advance(fromHandler = true) }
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
    private var showing: Pair<Session, Long>? = null

    private val timeChange = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // AlarmClockInfo uses wall time; all actual durations use elapsedRealtime.
            if (intent.action == Intent.ACTION_TIME_CHANGED) {
                cancelWake()
                showing = null
                advance()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (TimerTrace.enabled(this)) TimerTrace.record(this, TimerTrace.Event.SERVICE, "create")
        live = this
        ContextCompat.registerReceiver(this, timeChange, IntentFilter(Intent.ACTION_TIME_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        live = this
        try {
            advance(startedForeground = true)
        } finally {
            releaseHandoff()
        }
        return START_NOT_STICKY
    }

    private fun advance(startedForeground: Boolean = false, fromHandler: Boolean = false) {
        handler.removeCallbacks(step)
        val sampledAt = SystemClock.uptimeMillis()
        val now = SystemClock.elapsedRealtime()
        val pulse = timers.drain(now)
        if (TimerTrace.enabled(this)) {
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
            holdTabata(emptyList(), now)
            holdBriefly(emptyList(), now)
            pauseOnFailure(this)
            cancelWake()
            store.clear()
            if (live === this) live = null
            stopSelf()
            return
        }

        holdTabata(pulse.running, now)
        holdBriefly(pulse.running, now)
        val nextAlarm = WakePlan.next(pulse.running, now)
        if (nextAlarm == null) {
            cancelWake()
            store.clear()
        } else {
            val replaced = nextAlarm != alarm
            if (replaced || pulse.cues.isNotEmpty()) {
                store.save(nextAlarm, now, TimerKind.entries.mapNotNull(timers::get))
            }
            if (replaced) {
                cancelWake()
                exactWake = wake.arm(nextAlarm)
                alarm = nextAlarm
                if (TimerTrace.enabled(this)) TimerTrace.record(this, TimerTrace.Event.ARMED,
                    "kind=${nextAlarm.kind} inMs=${nextAlarm.atMs - now} exact=$exactWake")
                if (!exactWake && !warned) {
                    warned = true
                    Toast.makeText(this, R.string.timer_inexact, Toast.LENGTH_LONG).show()
                }
            }
        }
        alerts.play(pulse.cues, pulse.tabataVoicePhase)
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
            }
        }
    }

    private fun holdTabata(running: List<Running>, now: Long) {
        // Experimental: keep the CPU (not the display) awake for this active Tabata.
        // The monotonic session deadline is stable across phases; never renew on every tick.
        val end = running.firstOrNull { it.kind == TimerKind.TABATA }
            ?.let { now + it.session.tabataLeft(now) }
        if (end == tabataHeldUntil && (end == null || tabataLock.isHeld)) return
        if (tabataHeldUntil != null && tabataLock.isHeld) tabataLock.release()
        tabataHeldUntil = end
        // Bounded even if callbacks stop; normal finish releases immediately.
        if (end != null) tabataLock.acquire(end - now + 1_000L)
        if (TimerTrace.enabled(this)) TimerTrace.record(this, TimerTrace.Event.LEASE,
            "tabata inMs=${end?.let { it - now + 1_000L } ?: 0L} held=${end != null && tabataLock.isHeld}")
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
        alarm?.let(wake::cancel)
        alarm = null
    }

    override fun onDestroy() {
        if (TimerTrace.enabled(this)) TimerTrace.record(this, TimerTrace.Event.SERVICE, "destroy")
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

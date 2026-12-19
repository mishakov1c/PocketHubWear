package dev.mishakov.pockethub.wear

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.AtomicFile
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Local, opt-in diagnostic. Only bounded program-generated fields are accepted. */
internal object TimerTrace {
    private const val MAX_LINES = 560
    private const val MAX_LINE = 180
    private const val LENGTH_MS = 30 * 60 * 1000L
    private val lock = Any()
    private val worker = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "timer-audio-trace").apply { isDaemon = true }
    }
    private val reportWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "timer-trace-viewer").apply { isDaemon = true }
    }
    private val reportPending = AtomicBoolean(false)
    private val lines = ArrayDeque<String>()
    private lateinit var store: AtomicFile
    private lateinit var prefs: android.content.SharedPreferences
    private var loaded = false
    private var start = 0L
    private var until = 0L
    private var queued = false
    private var generation = 0
    private var hideSaved = false

    enum class Event { START, PAUSE, RESET, ACTIVITY, TICK, WAKE, ARMED, LEASE, SERVICE, ROUTE, AUDIO, END, SKIP, HAPTIC }
    private fun init(context: Context) {
        if (loaded) return
        val app = context.applicationContext
        prefs = app.getSharedPreferences("timer_audio_trace", Context.MODE_PRIVATE)
        store = AtomicFile(File(app.noBackupFilesDir, "timer-audio-trace-v1.txt"))
        start = prefs.getLong("start", 0L)
        until = prefs.getLong("until", 0L)
        if (until - start != LENGTH_MS || SystemClock.elapsedRealtime() < start) until = 0L
        // Keep normal timer startup and callbacks free of any trace file read.
        loaded = true
        if (until > SystemClock.elapsedRealtime()) {
            val snapshotGeneration = generation
            worker.execute {
                val previous = saved().lineSequence().filter { it.isNotBlank() }.take(MAX_LINES).toList()
                synchronized(lock) {
                    if (generation == snapshotGeneration && previous.isNotEmpty()) {
                        val merged = (previous + lines).takeLast(MAX_LINES)
                        lines.clear()
                        lines.addAll(merged)
                    }
                }
            }
        }
    }

    fun enabled(context: Context): Boolean = synchronized(lock) {
        init(context)
        val now = SystemClock.elapsedRealtime()
        until > now && now >= start
    }

    fun begin(context: Context) = synchronized(lock) {
        init(context)
        lines.clear()
        generation++
        hideSaved = true
        start = SystemClock.elapsedRealtime()
        until = start + LENGTH_MS
        prefs.edit().putLong("start", start).putLong("until", until).apply()
        record(context, Event.START, "trace=1 pcm=bundled tts=none focus=none")
    }

    fun stop(context: Context) = synchronized(lock) {
        init(context)
        until = 0
        prefs.edit().remove("until").apply()
        schedule()
    }

    private fun saved(): String = runCatching {
        store.openRead().bufferedReader().use { reader ->
            val result = StringBuilder()
            val buf = CharArray(1024)
            while (result.length <= MAX_LINES * MAX_LINE) {
                val count = reader.read(buf)
                if (count < 0) break
                result.append(buf, 0, count)
            }
            result.takeIf { it.length <= MAX_LINES * MAX_LINE }?.toString().orEmpty()
        }
    }.getOrDefault("")

    fun clear(context: Context) = synchronized(lock) {
        stop(context)
        lines.clear()
        generation++
        hideSaved = true
        schedule()
    }

    fun record(context: Context, event: Event, details: String) = synchronized(lock) {
        if (!enabled(context)) return@synchronized
        // Every caller supplies typed flags, numbers and app enums only. No intent strings,
        // device names, wall-clock timestamps, recordings, wallet values or account fields.
        val line = "t=${SystemClock.elapsedRealtime() - start} ${event.name} $details"
        if (line.length > MAX_LINE || line.any { it !in ' '..'~' }) return@synchronized
        if (lines.size >= MAX_LINES) lines.removeFirst()
        lines.addLast(line)
        schedule()
    }

    private fun schedule() {
        if (queued) return
        queued = true
        worker.schedule({
            val snapshot = synchronized(lock) {
                queued = false
                lines.joinToString("\n", postfix = if (lines.isEmpty()) "" else "\n")
            }
            runCatching {
                val out = store.startWrite()
                try {
                    out.write(snapshot.toByteArray(Charsets.US_ASCII))
                    store.finishWrite(out)
                } catch (error: Exception) {
                    store.failWrite(out)
                }
            }
        }, 800, TimeUnit.MILLISECONDS)
    }

    fun report(context: Context): String = synchronized(lock) {
        init(context)
        if (lines.isNotEmpty()) lines.joinToString("\n", postfix = "\n") else if (hideSaved) "" else saved()
    }

    fun show(activity: Activity) {
        val running = enabled(activity)
        val state = if (running) R.string.audio_trace_running else R.string.audio_trace_off
        val actions = intArrayOf(
            if (running) R.string.audio_trace_stop else R.string.audio_trace_start,
            R.string.audio_trace_workouts, R.string.audio_trace_legacy, R.string.audio_trace_clear
        )
        AlertDialog.Builder(activity).setTitle(state)
            .setItems(actions.map { activity.getString(it) }.toTypedArray()) { _, which ->
                when (which) {
                    0 -> if (running) stop(activity) else begin(activity)
                    1 -> selectWorkout(activity)
                    2 -> legacyMenu(activity)
                    3 -> clear(activity)
                }
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun selectWorkout(activity: Activity) {
        // The report may flush an independent store. Do not queue multiple
        // readers or delay existing capture persistence on its own worker.
        if (!reportPending.compareAndSet(false, true)) return
        reportWorker.execute {
            val reports = runCatching { WorkoutTrace.reports(activity.applicationContext) }
            activity.runOnUiThread {
                reportPending.set(false)
                if (activity.isFinishing || activity.isDestroyed || !activity.window.decorView.isShown)
                    return@runOnUiThread
                val rows = reports.getOrNull()
                if (rows.isNullOrEmpty()) {
                    AlertDialog.Builder(activity).setTitle(R.string.audio_trace_workouts)
                        .setMessage(if (rows == null) R.string.audio_trace_workouts_unavailable
                            else R.string.audio_trace_workouts_empty)
                        .setPositiveButton(android.R.string.ok, null)
                        .setNeutralButton(R.string.audio_trace_legacy) { _, _ -> legacyMenu(activity) }.show()
                    return@runOnUiThread
                }
                val labels = rows.mapIndexed { index, row ->
                    val state = when (workoutTraceState(row.body)) {
                        "closed" -> R.string.audio_trace_workout_closed
                        "open" -> R.string.audio_trace_workout_open
                        else -> R.string.audio_trace_workout_unknown
                    }
                    activity.getString(R.string.audio_trace_workout_label, index + 1,
                        workoutTraceShortId(row.id), activity.getString(state))
                }.toTypedArray()
                AlertDialog.Builder(activity).setTitle(R.string.audio_trace_workouts)
                    .setItems(labels) { _, which -> selectedWorkout(activity, labels[which], rows[which]) }
                    .setNegativeButton(android.R.string.cancel, null).show()
            }
        }
    }

    private fun selectedWorkout(activity: Activity, label: String, row: WorkoutTraceReport) {
        val actions = intArrayOf(R.string.audio_trace_qr_summary, R.string.audio_trace_view,
            R.string.audio_trace_share, R.string.audio_trace_qr_detail)
        AlertDialog.Builder(activity).setTitle(label)
            .setItems(actions.map { activity.getString(it) }.toTypedArray()) { _, which ->
                when (which) {
                    0 -> showWorkoutTraceQrSummary(activity, row.id, row.body)
                    1 -> view(activity, row.body)
                    2 -> share(activity, row.body) { showWorkoutTraceQrSummary(activity, row.id, row.body) }
                    3 -> showWorkoutTraceQrDetails(activity, row.id, row.body)
                }
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun legacyMenu(activity: Activity) {
        val actions = intArrayOf(R.string.audio_trace_view, R.string.audio_trace_share, R.string.audio_trace_qr)
        AlertDialog.Builder(activity).setTitle(R.string.audio_trace_legacy)
            .setItems(actions.map { activity.getString(it) }.toTypedArray()) { _, which ->
                when (which) {
                    0 -> view(activity)
                    1 -> share(activity)
                    2 -> qr(activity)
                }
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun view(activity: Activity, body: String = report(activity)) {
        val log = TextView(activity).apply {
            text = body.ifBlank { activity.getString(R.string.audio_trace_empty) }
            setTextIsSelectable(true)
        }
        AlertDialog.Builder(activity).setTitle(R.string.audio_trace_view)
            .setView(ScrollView(activity).apply { addView(log) })
            .setPositiveButton(android.R.string.ok, null).show()
    }

    private fun share(activity: Activity, body: String = report(activity), fallback: () -> Unit = { qr(activity) }) {
        if (body.isBlank()) { view(activity, body); return }
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, body)
        try {
            activity.startActivity(Intent.createChooser(intent, activity.getString(R.string.audio_trace_share)))
        } catch (_: ActivityNotFoundException) {
            fallback()
        } catch (_: SecurityException) {
            fallback()
        }
    }

    private fun qr(activity: Activity, body: String = report(activity)) {
        if (body.isBlank()) { view(activity, body); return }
        showTimerTraceQr(activity, body)
    }
}

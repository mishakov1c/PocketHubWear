package dev.mishakov.pockethub.wear

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlin.math.PI
import kotlin.math.sin

internal data class SignalOptions(val sound: Boolean = true, val vibration: Boolean = true, val voice: Boolean = false) {
    fun save(context: Context, kind: TimerKind) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(kind.name + "_sound", sound)
            .putBoolean(kind.name + "_buzz", vibration)
            .apply { if (kind == TimerKind.TABATA) putBoolean("TABATA_voice", voice) }
            .apply()
    }

    companion object {
        const val FILE = "timer_signals"
        fun read(context: Context, kind: TimerKind): SignalOptions {
            val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            return SignalOptions(
                prefs.getBoolean(kind.name + "_sound", true),
                prefs.getBoolean(kind.name + "_buzz", true),
                kind == TimerKind.TABATA && prefs.getBoolean("TABATA_voice", false)
            )
        }
    }
}

// Each sound, including pauses between notes, uses a single static AudioTrack.
internal data class Pattern(val hz: Int, val timings: LongArray, val laterNotes: List<Int> = emptyList()) {
    val duration = timings.sum()
    fun pcm(): ByteArray {
        // 24 kHz, mono, signed 16-bit little endian. Short ramps avoid clicks on the watch speaker.
        val bytes = ByteArray(duration.toInt() * 24 * 2)
        var frame = 0
        for ((segment, ms) in timings.withIndex()) {
            val count = ms.toInt() * 24
            if (segment % 2 != 0) {
                val frequency = if (segment == 1 || laterNotes.isEmpty()) hz else laterNotes[segment / 2 - 1]
                for (i in 0 until count) {
                    val ramp = minOf(i, count - 1 - i, 144) / 144.0
                    val value = (22_000 * ramp * sin(2 * PI * frequency * i / 24_000.0)).toInt()
                    bytes[(frame + i) * 2] = value.toByte()
                    bytes[(frame + i) * 2 + 1] = (value shr 8).toByte()
                }
            }
            frame += count
        }
        return bytes
    }
}

internal val Chime.pattern get() = when (this) {
    Chime.THREE -> Pattern(740, longArrayOf(0, 95, 95, 95))
    Chime.START -> Pattern(880, longArrayOf(0, 180))
    Chime.ZERO -> Pattern(1_100, longArrayOf(0, 330))
    Chime.CHANGE -> Pattern(990, longArrayOf(0, 350, 160, 350, 160, 350))
    Chime.FINISH -> Pattern(784, longArrayOf(0, 160, 80, 160, 80, 470), listOf(988, 1_319))
}

// Keep the existing motor feedback independent of the new audio envelopes.
private val Chime.vibrationPattern get() = when (this) {
    Chime.THREE -> Pattern(740, longArrayOf(0, 90))
    Chime.FINISH -> Pattern(784, longArrayOf(0, 450, 160, 450))
    else -> pattern
}

private val alarmAudio by lazy {
    AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()
}

/** Capture the originating cue before asynchronous Android callbacks. */
internal class AudioCueDiagnostic(
    private val kind: TimerKind,
    private val cue: Chime,
    private val sink: (TimerKind, Chime, String) -> Unit,
) {
    private companion object {
        val nextAttempt = java.util.concurrent.atomic.AtomicLong()
    }

    fun result(token: String, fields: String = "") {
        // The callback is observation only; failures never interrupt an alert.
        runCatching { sink(kind, cue, if (fields.isEmpty()) "result=$token" else "result=$token $fields") }
    }

    fun attempt(mode: String): Long = nextAttempt.incrementAndGet().also {
        result("attempt", "a=$it mode=$mode")
    }

    fun failure(stage: String, error: Throwable, attempt: Long? = null) {
        val type = error.javaClass.simpleName.take(36).filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' }
        result("exception", (attempt?.let { "a=$it " } ?: "") + "at=$stage type=${type.ifEmpty { "Unknown" }}")
    }
}

/** Alarm output is independent of UI focus, touch-feedback preferences and phone connectivity. */
internal class TimerAlerts(context: Context) {
    private companion object {
        const val VOICE_RATE = 22_050
        // Alarm receiver and live service can each own TimerAlerts; audio is sequential on the main thread.
        var speechUntil = 0L
        private var traceSequence = 0
        fun voiceMillis(bytes: ByteArray?) = (bytes?.size ?: 0) * 1_000L / (VOICE_RATE * 2L)
    }
    private val app = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())

    fun play(
        cues: Map<TimerKind, Chime>,
        voicePhase: Phase? = null,
        diagnostic: ((TimerKind, Chime, String) -> Unit)? = null,
    ) {
        if (cues.isEmpty()) return
        val settings = cues.keys.associateWith { SignalOptions.read(app, it) }
        // Simultaneous phases: independently choose the strongest requested cue on each channel.
        val canUseVoice = settings[TimerKind.TABATA]?.voice == true &&
            app.resources.configuration.locales[0]?.language == "ru"
        val soundEntry = cues.entries.filter {
            settings.getValue(it.key).sound
        }.maxByOrNull { it.value }
        val sound = soundEntry?.value?.pattern
        val requestedVoice = voicePhase.takeIf {
            soundEntry?.key == TimerKind.TABATA && soundEntry.value == Chime.ZERO && canUseVoice
        }
        val audio = if (diagnostic != null) {
            var selected: AudioCueDiagnostic? = null
            for ((kind, cue) in cues) {
                val observed = AudioCueDiagnostic(kind, cue, diagnostic)
                when {
                    !settings.getValue(kind).sound -> observed.result("muted")
                    soundEntry?.key != kind -> observed.result("coalesced", "winner=${soundEntry?.key ?: "none"}")
                    else -> {
                        selected = observed
                        observed.result("eligible", "voice=${requestedVoice ?: "none"}")
                    }
                }
            }
            selected
        } else null
        val speech = requestedVoice?.let { offlineClip(it) }
        if (audio != null) audio.result(
            "clip",
            "state=${if (speech != null) "present" else if (requestedVoice != null) "missing" else "not-requested"}",
        )
        val buzz = cues.filterKeys { settings.getValue(it).vibration }.values.maxOrNull()?.vibrationPattern
        val tracing = TimerTrace.enabled(app)
        if (tracing) {
            val cue = cues[TimerKind.TABATA] ?: cues[TimerKind.POMODORO]
            TimerTrace.record(app, TimerTrace.Event.ROUTE,
                "cue=$cue sound=${sound != null} haptic=${buzz != null} phase=$voicePhase clip=${speech != null}")
            if (sound == null) TimerTrace.record(app, TimerTrace.Event.SKIP, "audio muted-or-absent")
            if (sound != null && SystemClock.elapsedRealtime() < speechUntil)
                TimerTrace.record(app, TimerTrace.Event.SKIP, "audio voice-in-flight")
        }
        if (sound == null && buzz == null) return
        val tail = maxOf(sound?.duration ?: 0L, buzz?.duration ?: 0L, voiceMillis(speech)) + 300L
        val lock = app.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketHubWear:timer-cue")
        lock.acquire(tail + 500L)
        handler.postDelayed({ if (lock.isHeld) lock.release() }, tail)
        // A watch without a vibrator must still play audio and vice versa.
        try {
            if (buzz != null) vibrate(buzz)
        } catch (_: RuntimeException) {
            if (tracing) TimerTrace.record(app, TimerTrace.Event.HAPTIC, "motor-error")
            // Optional motor unavailable or disabled by this device.
        }
        try {
            if (sound != null && SystemClock.elapsedRealtime() >= speechUntil) {
                // No queue, no boundary replay, and a simultaneous tone must not interrupt a word.
                if (speech != null && playPcm(speech, voiceMillis(speech), sound, VOICE_RATE, audio, "voice")) {
                    speechUntil = SystemClock.elapsedRealtime() + voiceMillis(speech) + 30L
                } else {
                    tone(sound, audio)
                }
            } else if (sound != null) {
                audio?.result("voice-inflight")
            }
        } catch (error: RuntimeException) {
            audio?.failure("dispatch", error)
            if (tracing) TimerTrace.record(app, TimerTrace.Event.AUDIO, "fallback-exception")
            // No working audio output. Do not cancel subsequent phases.
        }
    }

    @Suppress("DEPRECATION")
    private fun vibrate(pattern: Pattern) {
        val motor = if (Build.VERSION.SDK_INT >= 31) {
            app.getSystemService(VibratorManager::class.java).defaultVibrator
        } else {
            app.getSystemService(Vibrator::class.java)
        }
        if (!motor.hasVibrator()) return
        val effect = VibrationEffect.createWaveform(pattern.timings, -1)
        if (Build.VERSION.SDK_INT >= 33) {
            motor.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
        } else {
            motor.vibrate(effect, alarmAudio)
        }
    }

    private fun offlineClip(phase: Phase): ByteArray? {
        val name = when (phase) {
            Phase.WORK -> "work"
            Phase.REST -> "rest"
            else -> return null
        }
        val language = when (app.resources.configuration.locales[0]?.language) {
            "ru" -> "ru"
            else -> return null
        }
        return try {
            app.assets.open("voice/${language}_${name}.pcm").use { input ->
                val bounded = ByteArray(48_001)
                var size = 0
                while (size < bounded.size) {
                    val count = input.read(bounded, size, bounded.size - size)
                    if (count < 0) break
                    if (count == 0) return null
                    size += count
                }
                if (size in 48..48_000 && size % 2 == 0) bounded.copyOf(size) else null
            }
        } catch (_: java.io.IOException) {
            null
        }
    }

    private fun playPcm(
        pcm: ByteArray, duration: Long, pattern: Pattern, sampleRate: Int = 24_000,
        audio: AudioCueDiagnostic? = null, mode: String = "tone",
    ): Boolean {
        val attemptId = audio?.attempt(mode)
        var pending: AudioTrack? = null
        var attempt = "build"
        val traceId = if (TimerTrace.enabled(app)) ++traceSequence else 0
        try {
            val track = AudioTrack.Builder()
                .setAudioAttributes(alarmAudio)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size)
                .build()
            pending = track
            attempt = "write"
            val written = track.write(pcm, 0, pcm.size)
            if (traceId != 0) TimerTrace.record(app, TimerTrace.Event.AUDIO,
                "id=$traceId write=$written expected=${pcm.size} rate=$sampleRate hz=${pattern.hz}")
            audio?.result("write", "a=$attemptId n=$written want=${pcm.size}")
            check(written == pcm.size)
            val frames = pcm.size / 2
            val observer = audio
            if ((traceId != 0 || observer != null) && frames > 1) runCatching {
                track.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
                    override fun onMarkerReached(audio: AudioTrack) {
                        val head = runCatching { audio.playbackHeadPosition }
                        head.onSuccess { value ->
                            if (traceId != 0) TimerTrace.record(app, TimerTrace.Event.END, "id=$traceId marker head=$value target=$frames")
                            observer?.result("marker", "a=$attemptId head=$value frames=$frames")
                        }.onFailure { observer?.failure("marker-head", it, attemptId) }
                    }
                    override fun onPeriodicNotification(audio: AudioTrack) = Unit
                }, handler)
                val registration = track.setNotificationMarkerPosition(frames - 1)
                observer?.result("mark-reg", "a=$attemptId code=$registration frames=$frames")
            }.onFailure { observer?.failure("mark-reg", it, attemptId) }
            attempt = "play"
            track.play()
            if (traceId != 0) runCatching {
                val mgr = app.getSystemService(AudioManager::class.java)
                TimerTrace.record(app, TimerTrace.Event.AUDIO,
                    "id=$traceId start state=${track.playState} route=${track.routedDevice?.type ?: -1} alarmUnmuted=${!mgr.isStreamMute(AudioManager.STREAM_ALARM)} alarmLevelNonzero=${mgr.getStreamVolume(AudioManager.STREAM_ALARM) > 0}")
            }
            val playing = track.playState == AudioTrack.PLAYSTATE_PLAYING
            audio?.result(if (playing) "submitted" else "not-playing", "a=$attemptId frames=$frames")
            check(playing)
            handler.postDelayed({
                if (traceId != 0 || audio != null) runCatching {
                    val head = track.playbackHeadPosition
                    if (traceId != 0) TimerTrace.record(app, TimerTrace.Event.END,
                        "id=$traceId release head=$head target=$frames ${if (head >= frames - 1) "consumed" else "short-or-unreported"}")
                    audio?.result(if (head >= frames - 1) "frames-consumed" else "short-head",
                        "a=$attemptId head=$head frames=$frames")
                }.onFailure { audio?.failure("release-head", it, attemptId) }
                // Discard this completed word's guard, never a newer word's lease.
                if (mode == "voice" && SystemClock.elapsedRealtime() >= speechUntil) speechUntil = 0L
                track.release()
            }, duration + 250L)
            return true
        } catch (error: RuntimeException) {
            audio?.failure(attempt, error, attemptId)
            if (traceId != 0) TimerTrace.record(app, TimerTrace.Event.AUDIO, "id=$traceId failed=$attempt")
            pending?.release()
            return false
        }
    }

    @Suppress("DEPRECATION")
    private fun tone(pattern: Pattern, audio: AudioCueDiagnostic?) {
        if (!playPcm(pattern.pcm(), pattern.duration, pattern, audio = audio)) {
            // Some OEM drivers cannot play short static PCM. Stay on the user's alarm stream.
            val fallbackAttempt = audio?.attempt("fallback")
            val fallback = try { ToneGenerator(AudioManager.STREAM_ALARM, 80) }
            catch (error: RuntimeException) {
                audio?.failure("fallback-create", error, fallbackAttempt)
                throw error
            }
            handler.postDelayed({ fallback.release() }, pattern.duration + 250L)
            val started = try {
                fallback.startTone(
                    if (pattern.duration < 150) ToneGenerator.TONE_PROP_BEEP else ToneGenerator.TONE_PROP_ACK,
                    pattern.duration.toInt()
                )
            } catch (error: RuntimeException) {
                audio?.failure("fallback-start", error, fallbackAttempt)
                throw error
            }
            audio?.result(if (started) "fallback-accepted" else "fallback-rejected",
                "a=$fallbackAttempt end=${if (started) "unobservable" else "none"}")
            if (TimerTrace.enabled(app)) TimerTrace.record(app, TimerTrace.Event.AUDIO,
                "tone-fallback accepted=$started millis=${pattern.duration} end=unobservable")
        }
    }
}

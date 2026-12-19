from pathlib import Path
import os, shutil, subprocess, sys
out=Path(sys.argv[1]).resolve()
root=Path(os.environ["RUNNER_TEMP"]).resolve()
if root not in out.parents or out.exists():
    raise SystemExit("fixture must be a new directory in runner temp")
tracked=subprocess.check_output(["git","ls-files","-z"]).decode().split("\0")
for name in filter(None, tracked):
    if not Path(name).is_file(): continue
    dest=out/name
    dest.parent.mkdir(parents=True,exist_ok=True)
    shutil.copy2(name,dest)
def patch(path, old, new):
    q=out/path
    s=q.read_text()
    assert s.count(old)==1,(path,old)
    q.write_text(s.replace(old,new))
patch("wear/build.gradle.kts",'applicationId = "dev.mishakov.pockethub.release"','applicationId = "dev.mishakov.pockethub.timerlab"')
src="wear/src/main/java/dev/mishakov/pockethub/wear/"
patch(src+"Timer.kt","POMODORO_10(TimerKind.POMODORO, 4, 10 * 60, 2 * 60, 5 * 60)","POMODORO_10(TimerKind.POMODORO, 4, 60, 60, 60)")
patch(src+"TimerAlerts.kt","        if (cues.isEmpty()) return","""        if (cues.isEmpty()) return
        val power = app.getSystemService(PowerManager::class.java)
        val display = app.getSystemService(android.hardware.display.DisplayManager::class.java)
            .getDisplay(android.view.Display.DEFAULT_DISPLAY).state
        android.util.Log.i("PHWTimerLab", "CUE=$cues interactive=${power.isInteractive} display=$display idle=${power.isDeviceIdleMode} elapsed=${android.os.SystemClock.elapsedRealtime()}")""")
patch(src+"TimerAlerts.kt","            motor.vibrate(effect, alarmAudio)\n        }",
    """            motor.vibrate(effect, alarmAudio)
        }
        android.util.Log.i("PHWTimerLab", "HAPTIC_SUBMITTED hz=${pattern.hz}")""")
patch(src+"TimerAlerts.kt","            track.play()","""            track.play()
            android.util.Log.i("PHWTimerLab", "AUDIO_PLAY state=${track.playState} hz=${pattern.hz} millis=$duration rate=$sampleRate")""")

patch(src+"TimerWake.kt", "        TimerWake.read(intent)?.let { TimerService.receiveWake(context.applicationContext, it) }", """        val power = context.getSystemService(android.os.PowerManager::class.java)
        val display = context.getSystemService(android.hardware.display.DisplayManager::class.java)
            .getDisplay(android.view.Display.DEFAULT_DISPLAY).state
        android.util.Log.i("PHWTimerLab", "WAKE_RECEIVER interactive=${power.isInteractive} display=$display idle=${power.isDeviceIdleMode} elapsed=${android.os.SystemClock.elapsedRealtime()}")
        TimerWake.read(intent)?.let { TimerService.receiveWake(context.applicationContext, it) }""")

# A different preset from the cue checks finishes naturally in a short lab window.
patch(src+"Timer.kt", "TABATA_8(TimerKind.TABATA, 8, 20, 10)", "TABATA_8(TimerKind.TABATA, 1, 10, 0)")
# Shorter lab-only 8-round preset keeps the full transitions tractable.
patch(src+"Timer.kt", "TABATA_4(TimerKind.TABATA, 4, 20, 10)", "TABATA_4(TimerKind.TABATA, 8, 10, 10)")
manifest="wear/src/main/AndroidManifest.xml"
patch(manifest, "</application>", """
        <receiver android:name=".LabNoticeProbe" android:exported="true" />
        <activity android:name=".LabNoticeTap" android:exported="true"
            android:taskAffinity="dev.mishakov.pockethub.timerlab.noticetap" />
    </application>""")
(out/(src+"LabNoticeProbe.kt")).write_text("""
package dev.mishakov.pockethub.wear

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.wear.ongoing.OngoingActivity

/** Temporary lab APK only: invoke the exact same PendingIntent as a system surface tap. */
class LabNoticeProbe : BroadcastReceiver() {
    private val regexCue = Regex("(?:^|[ ])(PLAN|DECIDE|AUDIO)[ ]+cue=([^ ]+)")
    override fun onReceive(context: Context, intent: Intent) {
        if (context.packageName != "dev.mishakov.pockethub.timerlab") return
        if (intent.getBooleanExtra("labWorkoutRead", false)) {
            resultData = WorkoutTrace.reports(context).joinToString(";") { report ->
                val lines = report.body.lines()
                val header = lines.first()
                fun field(key: String) = header.split(' ').first { it.startsWith("$key=") }.substringAfter('=')
                fun cues(stage: String) = lines.mapNotNull { line ->
                    regexCue.find(line)?.takeIf { it.groupValues[1] == stage }?.groupValues?.get(2)
                }.toSet()
                val planned = cues("PLAN")
                val decided = cues("DECIDE")
                val audio = cues("AUDIO")
                val full = (planned intersect decided intersect audio).size
                "workout=${report.id} state=${field("state")} lost=${field("lost")} " +
                    "older=${field("olderOmitted")} plan=${planned.size} decide=${decided.size} " +
                    "audio=${audio.size} linked=$full"
            }
            return
        }
        if (intent.getBooleanExtra("labTraceRead", false)) {
            val trace = TimerTrace.report(context)
            val lines = trace.lines()
            fun counted(piece: String) = lines.count { piece in it }
            resultData = "tick=${counted(" TICK ")} route=${counted(" ROUTE ")} wake=${counted(" WAKE ")} " +
                "write=${counted(" write=")} start=${counted(" start state=")} release=${counted(" release head=")} " +
                "toggle=${counted(" PAUSE ")} reset=${counted(" RESET ")}"
            return
        }
        if (intent.getBooleanExtra("labTraceBegin", false)) {
            TimerTrace.begin(context)
            resultData = "trace-opted-in"
            return
        }
        if (intent.getBooleanExtra("labVoiceOn", false)) {
            val kind = TimerKind.TABATA
            SignalOptions.read(context, kind).copy(voice = true).save(context, kind)
            context.getSystemService(android.app.LocaleManager::class.java).applicationLocales =
                android.os.LocaleList.forLanguageTags("ru")
            resultData = "voice-opted-in"
            return
        }
        val id = intent.getIntExtra("noticeId", -1)
        if (id !in 710..712) return
        val notice = OngoingActivity.recoverOngoingActivity(context, id)
        resultData = if (notice == null) "absent" else "present"
    }
}

/** The shell explicitly opens this visible lab surface as a simulated user action. */
class LabNoticeTap : android.app.Activity() {
    override fun onCreate(state: android.os.Bundle?) {
        super.onCreate(state)
        if (packageName != "dev.mishakov.pockethub.timerlab") { finish(); return }
        val id = intent.getIntExtra("noticeId", -1)
        val notice = if (id in 710..712) OngoingActivity.recoverOngoingActivity(this, id) else null
        if (notice != null) {
            val options = android.app.ActivityOptions.makeBasic()
            if (android.os.Build.VERSION.SDK_INT >= 34) options.setPendingIntentBackgroundActivityStartMode(
                android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
            // Foreground, explicit user stand-in. Never available in the release APK.
            window.decorView.postDelayed({
                notice.touchIntent.send(this, 0, null, null, null, null, options.toBundle())
                finish()
            }, 400)
        } else finish()
    }
}
""")

patch(src+"WearActivity.kt", "                    timers.reset(kind)", """                    android.util.Log.i("PHWTimerLab", "RESET_CLICK kind=$kind")
                    timers.reset(kind)""")
patch(src+"WearActivity.kt", "                    it.performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM)",
    """                    val haptic = it.performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM)
                    android.util.Log.i("PHWTimerLab", "RESET_HAPTIC_REQUEST kind=$kind accepted=$haptic")""")

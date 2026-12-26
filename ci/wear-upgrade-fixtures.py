"""Generate LAB-ONLY copies for Android Keystore and in-place upgrade checks."""
import os
from pathlib import Path
import shutil
import sys

if len(sys.argv) != 2:
    raise SystemExit("usage: wear-upgrade-fixtures.py RUNNER_TEMP/isolated-checkout")
source = Path.cwd().resolve()
target = Path(sys.argv[1]).resolve()
runner_temp = Path(os.environ["RUNNER_TEMP"]).resolve()
if target == source or runner_temp not in target.parents:
    raise SystemExit("fixtures must stay outside the release checkout in runner temp")
shutil.copytree(source, target, ignore=shutil.ignore_patterns(
    ".git", ".gradle", ".kotlin", ".github", "build", "local.properties"))
p = target / "wear/build.gradle.kts"
s = p.read_text()
if s.count('applicationId = "dev.mishakov.pockethub.release"') != 1:
    raise SystemExit("unexpected package declaration")
p.write_text(s.replace('applicationId = "dev.mishakov.pockethub.release"',
    'applicationId = "dev.mishakov.pockethub.upgradelab"'))
p = target / "wear/src/main/java/dev/mishakov/pockethub/wear/WearActivity.kt"
s = p.read_text()
hook = "        super.onCreate(savedInstanceState)\n"
if s.count(hook) != 1:
    raise SystemExit("unexpected activity entry")
fixture = '''
        // Upgrade-lab only: retain QR rendering coverage outside the actual About screen.
        if (intent.getBooleanExtra("phwSyntheticTraceViewer", false)) {
            check(packageName == "dev.mishakov.pockethub.upgradelab")
            window.decorView.post {
                about.open()
                TimerTrace.show(this)
            }
        }
        intent.getStringExtra("phwSyntheticTraceOperation")?.let { action ->
            Thread {
                check(packageName == "dev.mishakov.pockethub.upgradelab")
                val workoutId = "11111111111111111111111111111111"
                val traceFile = java.io.File(noBackupFilesDir, "timer-audio-trace-v1.txt")
                when (action) {
                    "seed" -> {
                        check(!traceFile.exists())
                        WorkoutTrace.open(this, workoutId, "kind=TABATA rounds=8")
                        WorkoutTrace.record(this, workoutId, "AUDIO", "cue=WORK1_edge result=submitted")
                        WorkoutTrace.close(this, workoutId, "completed")
                        TimerTrace.begin(this)
                        repeat(40) { i ->
                            TimerTrace.record(this, TimerTrace.Event.TICK,
                                "kind=TABATA r=${1 + i / 5} phase=WORK left=1000 cue=THREE late=${300 + i} cpuLate=5 screen=false/1")
                        }
                        TimerTrace.record(this, TimerTrace.Event.AUDIO, "track start sample")
                        TimerTrace.record(this, TimerTrace.Event.END, "track marker done")
                        TimerTrace.record(this, TimerTrace.Event.AUDIO, "write failed=3")
                        TimerTrace.record(this, TimerTrace.Event.SKIP, "wake stale")
                        TimerTrace.stop(this)
                        repeat(100) {
                            if (!traceFile.isFile || !traceFile.readText().contains("wake stale")) Thread.sleep(50)
                        }
                    }
                    "verify" -> {
                        check(!TimerTrace.enabled(this))
                        check(!getSharedPreferences("timer_audio_trace", android.content.Context.MODE_PRIVATE).contains("until"))
                        TimerTrace.record(this, TimerTrace.Event.TICK, "after-upgrade")
                    }
                    else -> error("not a synthetic trace operation")
                }
                val report = TimerTrace.report(this)
                check(traceFile.isFile && traceFile.readText() == report)
                check(report.lineSequence().count { " TICK kind=TABATA " in it } == 40)
                check(report.contains("wake stale") && report.contains("marker done"))
                if (action == "seed") {
                    // Recreate the old opt-in lease before replacement, without rewriting the log.
                    val started = android.os.SystemClock.elapsedRealtime()
                    check(getSharedPreferences("timer_audio_trace", android.content.Context.MODE_PRIVATE).edit()
                        .putLong("start", started).putLong("until", started + 1_800_000L).commit())
                }
                val training = WorkoutTrace.reports(this).single()
                check(training.id == workoutId && training.body.contains("state=closed"))
                check(training.body.contains("cue=WORK1_edge result=submitted"))
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest((report + training.body).encodeToByteArray())
                    .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
                android.util.Log.i("PHWEmulatorFixture", "TRACE-HASH " + digest)
            }.start()
        }
        intent.getStringExtra("phwSyntheticWalletOperation")?.let { action ->
            Thread {
                check(packageName == "dev.mishakov.pockethub.upgradelab")
                val file = WalletReplicaFile.appPrivate(this)
                val code = packageManager.getPackageInfo(packageName, 0).longVersionCode
                val phone = "EMULATOR-WEAR-FIXTURE"
                val seed = """{"schemaVersion":1,"revision":3,"cards":[{"id":"00000000-0000-4000-8000-000000000001","name":"Synthetic Watch Fixture","format":"CODE128","payload":"001234567890"}]}"""
                val clear = """{"schemaVersion":1,"revision":7,"cards":[]}"""
                if (action.startsWith("channel-")) {
                    val prefs = getSharedPreferences("wear_update", android.content.Context.MODE_PRIVATE)
                    when (action) {
                        "channel-seed-on" -> check(prefs.edit().putBoolean("include_beta", true).commit())
                        "channel-seed-off" -> check(prefs.edit().putBoolean("include_beta", false).commit())
                        "channel-verify-on" -> check(prefs.contains("include_beta") && prefs.getBoolean("include_beta", false))
                        "channel-verify-off" -> check(prefs.contains("include_beta") && !prefs.getBoolean("include_beta", true))
                        "channel-reset" -> check(prefs.edit().remove("include_beta").commit())
                        else -> error("not a synthetic channel operation")
                    }
                    android.util.Log.i("PHWEmulatorFixture", "PASS code=" + code + " action=" + action)
                    return@Thread
                }
                if (action.startsWith("media-choice-")) {
                    val prefs = getSharedPreferences("media_pc_selection", android.content.Context.MODE_PRIVATE)
                    when (action) {
                        "media-choice-seed" -> check(prefs.edit().putString("phone_node", "fixture-phone")
                            .putString("pc_id", "11111111-1111-4111-8111-111111111111").putString("pc_name", "Ноутбук").commit())
                        "media-choice-verify" -> check(prefs.getString("phone_node", null) == "fixture-phone" &&
                            prefs.getString("pc_id", null) == "11111111-1111-4111-8111-111111111111")
                        "media-choice-clear" -> check(prefs.edit().clear().commit())
                        else -> error("not a synthetic media choice operation")
                    }
                    android.util.Log.i("PHWEmulatorFixture", "PASS code=" + code + " action=" + action)
                    return@Thread
                }
                if (action.startsWith("modules-")) {
                    val prefs = getSharedPreferences("watch_modules", android.content.Context.MODE_PRIVATE)
                    when (action) {
                        "modules-seed" -> check(prefs.edit().putInt("visible", 5).commit())
                        "modules-verify" -> check(prefs.getInt("visible", -1) == 5)
                        "modules-restore" -> check(prefs.edit().putInt("visible", 7).commit())
                        else -> error("not a synthetic module operation")
                    }
                    android.util.Log.i("PHWEmulatorFixture", "PASS code=" + code + " action=" + action)
                    return@Thread
                }
                val value = when (action) {
                    "seed" -> requireNotNull(file.replace(phone, file.restore(), seed.encodeToByteArray()))
                    "clear" -> requireNotNull(file.replace(phone, file.restore(), clear.encodeToByteArray()))
                    "verify", "verify-empty" -> file.restore()
                    else -> error("not a synthetic test action")
                }
                if (action == "verify-empty" || action == "clear") {
                    check(value.revisionFor(phone) == 7L && value.inbox.rows().isEmpty())
                } else {
                    check(value.revisionFor(phone) == 3L)
                    val row = value.inbox.rows().single()
                    check(row.title == "Synthetic Watch Fixture")
                    check(value.inbox.showOnTap(row) { format, payload ->
                        check(format == CardFormat.CODE128 && payload == "001234567890")
                    })
                }
                android.util.Log.i("PHWEmulatorFixture", "PASS code=" + code + " action=" + action)
            }.start()
        }
'''
p.write_text(s.replace(hook, hook + fixture))

# Only candidate lab checkout contains the new module. No fixture is compiled into the release.
media_line = "internal var mediaPc = MediaPcScreen(this)"
if media_line in p.read_text():
    p.write_text(p.read_text().replace(media_line, "internal var mediaPc = MediaPcScreen(this, PHWMediaLabFixture())"))
    p.with_name("PHWMediaLabFixture.kt").write_text(r"""package dev.mishakov.pockethub.wear

internal class PHWMediaLabFixture : MediaPcLink {
    private val a = "11111111-1111-4111-8111-111111111111"
    private val b = "22222222-2222-4222-8222-222222222222"
    private var playing = false
    private var track = 1
    private var revision = 1L
    override fun phones(done: (List<MediaPcPhone>?) -> Unit) {
        done(listOf(MediaPcPhone("fixture-phone", "Телефон (тест)")))
    }
    override fun request(phone: String, request: MediaPcRequest, active: () -> Boolean, done: (MediaPcReply?) -> Unit) {
        check(active() && phone == "fixture-phone")
        android.util.Log.i("PHWMediaLabFixture", "RPC " + request.operation)
        when (request.operation) {
            "list" -> done(MediaPcReply("ok", listOf(MediaPcDevice(a, "Ноутбук"), MediaPcDevice(b, "Рабочий ПК"))))
            "state", "command" -> {
                val pc = requireNotNull(request.pcId)
                if (pc == b) { done(MediaPcReply("offline")); return }
                if (request.operation == "command") {
                    val cmd = org.json.JSONObject(request.bytes.decodeToString()).getJSONObject("command")
                    check(cmd.getString("revision") == revision.toString())
                    when (cmd.getString("action")) {
                        "setPlaying" -> playing = cmd.getBoolean("playing")
                        "next" -> track++
                        "previous" -> track--
                        else -> error("invalid command")
                    }
                    revision++
                }
                done(MediaPcReply("ok", state = MediaPcState(a, "Ноутбук", b, true, a, revision.toString(), "A".repeat(43),
                    playing, "Тестовая композиция $track", "Исполнитель", "", true, true, true, "ready"),
                    result = if (request.operation == "command") "accepted" else null))
            }
            else -> error("unexpected operation")
        }
    }
}
""")

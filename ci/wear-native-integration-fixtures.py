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
        intent.getStringExtra("phwSyntheticWalletOperation")?.let { action ->
            Thread {
                check(packageName == "dev.mishakov.pockethub.upgradelab")
                val file = WalletReplicaFile.appPrivate(this)
                val code = packageManager.getPackageInfo(packageName, 0).longVersionCode
                val phone = "EMULATOR-WEAR-FIXTURE"
                val seed = """{"schemaVersion":1,"revision":3,"cards":[{"id":"00000000-0000-4000-8000-000000000001","name":"Synthetic Watch Fixture","format":"CODE128","payload":"001234567890"}]}"""
                val clear = """{"schemaVersion":1,"revision":7,"cards":[]}"""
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

# Only disposable fixtures use this transport; production keeps canonical HTTPS.
about=target/"wear/src/main/java/dev/mishakov/pockethub/wear/AboutWatchScreen.kt"
s=about.read_text()
original="private val source: WearUpdateSource = GitHubWearUpdates(),"
assert s.count(original)==1
about.write_text(s.replace(original, """private val source: WearUpdateSource = GitHubWearUpdates(
        connect = { remote ->
            val path = when (remote.host) {
                "api.github.com" -> "/releases.json"
                "github.com" -> "/next.apk"
                else -> error("Unexpected fixture host")
            }
            java.net.URL("http://127.0.0.1:18745" + path).openConnection() as java.net.HttpURLConnection
        }
    ),"""))
manifest=target/"wear/src/main/AndroidManifest.xml"
s=manifest.read_text()
assert s.count('android:usesCleartextTraffic="false"')==1
manifest.write_text(s.replace('android:usesCleartextTraffic="false"','android:usesCleartextTraffic="true"'))

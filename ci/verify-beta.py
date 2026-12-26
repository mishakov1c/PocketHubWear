"""Check both APKs after a clean Gradle build; never sign or install either one."""
import hashlib
import os
from pathlib import Path
import re
import subprocess
import zipfile
from xml.etree import ElementTree as ET

ROOT = Path("wear/build")
TOOLS = Path(os.environ["ANDROID_HOME"]) / "build-tools/36.0.0"
REQUIRED = {
    "FavoritesInboxTest", "TimerTest", "WalletScreensTest",
    "WalletSymbolTest", "WearActivityTest", "WalletReceiverTest",
    "TabataVoiceTest", "TimerAudioDiagnosticTest", "WorkoutTimerDiagnosticsTest",
    "CuePlanTest", "TimerServiceTest", "TimerPresenceTest",
    "WalletReplicaTest", "WearUpdateTest", "AboutWatchTest", "WatchModulesTest", "MediaPcTest", "TimerWakeTest", "TimerResetTest", "CustomTimerTest", "CustomTimerUiTest",
}


def require(ok, reason):
    if not ok:
        raise RuntimeError(reason)


def verify_tests(variant):
    report = ROOT / "test-results" / f"test{variant.title()}UnitTest"
    suites = [ET.parse(f).getroot() for f in report.glob("TEST-*.xml")]
    passed = {s.get("name").split(".")[-1] for s in suites if int(s.get("tests")) > 0}
    require(REQUIRED <= passed, f"{variant}: missing suite(s): {REQUIRED - passed}")
    require(all(int(s.get(k)) == 0 for s in suites for k in ("skipped", "errors", "failures")),
            f"{variant}: some tests did not pass")
    count = sum(int(s.get("tests")) for s in suites)
    require(count >= 225, f"{variant}: insufficient test coverage: {count}")
    print(f"{variant}: {count} tests passed, none skipped")


def verify_apk(variant):
    debug = variant == "debug"
    app = "dev.mishakov.pockethub.release" + (".dev" if debug else "")
    version = "1.1.0-beta.2" + ("-dev" if debug else "")
    apk = ROOT / "outputs/apk" / variant / f"wear-{variant}-unsigned.apk"
    subprocess.run([TOOLS / "zipalign", "-c", "-P", "16", "4", apk], check=True)
    signature = subprocess.run([TOOLS / "apksigner", "verify", apk], capture_output=True, text=True)
    require(signature.returncode and "Missing META-INF/MANIFEST.MF" in signature.stderr + signature.stdout,
            f"{variant}: unexpected signing state")
    manifest = subprocess.check_output(
        [TOOLS / "aapt2", "dump", "xmltree", apk, "--file", "AndroidManifest.xml"], text=True
    )
    require(f'package="{app}"' in manifest, f"{variant}: package")
    for key, value in {
        "versionCode": "22", "versionName": f'"{version}"', "minSdkVersion": "30",
        "targetSdkVersion": "36", "allowBackup": "false", "fullBackupContent": "false",
        "usesCleartextTraffic": "false",
    }.items():
        require(re.search(rf":{key}\(.*?\)={re.escape(value)}(?:\s|$)", manifest), f"{variant}: {key}")
    require(bool(re.search(r":debuggable\(.*?\)=true", manifest)) == debug, f"{variant}: debug flag")
    require(re.search(r'android\.hardware\.type\.watch[\s\S]*?:required\(.*?\)=true', manifest),
            f"{variant}: not watch-only")
    require(re.search(r'com\.google\.android\.wearable\.standalone[\s\S]*?:value\(.*?\)=true', manifest),
            f"{variant}: standalone flag")
    require(not re.search(r"E: (provider|activity-alias|uses-permission-sdk)", manifest),
            f"{variant}: unexpected component or permission")
    # AndroidX Core adds exactly one application-local, signature-only receiver permission.
    local = app + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
    sections = re.split(r"\s*E: ", manifest)
    permissions = [s for s in sections if s.startswith("permission ")]
    require(len(permissions) == 1 and f'="{local}"' in permissions[0]
            and re.search(r":protectionLevel\(.*?\)=0x00000002\b", permissions[0]),
            f"{variant}: permission is not signature-only")
    uses = [s for s in sections if s.startswith("uses-permission ")]
    expected = {local} | {"android.permission." + name for name in (
        "FOREGROUND_SERVICE", "FOREGROUND_SERVICE_SPECIAL_USE", "WAKE_LOCK", "VIBRATE",
        "POST_NOTIFICATIONS", "USE_EXACT_ALARM", "SCHEDULE_EXACT_ALARM", "INTERNET", "REQUEST_INSTALL_PACKAGES")}
    names = {re.search(r':name\(.*?\)="([^"]+)"', s).group(1) for s in uses}
    require(names == expected and len(uses) == len(expected), f"{variant}: permission set {names}")
    old_alarm = next(s for s in uses if "SCHEDULE_EXACT_ALARM" in s)
    require(re.search(r":maxSdkVersion\(.*?\)=32\b", old_alarm), f"{variant}: exact alarm SDK split")
    shared = [s for s in sections if s.startswith("uses-library ")]
    require(any('="com.google.android.wearable"' in s for s in shared) and
            all(re.search(r":required\(.*?\)=false\b", s) for s in shared),
            f"{variant}: missing or required ambient library")
    with zipfile.ZipFile(apk) as archive:
        # Test-only entry points belong solely to the disposable upgrade fixture.
        for part in archive.namelist():
            if part.endswith(".dex"):
                payload = archive.read(part)
                require(b"PHWMediaLabFixture" not in payload, f"{variant}: synthetic media fixture in APK")
                require(b"phwSyntheticTraceViewer" not in payload, f"{variant}: test viewer hook in APK")
    receivers = [s for s in sections if s.startswith("receiver ")]
    require(len(receivers) == 1 and '="dev.mishakov.pockethub.wear.TimerWakeReceiver"' in receivers[0]
            and re.search(r":exported\(.*?\)=false\b", receivers[0])
            and "E: intent-filter" not in receivers[0],
            f"{variant}: unexpected alarm receiver or exposure")
    services = [s for s in sections if s.startswith("service ")]
    require(len(services) == 1 and '="dev.mishakov.pockethub.wear.TimerService"' in services[0]
            and re.search(r":exported\(.*?\)=false\b", services[0])
            and re.search(r":stopWithTask\(.*?\)=false\b", services[0])
            and re.search(r":foregroundServiceType\(.*?\)=0x40000000\b", services[0])
            and "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" in manifest,
            f"{variant}: unexpected service or exposure")
    activities = re.split(r"E: activity ", manifest)[1:]
    require(len(activities) == 2, f"{variant}: unexpected number of activities")
    for name, exported in {
        "dev.mishakov.pockethub.wear.WearActivity": "true",
        "com.google.android.gms.common.api.GoogleApiActivity": "false",
    }.items():
        hits = [section for section in activities if f'="{name}"' in section]
        require(len(hits) == 1 and re.search(rf":exported\(.*?\)={exported}", hits[0]),
                f"{variant}: wrong activity or export flag: {name}")
        require(("android.intent.category.LAUNCHER" in hits[0]) == (exported == "true"),
                f"{variant}: wrong launcher")
    print(f"Verified unsigned {app} {version}, SHA-256 {hashlib.sha256(apk.read_bytes()).hexdigest()}")


if __name__ == "__main__":
    for build in ("debug", "release"):
        verify_tests(build)
        verify_apk(build)

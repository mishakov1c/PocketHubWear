"""Check both APKs after a clean Gradle build; never sign or install either one."""
import hashlib
import os
from pathlib import Path
import re
import subprocess
from xml.etree import ElementTree as ET

ROOT = Path("wear/build")
TOOLS = Path(os.environ["ANDROID_HOME"]) / "build-tools/36.0.0"
REQUIRED = {
    "FavoritesInboxTest", "TimerTest", "WalletScreensTest",
    "WalletSymbolTest", "WearActivityTest", "WalletReceiverTest",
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
    require(count >= 62, f"{variant}: insufficient test coverage: {count}")
    print(f"{variant}: {count} tests passed, none skipped")


def verify_apk(variant):
    debug = variant == "debug"
    app = "dev.mishakov.pockethub.release" + (".dev" if debug else "")
    version = "0.1.0-beta.1" + ("-dev" if debug else "")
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
        "versionCode": "1", "versionName": f'"{version}"', "minSdkVersion": "30",
        "targetSdkVersion": "36", "allowBackup": "false", "fullBackupContent": "false",
    }.items():
        require(re.search(rf":{key}\(.*?\)={re.escape(value)}(?:\s|$)", manifest), f"{variant}: {key}")
    require(bool(re.search(r":debuggable\(.*?\)=true", manifest)) == debug, f"{variant}: debug flag")
    require(re.search(r'android\.hardware\.type\.watch[\s\S]*?:required\(.*?\)=true', manifest),
            f"{variant}: not watch-only")
    require(re.search(r'com\.google\.android\.wearable\.standalone[\s\S]*?:value\(.*?\)=true', manifest),
            f"{variant}: standalone flag")
    require(not re.search(r"E: (provider|receiver|service|permission|uses-permission|activity-alias)", manifest),
            f"{variant}: unexpected component or permission")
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

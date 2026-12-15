#!/usr/bin/env bash
# Disposable, lab-only APKs. No publishing, real devices or production package/signature.
set -euo pipefail
export JAVA_HOME="$JAVA_HOME_21_X64"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export ANDROID_AVD_HOME="$RUNNER_TEMP/wear-upgrade-avds"
export ANDROID_USER_HOME="$RUNNER_TEMP/wear-upgrade-android-user"
mkdir -p "$ANDROID_AVD_HOME" "$ANDROID_USER_HOME"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
image='system-images;android-36;android-wear-signed;x86_64'
lab="$RUNNER_TEMP/pockethubwear-upgrade-fixture"
app=dev.mishakov.pockethub.upgradelab
tools="$ANDROID_HOME/build-tools/36.0.0"
serial=emulator-5556
bootlog="$RUNNER_TEMP/wear-upgrade-boot.log"

test -c /dev/kvm
# This permission affects only the runner's virtual CPU accelerator, not the watch.
sudo chmod a+rw /dev/kvm
sdkmanager "emulator" "platform-tools" "$image"
echo no | avdmanager create avd -n phw_lifecycle_lab -k "$image" -d wearos_large_round -p "$ANDROID_AVD_HOME/phw_lifecycle_lab.avd"
test -r "$ANDROID_AVD_HOME/phw_lifecycle_lab.ini"
emulator -list-avds | grep -Fx phw_lifecycle_lab
adb start-server
emulator -avd phw_lifecycle_lab -port 5556 -no-window -no-audio -no-snapshot -gpu swiftshader_indirect >"$bootlog" 2>&1 &
emulator_pid=$!
trap 'kill "$emulator_pid" 2>/dev/null || true; tail -35 "$bootlog"' EXIT
sleep 5
kill -0 "$emulator_pid"

python3 ci/wear-native-integration-fixtures.py "$lab"
cd "$RUNNER_TEMP"
curl --proto '=https' --proto-redir '=https' -fLsS --retry 3 -o gradle.zip \
  https://services.gradle.org/distributions/gradle-9.6.1-bin.zip
echo '9c0f7faeeb306cb14e4279a3e084ca6b596894089a0638e68a07c945a32c9e14  gradle.zip' | sha256sum -c -
unzip -q gradle.zip
cd "$lab"
keytool -genkeypair -alias synthetic -keystore "$lab/fixture.p12" -storepass discarded-fixture \
  -dname CN=PocketHubWear-Synthetic-Test -keyalg RSA -keysize 2048 -validity 3

build() {
  local apk="$1"
  "$RUNNER_TEMP/gradle-9.6.1/bin/gradle" :wear:assembleRelease \
    -Pandroid.builder.sdkDownload=false -Pkotlin.compiler.execution.strategy=in-process \
    --no-daemon --console=plain --max-workers=3
  "$tools/apksigner" sign --ks "$lab/fixture.p12" --ks-pass pass:discarded-fixture \
    --out "$apk" wear/build/outputs/apk/release/wear-release-unsigned.apk
  "$tools/apksigner" verify "$apk"
  "$tools/aapt2" dump badging "$apk" | grep -F "package: name='$app'"
}

build "$lab/first.apk"
sed -i 's/versionCode = 3/versionCode = 4/;s/versionName = "0.1.0-beta.3"/versionName = "0.1.0-beta.4"/' wear/build.gradle.kts
build "$lab/next.apk"

a() { adb -s "$serial" "$@"; }
timeout 200 adb -s "$serial" wait-for-device
booted=''
for i in $(seq 1 90); do
  booted="$(a shell getprop sys.boot_completed | tr -d '\r')"
  [[ "$booted" == 1 ]] && break
  sleep 2
done
[[ "$booted" == 1 ]]
[[ "$(a shell getprop ro.build.version.sdk | tr -d '\r')" == 36 ]]
a shell pm list features | grep -Fx 'feature:android.hardware.type.watch'
a shell input keyevent KEYCODE_WAKEUP
a shell wm dismiss-keyguard
a install "$lab/first.apk"

verify() {
  local action="$1" version="$2" got=''
  a shell am force-stop "$app"
  a logcat -c
  a shell am start -W -n "$app/dev.mishakov.pockethub.wear.WearActivity" \
    --es phwSyntheticWalletOperation "$action"
  for i in $(seq 1 30); do
    got="$(a logcat -d -s PHWEmulatorFixture:I)"
    if grep -Fq "PASS code=$version action=$action" <<<"$got"; then echo "$got"; return 0; fi
    sleep 1
  done
  a logcat -d -s AndroidRuntime:E
  return 1
}

verify seed 3
verify verify 3
python3 - <<'PY'
import hashlib,json
from pathlib import Path
apk=Path("next.apk").read_bytes()
Path("releases.json").write_text(json.dumps([{
    "tag_name":"v0.1.0-beta.4","draft":False,"prerelease":True,"published_at":"2026-12-15T11:00:00Z",
    "body":"## English\n- Native update validation",
    "assets":[{"name":"PocketHubWear-0.1.0-beta.4.apk","state":"uploaded","size":len(apk),
        "digest":"sha256:"+hashlib.sha256(apk).hexdigest(),
        "browser_download_url":"https://github.com/mishakov1c/PocketHubWear/releases/download/v0.1.0-beta.4/PocketHubWear-0.1.0-beta.4.apk",
        "content_type":"application/vnd.android.package-archive"}]}]))
PY
python3 -m http.server 18745 --bind 127.0.0.1 >"$RUNNER_TEMP/wear-fixture-http.log" 2>&1 &
server_pid=$!
trap 'kill "$server_pid" "$emulator_pid" 2>/dev/null || true; tail -25 "$bootlog"; cat "$RUNNER_TEMP/wear-fixture-http.log"' EXIT
a reverse tcp:18745 tcp:18745
page() {
  a shell uiautomator dump /sdcard/phw-window.xml >/dev/null || return
  a shell cat /sdcard/phw-window.xml > phw-window.xml
}
tap() {
  page || return 1
  local x y
  read -r x y < <(python3 - "$@" <<'PY'
import re,sys,xml.etree.ElementTree as E
args=set(v.lower() for v in sys.argv[1:])
for node in E.parse("phw-window.xml").iter("node"):
    text=(node.get("text") or node.get("content-desc") or "").strip().lower()
    resource=(node.get("resource-id") or "").strip().lower()
    if text not in args and resource not in args:
        continue
    l,t,r,b=map(int,re.findall(r"\d+",node.get("bounds","")))
    if l < r and t < b:
        print((l+r)//2,(t+b)//2)
        break
PY
  ) || return 1
  a shell input tap "$x" "$y"
}
print_page() {
  page || return 0
  python3 -c 'import xml.etree.ElementTree as E; print([(n.get("text"),n.get("resource-id"),n.get("checked")) for n in E.parse("phw-window.xml").iter("node")])'
}
wait_tap() {
  echo "Waiting for: $*"
  for i in $(seq 1 10); do
    tap "$@" && return
    sleep 1
  done
  print_page
  return 1
}
a shell am force-stop "$app"
a shell input keyevent KEYCODE_WAKEUP
a shell am start -W -n "$app/dev.mishakov.pockethub.wear.WearActivity"
sleep 7
a shell input swipe 220 385 220 115 250
wait_tap "About"
wait_tap "Check for updates"
wait_tap "Update"
wait_tap "Install unknown apps" "Allow from this source"
sleep 2
a shell input swipe 227 360 227 103 450
sleep 2
print_page
wait_tap "Allow" "Confirm" "Yes" "OK" "com.google.android.apps.wearable.settings:id/wear_alertdialog_positive_button"
sleep 2
a shell input keyevent KEYCODE_BACK
wait_tap "Update"
sleep 4
print_page
a shell input swipe 227 360 227 103 450
sleep 2
print_page
wait_tap "Update" "Install" "android:id/button1"
changed=''
for i in $(seq 1 20); do
  changed="$(a shell dumpsys package "$app" | grep -E 'versionCode=4([^0-9]|$)' || true)"
  [[ -n "$changed" ]] && break
  sleep 1
done
echo "$changed"
test -n "$changed"
verify verify 4
verify clear 4
verify verify-empty 4
echo "About -> check -> SHA/identity -> permission -> system-confirmed in-place update and Keystore clear: PASS"

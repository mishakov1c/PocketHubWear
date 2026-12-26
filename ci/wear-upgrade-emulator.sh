#!/usr/bin/env bash
# Disposable, lab-only APKs. No publishing, real devices or production package/signature.
set -euo pipefail
WORKFLOW_DIR="$(cd "$(dirname "$0")" && pwd)"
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

python3 ci/wear-upgrade-fixtures.py "$lab"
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
  local gradle="$RUNNER_TEMP/gradle-9.6.1/bin/gradle" output
  local args=(--init-script "$WORKFLOW_DIR/maven-central-mirror.init.gradle" :wear:assembleRelease -Pandroid.builder.sdkDownload=false
    -Pkotlin.compiler.execution.strategy=in-process --no-daemon --console=plain --max-workers=3)
  output="$(mktemp "$RUNNER_TEMP/wear-upgrade-gradle.XXXXXX")"
  if ! "$gradle" "${args[@]}" 2>&1 | tee "$output"; then
    # The first lab runner got an upstream 429 before dependency resolution could complete.
    # Retry only a diagnosed Maven throttle, not build, installation, or acceptance failures.
    if grep -Fq 'Received status code 429' "$output" && grep -Fq 'maven-central.storage-download.googleapis.com/maven2/' "$output"; then
      sleep 20
      "$gradle" "${args[@]}"
    else
      return 1
    fi
  fi
  "$tools/apksigner" sign --ks "$lab/fixture.p12" --ks-pass pass:discarded-fixture \
    --out "$apk" wear/build/outputs/apk/release/wear-release-unsigned.apk
  "$tools/apksigner" verify "$apk"
  "$tools/aapt2" dump badging "$apk" | grep -F "package: name='$app'"
}

# Pin the exact stable 0.1.0 source tree. Only the synthetic ID and signer are shared.
old="$RUNNER_TEMP/pockethubwear-previous-source"
stable="d746f062cfe3897ba22f0dee0f5d5cb0329a8698"
git init -q "$old"
git -C "$old" fetch --depth 1 https://github.com/mishakov1c/PocketHubWear.git "$stable"
git -C "$old" checkout --detach FETCH_HEAD
test "$(git -C "$old" rev-parse HEAD)" = "$stable"
(cd "$old"; python3 "$WORKFLOW_DIR/wear-upgrade-fixtures.py" "$lab/previous")
(cd "$lab/previous"; build "$lab/first.apk")
beta="$RUNNER_TEMP/pockethubwear-accepted-beta-source"
accepted="8edd47e5c445a2ecff44b05885c86d584c29af43"
git init -q "$beta"
git -C "$beta" fetch --depth 1 https://github.com/mishakov1c/PocketHubWear.git "$accepted"
git -C "$beta" checkout --detach FETCH_HEAD
test "$(git -C "$beta" rev-parse HEAD)" = "$accepted"
(cd "$beta"; python3 "$WORKFLOW_DIR/wear-upgrade-fixtures.py" "$lab/beta")
(cd "$lab/beta"; build "$lab/beta.apk")
latest="$RUNNER_TEMP/pockethubwear-stable-100-source"
latest_sha="9bbb2f2a7337590dce8838f56e73a46720f9d579"
git init -q "$latest"
git -C "$latest" fetch --depth 1 https://github.com/mishakov1c/PocketHubWear.git "$latest_sha"
git -C "$latest" checkout --detach FETCH_HEAD
test "$(git -C "$latest" rev-parse HEAD)" = "$latest_sha"
(cd "$latest"; python3 "$WORKFLOW_DIR/wear-upgrade-fixtures.py" "$lab/latest")
(cd "$lab/latest"; build "$lab/stable-100.apk")
bridge="$RUNNER_TEMP/pockethubwear-stable-101-source"
bridge_sha="b30d5285925d00831c2382b61431da2b9e5055a6"
git init -q "$bridge"
git -C "$bridge" fetch --depth 1 https://github.com/mishakov1c/PocketHubWear.git "$bridge_sha"
git -C "$bridge" checkout --detach FETCH_HEAD
test "$(git -C "$bridge" rev-parse HEAD)" = "$bridge_sha"
(cd "$bridge"; python3 "$WORKFLOW_DIR/wear-upgrade-fixtures.py" "$lab/bridge")
(cd "$lab/bridge"; build "$lab/stable-101.apk")
prevbeta="$RUNNER_TEMP/pockethubwear-beta2-source"
prevbeta_sha="8d5307b00b0c00eb974e27d4f254922f4cb73c24"
git init -q "$prevbeta"
git -C "$prevbeta" fetch --depth 1 https://github.com/mishakov1c/PocketHubWear.git "$prevbeta_sha"
git -C "$prevbeta" checkout --detach FETCH_HEAD
test "$(git -C "$prevbeta" rev-parse HEAD)" = "$prevbeta_sha"
(cd "$prevbeta"; python3 "$WORKFLOW_DIR/wear-upgrade-fixtures.py" "$lab/prevbeta")
(cd "$lab/prevbeta"; build "$lab/beta2.apk")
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
verify seed 15
verify verify 15

trace_check() {
  local action="$1" out=''
  a shell am force-stop "$app"
  a logcat -c
  a shell am start -W -n "$app/dev.mishakov.pockethub.wear.WearActivity" \
    --es phwSyntheticTraceOperation "$action" >&2
  for i in $(seq 1 30); do
    out="$(a logcat -d -s PHWEmulatorFixture:I)"
    if grep -Eq 'TRACE-HASH [0-9a-f]{64}' <<<"$out"; then
      sed -nE 's/.*TRACE-HASH ([0-9a-f]{64}).*/\1/p' <<<"$out"
      return 0
    fi
    sleep 1
  done
  a logcat -d -s AndroidRuntime:E >&2
  return 1
}
old_trace="$(trace_check seed)"
# Signed same-ID replacement, no uninstall, no clearing app data, no new keystore.
a install -r "$lab/next.apk"
a shell dumpsys package "$app" | grep -E 'versionCode=23([^0-9]|$)'
new_trace="$(trace_check verify)"
test "$old_trace" = "$new_trace"
echo "Stable 0.1.0 capture stopped, legacy and workout reports preserved byte-for-byte: $new_trace"
verify verify 23
verify clear 23
verify verify-empty 23
echo "PASS direct stable 0.1.0 (15) -> 1.1.0-beta.3 (23)"
# Independent beta path: only the disposable lab package is cleared between cases.
# Never uninstall or clear across the signed in-place upgrade itself.
a uninstall "$app"
a install "$lab/beta.apk"
verify seed 18
verify verify 18
verify modules-seed 18
beta_trace="$(trace_check seed)"
a install -r "$lab/next.apk"
a shell dumpsys package "$app" | grep -E 'versionCode=23([^0-9]|$)'
test "$beta_trace" = "$(trace_check verify)"
verify verify 23
verify modules-verify 23
verify clear 23
verify verify-empty 23
echo "PASS accepted beta 0.2.0-beta.3 (18) -> 1.1.0-beta.3 (23): wallet, module configuration, trace preserved"
# Independent exact stable 1.0.0 (19) upgrade. Uninstall only BETWEEN lab paths.
a uninstall "$app"
a install "$lab/stable-100.apk"
verify seed 19
verify verify 19
verify modules-seed 19
stable_trace="$(trace_check seed)"
a install -r "$lab/next.apk"
a shell dumpsys package "$app" | grep -E 'versionCode=23([^0-9]|$)'
test "$stable_trace" = "$(trace_check verify)"
verify verify 23
verify modules-verify 23
verify clear 23
verify verify-empty 23
echo "PASS published stable 1.0.0 (19) -> 1.1.0-beta.3 (23): wallet, legacy preferences, trace preserved"
# Exact public predecessor paths with local opt-in and selected media PC.
a uninstall "$app"
a install "$lab/stable-101.apk"
verify seed 21
verify modules-seed 21
verify channel-seed-on 21
bridge_trace="$(trace_check seed)"
a install -r "$lab/next.apk"
a shell dumpsys package "$app" | grep -E 'versionCode=23([^0-9]|$)'
test "$bridge_trace" = "$(trace_check verify)"
verify verify 23
verify modules-verify 23
verify channel-verify-on 23
echo "PASS actual stable 1.0.1 (21) -> 1.1.0-beta.3 (23): wallet, trace and explicit opt-in retained"
a uninstall "$app"
a install "$lab/beta2.apk"
verify seed 22
verify modules-seed 22
verify channel-seed-off 22
verify media-choice-seed 22
beta2_trace="$(trace_check seed)"
a install -r "$lab/next.apk"
a shell dumpsys package "$app" | grep -E 'versionCode=23([^0-9]|$)'
test "$beta2_trace" = "$(trace_check verify)"
verify verify 23
verify modules-verify 23
verify channel-verify-off 23
verify media-choice-verify 23
verify clear 23
verify verify-empty 23
echo "PASS actual beta.2 (22) -> beta.3 (23): wallet, trace, chosen PC and explicit opt-out retained"
verify channel-reset 23
verify media-choice-clear 23
# Restore all module preferences for the existing round-display UI acceptance.
verify modules-restore 23
zxing="$(find "$HOME/.gradle/caches/modules-2/files-2.1/com.google.zxing/core/3.5.4" -name 'core-3.5.4.jar' -type f -print -quit)"
test -r "$zxing"
python3 "$WORKFLOW_DIR/verify-wear-qr.py" "$serial" "$app" "$lab" "$zxing"
python3 "$WORKFLOW_DIR/verify-wear-media.py" "$serial" "$app" "$lab"
python3 "$WORKFLOW_DIR/verify-wear-update-channel.py" "$serial" "$app" "$lab" true
echo 'API 36 Wear: encrypted fixture survived process death and signed in-place update; clear persisted.'

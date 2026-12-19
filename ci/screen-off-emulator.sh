#!/usr/bin/env bash
# Disposable, lab-only APKs. No publishing, real devices or production package/signature.
set -euo pipefail
DRAFT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
export JAVA_HOME="$JAVA_HOME_21_X64"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export ANDROID_AVD_HOME="$RUNNER_TEMP/wear-screen-off-avds"
export ANDROID_USER_HOME="$RUNNER_TEMP/wear-screen-off-android-user"
mkdir -p "$ANDROID_AVD_HOME" "$ANDROID_USER_HOME"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
image='system-images;android-36;android-wear-signed;x86_64'
lab="$RUNNER_TEMP/pockethubwear-screen-off-fixture"
app=dev.mishakov.pockethub.timerlab
tools="$ANDROID_HOME/build-tools/36.0.0"
serial=emulator-5556
bootlog="$RUNNER_TEMP/wear-screen-off-boot.log"

test -c /dev/kvm
# This permission affects only the runner's virtual CPU accelerator, not the watch.
sudo chmod a+rw /dev/kvm
sdkmanager "emulator" "platform-tools" "$image"
echo no | avdmanager create avd -n phw_lifecycle_lab -k "$image" -d wearos_large_round -p "$ANDROID_AVD_HOME/phw_lifecycle_lab.avd"
test -r "$ANDROID_AVD_HOME/phw_lifecycle_lab.ini"
emulator -list-avds | grep -Fx phw_lifecycle_lab
adb start-server
emulator -avd phw_lifecycle_lab -port 5556 -no-window -no-snapshot -gpu swiftshader_indirect >"$bootlog" 2>&1 &
emulator_pid=$!
trap 'kill "$emulator_pid" 2>/dev/null || true; tail -35 "$bootlog"' EXIT
sleep 5
kill -0 "$emulator_pid"

python3 "$DRAFT/screen-off-fixtures.py" "$lab"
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
  "$RUNNER_TEMP/gradle-9.6.1/bin/gradle" --init-script "$DRAFT/maven-central-mirror.init.gradle" :wear:assembleRelease \
    -Pandroid.builder.sdkDownload=false -Pkotlin.compiler.execution.strategy=in-process \
    --no-daemon --console=plain --max-workers=3
  "$tools/apksigner" sign --ks "$lab/fixture.p12" --ks-pass pass:discarded-fixture \
    --out "$apk" wear/build/outputs/apk/release/wear-release-unsigned.apk
  "$tools/apksigner" verify "$apk"
  "$tools/aapt2" dump badging "$apk" | grep -F "package: name='$app'"
}

build "$lab/first.apk"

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
a shell pm grant "$app" android.permission.POST_NOTIFICATIONS

# Disable AOD only on this otherwise-disposable emulator; allow the ordinary display timeout.
# Wear OS reads the separate Settings.Global key; the generic Android key is not enough.
a shell settings put global ambient_enabled 0
test "$(a shell settings get global ambient_enabled | tr -d '\r')" = 0
a shell settings put secure doze_always_on 0
a shell cmd power suppress-ambient-display phw-ci true
a shell cmd power list-ambient-display-suppression-tokens | grep -F phw-ci
a shell settings put system screen_off_timeout 15000
a shell svc power stayon false
sleep 18
start() { a shell am start -W -n "$app/dev.mishakov.pockethub.wear.WearActivity" >/dev/null; }
tapid() {
  a shell uiautomator dump /sdcard/wear-timer-lab.xml >/dev/null
  a shell cat /sdcard/wear-timer-lab.xml >"$RUNNER_TEMP/wear-timer-lab.xml"
  local pos
  pos=$(python3 - "$RUNNER_TEMP/wear-timer-lab.xml" "$1" <<'PY'
import re,sys,xml.etree.ElementTree as E
for n in E.parse(sys.argv[1]).iter("node"):
    if n.get("resource-id","").endswith("/"+sys.argv[2]):
        x,y,r,b=map(int,re.findall(r"\d+",n.get("bounds")))
        print((x+r)//2,(y+b)//2); break
else: raise SystemExit(1)
PY
  ) || return 1
  printf 'Tap resource=%s with coordinates=%s\n' "$1" "$pos"
  if [[ "${2:-tap}" == hold ]]; then
    a shell input swipe $pos $pos 1250
  else
    a shell input tap $pos
  fi
}
launch_tap() {
  a shell input keyevent KEYCODE_WAKEUP
  for i in $(seq 1 10); do start; tapid "$1" && return; sleep 3; done
  return 1
}
probe_notice() {
  local id="$1" expected="$2" invoke="${3:-false}"
  local result
  for i in {1..8}; do
    result=$(a shell am broadcast -n "$app/dev.mishakov.pockethub.wear.LabNoticeProbe" \
      --ei noticeId "$id")
    if grep -Fq "data=\"$expected\"" <<<"$result"; then
      printf 'Notice id=%s observed=%s\n' "$id" "$expected"
      if [[ "$invoke" == true ]]; then
        a shell am start -W -n "$app/dev.mishakov.pockethub.wear.LabNoticeTap" --ei noticeId "$id"
      fi
      return
    fi
    sleep .5
  done
  printf 'Notice id=%s expected=%s actual=%s\n' "$id" "$expected" "$result" >&2
  return 1
}
not_foreground() {
  local resumed
  resumed=$(a shell dumpsys activity activities | grep -E 'topResumedActivity=|mResumedActivity:' | head -1)
  test -n "$resumed"
  if grep -Fq "$app/" <<<"$resumed"; then echo "Timer unexpectedly refocused: $resumed"; return 1; fi
}
expect_timer() {
  local label="$1"
  for i in {1..5}; do
    a shell uiautomator dump /sdcard/wear-ongoing-ci.xml >/dev/null || continue
    a shell cat /sdcard/wear-ongoing-ci.xml >"$RUNNER_TEMP/wear-ongoing-ci.xml"
    if python3 - "$RUNNER_TEMP/wear-ongoing-ci.xml" "$label" <<'PY3'
import sys, xml.etree.ElementTree as E
nodes=list(E.parse(sys.argv[1]).iter("node"))
assert any(n.get("resource-id","").endswith("/title") and n.get("text")==sys.argv[2] for n in nodes), [(n.get("resource-id"),n.get("text")) for n in nodes if n.get("text")]
assert any(n.get("resource-id","").endswith("/toggle") for n in nodes), "Timer view missing toggle"
PY3
    then return; fi
  done
  return 1
}

panel_off() {
  local snapshot="${RUNNER_TEMP}/wear-display-state.txt"
  for i in $(seq 1 22); do
    a shell dumpsys display >"$snapshot"
    if awk '
      /^[[:space:]]*Display [[:digit:]]+:[[:space:]]*$/ { primary=($0 ~ /Display 0:/) }
      primary && /mBaseDisplayInfo=/ && /, state OFF, committedState OFF[,}]/ { print; off=1 }
      END { exit !off }
      ' "$snapshot"; then
      a shell dumpsys power | grep -E 'mWakefulness=|mDozeScreenStateOverrideFromDreamManager'
      return
    fi
    # Give the 15-second normal timeout its chance first. Then emulate the user's sleep key.
    if [[ "$i" == 17 ]]; then a shell input keyevent KEYCODE_SLEEP; fi
    sleep 1
  done
  grep -E 'mBaseDisplayInfo=|mOverrideDisplayInfo=|mState=|mCommittedState=' "$snapshot" || true
  return 1
}

logs() { a logcat -d -s PHWTimerLab:I; }
wake() { a shell dumpsys deviceidle unforce; a shell dumpsys battery reset; a shell input keyevent KEYCODE_WAKEUP; }
trap 'status=$?; if (( status )); then logs || true; fi; wake || true; a shell cmd power suppress-ambient-display phw-ci false || true; kill "$emulator_pid" 2>/dev/null || true; tail -20 "$bootlog"' EXIT

a logcat -c
launch_tap second # Home -> Pomodoro
tapid second     # 10/2 preset, duration shortened only in fixture
a shell input keyevent KEYCODE_HOME
panel_off
a shell dumpsys battery unplug
# Android 16's force-idle command prints this exact success only after its
# locked loop reaches STATE_IDLE. A later separate IPC can already observe
# IDLE_MAINTENANCE on this Wear image; record it without claiming the alarm
# itself fired in deep IDLE. The receiver/cues still must see real display OFF.
a logcat -b events -c
a shell dumpsys deviceidle force-idle deep | tr -d '\r' | grep -Fx 'Now forced in to deep idle mode'
printf 'Next deep-idle snapshot: '
a shell dumpsys deviceidle get deep
a logcat -b events -d -s device_idle:I | grep -E 'device_idle:.*\[5,' || true
for i in $(seq 1 58); do
  if logs | grep -Eq 'CUE=.*POMODORO=CHANGE'; then break; fi
  sleep 1
done
a shell dumpsys vibrator_manager >"$RUNNER_TEMP/vibrator-pomodoro.txt"
grep -F -C2 "$app" "$RUNNER_TEMP/vibrator-pomodoro.txt" || true
a shell dumpsys audio >"$RUNNER_TEMP/audio-pomodoro.txt"
logs
logs >"$RUNNER_TEMP/pomodoro-cues.txt"
python3 - "$RUNNER_TEMP/pomodoro-cues.txt" <<'PY2'
import re, sys
events=open(sys.argv[1]).readlines()
for i, line in enumerate(events):
    if not re.search(r'CUE=.*POMODORO=CHANGE.*interactive=false display=1',line): continue
    cue=int(re.search(r'elapsed=(\d+)',line)[1])
    for receive in reversed(events[:i]):
        m=re.search(r'WAKE_RECEIVER interactive=false display=1 idle=(true|false) elapsed=(\d+)',receive)
        if m and 0 <= cue-int(m[2]) <= 1500:
            print(f"Exact receiver to cue: {cue-int(m[2])} ms; receiver idle={m[1]}")
            sys.exit()
raise SystemExit("No exact-alarm receiver and OFF Pomodoro cue pair")
PY2
logs | grep 'AUDIO_PLAY state=3 hz=990'
logs | grep 'HAPTIC_SUBMITTED hz=990'
wake
sleep 2
not_foreground
probe_notice 710 present true
expect_timer Pomodoro
tapid toggle
probe_notice 712 present
a shell input keyevent KEYCODE_HOME
sleep 2
not_foreground
probe_notice 712 present true
expect_timer Pomodoro
# This emulator returns to the face on an explicit SLEEP key with AOD
# disabled. No forced reopen is allowed; resume using the existing affordance.
a shell input keyevent KEYCODE_SLEEP
panel_off
a shell input keyevent KEYCODE_WAKEUP
sleep 2
not_foreground
probe_notice 712 present true
expect_timer Pomodoro

# Independently exercise the documented Wear 6 Global AOD transition.
a shell cmd power suppress-ambient-display phw-ci false
a shell settings put global ambient_enabled 1
a shell settings put secure doze_always_on 1
sleep 2
a shell input keyevent KEYCODE_SLEEP
dozed=false
for i in {1..12}; do
  a shell dumpsys display >"$RUNNER_TEMP/wear-ambient-state.txt"
  if grep -E 'mBaseDisplayInfo=.*state DOZE(_SUSPEND)?[,}]' "$RUNNER_TEMP/wear-ambient-state.txt"; then
    dozed=true
    break
  fi
  sleep 1
done
"$dozed"
a shell input keyevent KEYCODE_WAKEUP
expect_timer Pomodoro
a shell settings put global ambient_enabled 0
a shell settings put secure doze_always_on 0
a shell cmd power suppress-ambient-display phw-ci true
# Ensure an ordinary tap cannot discard a paused Pomodoro.
tapid reset
expect_timer Pomodoro
probe_notice 712 present
tapid reset hold
logs | grep -F 'RESET_HAPTIC_REQUEST kind=POMODORO'
echo 'PASS: Pomodoro ignored a short tap and reset after a hold.'
probe_notice 712 absent
a shell input keyevent KEYCODE_BACK
a logcat -c
launch_tap first
tapid second
a shell input keyevent KEYCODE_HOME
# The real factory prep phase is ten seconds; the normal display timeout is
# longer. Simulate physically putting the display to sleep immediately.
a shell input keyevent KEYCODE_SLEEP
panel_off
sleep 12
logs
logs >"$RUNNER_TEMP/tabata-cues.txt"
python3 - "$RUNNER_TEMP/tabata-cues.txt" <<'PY2'
import re,sys
events=open(sys.argv[1]).readlines()
marks=[]
for cue,hz in (("THREE",740),("ZERO",1100)):
    for i,line in enumerate(events):
        m=re.search(r"CUE=.*TABATA="+cue+r".*interactive=false display=1.*elapsed=(\d+)",line)
        if not m: continue
        between=[]
        for entry in events[i+1:]:
            if " CUE=" in entry or " WAKE_RECEIVER" in entry: break
            between.append(entry)
        if any(f"HAPTIC_SUBMITTED hz={hz}" in v for v in between) and any(f"AUDIO_PLAY state=3 hz={hz}" in v for v in between):
            marks.append(int(m[1])); break
    else: raise SystemExit("Missing OFF Tabata cue/corresponding audio and haptic requests: "+cue)
wake=[int(m[1]) for l in events if (m:=re.search(r"WAKE_RECEIVER interactive=false display=1 idle=(?:true|false) elapsed=(\d+)",l))]
if not any(0 <= marks[0]-t <= 3000 for t in wake):
    raise SystemExit("No exact-alarm receiver immediately before the OFF Tabata warning and boundary")
intervals=[b-a for a,b in zip(marks,marks[1:])]
assert len(intervals)==1 and 2700 <= intervals[0] <= 3400, intervals
print("Tabata cue intervals (ms):",intervals)
PY2
a shell dumpsys vibrator_manager >"$RUNNER_TEMP/vibrator-tabata.txt"
grep -F -C2 "$app" "$RUNNER_TEMP/vibrator-tabata.txt" || true
a shell dumpsys audio >"$RUNNER_TEMP/audio-tabata.txt"
wake
start
tapid toggle || { tapid first; tapid toggle; }
a logcat -c
sleep 8
if logs | grep -q 'CUE=.*TABATA'; then echo 'Unexpected duplicate while paused'; exit 1; fi
probe_notice 711 present
a shell am start -W -a android.settings.SETTINGS >/dev/null
sleep 2
not_foreground
probe_notice 711 present
a shell input keyevent KEYCODE_HOME
sleep 2
not_foreground
probe_notice 711 present true
expect_timer Tabata
echo 'Tabata did not displace Settings; pause screen reopened via the indicator at Home'
# A task brought through another activity can still be settling its window
# when UiAutomator first sees its view. Require an actual app click before
# judging the notification, and never tap a fresh preset after click delivery.
clicked=false
for i in {1..3}; do
  sleep 1
  if logs | grep -Fq 'RESET_CLICK kind=TABATA'; then clicked=true; break; fi
  tapid reset hold || true
done
if logs | grep -Fq 'RESET_CLICK kind=TABATA'; then clicked=true; fi
if [[ "$clicked" != true ]]; then
  a shell dumpsys window | grep -E 'mCurrentFocus=|mFocusedApp=' || true
  a shell dumpsys activity activities | grep -E 'topResumedActivity=|mResumedActivity:' || true
  cat "$RUNNER_TEMP/wear-timer-lab.xml"
  echo 'Tabata RESET click was not delivered to the visible timer' >&2
  exit 1
fi
probe_notice 711 absent
logs | grep -F 'RESET_HAPTIC_REQUEST kind=TABATA'
echo 'Tabata RESET removed the paused continuation'
a logcat -c
sleep 5
if logs | grep -q 'CUE=.*TABATA'; then echo 'Unexpected duplicate after reset'; exit 1; fi

# The lab-only first preset runs exactly one short work interval. END must
# remove any ongoing affordance, even if the user is on Home.
tapid first
probe_notice 710 present
a shell input keyevent KEYCODE_HOME
sleep 24
a shell input keyevent KEYCODE_WAKEUP
not_foreground
probe_notice 710 absent
probe_notice 711 absent
echo 'PASS: running and paused Ongoing Activity intents return to the correct timer after explicit invocation; Home/settings do not reopen it; RESET/END remove continuation.'

# Before the 8-round voice pass, measure a whole voice-off session with capture OFF.
wake
start
tapid first || true
tapid reset || true
a logcat -c
tapid second
a shell input keyevent KEYCODE_HOME
a shell input keyevent KEYCODE_SLEEP
panel_off
sleep 163
logs >"$RUNNER_TEMP/tabata-off-full.txt"
python3 - "$RUNNER_TEMP/tabata-off-full.txt" <<'PY5'
import sys
events=open(sys.argv[1]).read().splitlines()
audio=[line for line in events if "AUDIO_PLAY" in line]
assert len(audio)==33, audio
for hz,millis,count in ((880,180,1),(740,285,16),(1100,330,15),(784,950,1)):
    assert sum(f"AUDIO_PLAY state=3 hz={hz} millis={millis} rate=24000" in line for line in audio)==count, audio
assert not any("rate=22050" in line for line in events)
assert sum("TABATA=FINISH" in line for line in events)==1
print("PASS: full voice-off 8-round countdown and terminal cue through actual AudioTrack.")
PY5
# Next session enables the app's diagnostic report before starting the real voice.
wake
start
tapid first || true
tapid reset || true
a shell am broadcast -n "$app/dev.mishakov.pockethub.wear.LabNoticeProbe" --ez labVoiceOn true | grep -F 'data="voice-opted-in"'
sleep 2
start
a shell am broadcast -n "$app/dev.mishakov.pockethub.wear.LabNoticeProbe" --ez labTraceBegin true | grep -F 'data="trace-opted-in"'
a logcat -c
tapid second
a shell input keyevent KEYCODE_HOME
a shell input keyevent KEYCODE_SLEEP
panel_off
sleep 163
logs >"$RUNNER_TEMP/tabata-voice.txt"
python3 - "$RUNNER_TEMP/tabata-voice.txt" <<'PY4'
import re,sys
events=open(sys.argv[1]).read().splitlines()
windows=[]
for entry in events:
    if " CUE=" in entry or not windows:
        windows.append([])
    windows[-1].append(entry)
voices=[]
for window in windows:
    if "TABATA=" not in window[0]: continue
    audio=[line for line in window if "AUDIO_PLAY" in line]
    assert len(audio)==1, window
    if "TABATA=START" in window[0]: continue
    assert "interactive=false display=1" in window[0], window
    if "TABATA=ZERO" in window[0]:
        assert "AUDIO_PLAY state=3 hz=1100" in audio[0] and "rate=22050" in audio[0], window
        assert any("HAPTIC_SUBMITTED hz=1100" in e for e in window), window
        voices.append(int(re.search(r"millis=(\d+)",audio[0])[1]))
    elif "TABATA=THREE" in window[0]:
        assert "AUDIO_PLAY state=3 hz=740 millis=285 rate=24000" in audio[0], window
        assert any("HAPTIC_SUBMITTED hz=740" in e for e in window), window
    else:
        assert "TABATA=FINISH" in window[0], window
        assert "AUDIO_PLAY state=3 hz=784 millis=950 rate=24000" in audio[0], window
        assert any("HAPTIC_SUBMITTED hz=784" in e for e in window), window
assert voices == [963,882]*7+[963], voices
sequence=[re.search(r"TABATA=(\w+)",w[0])[1] for w in windows if "TABATA=" in w[0]]
assert sequence == ["START"] + ["THREE","ZERO"] * 15 + ["THREE","FINISH"], sequence
print("PASS: full 8-round Tabata with display OFF: 16 double warnings, 8 Work, 7 Rest, one finish, vibration, one AudioTrack per cue.")
PY4

a shell am broadcast -n "$app/dev.mishakov.pockethub.wear.LabNoticeProbe" --ez labTraceRead true >"$RUNNER_TEMP/tabata-diagnostic.txt"
python3 - "$RUNNER_TEMP/tabata-diagnostic.txt" <<'PY6'
import re,sys
raw=open(sys.argv[1]).read()
print(raw)
counts=dict((key,int(n)) for key,n in re.findall(r"(tick|route|wake|write|start|release)=(\d+)",raw))
# Start plus 16 warnings, 15 transitions and one finish, each with one audio submission.
assert counts["tick"]>=33 and counts["route"]==33 and counts["wake"]>=1, counts
assert counts["write"]==counts["start"]==counts["release"]==33, counts
print("PASS: enabled trace linked full session ticks and wakeups to PCM writes, starts, and release samples.")
PY6

workout_summary() {
    a shell am broadcast -n "$app/dev.mishakov.pockethub.wear.LabNoticeProbe" --ez labWorkoutRead true >"$1"
}
workout_summary "$RUNNER_TEMP/tabata-workout-off.txt"

# Genuine ON comparison. Only this disposable AVD's inactivity setting changes;
# no display state is overridden or relabelled by the app or fixture.
a shell settings put system screen_off_timeout 300000
wake
start
tapid first || true
tapid reset || true
a shell am broadcast -n "$app/dev.mishakov.pockethub.wear.LabNoticeProbe" --ez labTraceBegin true | grep -F 'data="trace-opted-in"'
tapid first
tapid toggle
tapid toggle
a logcat -c
tapid reset
# The preceding voice session selected the Russian app locale.
expect_timer 'Табата'
probe_notice 710 present
tapid reset hold
logs | grep -F 'RESET_HAPTIC_REQUEST kind=TABATA'
echo 'PASS: active Tabata ignored a short tap and reset after a hold.'
a shell am broadcast -n "$app/dev.mishakov.pockethub.wear.LabNoticeProbe" --ez labTraceRead true >"$RUNNER_TEMP/tabata-action-diagnostic.txt"
grep -E 'toggle=[2-9][0-9]* reset=[1-9][0-9]*' "$RUNNER_TEMP/tabata-action-diagnostic.txt"
a logcat -c
a shell dumpsys display | grep -E 'mBaseDisplayInfo=.*state ON[,}]'
tapid second
sleep 163
a shell dumpsys display | grep -E 'mBaseDisplayInfo=.*state ON[,}]'
workout_summary "$RUNNER_TEMP/tabata-workout-after.txt"
python3 - "$RUNNER_TEMP/tabata-workout-off.txt" "$RUNNER_TEMP/tabata-workout-after.txt" <<'PY_ARCHIVE'
import re, sys

def reports(path):
    text = open(path).read()
    match = re.search(r'data="([^"]*)"', text)
    assert match, "Missing workout archive summary"
    result = {}
    for line in match[1].split(";"):
        fields = re.fullmatch(
            r"workout=([a-zA-Z0-9_-]+) state=(open|closed) lost=(\d+) older=(\d+) "
            r"plan=(\d+) decide=(\d+) audio=(\d+) linked=(\d+)", line
        )
        assert fields, "Malformed or empty workout archive summary"
        session, state, lost, older, plan, decide, audio, linked = fields.groups()
        assert session not in result, "Repeated workout ID"
        result[session] = (state, *map(int, (lost, older, plan, decide, audio, linked)))
    return result

before, after = map(reports, sys.argv[1:])
prior_id, first = next(iter(before.items()))
assert first[0] == "closed" and first[1] == 0, "Screen-off workout incomplete or truncated"
assert min(first[3:]) >= 15, "Missing linked planned/decided/audio cues"
assert after.get(prior_id) == first, "Prior screen-off capture lost or changed after next capture"
assert any(k != prior_id and v[0] == "closed" and min(v[3:]) >= 15 for k, v in after.items()), (
    "No new closed full workout after screen-off capture"
)
print("PASS: real emulator workout trace linked planned/decided/audio cues; prior session survived reset and next capture.")
PY_ARCHIVE

logs >"$RUNNER_TEMP/tabata-voice-on-panel.txt"
python3 - "$RUNNER_TEMP/tabata-voice-on-panel.txt" <<'PY7'
import re,sys
blocks=[]
for line in open(sys.argv[1]):
    if " CUE=" in line or not blocks:
        blocks.append([])
    blocks[-1].append(line)
timers=[b for b in blocks if " CUE=" in b[0] and "TABATA=" in b[0]]
assert timers and all("interactive=true display=2" in b[0] for b in timers), timers
spoken=[]
for b in timers:
    for line in b:
        if "AUDIO_PLAY state=3 hz=1100" in line and "rate=22050" in line:
            assert "TABATA=ZERO" in b[0], b
            spoken.append(int(re.search(r"millis=(\d+)",line)[1]))
assert spoken == [963,882]*7+[963], spoken
assert all(sum("AUDIO_PLAY" in line for line in b)==1 for b in timers), timers
assert sum("TABATA=THREE" in b[0] for b in timers)==16, "Expected 16 warnings"
assert sum("TABATA=FINISH" in b[0] for b in timers)==1, "Expected one finish"
print("PASS: genuine display ON throughout complete 8-round session; 15 announcements, no repeated tail.")
PY7
a shell settings put system screen_off_timeout 15000

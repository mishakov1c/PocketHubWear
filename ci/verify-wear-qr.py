"""Decode the actual Wear emulator display after masking pixels outside a conservative watch circle."""
from pathlib import Path
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

serial, app, folder, jar = sys.argv[1:]
assert serial == "emulator-5556" and app == "dev.mishakov.pockethub.upgradelab"
folder = Path(folder)
java = Path(__file__).with_name("DecodeRoundTraceQr.java")
subprocess.run(["javac", "-cp", jar, "-d", folder, java], check=True)

def adb(*args):
    return subprocess.check_output(["adb", "-s", serial, *args], timeout=30)

def shell(*args):
    return adb("shell", *args).decode("utf-8", errors="strict")

def tree():
    xml = "/sdcard/phw-ci-round-qr.xml"
    shell("uiautomator", "dump", xml)
    return list(ET.fromstring(shell("cat", xml)).iter("node"))

def find(predicate):
    for attempt in range(5):
        found = list(filter(predicate, tree()))
        if found:
            return found[0]
        # A real round Wear scroll can require more than one gesture for four modules.
        if any(by_id("module_media_pc")(n) for n in tree()):
            width = int(re.search(r"Override size: (\d+)x", shell("wm", "size")).group(1))
            y0, y1 = ((width*4//5, width//5) if attempt < 2 else (width//5, width*4//5))
            shell("input", "swipe", str(width//2), str(y0), str(width//2), str(y1), "350")
    (folder / "modules-failure.png").write_bytes(adb("exec-out", "screencap", "-p"))
    visible = [n.get("resource-id") for n in tree() if n.get("resource-id")]
    raise AssertionError(f"Required visible control not found. Visible IDs: {visible}")

def tap(predicate):
    node = find(predicate)
    x0, y0, x1, y1 = map(int, re.findall(r"\d+", node.get("bounds", "")))
    assert x0 < x1 and y0 < y1
    shell("input", "tap", str((x0 + x1) // 2), str((y0 + y1) // 2))

def by_id(value):
    return lambda node: node.get("resource-id") == f"{app}:id/{value}"

def open_settings():
    # The round watch can consume the first input while waking or after an app locale change.
    # Retry only if still on the launcher. Never send a blind tap to a different panel.
    shell("input", "keyevent", "KEYCODE_WAKEUP")
    for attempt in range(2):
        tap(by_id("watch_settings"))
        nodes = tree()
        if any(by_id("modules")(node) for node in nodes):
            return
        if not any(by_id("watch_settings")(node) for node in nodes):
            break
        print("Launcher still visible after settings tap", attempt + 1)
    find(by_id("modules"))

def by_word(value):
    return lambda node: value in (node.get("text"), node.get("content-desc"))

def screenshot(label, size):
    png = folder / f"wear-{size}-{label}.png"
    png.write_bytes(adb("exec-out", "screencap", "-p"))
    return subprocess.check_output(
        ["java", "-Djava.awt.headless=true", "-cp", f"{folder}:{jar}", "DecodeRoundTraceQr", png, str(size)],
        text=True, timeout=15).rstrip("\r\n")

shell("wm", "dismiss-keyguard")
shell("pm", "grant", app, "android.permission.POST_NOTIFICATIONS")
shell("settings", "put", "system", "screen_off_timeout", "120000")
for px, font in [(384, "1.0"), (404, "1.5")]:
    shell("wm", "density", "320")
    shell("wm", "size", f"{px}x{px}")
    shell("settings", "put", "system", "font_scale", font)
    shell("input", "keyevent", "KEYCODE_WAKEUP")
    # Request Russian for the synthetic app only. The legacy trace viewer uses English strings.
    shell("cmd", "locale", "set-app-locales", app, "--user", "0", "--locales", "ru-RU")
    shell("am", "force-stop", app)
    shell("am", "start", "-W", "-n", f"{app}/dev.mishakov.pockethub.wear.WearActivity")
    def capture_modules(name, expected):
        if not any(by_id(expected)(node) for node in tree()):
            shell("input", "swipe", str(px//2), str(px*4//5), str(px//2), "280")
        find(by_id(expected))
        time.sleep(0.35)
        (folder / f"modules-{px}-{name}.png").write_bytes(adb("exec-out", "screencap", "-p"))

    capture_modules("home", "watch_settings")
    open_settings()
    capture_modules("settings", "modules")
    tap(by_id("modules"))
    capture_modules("all", "module_wallet")
    tap(by_id("module_wallet"))
    tap(by_id("module_pomodoro"))
    last = find(by_id("module_tabata"))
    assert last.get("checked") == "true" and last.get("enabled") == "false"
    capture_modules("last", "modules_hint")
    shell("am", "force-stop", app)
    shell("am", "start", "-W", "-n", f"{app}/dev.mishakov.pockethub.wear.WearActivity")
    capture_modules("single", "first")
    assert not any(by_id(name)(node) for node in tree() for name in ("second", "wallet"))
    open_settings()
    tap(by_id("modules"))
    tap(by_id("module_pomodoro"))
    tap(by_id("module_wallet"))
    shell("input", "keyevent", "KEYCODE_BACK")
    tap(by_id("about"))
    find(by_id("update_check"))
    assert not any(by_id(name)(node) for node in tree() for name in ("update_github", "audio_trace"))
    shell("cmd", "locale", "set-app-locales", app, "--user", "0", "--locales", "en-US")
    # The release has no trace viewer entry point. Only the synthetic APK exposes
    # this fixture, so we can still verify real QR pixels and old report contents.
    shell("am", "force-stop", app)
    shell("am", "start", "-W", "-n", f"{app}/dev.mishakov.pockethub.wear.WearActivity",
          "--ez", "phwSyntheticTraceViewer", "true")
    find(by_word("Audio capture is off"))
    # Both labels are explicit on the upgraded UI; scroll only the action lists.
    for label in ("Capture log", "Read with phone (QR)"):
        if not any(by_word(label)(node) for node in tree()):
            shell("input", "swipe", str(px // 2), str(px * 4 // 5), str(px // 2), str(px // 2), "280")
        tap(by_word(label))
    title = find(lambda n: re.fullmatch(r"1/(?:[2-9]|[1-9][0-9]+)", n.get("text", ""))).get("text")
    first = screenshot("summary", px)
    assert first.startswith(f"PHW-AUDIO 2 {title}\n"), first
    assert "T40 A1 H1 F1 S1\nL339 D5 R8 @" in first, first
    tap(by_word("Next"))
    title2 = "2/" + title.split("/")[1]
    find(by_word(title2))
    follow = screenshot("next", px)
    assert follow.startswith(f"PHW-AUDIO 2 {title2}\nW1:1000/TH+300"), follow
    tap(by_word("Back"))
    find(by_word(title))
    assert screenshot("back", px) == first
    tap(by_word("Cancel"))
    find(by_id("update_check"))
    print(f"Wear {px // 2}dp font={font}: first, next and back decoded from masked simulator screen; controls verified.")

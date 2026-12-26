"""Synthetic transport, real Wear UI. No physical devices, no network or user data."""
import re
import subprocess
import sys
import time
from pathlib import Path
import xml.etree.ElementTree as ET

serial, app, folder = sys.argv[1:]
assert serial == "emulator-5556" and app == "dev.mishakov.pockethub.upgradelab"
folder = Path(folder)
def adb(*args):
    return subprocess.check_output(["adb", "-s", serial, *args], timeout=30)
def shell(*args):
    return adb("shell", *args).decode("utf-8", errors="strict")
def tree():
    xml = "/sdcard/phw-ci-media.xml"
    shell("uiautomator", "dump", xml)
    return list(ET.fromstring(shell("cat", xml)).iter("node"))
def rid(name):
    return lambda node: node.get("resource-id") == f"{app}:id/{name}"
def find(predicate):
    for _ in range(4):
        matches = [node for node in tree() if predicate(node)]
        if matches: return matches[0]
    return None
def bounds(node):
    result = tuple(map(int, re.findall(r"\d+", node.get("bounds", ""))))
    assert len(result) == 4, node.attrib
    return result
def locate(predicate, px):
    for attempt in range(7):
        node = next((node for node in tree() if predicate(node)), None)
        if node is not None:
            return node
        y0, y1 = ((px*4//5, px//5) if attempt < 3 else (px//5, px*4//5))
        shell("input", "swipe", str(px//2), str(y0), str(px//2), str(y1), "350")
    assert False, [n.attrib for n in tree()]
def tap(predicate, px):
    x0,y0,x1,y1 = bounds(locate(predicate, px))
    assert x0 < x1 and y0 < y1
    shell("input", "tap", str((x0+x1)//2), str((y0+y1)//2))
def shot(px, state):
    (folder / f"modules-media-{px}-{state}.png").write_bytes(adb("exec-out", "screencap", "-p"))
def text(value):
    return lambda node: node.get("text") == value
shell("settings", "put", "system", "screen_off_timeout", "120000")
for px, font in [(320,"1.0"),(384,"1.0"),(466,"1.5")]:
    shell("wm", "density", "320")
    shell("wm", "size", f"{px}x{px}")
    shell("settings", "put", "system", "font_scale", font)
    shell("cmd", "locale", "set-app-locales", app, "--user", "0", "--locales", "ru-RU")
    shell("input", "keyevent", "KEYCODE_WAKEUP")
    shell("am", "force-stop", app)
    shell("am", "start", "-W", "-n", f"{app}/dev.mishakov.pockethub.wear.WearActivity")
    # Enable Media through actual settings on the first run; preserve selected settings after restart.
    if find(rid("media_pc")) is None:
        tap(rid("watch_settings"), px)
        tap(rid("modules"), px)
        media = locate(rid("module_media_pc"), px)
        if media.get("checked") == "false": tap(rid("module_media_pc"), px)
        shell("input", "keyevent", "KEYCODE_BACK")
        shell("input", "keyevent", "KEYCODE_BACK")
    tap(rid("media_pc"), px)
    if find(rid("media_pc_play")) is None:
        tap(text("Ноутбук"), px)
    name = locate(rid("media_pc_name"), px)
    assert name.get("text") == "Ноутбук", name.attrib
    # Controls in the middle of the circle; non-overlap and 48dp target widths.
    controls = [locate(rid(k), px) for k in ("media_pc_previous", "media_pc_play", "media_pc_next")]
    boxes = [bounds(n) for n in controls]
    assert all(x[2]-x[0] >= 96 for x in boxes), boxes
    assert boxes[0][2] <= boxes[1][0] and boxes[1][2] <= boxes[2][0], boxes
    assert all(n.get("enabled") == "true" for n in controls), [n.attrib for n in controls]
    shot(px,"ready")
    tap(rid("media_pc_play"), px)
    play = locate(rid("media_pc_play"), px)
    assert play.get("content-desc") == "Приостановить", play.attrib
    shot(px,"playing")
    tap(rid("media_pc_next"), px)
    assert locate(rid("media_pc_title"), px).get("text") == "Тестовая композиция 2"
    tap(rid("media_pc_previous"), px)
    assert locate(rid("media_pc_title"), px).get("text") == "Тестовая композиция 1"
    tap(rid("media_pc_devices"), px)
    tap(text("Рабочий ПК"), px)
    assert locate(rid("media_pc_status"), px).get("text") == "Нет связи с ПК"
    assert locate(rid("media_pc_play"),px).get("enabled")=="false"
    shot(px,"offline")
    tap(rid("media_pc_devices"),px)
    tap(text("Ноутбук"),px)
    shell("input","keyevent","KEYCODE_BACK")
    print(f"PASS PW010: actual round {px//2}dp font={font}, selected PC, play/next/previous, offline + switch")

# Observe real UI on a synthetic relay during quiet polling and a physical-style
# display sleep/wake. Request logs are fixture operations, not real PC traffic.
px=384
shell("wm","density","320")
shell("wm","size",f"{px}x{px}")
shell("settings","put","system","font_scale","1.0")
shell("input","keyevent","KEYCODE_WAKEUP")
shell("am","force-stop",app)
shell("am","start","-W","-n",f"{app}/dev.mishakov.pockethub.wear.WearActivity")
tap(rid("media_pc"),px)
if find(rid("media_pc_play")) is None: tap(text("Ноутбук"),px)
assert locate(rid("media_pc_play"),px).get("enabled")=="true"
status=locate(rid("media_pc_status"),px).get("text")
def reads():
    return shell("logcat","-d","-s","PHWMediaLabFixture:I").count("RPC state")
before=reads()
time.sleep(11)
after=reads()
assert 2 <= after-before <= 3,(before,after)
assert locate(rid("media_pc_status"),px).get("text")==status
assert locate(rid("media_pc_play"),px).get("enabled")=="true"
shot(px,"quiet")
shell("input","keyevent","KEYCODE_SLEEP")
time.sleep(4)  # Any already-started RPC has finished.
power=shell("dumpsys","power")
m=re.search(r"mWakefulness=(\w+)",power)
assert m and m.group(1) in ("Asleep","Dozing","Dreaming"), (m.group(1) if m else power[:1000])
asleep=reads()
time.sleep(12)
assert reads()==asleep, "Media state request while display sleeping"
shell("input","keyevent","KEYCODE_WAKEUP")
shell("wm","dismiss-keyguard")
time.sleep(2)
woken=reads()
assert woken-asleep in (0,1),(asleep,woken)
if woken==asleep:
    # A Wear system that returns to its watch face is intentionally not polled.
    # Open our activity explicitly; if it kept the media screen, resume performs
    # one state GET, otherwise the ordinary user entry does so.
    shell("am","start","-W","-n",f"{app}/dev.mishakov.pockethub.wear.WearActivity")
    if find(rid("media_pc_name")) is None:
        tap(rid("media_pc"),px)
        if find(rid("media_pc_play")) is None: tap(text("Ноутбук"),px)
    assert reads()>asleep, "No fresh state after returning to media"
assert locate(rid("media_pc_play"),px).get("enabled")=="true"
shell("input","keyevent","KEYCODE_BACK")
time.sleep(3)
closed=reads()
time.sleep(10)
assert reads()==closed, "Media state request after leaving screen"
print(f"PASS quiet native screen: {after-before} states in 11s; display {m.group(1)}: zero state requests; wake refresh; close zero requests")

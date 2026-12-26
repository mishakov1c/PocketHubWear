"""CI-only actual update channel UI on disposable same-ID lab Wear API36."""
import re, subprocess, sys, time
from pathlib import Path
import xml.etree.ElementTree as ET

serial, app, directory, expect = sys.argv[1:]
assert serial == "emulator-5556" and app == "dev.mishakov.pockethub.upgradelab"
assert expect in ("true","false")
folder = Path(directory)
def adb(*args):
    return subprocess.check_output(["adb","-s",serial,*args],timeout=35)
def sh(*args): return adb("shell",*args).decode("utf-8")
def nodes():
    sh("uiautomator","dump","/sdcard/phw-ci-channel.xml")
    return list(ET.fromstring(sh("cat","/sdcard/phw-ci-channel.xml")).iter("node"))
def locate(rid, px):
    for i in range(10):
        try:
            v=next((n for n in nodes() if n.get("resource-id")==f"{app}:id/{rid}"),None)
            if v is not None:
                x0,y0,x1,y1=map(int,re.findall(r"\d+",v.get("bounds")))
                if x1>x0 and y1>y0: return v
        except (subprocess.SubprocessError, ET.ParseError): pass
        y0,y1=(px*4//5,px//5) if i<5 else (px//5,px*4//5)
        sh("input","swipe",str(px//2),str(y0),str(px//2),str(y1),"350")
        time.sleep(.5)
    raise AssertionError(f"Missing visible {rid} on round screen")
def click(rid,px):
    v=locate(rid,px)
    x0,y0,x1,y1=map(int,re.findall(r"\d+",v.get("bounds")))
    sh("input","tap",str((x0+x1)//2),str((y0+y1)//2))
    time.sleep(.5)
def open_page(px):
    sh("input","keyevent","KEYCODE_WAKEUP")
    sh("wm","dismiss-keyguard")
    sh("am","force-stop",app)
    sh("am","start","-W","-n",f"{app}/dev.mishakov.pockethub.wear.WearActivity")
    click("watch_settings",px)
    click("about",px)
    return locate("update_include_beta",px)
def capture(px,kind):
    (folder/f"modules-channel-{px}-{kind}.png").write_bytes(adb("exec-out","screencap","-p"))
state=expect
sh("settings","put","system","screen_off_timeout","180000")
for px,font in [(320,"1.0"),(384,"1.0"),(466,"1.5")]:
    sh("wm","density","320")
    sh("wm","size",f"{px}x{px}")
    sh("settings","put","system","font_scale",font)
    sh("cmd","locale","set-app-locales",app,"--user","0","--locales","ru-RU")
    toggle=open_page(px)
    assert toggle.get("checked")==state, toggle.attrib
    assert toggle.get("enabled")=="true" and toggle.get("checkable")=="true"
    assert "Получать бета-версии" in (toggle.get("text") or toggle.get("content-desc") or ""), toggle.attrib
    capture(px,"on" if state=="true" else "off")
    click("update_include_beta",px)
    state="false" if state=="true" else "true"
    toggle=locate("update_include_beta",px)
    assert toggle.get("checked")==state
    capture(px,"on" if state=="true" else "off")
    assert locate("update_check",px).get("enabled")=="true"
    assert open_page(px).get("checked")==state
    print(f"PASS round {px//2}dp font={font}: explicit channel preference retained after process restart")

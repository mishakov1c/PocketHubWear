import os, re, subprocess, time, xml.etree.ElementTree as ET
serial="emulator-5556"
pkg="dev.mishakov.pockethub.release"
def a(*args):
    return subprocess.check_output(["adb","-s",serial,*args],text=True,timeout=25)
def page():
    a("shell","uiautomator","dump","/sdcard/verify-update.xml")
    return list(ET.fromstring(a("shell","cat","/sdcard/verify-update.xml")).iter("node"))
def text(n): return (n.get("text") or n.get("content-desc") or "").strip()
def rid(n): return n.get("resource-id","").split(":id/")[-1]
def tap_node(n):
    x1,y1,x2,y2=map(int,re.findall(r"\d+",n["bounds"] if isinstance(n,dict) else n.get("bounds")))
    if x2<=x1 or y2<=y1: return False
    a("shell","input","tap",str((x1+x2)//2),str((y1+y2)//2))
    time.sleep(1)
    return True
def tap(pred, attempts=5, scroll=False):
    for i in range(attempts):
        for n in page():
            if pred(n) and tap_node(n): return True
        if scroll:
            a("shell","input","swipe","225","350","225","105","480")
        time.sleep(1)
    return False
def show():
    print([(text(n),rid(n)) for n in page() if text(n) or rid(n)])
def start():
    a("shell","input","keyevent","KEYCODE_WAKEUP")
    a("shell","wm","dismiss-keyguard")
    a("shell","am","force-stop",pkg)
    a("shell","am","start","-W","-n",pkg+"/dev.mishakov.pockethub.wear.WearActivity")
    time.sleep(3)
def open_about():
    # The signed Wear image can display Setup/launcher over an early start.
    # Repeat actual Activity launch until the application window is visible.
    time.sleep(15)
    opened=False
    for attempt in range(10):
        a("shell","input","keyevent","KEYCODE_WAKEUP")
        a("shell","wm","dismiss-keyguard")
        print(a("shell","am","start","-W","-n",pkg+"/dev.mishakov.pockethub.wear.WearActivity"))
        time.sleep(3)
        try:
            nodes=page()
            print("Home attempt",attempt,[(text(n),rid(n),n.get("package")) for n in nodes if text(n) or rid(n)])
            if any(rid(n) in {"about","watch_settings"} for n in nodes):
                opened=True
                break
            # Initial notification permission is not the installer permission.
            if any("permission_allow_button" in rid(n) for n in nodes):
                tap(lambda n: "permission_allow_button" in rid(n),attempts=1)
            if any(rid(n)=="update_check" for n in nodes):
                return
        except (subprocess.SubprocessError,ET.ParseError): pass
        time.sleep(3)
    assert opened, "App launcher did not expose Settings/About"
    if not tap(lambda n: rid(n)=="about",attempts=1):
        assert tap(lambda n: rid(n)=="watch_settings",scroll=True), "Settings absent"
        assert tap(lambda n: rid(n)=="about",scroll=True), "Updates absent"

def wait_for(pred,seconds=45):
    deadline=time.monotonic()+seconds
    while time.monotonic()<deadline:
        try:
            found=next((n for n in page() if pred(n)),None)
            if found is not None: return found
        except (subprocess.SubprocessError,ET.ParseError): pass
        time.sleep(1)
    show()
    raise AssertionError("Expected UI state absent")
def version():
    s=a("shell","dumpsys","package",pkg)
    return re.search(r"versionCode=(\d+)",s).group(1)
def open_updates():
    open_about()
    assert tap(lambda n: rid(n)=="update_check",scroll=True), "Check command absent"

def channel():
    for attempt in range(5):
        found=next((n for n in page() if rid(n)=="update_include_beta"),None)
        if found is not None:return found
        a("shell","input","swipe","225","350","225","105","420")
    raise AssertionError("Channel switch absent")

def set_channel(want):
    n=channel()
    if n.get("checked") != want:
        assert tap(lambda n: rid(n)=="update_include_beta",scroll=True)
    assert wait_for(lambda n: rid(n)=="update_include_beta" and n.get("checked")==want) is not None
def check_current():
    assert tap(lambda n: rid(n)=="update_check",scroll=True)
    wait_for(lambda n: rid(n)=="update_status" and ("up to date" in text(n).lower() or "актуальна" in text(n).lower()))
    assert not any(rid(n)=="update_apply" for n in page())

def offered(expected):
    return wait_for(lambda n: rid(n)=="update_version" and expected in text(n))
def install(expected, code):
    offered(expected)
    print("PASS actual built-in updater finds",expected)
    assert tap(lambda n: rid(n)=="update_apply",scroll=True), "Update apply absent"
    time.sleep(3)
    if tap(lambda n: text(n).lower() in {"install unknown apps","allow from this source"},attempts=2):
        time.sleep(2)
        if tap(lambda n: text(n).lower()=="pockethubwear",attempts=2):
            tap(lambda n: text(n).lower()=="allow from this source",attempts=2)
        a("shell","input","swipe","227","360","227","103","450")
        tap(lambda n: text(n).lower() in {"allow","confirm","yes","ok"},attempts=2)
        a("shell","input","keyevent","KEYCODE_BACK")
        time.sleep(2)
        if not tap(lambda n: rid(n)=="update_apply",attempts=2):
            open_updates();offered(expected)
            assert tap(lambda n: rid(n)=="update_apply",scroll=True)
    deadline=time.monotonic()+130
    while time.monotonic()<deadline:
        if version()==code: break
        try:
            nodes=page()
            if any("install_confirm_question_update" in n.get("resource-id","") for n in nodes):
                a("shell","input","swipe","227","360","227","110","480")
                tap(lambda n: text(n).lower() in {"update","install"},attempts=2)
            if any(rid(n)=="update_status" and ("failed" in text(n).lower() or "verification" in text(n).lower()) for n in nodes):
                show(); raise AssertionError("Updater failed")
        except (subprocess.SubprocessError,ET.ParseError): pass
        time.sleep(2)
    assert version()==code, "Native update did not install exact new version"
    print("PASS real updater signed package installed",expected,code)

route=os.environ["MODE"]
start();open_about()
if route=="stable":
    assert channel().get("checked")=="false"
    assert version()=="21"
    assert tap(lambda n: rid(n)=="update_check",scroll=True)
    install("1.1.0","24")
    start();open_about()
    assert channel().get("checked")=="false"
    check_current()
    print("PASS stable 1.0.1 default OFF finds and installs stable 1.1.0")
    set_channel("true")
    start();open_about()
    assert channel().get("checked")=="true"
    check_current()
else:
    assert version()=="23"
    assert channel().get("checked")=="true"
    set_channel("false")
    set_channel("true")
    start();open_about()
    assert channel().get("checked")=="true"
    assert tap(lambda n: rid(n)=="update_check",scroll=True)
    install("1.1.0","24")
    start();open_about()
    assert channel().get("checked")=="true"
    check_current()
    print("PASS accepted beta.3 explicit ON finds and installs stable 1.1.0, choice retained")
set_channel("false")
start();open_about()
assert channel().get("checked")=="false"
check_current()
assert version()=="24"
print("PASS explicit off persisted across process restart; no downgrade to previous stable or beta")

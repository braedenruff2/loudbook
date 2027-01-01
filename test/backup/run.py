#!/usr/bin/env python3
"""Back up and Restore on an emulator, tapped through as on the phone: back up, uninstall Loudbook, install it again,
restore, and compare every place, setting and file. Also undo, and a backup cut short. Writes results.md and shots/."""
import json, os, re, subprocess, sys, time, zipfile
import xml.etree.ElementTree as ET

PKG = "com.loudbook.app"
PREFS = f"/data/data/{PKG}/shared_prefs/lb.xml"
FILES = f"/sdcard/Android/data/{PKG}/files"
REAL = f"/data/media/0/Android/data/{PKG}/files"
results, failed = [], False
os.makedirs("shots", exist_ok=True)
os.makedirs("work", exist_ok=True)

def adb(*a, check=True):
    r = subprocess.run(["adb", *a], capture_output=True, timeout=120)
    if check and r.returncode: raise RuntimeError(f"adb {a}: {r.stderr.decode(errors='replace')[:300]}")
    return r.stdout.decode(errors="replace")
def sh(c, check=True): return adb("shell", c, check=check)
def ok(b, what):
    global failed
    results.append(("pass" if b else "FAIL") + ": " + what); print(results[-1], flush=True)
    if not b: failed = True
def shot(n): sh("screencap -p /sdcard/s.png"); adb("pull", "/sdcard/s.png", f"shots/{n}.png")

def screen():
    for _ in range(6):
        sh("rm -f /sdcard/ui.xml; uiautomator dump /sdcard/ui.xml", check=False)
        x = sh("cat /sdcard/ui.xml", check=False)
        try: return list(ET.fromstring(x[x.index("<"):]).iter("node"))
        except Exception: time.sleep(1)
    return []
def texts(): return [n.get("text") or n.get("content-desc") or "" for n in screen()]
def find(pat, nodes=None):
    for n in nodes if nodes is not None else screen():
        for t in (n.get("text"), n.get("content-desc")):
            if t and re.search(pat, t): return n
def tap(n):
    l, t, r, b = map(int, re.findall(r"\d+", n.get("bounds")))
    sh(f"input tap {(l+r)//2} {(t+b)//2}"); time.sleep(1.5)
def wait(pat, secs=60):
    end = time.time() + secs
    while time.time() < end:
        n = find(pat)
        if n is not None: return n
        time.sleep(1)
    shot("stuck"); raise RuntimeError(f"never saw {pat!r}; on screen: {[t for t in texts() if t][:40]}")

def start(*extra):
    sh(f"am start -n {PKG}/.MainActivity " + " ".join(extra)); time.sleep(6)
def size():
    m = re.findall(r"(\d+)x(\d+)", sh("wm size"))[-1]; return int(m[0]), int(m[1])
def settings_tap(pat):
    """Opens Settings, its Backup section, and taps the button."""
    start("--ez settings true")
    wait("^(Done|DONE)$")
    w, h = size()
    for _ in range(25):
        ns = screen()
        n = find(pat, ns)
        if n is not None: tap(n); return
        b = find(r"^\u25B8\s+Backup$", ns)
        if b is not None: tap(b); continue
        sh(f"input swipe {w//2} {h*2//3} {w//2} {h//3} 300"); time.sleep(1)
    shot("stuck"); raise RuntimeError(f"no {pat} in Settings")

def prefs():
    out = {}
    for e in ET.fromstring(sh("cat " + PREFS)):
        out[e.get("name")] = (e.tag, sorted(x.text or "" for x in e) if e.tag == "set" else e.text or "" if e.tag == "string" else e.get("value"))
    return out
def seed(new):
    sh("am force-stop " + PKG); time.sleep(1)
    root = ET.fromstring(sh("cat " + PREFS))
    for e in list(root):
        if e.get("name") in new: root.remove(e)
    for k, (tag, v) in new.items():
        e = ET.SubElement(root, tag, name=k)
        if tag == "string": e.text = v
        elif tag == "set":
            for x in v: ET.SubElement(e, "string").text = x
        else: e.set("value", v)
    ET.ElementTree(root).write("work/lb.xml", encoding="utf-8", xml_declaration=True)
    own = sh(f"stat -c %u:%g {PREFS}").strip()
    adb("push", "work/lb.xml", "/data/local/tmp/lb.xml")
    sh(f"cat /data/local/tmp/lb.xml > {PREFS} && chown {own} {PREFS} && restorecon {PREFS}")
def install():
    adb("install", "-r", "build/Loudbook.apk")
    sh(f"pm grant {PKG} android.permission.POST_NOTIFICATIONS")
    start()
def sums():
    o = sh(f"cd {FILES} && find books made -type f -exec sha256sum {{}} +", check=False)
    return {l.split(None, 1)[1].strip(): l.split()[0] for l in o.splitlines() if len(l.split()) >= 2}

U = "https://example.com/story/chapter-7?x=1&y=2"
STORY = '[{"fiction":"Test Story","title":"Chapter 7","url":"%s","site":"web","pct":40,"at":1000,"caughtUp":false}]' % U
MINE = {
    "pos:" + U: ("int", "42"), "posText:" + U: ("string", "He said \"hi\" & left."), "pos:https://example.com/old": ("int", "7"),
    "shelf": ("string", STORY), "lastUrl": ("string", U), "lastTitle": ("string", "Chapter 7"), "lastFiction": ("string", "Test Story"), "lastPct": ("int", "40"),
    "bookAt:Test B\u00f6ok": ("string", "0001 - One.json|3.5"), "bookLast": ("string", "Test B\u00f6ok"), "bookPausedAt:Test B\u00f6ok": ("long", "1790000000000"),
    "speed": ("float", "1.85"), "tidy": ("boolean", "false"), "fixes": ("string", "Xiao = Shyow\nQi = Chee"), "booksCopied": ("set", ["Test B\u00f6ok/0001 - One.json|2"]),
}
SECRET = {"cloudKey": ("string", "SECRET-key"), "voiceProfile": ("string", "0.123457,0.765431")}   # (numbers, as a real one: Settings reads it)
PHONE_STORY = '[{"fiction":"Phone Story","title":"One","url":"https://example.com/p/1","site":"web","pct":5,"at":2000,"caughtUp":true}]'
HERE = {"shelf": ("string", PHONE_STORY), "pos:https://example.com/only-here": ("int", "5"), "speed": ("float", "1.1"), "cloudKey": ("string", "this-phones-own")}

def same(now, want): return [k for k, v in want.items() if (k not in now) or (now[k][1] != (sorted(v[1]) if v[0] == "set" else v[1]) and not (v[0] == "float" and abs(float(now[k][1]) - float(v[1])) < 1e-6))]

def main():
    for i in range(6):                                  # (the connection was dropped as one emulator started, fb31ef0)
        adb("root", check=False); time.sleep(4); adb("wait-for-device")
        if sh("id -u", check=False).strip() == "0": break
    else: raise RuntimeError("the emulator gave no root")
    install()
    d = "work/files"
    for p, b in {"books/Test B\u00f6ok/0001 - One.json": b"{}", "books/Test B\u00f6ok/0002 - Two.text.json": b'{"t":"two"}',
                 "made/abc.json": b"{}", "made/abc.m4a": os.urandom(30_000_000)}.items():
        os.makedirs(os.path.dirname(f"{d}/{p}"), exist_ok=True); open(f"{d}/{p}", "wb").write(b)
    # (Loudbook makes its own folder, as on a phone; made here first, by root, Loudbook isn't let into it)
    for _ in range(60):
        if sh(f"ls -d {FILES}", check=False).strip(): break
        time.sleep(1)
    print("folder:", sh(f"ls -lanZ {FILES}/..", check=False), flush=True)
    adb("push", f"{d}/books", FILES + "/"); adb("push", f"{d}/made", FILES + "/")
    seed({**MINE, **SECRET})
    seen = sh(f"ls -lanZ {REAL} {REAL}/books {REAL}/made; stat -c '%u:%g %a %n' {REAL} {REAL}/books", check=False)
    results.append("note: its folders: " + " / ".join(l for l in seen.splitlines() if l.strip())[:900])
    before = sums(); ok(len(before) == 4, f"test books are on the phone ({len(before)} files)")

    settings_tap("^Back up$"); shot("1-save-as")
    tap(wait("^(SAVE|Save)$")); wait("^Backup saved$", 120); shot("2-saved")
    said = " ".join(texts()); ok("1 book," in said and "1 chapter made" in said, "it says what it saved: 1 book, 1 chapter")
    full = prefs()
    zs = [l for l in sh("ls /sdcard/Download").splitlines() if l.startswith("Loudbook backup")]
    ok(len(zs) == 1, f"one backup file saved: {zs}")
    for i in range(4):                                  # (the emulator dropped this copy once, 0d07c40; what it copies is checked below)
        r = subprocess.run(["adb", "pull", "/sdcard/Download/" + zs[0], "work/b.zip"], capture_output=True, timeout=120)
        if r.returncode == 0: break
        results.append(f"note: copying it off the emulator failed (try {i + 1}): {(r.stdout + r.stderr).decode(errors='replace')[-300:].strip()}")
        time.sleep(5); adb("wait-for-device")
    size_there = int(sh("stat -c %s '/sdcard/Download/" + zs[0] + "'"))
    ok(os.path.getsize("work/b.zip") == size_there, f"copied off whole ({size_there} bytes)")
    with zipfile.ZipFile("work/b.zip") as z:
        ok(z.testzip() is None, "the zip is sound (Python reads it too)")
        ok(len([n for n in z.namelist() if n.startswith("files/")]) == 4, "all 4 book files are in it")
        everything = b"".join(z.read(n) for n in z.namelist() if not n.endswith(".m4a"))
    ok(b"SECRET" not in everything and b"0.123457" not in everything and full["homeKey"][1].encode() not in everything, "no password or voice in it")

    # a new phone: Loudbook gone with everything it kept, then installed again
    adb("uninstall", PKG); install()
    ok(not sums() and not same(prefs(), {}) and ("pos:" + U) not in prefs(), "after reinstalling, nothing is there")
    seed(HERE); was = prefs()
    settings_tap("^Restore from a backup$")
    def pick(name):
        n = find("^" + re.escape(name))
        if n is None:                                  # (the picker opened on Recents: go to Downloads)
            r = find("^Show roots$")
            if r is not None: tap(r); tap(wait("^Downloads$"))
            n = wait("^" + re.escape(name))
        tap(n)
    time.sleep(2); shot("3-pick"); pick(zs[0][:24])
    wait("^Restore this backup", 120); shot("4-confirm")
    pid = sh("pidof " + PKG).strip()
    tap(wait("^(RESTORE|Restore)$")); wait("^Restored: ", 120); shot("5-restored")
    ok(sh("pidof " + PKG).strip() not in ("", pid), "Loudbook started afresh by itself")
    now = prefs()
    bad = same(now, {k: v for k, v in MINE.items() if k != "shelf"}); ok(not bad, f"every place and setting is back {bad}")
    # (compared as lists: Android writes / in them as \\/)
    shelf, want = json.loads(now["shelf"][1]), json.loads(PHONE_STORY) + json.loads(STORY)
    ok(shelf == want, "Your stories: the backup's and this phone's, newest first, with everything about each" + ("" if shelf == want else f": {shelf}"))
    ok(now["cloudKey"][1] == "this-phones-own" and "voiceProfile" not in now, "this phone's own key is left alone")
    ok(now.get("pos:https://example.com/only-here", (0, 0))[1] == "5", "a place only this phone had stays")
    after = sums(); ok(after == before, f"every file is back, byte for byte ({len(after)})")
    tap(wait("^OK$"))

    settings_tap("^Undo the last restore$"); tap(wait("^(UNDO|Undo)$")); wait("^Undone", 60); shot("6-undone")
    now = prefs(); ok(not same(now, HERE) and ("pos:" + U) not in now, "undo puts this phone's own places back")
    tap(wait("^OK$"))

    b = open("work/b.zip", "rb").read(); open("work/cut.zip", "wb").write(b[: len(b) * 2 // 3])
    adb("push", "work/cut.zip", "/sdcard/Download/cut-short.zip")
    sh("content call --uri content://media --method scan_volume --arg external_primary", check=False); time.sleep(3)
    was = prefs(); settings_tap("^Restore from a backup$"); time.sleep(2); pick("cut-short")
    wait("^Can't use this file$", 60); shot("7-cut-short")
    ok(not same(prefs(), {k: was[k] for k in was if k.startswith(("pos", "speed", "cloud"))}), "a backup cut short is refused and changes nothing")
    tap(wait("^OK$"))

    # its books folder there but closed to it: no backup at all, rather than one without the books (f8a3972)
    sh(f"chown 0:0 {REAL}/books && chmod 700 {REAL}/books")
    n = len(sh("ls /sdcard/Download").splitlines())
    settings_tap("^Back up$"); tap(wait("^(SAVE|Save)$")); wait("^(The backup didn.t work|Backup saved)$", 120); shot("8-closed-folder")
    said = " ".join(texts())
    ok("didn" in said and "books" in said and len(sh("ls /sdcard/Download").splitlines()) == n, "when Loudbook can't see its books it says so and leaves no file: " + said[:200])

try: main()
except Exception as e: ok(False, f"stopped: {e}")
log = adb("logcat", "-d", check=False)
ok("AndroidRuntime: Process: " + PKG not in log, "Loudbook didn't crash")
with open("results.md", "w") as f:
    f.write("## Back up and Restore on the emulator\n\ncommit " + os.environ.get("GITHUB_SHA", "")[:7] + "\n\n" + "\n".join("- " + r for r in results) + "\n\n```\n"
            + "\n".join(l for l in log.splitlines() if re.search(r"LoudbookTest|Loudbook *:|E AndroidRuntime", l))[-6000:] + "\n```\n")
sys.exit(1 if failed else 0)

#!/usr/bin/env python3
"""Two real phones, no computer: pairing by code, copies, files, dropped links, roles and unpairing.

Needs macOS, two running emulators on the same virtual Wi-Fi and an APK built with -PadbPairing:
    scripts/phones-test.py app-release.apk [emulator-5554 emulator-5556]
"""
import hashlib, os, random, re, subprocess, sys, tempfile, time
from concurrent.futures import ThreadPoolExecutor

ADB = os.path.expanduser(os.environ.get("ADB", "~/Library/Android/sdk/platform-tools/adb"))
APP = "app.twining"
QR = '''import CoreImage
import Foundation
let i = CIImage(contentsOf: URL(fileURLWithPath: CommandLine.arguments[1]))!
let d = CIDetector(ofType: CIDetectorTypeQRCode, context: nil, options: [CIDetectorAccuracy: CIDetectorAccuracyHigh])!
print(d.features(in: i).compactMap { ($0 as? CIQRCodeFeature)?.messageString }.first ?? "")
'''
dir = tempfile.TemporaryDirectory(prefix="phones-")
start = time.time()


def step(what):
    print(f"{time.time() - start:6.1f}s  {what}", flush=True)


class Phone:
    def __init__(self, serial, name):
        self.serial, self.name = serial, name

    def adb(self, *a, raw=False):
        out = subprocess.run([ADB, "-s", self.serial, *a], capture_output=True, timeout=60)
        return out.stdout if raw else (out.stdout + out.stderr).decode(errors="replace").strip()

    def sh(self, c):
        return self.adb("shell", c)

    def install(self, apk):
        self.adb("uninstall", APP)
        assert "Success" in self.adb("install", "-r", apk)
        self.sh(f"pm grant {APP} android.permission.POST_NOTIFICATIONS; settings put global device_name {self.name}; rm -rf /sdcard/Download/*")
        self.open()

    def open(self, extra=""):
        self.sh(f"am start -n {APP}/.MainActivity {extra}")

    def ui(self):
        for _ in range(4):
            self.sh("uiautomator dump /sdcard/ui.xml")
            x = self.adb("exec-out", "cat", "/sdcard/ui.xml")
            if "<node" in x:
                break
            time.sleep(.4)
        found = re.finditer(r'text="([^"]*)"[^>]*?content-desc="([^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', x)
        return [(m[1] or m[2], ((int(m[3]) + int(m[5])) // 2, (int(m[4]) + int(m[6])) // 2)) for m in found]

    def texts(self):
        return [t for t, _ in self.ui() if t]

    def tap(self, label, twice=False):
        for _ in range(8):
            for t, (x, y) in self.ui():
                if t.startswith(label):
                    self.sh(f"input tap {x} {y}" + (f"; sleep .5; input tap {x} {y}" if twice else ""))
                    return time.sleep(.6)
            time.sleep(.3)
        raise SystemExit(f"FAIL {self.name}: no '{label}' in {self.texts()}")

    def until(self, label, seconds=20):
        end = time.time() + seconds
        while True:
            seen = self.texts()
            if any(label in t for t in seen):
                return
            if time.time() > end:
                raise SystemExit(f"FAIL {self.name}: never '{label}' in {seen}")

    def code(self):
        for _ in range(12):
            p = f"{dir.name}/{self.name}.png"
            open(p, "wb").write(self.adb("exec-out", "screencap", "-p", raw=True))
            q = subprocess.run([f"{dir.name}/qr", p], capture_output=True, text=True).stdout.strip()
            if q:
                return q
            time.sleep(.4)
        raise SystemExit(f"FAIL {self.name}: its code doesn't scan")

    def shot(self, name):
        if os.environ.get("SHOTS"):
            open(f"{os.environ['SHOTS']}/{name}.png", "wb").write(self.adb("exec-out", "screencap", "-p", raw=True))

    def scan(self, code):
        self.open(f"--es pair '{code}'")

    def say(self, text):
        self.sh(f"am start -n {APP}/.SendActivity -a android.intent.action.PROCESS_TEXT -t text/plain --es android.intent.extra.PROCESS_TEXT {text}")

    def send(self, name, data):
        p = f"{dir.name}/{name}"
        open(p, "wb").write(data)
        self.adb("push", p, f"/sdcard/Download/{name}")
        os.remove(p)
        self.sh("content call --uri content://media --method scan_volume --arg external_primary")
        time.sleep(1.5)  # The media store refuses access to a file it has only just seen.
        row = self.sh(f"content query --uri content://media/external/file --projection _id --where \"_display_name='{name}'\"")
        uri = "content://media/external/file/" + re.findall(r"_id=(\d+)", row)[-1]
        self.sh(f"am start -n {APP}/.SendActivity -a android.intent.action.SEND -t application/octet-stream -d {uri} --eu android.intent.extra.STREAM {uri} --grant-read-uri-permission")

    def notes(self):
        """Title by channel of every notification Twining shows."""
        d = self.sh("dumpsys notification --noredact").split("Notification List:")[-1].split("mArchive")[0]
        found = {}
        for r in d.split("NotificationRecord(")[1:]:
            title = re.search(r"android\.title=\w+ \((.*?)\)\s*\n", r)
            if f"pkg={APP} " in r and title:
                found[re.search(r"channel=(\w+)", r)[1]] = title[1]
        return found

    def has(self, name):
        return name in self.sh("ls /sdcard/Download")

    def gets(self, name, data, seconds=40):
        begun = time.time()
        end = begun + seconds
        while time.time() < end:
            if self.sh(f"sha256sum /sdcard/Download/{name}").startswith(hashlib.sha256(data).hexdigest()):
                return
            if time.time() - begun > 25:
                step(f"waiting for {name}: {[t for t in self.texts() if 'MB' in t or 'find' in t or t == 'Connected']}")
            time.sleep(.5)
        raise SystemExit(f"FAIL {self.name}: {name} never arrived whole")


open(f"{dir.name}/qr.swift", "w").write(QR)
subprocess.run(["swiftc", f"{dir.name}/qr.swift", "-o", f"{dir.name}/qr"], check=True, capture_output=True)
serials = sys.argv[2:4] or ["emulator-5554", "emulator-5556"]
a, b = Phone(serials[0], "Alpha"), Phone(serials[1], "Beta")
both = ThreadPoolExecutor(2)
rnd = random.Random(1)
small, large = rnd.randbytes(400_000), rnd.randbytes(150_000_000)


def connected(seconds=30):
    a.until("Connected", seconds)
    b.until("Connected", seconds)


list(both.map(lambda p: p.install(sys.argv[1]), (a, b)))
a.tap("Skip")
a.tap("Pair with another phone")
b.scan(a.code())
connected()
b.tap("Start using")
step("paired by the code on screen")

a.say("one")
b.until("Received", 8)
b.say("two")
a.until("Received", 8)
step("text both ways")
a.send("a.bin", small)
b.gets("a.bin", small)
b.send("b.bin", small)
a.gets("b.bin", small)
step("files both ways")

for p in (a, b):
    n = p.notes()
    assert set(n) <= {"link", "files"} and "files" in n, n
a.send("seen.bin", large)
seen = [{}, {}]
end = time.time() + 40
while time.time() < end and not all("moving" in n for n in seen):
    seen = [{**n, **p.notes()} for n, p in zip(seen, (a, b))]
assert all(n.get("moving") == "seen.bin" for n in seen), seen
b.gets("seen.bin", large, 60)
time.sleep(1)
assert not any("moving" in p.notes() for p in (a, b)), "still says a file is moving"
step("a notification only while a file moves")

a.open()
a.shot("card")
a.tap("Open settings")
a.until("Running in the background", 10)
a.shot("settings")
a.tap("Show notifications" if "Show notifications" in a.texts() else "Running in the background")
time.sleep(1)
a.sh("input keyevent 4")
a.until("Connected", 10)
assert "Hide the background notification" not in a.texts(), a.texts()
a.shot("hidden")
a.sh("input keyevent 3")
time.sleep(12)
b.say("unseen")
b.until("Sent", 10)
b.send("unseen.bin", small)
a.gets("unseen.bin", small)
assert set(a.notes()) == {"files"}, a.notes()
a.open()
step("the background notice is hidden, and closed Twining still receives")

a.tap("Pause sharing")
b.until("Paused on", 8)
for p in (a, b):
    assert not re.search("onnected|aused|ooking", str(p.notes())), p.notes()
b.send("held.bin", small)
time.sleep(1)
assert not a.has("held.bin"), "sent to a paused phone"
a.open()
a.tap("Resume sharing")
connected()
step("pause holds and resumes")

for p, other in ((b, a), (a, b)):
    p.sh(f"am force-stop {APP}")
    other.until("Can't find")
    p.open()
    connected()
step("each one restarted, reconnected")

a.sh("input keyevent 223; dumpsys battery unplug; dumpsys deviceidle force-idle")
b.sh(f"am force-stop {APP}")
time.sleep(1)
b.open()
b.until("Connected", 30)
a.sh("dumpsys deviceidle unforce; dumpsys battery reset; input keyevent 224; wm dismiss-keyguard")
a.open()
step("reconnected to a sleeping phone")

b.send("cut.bin", large)
time.sleep(1.5)
a.sh(f"am force-stop {APP}")
time.sleep(1)
assert not a.has("cut.bin"), "too fast to cut"
a.open()
a.gets("cut.bin", large, 60)
step("a cut transfer finished")
for p, other in ((b, a), (a, b)):
    p.send(f"no{p.name}.bin", large)
    p.tap("Cancel transfer")
    time.sleep(1.5)
    assert not other.has(f"no{p.name}.bin")
step("cancelled both ways")

b.tap("Settings")
b.tap("Add a device")
b.scan(b.code())
b.until("own code", 8)
code = b.code()
a.scan(code)
connected()
step("own code refused, roles swapped")
a.send("swapped.bin", small)
b.gets("swapped.bin", small)
b.send("back.bin", small)
a.gets("back.bin", small)
step("files both ways after the swap")

# Losing Wi-Fi leaves the listener with a file connection that never closes. The next one must not wait for it.
a.send("wifi.bin", large)
time.sleep(1.5)
a.sh("svc wifi disable")
time.sleep(3)
assert not b.has("wifi.bin"), "too fast to cut"
a.sh("svc wifi enable")
b.gets("wifi.bin", large, 90)
connected()
a.say("after-a")
b.until("Text", 10)
b.send("last.bin", small)
a.gets("last.bin", small)
b.say("after-b")
a.until("Text", 10)
step("Wi-Fi lost halfway through a file, then text and files")

# The saved address is wrong now, so only discovery can bring them back together.
a.sh(f"am force-stop {APP}")
b.sh(f"am force-stop {APP}")
hold = subprocess.Popen([ADB, "-s", b.serial, "shell", "toybox nc -L -p 47811 cat"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
time.sleep(1)
b.open()
time.sleep(1)
a.open()
connected(45)
hold.kill()
b.sh("pkill -f 'nc -L'")
step("found again on another port")

a.tap("Settings")
a.tap("Beta")
a.tap("Unpair Beta", twice=True)
b.until("Unpaired", 8)
a.scan(code)
a.until("Can't reach", 15)
step("unpaired by the one that scanned, and its old code is dead")
b.open()
if "Pairing code" not in b.texts():
    b.tap("Show a code")
a.scan(b.code())
connected()
b.tap("Settings")
b.tap("Alpha")
b.tap("Unpair Alpha", twice=True)
a.until("Unpaired", 8)
step("unpaired by the one that showed the code")

for p in (a, b):
    crash = p.adb("logcat", "-d", "-b", "crash")
    assert APP not in crash, crash[-2000:]
    p.sh("rm -rf /sdcard/Download/* /sdcard/ui.xml")
print("passed")

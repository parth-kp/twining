"""Drives the installed app on a real Windows desktop: reads the code off the screen, pairs, and copies both ways.
Usage: e2e.py <twining.exe> <output folder>. Uses the real clipboard, so only run it on a throwaway machine."""
import ctypes, ctypes.wintypes, datetime, hashlib, json, os, re, socket, ssl, struct, subprocess, sys, tempfile, time, uuid
from urllib.parse import unquote

import cv2
import numpy
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from PIL import ImageGrab

exe, out = sys.argv[1], sys.argv[2]
os.makedirs(out, exist_ok=True)
state = tempfile.mkdtemp()
env = dict(os.environ, TWINING_DIR=state, TWINING_NAME="Test PC")


def shot(name):
    img = ImageGrab.grab()
    img.save(f"{out}/{name}.png")
    return cv2.cvtColor(numpy.array(img), cv2.COLOR_RGB2BGR)


def scan(name, seconds):
    end = time.time() + seconds
    while time.time() < end:
        img = shot(name)
        for k in (1, 2, 3):
            text, *_ = cv2.QRCodeDetectorAruco().detectAndDecode(cv2.resize(img, None, fx=k, fy=k, interpolation=cv2.INTER_NEAREST))
            if text.startswith("twining://pair?"):
                return dict(re.findall(r"[?&](\w)=([^&]*)", text))
        time.sleep(0.5)
    sys.exit(f"no code on screen: {name}")


def powershell(cmd):
    r = subprocess.run(["powershell", "-NoProfile", "-Command", "[Console]::OutputEncoding=[Text.Encoding]::UTF8;" + cmd], capture_output=True)
    return r.stdout.decode("utf-8", "replace").strip()


def until(what, f, seconds=10):
    end = time.time() + seconds
    while time.time() < end:
        if f():
            return print("ok  ", what)
        time.sleep(0.2)
    shot("failed")
    sys.exit(f"FAIL {what}")


def panel():
    """The panel's place on screen."""
    user, found = ctypes.windll.user32, []

    @ctypes.WINFUNCTYPE(ctypes.c_bool, ctypes.c_void_p, ctypes.c_void_p)
    def each(w, _):
        title, r = ctypes.create_unicode_buffer(64), ctypes.wintypes.RECT()
        user.GetWindowTextW(ctypes.c_void_p(w), title, 64)
        user.GetWindowRect(ctypes.c_void_p(w), ctypes.byref(r))
        if user.IsWindowVisible(ctypes.c_void_p(w)) and title.value == "Twining" and 300 < r.right - r.left < 360:
            found.append(r)
        return True

    user.EnumWindows(each, None)
    return found[0] if found else sys.exit("FAIL no panel on screen")


def click(x, y):
    r = panel()
    ctypes.windll.user32.SetCursorPos(r.left + x, r.top + y)
    time.sleep(0.2)
    for flag in (2, 4):
        ctypes.windll.user32.mouse_event(flag, 0, 0, 0, 0)
    time.sleep(1)


def certificate(name):
    key = ec.generate_private_key(ec.SECP256R1())
    who = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, name)])
    now = datetime.datetime(2025, 1, 1)
    cert = x509.CertificateBuilder().subject_name(who).issuer_name(who).public_key(key.public_key()).serial_number(1).not_valid_before(now).not_valid_after(now.replace(year=2045)).sign(key, hashes.SHA256())
    pem = os.path.join(state, name + ".pem")
    with open(pem, "wb") as f:
        f.write(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()) + cert.public_bytes(serialization.Encoding.PEM))
    return pem, cert.fingerprint(hashes.SHA256()).hex()


FIRST, SECOND = certificate("Pixel 8"), certificate("Galaxy Tab")


class Phone:
    def __init__(self, link, name="Pixel 8", pem=FIRST[0], **hello):
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.minimum_version = ssl.TLSVersion.TLSv1_3
        ctx.check_hostname, ctx.verify_mode = False, ssl.CERT_NONE
        ctx.load_cert_chain(pem)
        self.s = ctx.wrap_socket(socket.create_connection(("127.0.0.1", int(link["p"])), 5))
        assert hashlib.sha256(self.s.getpeercert(True)).hexdigest() == link["f"], "fingerprint"
        self.send({"t": "hello", "v": 1, "name": name, **hello})
        welcome = self.next()[0]
        assert (welcome["t"], welcome["name"], welcome["v"]) == ("welcome", "Test PC", 2), welcome

    def send(self, h, body=b""):
        j = json.dumps({**h, **({"size": len(body)} if body else {})}).encode()
        self.s.sendall(struct.pack(">I", len(j)) + j + body)

    def read(self, n):
        b = b""
        while len(b) < n:
            d = self.s.recv(n - len(b))
            if not d:
                raise EOFError
            b += d
        return b

    def next(self, want=None, wait=10):
        self.s.settimeout(wait)
        while True:
            h = json.loads(self.read(struct.unpack(">I", self.read(4))[0]))
            body = self.read(h.get("size", 0))
            if want in (None, h["t"]):
                return h, body


# Where things are in Settings with one device paired.
ADD_ROW, COPY_ROW = 172, 275

app = subprocess.Popen([exe], env=env)
time.sleep(6)
shot("1-film")
link = scan("2-code", 25)
print("ok   the code on screen scans:", unquote(link["n"]), link["h"])
phone = Phone(link, ch="clip", secret=link["s"])
time.sleep(1)
shot("3-joined")
time.sleep(4)

powershell("Set-Clipboard -Value 'copied on the pc'")
t = time.time()
h, body = phone.next("clip")
phone.send({"t": "ack", "id": h["id"]})
assert (h["kind"], body) == ("text", b"copied on the pc"), (h, body)
print(f"ok   PC to phone in {time.time() - t:.2f} s")
time.sleep(0.7)
shot("4-try-it")

phone.send({"t": "clip", "id": str(uuid.uuid4()), "kind": "text", "mime": "text/plain", "name": "Text"}, "from the phone é".encode())
phone.next("ack")
until("phone to PC lands on the clipboard", lambda: powershell("Get-Clipboard") == "from the phone é")

data = os.urandom(3_000_000)
up = Phone(link, ch="file", dir="up")
fid = str(uuid.uuid4())
up.send({"t": "offer", "id": fid, "name": "Boarding pass.pdf", "total": len(data)})
assert up.next("accept")[0]["offset"] == 0
for i in range(0, len(data), 1 << 18):
    up.send({"t": "chunk", "id": fid}, data[i:i + (1 << 18)])
up.send({"t": "end", "id": fid, "sha256": hashlib.sha256(data).hexdigest()})
assert up.next("done")[0]["ok"]
up.send({"t": "bye"})
saved = os.path.join(state, "Downloads", "Boarding pass.pdf")
assert open(saved, "rb").read() == data
until("a file from the phone can be pasted", lambda: powershell("(Get-Clipboard -Format FileDropList).FullName").lower().endswith("boarding pass.pdf"))
try:
    h = phone.next(wait=1.5)[0]
    sys.exit(f"FAIL echoed {h}")
except (TimeoutError, socket.timeout):
    print("ok   nothing is echoed back")

phone.send({"t": "pause", "on": True})
time.sleep(1)
app.kill()
app.wait()
app = subprocess.Popen([exe, "--hidden"], env=env)
time.sleep(4)
phone = Phone(link, ch="clip")
assert phone.next("pause")[0]["on"] is True
print("ok   still paused after a restart")
phone.send({"t": "pause", "on": False})
time.sleep(1)
app.kill()
app.wait()
open(os.path.join(state, "welcomed"), "w").close()
app = subprocess.Popen([exe], env=env)
time.sleep(5)
shot("5-panel-searching")
click(288, 30)
shot("5b-settings")
click(274, COPY_ROW)
shot("5c-settings-changed")
settings = os.path.join(state, "settings.json")
assert os.path.exists(settings) and json.load(open(settings))["no_copy"] is True, "the switch was not saved"
print("ok   settings open and a switch is saved")
with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as net:
    net.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    net.bind(("", 5353))
    for a in {i[4][0] for i in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET)}:
        net.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, socket.inet_aton("224.0.0.251") + socket.inet_aton(a))
    net.settimeout(0.5)
    r = panel()
    click(270, r.bottom - r.top - 26)
    app.wait(10)
    assert app.returncode == 0, app.returncode
    heard = []
    try:
        while True:
            heard.append(net.recv(9000))
    except (TimeoutError, socket.timeout):
        pass
# A pointer record that is valid for 0 seconds.
assert any(b"_twining" in d and bytes([0, 12, 0, 1, 0, 0, 0, 0]) in d for d in heard), heard
print("ok   Quit tells the network the PC is leaving")

new, old = os.path.join(state, "peers.json"), os.path.join(state, "peer.json")
os.remove(new)
with open(old, "w") as f:
    json.dump({"fingerprint": FIRST[1], "name": "Pixel 8"}, f)
app = subprocess.Popen([exe], env=env)
time.sleep(5)
phone = Phone(link, ch="clip")
assert os.path.exists(new) and not os.path.exists(old), os.listdir(state)
print("ok   a phone paired with 1.2 is still paired")
time.sleep(2)  # The panel changes size when the phone connects, and would move away from the click.
click(288, 30)
shot("7a-settings")
click(160, ADD_ROW)
link2 = scan("7-add-a-device", 15)
tablet = Phone(link2, "Galaxy Tab", SECOND[0], ch="clip", secret=link2["s"])
time.sleep(1)
shot("7b-two-devices")
powershell("Set-Clipboard -Value 'for everyone'")
for p in (phone, tablet):
    h, body = p.next("clip")
    p.send({"t": "ack", "id": h["id"]})
    assert body == b"for everyone", (h, body)
print("ok   a copy on the PC reaches both")
phone.send({"t": "clip", "id": str(uuid.uuid4()), "kind": "text", "mime": "text/plain", "name": "Text"}, b"passed on")
phone.next("ack")
h, body = tablet.next("clip")
tablet.send({"t": "ack", "id": h["id"]})
assert body == b"passed on", (h, body)
until("a copy on one phone reaches the PC and the other phone", lambda: powershell("Get-Clipboard") == "passed on")
app.kill()
app.wait()

app = subprocess.Popen([exe, "--hidden", saved], env=env)
time.sleep(5)
phone, tablet = Phone(link, ch="clip"), Phone(link, "Galaxy Tab", SECOND[0], ch="clip")
time.sleep(1)
shot("8-send-to")
panel()
for p in (phone, tablet):
    try:
        while True:
            h = p.next(wait=1.5)[0]
            assert h["t"] not in ("files", "offer"), h
    except (TimeoutError, socket.timeout):
        pass
print("ok   with two devices, a file waits to be told where to go")
app.kill()
app.wait()
os.remove(new)
app = subprocess.Popen([exe], env=env)
link = scan("6-panel-code", 15)
print("ok   the panel's code scans")
rss = powershell("(Get-Process twining).WorkingSet64 / 1MB")
time.sleep(1)
app.kill()
app.wait()
app = subprocess.Popen([exe, "--hidden"], env=env)
time.sleep(5)
print("ok   memory, panel open:", rss, "MB; in the background:", powershell("(Get-Process twining).WorkingSet64 / 1MB"), "MB")
assert not powershell("Get-CimInstance Win32_Process -Filter \"Name='msedgewebview2.exe'\" | Where-Object { $_.CommandLine -match 'twining' } | Select-Object -Expand ProcessId"), "web engine still running in the background"
print("ok   no web engine in the background")
app.kill()

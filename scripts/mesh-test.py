"""Runs several headless computers against each other.
Usage: mesh-test.py <peer> [<peer> ...], where a peer is a path to a TwiningPeer or twining-peer. They take turns, so give both for every mix."""
import hashlib, itertools, os, queue, re, shutil, signal, subprocess, sys, tempfile, threading, time
from concurrent.futures import ThreadPoolExecutor

KINDS = sys.argv[1:]


class Peer:
    def __init__(self, name, exe):
        self.name, self.exe, self.dir = name, exe, tempfile.mkdtemp(prefix="mesh-")
        self.start(0)

    def start(self, port):
        self.p = subprocess.Popen([self.exe, f"{self.dir}/state", f"{self.dir}/down", str(port)], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, encoding="utf-8", env=dict(os.environ, TWINING_NAME=self.name, TWINING_NEARBY="1"))
        self.lines, self.log, self.devices = queue.Queue(), [], ""
        threading.Thread(target=self.read, args=(self.p,), daemon=True).start()
        self.port = int(self.want(r"PORT (\d+)")[1])

    def read(self, p):
        for l in p.stdout:
            l = l.rstrip("\n")
            self.log.append(l)
            if l.startswith("DEVICES"):
                self.devices = l[8:]
            self.lines.put(l)

    def say(self, s):
        self.p.stdin.write(s + "\n")
        self.p.stdin.flush()

    def want(self, pattern, seconds=12):
        end = time.time() + seconds
        while time.time() < end:
            try:
                m = re.match(pattern, self.lines.get(timeout=0.2))
                if m:
                    return m
            except queue.Empty:
                pass
        raise AssertionError(f"{self.name}: no '{pattern}' in {self.log[-12:]}")

    def until(self, what, f, seconds=15):
        end = time.time() + seconds
        while not f():
            if time.time() > end:
                raise AssertionError(f"{self.name}: {what}; {self.devices}; {self.log[-12:]}")
            time.sleep(0.05)

    def sees(self, other, how="connected"):
        self.until(f"never saw {other.name} as {how}", lambda: f"{other.name}={how}" in self.devices.split(","))

    def clips(self, text):
        return sum(l.startswith("CLIP text") and l.endswith(" " + text) for l in self.log)

    def lists(self, other):
        near = [l for l in self.log if l.startswith("NEARBY")]
        return bool(near) and other.name in near[-1][7:].split(",")

    def restart(self):
        self.p.kill()
        self.p.wait()
        time.sleep(0.3)
        self.start(self.port)

    def stop(self):
        # Killed, it would stay in the list of every computer on the network for an hour.
        self.p.send_signal(signal.SIGCONT) if os.name != "nt" else None
        try:
            self.say("quit")
            self.p.wait(5)
        except (OSError, subprocess.TimeoutExpired):
            self.p.kill()
            self.p.wait()
        shutil.rmtree(self.dir, ignore_errors=True)


def pair(dialer, listener):
    listener.say("pair")
    listener.want("QR twining")
    dialer.say(f"dial 127.0.0.1 {listener.port}")
    a, b = dialer.want(r"DIGITS (\d{6})")[1], listener.want(r"DIGITS (\d{6})")[1]
    assert a == b, "the numbers differ"
    return dialer, listener


def join(dialer, listener, first=None):
    pair(dialer, listener)
    one = first or dialer
    one.say("yes")
    time.sleep(0.2)
    (listener if one is dialer else dialer).say("yes")
    dialer.sees(listener)
    listener.sees(dialer)


def once(text, *peers):
    for p in peers:
        p.until(f"didn't get '{text}'", lambda: p.clips(text))
    time.sleep(0.6)
    for p in peers:
        assert p.clips(text) == 1, f"{p.name} got '{text}' {p.clips(text)} times"


def pairing(make):
    a, b = make("A"), make("B")
    pair(a, b)
    a.say("no")
    b.want("PAIRFAIL")
    assert not a.devices and not b.devices
    pair(a, b)
    a.say("yes")
    time.sleep(1)
    assert not a.devices and not b.devices, "one yes is not enough"
    b.say("no")
    a.want("PAIRFAIL")
    join(a, b, first=b)
    c = make("C")
    c.say(f"dial 127.0.0.1 {a.port}")
    c.want("PAIRFAIL")
    a.restart()
    b.sees(a)
    b.restart()
    a.sees(b)
    a.say("text after restarts")
    once("after restarts", b)
    b.say("name Studio")
    a.until("rename didn't arrive", lambda: "Studio=connected" in a.devices)
    a.say("unpairone Studio")
    b.want("STATE unpaired")


def both_pick_each_other(make):
    a, b = make("A"), make("B")
    for p in (a, b):
        p.say("pair")
        p.want("QR twining")
    a.say(f"dial 127.0.0.1 {b.port}")
    b.say(f"dial 127.0.0.1 {a.port}")
    assert a.want(r"DIGITS (\d+)")[1] == b.want(r"DIGITS (\d+)")[1]
    a.say("yes")
    b.say("yes")
    a.sees(b)
    b.sees(a)


def nearby(make):
    """Over real mDNS, each finds the other by name and pairs from the list, whichever one picks."""
    tag = os.urandom(3).hex()
    for i, picker in enumerate((0, 1)):
        two = make(f"Left {tag}{i}"), make(f"Right {tag}{i}")
        for p in two:
            p.say("pair")
            p.say("look")
        for p, other in (two, two[::-1]):
            p.until(f"never found {other.name}", lambda: any(l.startswith("NEARBY") and other.name in l for l in p.log), 20)
        a, b = two[picker], two[1 - picker]
        a.say(f"pick {b.name}")
        assert a.want(r"DIGITS (\d+)")[1] == b.want(r"DIGITS (\d+)")[1]
        a.say("yes")
        b.say("yes")
        a.sees(b)
        b.sees(a)
        a.say("text from the list")
        once("from the list", b)


def vanishes(make):
    """A computer that quits or crashes leaves the list, and one that's still there stays in it."""
    tag = os.urandom(3).hex()
    a, stays, quits, dies = (make(f"{n} {tag}") for n in ("Looks", "Stays", "Quits", "Dies"))
    for p in (a, stays, quits, dies):
        p.say("pair")
    a.say("look")
    for p in (stays, quits, dies):
        a.until(f"never found {p.name}", lambda: a.lists(p), 20)
    seen = len(a.log)
    quits.say("quit")
    a.until("still lists the one that quit", lambda: not a.lists(quits), 2.5)
    dies.p.kill()
    a.until("still lists the one that died", lambda: not a.lists(dies), 15)
    time.sleep(7)
    assert all(stays.name in l for l in a.log[seen:] if l.startswith("NEARBY")), f"lost one that was there: {a.log[seen:]}"


def chain(make):
    a, b, c = make("A"), make("B"), make("C")
    join(a, b)
    join(c, b)
    a.say("text from A")
    once("from A", b, c)
    c.say("text from C")
    once("from C", b, a)
    b.say("pause")
    a.sees(b, "connected:paused")
    b.say("text private")
    b.want("SENT false")
    a.say("text meanwhile")
    a.want("SENT false")
    b.say("resume")
    a.sees(b)
    c.sees(b)
    once("meanwhile", b, c)
    assert not a.clips("private") and not c.clips("private"), "a copy made during a pause got out"
    a.say("text back again")
    once("back again", b, c)


def triangle(make):
    a, b, c = make("A"), make("B"), make("C")
    join(a, b)
    join(b, c)
    join(c, a)
    for n in range(4):
        for p in (a, b, c):
            p.say(f"text {p.name}{n}")
            once(f"{p.name}{n}", *(x for x in (a, b, c) if x is not p))
    c.p.kill()
    a.sees(c, "searching")
    a.say("text while C was away")
    once("while C was away", b)
    a.say("text the newest")
    once("the newest", b)
    c.start(c.port)
    once("the newest", c)
    assert not c.clips("while C was away")
    c.p.kill()
    a.sees(c, "searching")
    a.say("text early")
    once("early", b)
    a.say("touch")
    b.say("touch")
    time.sleep(0.3)
    c.start(c.port)
    c.sees(a)
    time.sleep(1.5)
    assert not c.clips("early"), "something copied since should have kept this back"


def frozen(make):
    a, b, c = make("A"), make("B"), make("C")
    join(a, b)
    join(c, a)
    b.p.send_signal(signal.SIGSTOP)
    t = time.time()
    a.say("text still moving")
    c.until("held up", lambda: c.clips("still moving"), 3)
    print(f"     past a frozen device in {time.time() - t:.2f} s")
    a.sees(b, "searching")
    c.say("text and back")
    once("and back", a)
    b.p.send_signal(signal.SIGCONT)
    b.until("didn't catch up", lambda: b.clips("and back"), 45)


def crossing(make):
    """Large copies both ways at once must not leave each side waiting for the other to read."""
    a, b = make("A"), make("B")
    join(a, b)
    for p in (a, b):
        for i in range(3):
            open(f"{p.dir}/{i}.png", "wb").write(os.urandom(12_000_000))
    for i in range(3):
        for p in (a, b):
            p.say(f"image {p.dir}/{i}.png")
        time.sleep(0.05)
    time.sleep(0.5)
    a.say("text after the big ones")
    b.until("stuck", lambda: b.clips("after the big ones"), 25)
    b.say("text and the other way")
    a.until("stuck", lambda: a.clips("and the other way"), 25)


def files(make):
    a, b, c = make("A"), make("B"), make("C")
    join(a, b)
    join(c, a)
    data = os.urandom(60_000_000)
    src = f"{a.dir}/Trip.mov"
    open(src, "wb").write(data)
    sha = hashlib.sha256(data).hexdigest()
    a.say(f"file {src}")
    for p in (b, c):
        got = p.want("FILE (.*)", 30)[1]
        assert hashlib.sha256(open(got, "rb").read()).hexdigest() == sha
        assert not [f for _, _, fs in os.walk(f"{p.dir}/state/partial") for f in fs]
    a.say(f"fileto C {src}")
    c.want("FILE .*Trip 2.mov", 30)
    c.say(f"fileto A {src}")
    a.want("FILE .*Trip.mov", 30)
    time.sleep(0.5)
    assert os.listdir(f"{b.dir}/down") == ["Trip.mov"], "a file went to a device nobody chose"


def run(test, kinds):
    peers, turn = [], itertools.cycle(kinds)

    def make(name):
        peers.append(Peer(name, next(turn)))
        return peers[-1]
    label = f"{test.__name__} [{' '.join('mac' if k.endswith('TwiningPeer') else 'win' for k in kinds)}]"
    try:
        test(make)
        print("ok  ", label, flush=True)
        return True
    except AssertionError as e:
        print("FAIL", label, e, flush=True)
        return False
    finally:
        for p in peers:
            p.stop()


tests = [pairing, both_pick_each_other, chain, triangle, crossing, files] + ([frozen, nearby, vanishes] if os.name != "nt" else [])
mixes = [[k] for k in KINDS] + ([KINDS, KINDS[::-1]] if len(KINDS) > 1 else [])
with ThreadPoolExecutor(6) as pool:
    results = list(pool.map(lambda x: run(*x), itertools.product(tests, mixes)))
print(f"{sum(results)} of {len(results)} passed")
sys.exit(not all(results))

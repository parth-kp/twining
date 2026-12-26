use crate::conn::{now_ms, FrameConn};
use crate::frame::{Header, Result, WireError};
use crate::gate::{Gate, Peer, Verdict};
use crate::identity::{sha256_hex, write_private, Identity};
use crate::pair::{Attempt, Pairing};
use crate::transfer::{self, OutFile};
use crate::{names, net};
use mdns_sd::{instance_name_unescaped, ServiceDaemon, ServiceEvent};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};
use tokio::net::{TcpListener, TcpStream};
use tokio::runtime::Handle;
use tokio::sync::{mpsc, oneshot, Notify};
use tokio::time::{sleep, timeout};
use tokio_rustls::{TlsAcceptor, TlsConnector, TlsStream};
use tokio_util::sync::CancellationToken;

pub const PORT: u16 = 47811;
pub const ICONS: [&str; 12] = ["laptop", "desktop", "phone", "tablet", "home", "work", "game", "music", "heart", "star", "leaf", "bolt"];
const KEEP: i64 = 600_000;
const DAY: i64 = 86_400_000;
const WAITS: [u64; 5] = [1, 2, 5, 10, 30];

#[derive(Serialize, Clone, Copy, Debug, PartialEq)]
#[serde(rename_all = "lowercase")]
pub enum Link {
    Unpaired,
    Searching,
    Connected,
}

#[derive(Serialize, Clone, Debug)]
pub struct Item {
    pub kind: String,
    pub name: String,
    pub size: i64,
    pub outgoing: bool,
    /// Milliseconds since 1970.
    pub at: u64,
    /// Where a received file is.
    pub path: Option<PathBuf>,
}

#[derive(Serialize, Clone, Debug)]
pub struct Moving {
    pub device: String,
    pub id: String,
    pub name: String,
    pub done: i64,
    pub total: i64,
    pub outgoing: bool,
    pub rate: f64,
}

#[derive(Serialize, Clone, Debug, PartialEq)]
pub struct Device {
    pub id: String,
    pub name: String,
    pub icon: String,
    pub link: Link,
    pub paused: bool,
    pub dials: bool,
}

#[derive(Serialize, Clone, Debug, PartialEq)]
pub struct Nearby {
    pub key: String,
    pub name: String,
    /// False for version 1.2 and older, which can't pair with a computer.
    pub ready: bool,
    #[serde(skip)]
    id: Option<String>,
    #[serde(skip)]
    hosts: Vec<String>,
    #[serde(skip)]
    port: u16,
    /// How often in a row it didn't answer. None until it was first asked.
    #[serde(skip)]
    missed: Option<u8>,
}

impl Nearby {
    /// The network remembers a computer for an hour after it crashed or left, so only ones that answer are listed.
    fn answers(&self) -> bool {
        self.missed.is_some_and(|n| n < 2)
    }

    /// Only opens a connection and hangs up, which the other side ignores.
    async fn reached(&self) -> bool {
        for h in &self.hosts {
            if matches!(timeout(Duration::from_millis(2500), TcpStream::connect((h.as_str(), self.port))).await, Ok(Ok(_))) {
                return true;
            }
        }
        false
    }
}

#[derive(Serialize, Deserialize, Clone, Debug, Default, PartialEq)]
#[serde(default)]
pub struct Me {
    pub name: String,
    pub icon: String,
}

#[derive(Clone, Debug)]
pub struct Clip {
    pub kind: String,
    pub mime: String,
    pub name: String,
    pub data: Vec<u8>,
}

#[derive(Debug)]
pub enum Event {
    Changed,
    Clip(Arc<Clip>),
    Files(Vec<PathBuf>),
    Paired,
}

#[derive(Serialize, Clone, Debug)]
pub struct Snapshot {
    pub link: Link,
    pub devices: Vec<Device>,
    pub paused: bool,
    pub last: Option<Item>,
    pub moving: Vec<Moving>,
    pub notice: Option<String>,
    pub port: Option<u16>,
    pub busy: bool,
    pub nearby: Vec<Nearby>,
    pub pairing: Pairing,
    pub me: Me,
}

struct Move {
    shown: Moving,
    conn: Arc<FrameConn>,
    mark: (Instant, i64),
}

/// Everything about one paired device. Nothing here is shared, so one that is slow or away can't hold up the rest.
#[derive(Default)]
struct Line {
    peer: Peer,
    clip: Option<Arc<FrameConn>>,
    /// Its first `pause` has arrived, so we know whether it may be sent anything.
    heard: bool,
    syncing: bool,
    /// The last copy it sent us or acknowledged.
    has: Option<String>,
    ack: Option<(String, oneshot::Sender<()>)>,
    outbox: Vec<OutFile>,
    sending: bool,
    moves: Vec<Move>,
    cancelled: HashSet<String>,
    channels: Vec<Arc<FrameConn>>,
    stop: CancellationToken,
    nudge: Arc<Notify>,
}

impl Line {
    fn new(peer: Peer) -> Self {
        Line { peer, ..Default::default() }
    }

    fn name(&self) -> String {
        self.peer.label.clone().unwrap_or_else(|| self.peer.name.clone())
    }

    fn device(&self) -> Device {
        let icon = self.peer.own_icon.as_ref().unwrap_or(&self.peer.icon);
        let fallback = if self.peer.port.is_some() { "laptop" } else { "phone" };
        Device {
            id: self.peer.fingerprint.clone(),
            name: self.name(),
            icon: if ICONS.contains(&icon.as_str()) { icon.clone() } else { fallback.into() },
            link: if self.clip.is_some() { Link::Connected } else { Link::Searching },
            paused: self.peer.paused,
            dials: self.peer.port.is_some(),
        }
    }

    fn holds(&self, c: &Arc<FrameConn>) -> bool {
        self.clip.as_ref().is_some_and(|k| Arc::ptr_eq(k, c))
    }
}

#[derive(Default)]
struct Newest {
    id: String,
    at: i64,
    clip: Option<Arc<Clip>>,
    /// Copied here and not yet reported as sent.
    fresh: bool,
}

#[derive(Default)]
pub(crate) struct State {
    me: Me,
    lines: Vec<Line>,
    newest: Newest,
    seen: VecDeque<String>,
    paused: bool,
    last: Option<Item>,
    pub(crate) notice: Option<String>,
    port: Option<u16>,
    pub(crate) pairing: Pairing,
    pub(crate) attempt: Option<Attempt>,
    adding: bool,
    found: HashMap<String, Nearby>,
    advertised: Option<String>,
}

impl State {
    fn line(&mut self, fp: &str) -> Option<&mut Line> {
        self.lines.iter_mut().find(|l| l.peer.fingerprint == fp)
    }

    fn saw(&mut self, id: &str) {
        if self.seen.len() == 256 {
            self.seen.pop_front();
        }
        self.seen.push_back(id.into());
    }

    fn strangers(&self, own: &str) -> Vec<Nearby> {
        let paired = |id: &str| id == net::short(own) || self.lines.iter().any(|l| net::short(&l.peer.fingerprint) == id);
        self.found.values().filter(|n| !n.id.as_deref().is_some_and(paired)).cloned().collect()
    }

    fn nearby(&self, own: &str) -> Vec<Nearby> {
        let mut v = self.strangers(own);
        v.retain(Nearby::answers);
        v.sort_by(|a, b| (!a.ready, &a.name).cmp(&(!b.ready, &b.name)));
        v
    }
}

/// This computer's side of every link. Call from any thread; events arrive on the channel from `new`.
pub struct Hub {
    dir: PathBuf,
    downloads: Mutex<PathBuf>,
    pub(crate) id: Identity,
    pub(crate) gate: Arc<Gate>,
    tls: TlsAcceptor,
    pub(crate) rt: Handle,
    events: mpsc::UnboundedSender<Event>,
    state: Mutex<State>,
    mdns: Option<ServiceDaemon>,
    /// Someone started looking at the list, or it has a new entry.
    ask: Notify,
}

impl Hub {
    /// `me` is used until the person chooses a name and icon of their own.
    pub fn new(dir: &Path, downloads: &Path, me: Me, advertise: bool, rt: Handle) -> std::io::Result<(Arc<Hub>, mpsc::UnboundedReceiver<Event>)> {
        let id = Identity::load_or_create(dir)?;
        let saved: Me = read(&dir.join("me.json")).unwrap_or_default();
        let me = Me { name: names::device(&saved.name).or(names::device(&me.name)).unwrap_or("Computer".into()), icon: if saved.icon.is_empty() { me.icon } else { saved.icon } };
        let peers = load_peers(dir)?;
        let gate = Arc::new(Gate::new(peers.iter().map(|p| p.fingerprint.clone())));
        let tls = net::tls(&id, gate.clone()).map_err(std::io::Error::other)?;
        let (events, rx) = mpsc::unbounded_channel();
        let paused = !peers.is_empty() && dir.join("paused").exists();
        let hub = Hub {
            dir: dir.into(),
            downloads: Mutex::new(downloads.into()),
            id,
            gate,
            tls: tls.into(),
            rt,
            events,
            state: Mutex::new(State { me, paused, lines: peers.into_iter().map(Line::new).collect(), ..Default::default() }),
            mdns: advertise.then(net::discovery).flatten(),
            ask: Notify::new(),
        };
        Ok((Arc::new(hub), rx))
    }

    pub(crate) fn st(&self) -> MutexGuard<'_, State> {
        self.state.lock().unwrap()
    }

    fn line<R>(&self, fp: &str, f: impl FnOnce(&mut Line) -> R) -> Option<R> {
        self.st().line(fp).map(f)
    }

    pub fn downloads(&self) -> PathBuf {
        self.downloads.lock().unwrap().clone()
    }

    pub fn set_downloads(&self, dir: &Path) {
        *self.downloads.lock().unwrap() = dir.into();
        self.emit(Event::Changed);
    }

    /// Kept on disk, so nothing is shared by surprise after a restart.
    fn mark_paused(&self, on: bool) {
        let mark = self.dir.join("paused");
        let _ = if on { std::fs::write(mark, "") } else { std::fs::remove_file(mark) };
    }

    pub(crate) fn emit(&self, e: Event) {
        let _ = self.events.send(e);
    }

    pub(crate) fn change(&self, f: impl FnOnce(&mut State)) {
        f(&mut self.st());
        self.emit(Event::Changed);
    }

    fn save(&self) {
        let s = self.st();
        let peers: Vec<_> = s.lines.iter().map(|l| &l.peer).collect();
        let _ = serde_json::to_vec(&peers).map(|b| write_private(&self.dir.join("peers.json"), &b));
    }

    pub fn snapshot(&self) -> Snapshot {
        let s = self.st();
        let devices: Vec<_> = s.lines.iter().map(Line::device).collect();
        Snapshot {
            link: if devices.is_empty() { Link::Unpaired } else if devices.iter().any(|d| d.link == Link::Connected) { Link::Connected } else { Link::Searching },
            devices,
            paused: s.paused,
            last: s.last.clone(),
            moving: s.lines.iter().flat_map(|l| l.moves.iter().map(|m| m.shown.clone())).collect(),
            notice: s.notice.clone(),
            port: s.port,
            busy: s.lines.iter().any(|l| !l.moves.is_empty() || !l.outbox.is_empty()),
            nearby: if s.adding { s.nearby(&self.id.fingerprint) } else { vec![] },
            pairing: s.pairing.clone(),
            me: s.me.clone(),
        }
    }

    pub fn start(self: &Arc<Self>, port: Option<u16>) {
        transfer::sweep(&self.partials());
        let me = self.clone();
        self.rt.spawn(async move {
            let l = match TcpListener::bind(("0.0.0.0", port.unwrap_or(PORT))).await {
                Ok(l) => Ok(l),
                Err(_) => TcpListener::bind(("0.0.0.0", 0)).await,
            };
            let Some((l, port)) = l.ok().and_then(|l| l.local_addr().ok().map(|a| (l, a.port()))) else {
                return me.change(|s| s.notice = Some("Can't open a network port. Quit and reopen Twining.".into()));
            };
            me.change(|s| s.port = Some(port));
            me.advertise();
            loop {
                match l.accept().await {
                    Ok((tcp, _)) => drop(tokio::spawn(me.clone().accept(tcp))),
                    Err(_) => sleep(Duration::from_millis(200)).await,
                }
            }
        });
        let dialed: Vec<_> = self.st().lines.iter().filter(|l| l.peer.port.is_some()).map(|l| l.peer.fingerprint.clone()).collect();
        for fp in dialed {
            self.dial(&fp);
        }
        if self.mdns.is_some() {
            self.rt.spawn(self.clone().browse());
            self.rt.spawn(self.clone().ask_around());
        }
    }

    // Names

    pub fn set_me(self: &Arc<Self>, name: &str, icon: &str) {
        let me = {
            let mut s = self.st();
            if let Some(n) = names::device(name) {
                s.me.name = n;
            }
            if ICONS.contains(&icon) {
                s.me.icon = icon.into();
            }
            s.me.clone()
        };
        let _ = serde_json::to_vec(&me).map(|b| write_private(&self.dir.join("me.json"), &b));
        self.advertise();
        self.emit(Event::Changed);
        for c in self.connected() {
            let h = Header { name: Some(me.name.clone()), icon: Some(me.icon.clone()), ..Header::new("me") };
            self.rt.spawn(async move { c.send(&h, &[]).await });
        }
    }

    /// How a device looks here only. An empty name goes back to its own.
    pub fn set_label(&self, id: &str, name: &str, icon: &str) {
        self.line(id, |l| {
            l.peer.label = names::device(name).filter(|n| *n != l.peer.name);
            if ICONS.contains(&icon) {
                l.peer.own_icon = None;
                l.peer.own_icon = Some(icon.to_string()).filter(|i| *i != l.device().icon);
            }
        });
        self.save();
        self.emit(Event::Changed);
    }

    fn connected(&self) -> Vec<Arc<FrameConn>> {
        self.st().lines.iter().filter_map(|l| l.clip.clone()).collect()
    }

    // Finding each other

    fn advertise(&self) {
        let Some(d) = &self.mdns else { return };
        let mut s = self.st();
        let Some(port) = s.port else { return };
        if let Some(old) = s.advertised.take() {
            let _ = d.unregister(&old);
        }
        s.advertised = net::advertise(d, &s.me.name, port, &self.id.fingerprint);
    }

    /// Tells the network this computer is leaving. Call last: nobody finds it afterwards.
    pub fn quit(&self) {
        let Some(d) = &self.mdns else { return };
        let old = self.st().advertised.take();
        if let Some(rx) = old.and_then(|n| d.unregister(&n).ok()) {
            let _ = rx.recv_timeout(Duration::from_millis(500));
            // It is said once more after 120 ms, in case a device missed it.
            std::thread::sleep(Duration::from_millis(200));
        }
    }

    async fn ask_around(self: Arc<Self>) {
        loop {
            if !self.st().adding {
                self.ask.notified().await;
                continue;
            }
            let all = self.st().strangers(&self.id.fingerprint);
            let mut asked = tokio::task::JoinSet::new();
            for n in all {
                asked.spawn(async move { (n.reached().await, n) });
            }
            while let Some(r) = asked.join_next().await {
                let Ok((there, n)) = r else { continue };
                let changed = {
                    let mut s = self.st();
                    let Some(k) = s.found.get_mut(&n.key).filter(|k| (&k.hosts, k.port) == (&n.hosts, n.port)) else { continue };
                    let before = k.answers();
                    k.missed = Some(if there { 0 } else { k.missed.map_or(2, |m| m.saturating_add(1)) });
                    k.answers() != before
                };
                if changed {
                    self.emit(Event::Changed);
                }
            }
            let _ = timeout(Duration::from_secs(3), self.ask.notified()).await;
        }
    }

    /// Looks around only while a computer we connect to is missing or someone is adding a device.
    async fn browse(self: Arc<Self>) {
        let Some(d) = self.mdns.clone() else { return };
        loop {
            sleep(Duration::from_secs(1)).await;
            if !self.looking() {
                continue;
            }
            let Ok(rx) = d.browse(net::SERVICE) else { continue };
            while self.looking() {
                match timeout(Duration::from_secs(1), rx.recv_async()).await {
                    Ok(Ok(ServiceEvent::ServiceResolved(r))) => {
                        let id = r.get_property_val("id").flatten().map(|v| String::from_utf8_lossy(v).into_owned());
                        let mut hosts: Vec<_> = r.get_addresses_v4().iter().map(|a| a.to_string()).collect();
                        hosts.sort();
                        let name = instance_name_unescaped(r.get_fullname());
                        let n = Nearby { key: r.get_fullname().into(), name: names::device(&name).unwrap_or("Computer".into()), ready: id.is_some(), id, hosts, port: r.get_port(), missed: None };
                        self.change(|s| {
                            for l in s.lines.iter().filter(|l| n.id.as_deref() == Some(net::short(&l.peer.fingerprint))) {
                                l.nudge.notify_one();
                            }
                            let missed = s.found.get(&n.key).filter(|o| (&o.hosts, o.port) == (&n.hosts, n.port)).and_then(|o| o.missed);
                            s.found.insert(n.key.clone(), Nearby { missed, ..n });
                        });
                        self.ask.notify_one();
                    }
                    Ok(Ok(ServiceEvent::ServiceRemoved(_, name))) => self.change(|s| drop(s.found.remove(&name))),
                    Ok(Err(_)) => break,
                    _ => {}
                }
            }
            let _ = d.stop_browse(net::SERVICE);
            self.st().found.clear();
        }
    }

    fn looking(&self) -> bool {
        let s = self.st();
        s.adding || s.lines.iter().any(|l| l.peer.port.is_some() && l.clip.is_none())
    }

    /// True while the screen for adding a device shows.
    pub fn set_adding(&self, on: bool) {
        let mut s = self.st();
        if s.adding != on {
            s.adding = on;
            s.found.values_mut().for_each(|n| n.missed = None);
            self.ask.notify_one();
        }
    }

    pub(crate) fn near(&self, key: &str) -> Option<(Vec<String>, u16)> {
        self.st().found.get(key).filter(|n| n.ready).map(|n| (n.hosts.clone(), n.port))
    }

    // Pairing by code

    pub fn open_pairing(&self) -> Option<String> {
        let (port, name) = { let s = self.st(); (s.port?, s.me.name.clone()) };
        Some(net::pair_link(&net::hosts(), port, &self.id.fingerprint, &self.gate.open_pairing(Instant::now()), &name))
    }

    /// False once a code was used, even while it is still on screen.
    pub fn accepts_pairing(&self) -> bool {
        self.gate.is_open(Instant::now())
    }

    pub fn close_pairing(&self) {
        self.gate.close_pairing();
    }

    /// What someone has to type on another computer to reach this one.
    pub fn address(&self) -> Option<String> {
        let port = self.st().port?;
        let host = net::hosts().into_iter().next()?;
        Some(if port == PORT { host } else { format!("{host}:{port}") })
    }

    /// Pairing again replaces the old entry, but not what this computer calls it.
    pub(crate) fn remember(self: &Arc<Self>, mut p: Peer) {
        let fp = p.fingerprint.clone();
        {
            let mut s = self.st();
            if let Some(i) = s.lines.iter().position(|l| l.peer.fingerprint == fp) {
                let old = s.lines.remove(i);
                (p.label, p.own_icon) = (old.peer.label.clone(), old.peer.own_icon.clone());
                end(old);
            }
            s.lines.push(Line::new(p));
            s.notice = None;
        }
        self.gate.pin(&fp);
        self.save();
        self.emit(Event::Paired);
        self.emit(Event::Changed);
    }

    pub fn unpair(self: &Arc<Self>, id: &str) {
        // Taken out first: forgetting closes everything else at once, but this one still has to say goodbye.
        let old = self.line(id, |l| {
            let c = l.clip.take()?;
            l.channels.retain(|x| !Arc::ptr_eq(x, &c));
            Some(c)
        }).flatten();
        self.forget(id);
        if let Some(c) = old {
            self.rt.spawn(async move {
                let _ = timeout(Duration::from_secs(2), c.send(&Header::new("unpair"), &[])).await;
                c.finish().await;
            });
        }
    }

    fn forget(&self, fp: &str) {
        self.gate.forget(fp);
        let empty = {
            let mut s = self.st();
            if let Some(i) = s.lines.iter().position(|l| l.peer.fingerprint == fp) {
                end(s.lines.remove(i));
            }
            if s.lines.is_empty() {
                (s.last, s.paused, s.newest.clip) = (None, false, None);
            }
            s.lines.is_empty()
        };
        self.save();
        let _ = std::fs::remove_dir_all(self.partial(fp));
        if empty {
            self.mark_paused(false);
            let _ = std::fs::remove_dir_all(self.partials());
        }
        self.emit(Event::Changed);
    }

    // Copies

    /// This computer's clipboard changed to something that isn't sent.
    pub fn touch(&self) {
        self.set_newest(uuid::Uuid::new_v4().to_string(), now_ms(), None, false);
    }

    fn set_newest(&self, id: String, at: i64, clip: Option<Arc<Clip>>, fresh: bool) {
        let mut s = self.st();
        s.saw(&id);
        s.newest = Newest { id, at: at.max(s.newest.at), clip, fresh };
    }

    /// Something copied here at `at`. It reaches devices that connect within 10 minutes too.
    pub fn copied(self: &Arc<Self>, clip: Clip, at: i64) -> Option<String> {
        if self.st().paused {
            self.touch();
            return None;
        }
        let id = uuid::Uuid::new_v4().to_string();
        self.set_newest(id.clone(), at, Some(Arc::new(clip)), true);
        self.expire(&id);
        self.sync_all();
        Some(id)
    }

    fn expire(self: &Arc<Self>, id: &str) {
        let (me, id) = (self.clone(), id.to_string());
        self.rt.spawn(async move {
            sleep(Duration::from_millis(KEEP as u64)).await;
            let mut s = me.st();
            if s.newest.id == id {
                s.newest.clip = None;
            }
        });
    }

    /// Copies and waits until a device has it.
    pub async fn send(self: &Arc<Self>, clip: &Clip) -> bool {
        let limit = Instant::now() + Duration::from_secs_f64(5.5 + clip.data.len() as f64 / 1e6);
        let Some(id) = self.copied(clip.clone(), now_ms()) else { return false };
        loop {
            {
                let s = self.st();
                if s.lines.iter().any(|l| l.has.as_ref() == Some(&id)) {
                    return true;
                }
                if Instant::now() > limit || s.newest.id != id || s.lines.iter().all(|l| l.clip.is_none()) {
                    return false;
                }
            }
            sleep(Duration::from_millis(20)).await;
        }
    }

    fn sync_all(self: &Arc<Self>) {
        let all: Vec<_> = self.st().lines.iter().map(|l| l.peer.fingerprint.clone()).collect();
        for fp in all {
            self.sync(&fp);
        }
    }

    /// The one rule that sends everything: while a device lacks the newest copy, send it.
    fn sync(self: &Arc<Self>, fp: &str) {
        let (me, fp) = (self.clone(), fp.to_string());
        self.rt.spawn(async move { while me.sync_once(&fp).await {} });
    }

    async fn sync_once(self: &Arc<Self>, fp: &str) -> bool {
        let (c, clip, id, at, acked) = {
            let mut s = self.st();
            let (paused, id, at) = (s.paused, s.newest.id.clone(), s.newest.at);
            let Some(clip) = s.newest.clip.clone().filter(|_| !paused && now_ms() - at < KEEP) else { return false };
            let Some(l) = s.line(fp) else { return false };
            if l.syncing || !l.heard || l.peer.paused || l.has.as_ref() == Some(&id) { return false }
            let Some(c) = l.clip.clone() else { return false };
            let (tx, rx) = oneshot::channel();
            l.syncing = true;
            l.ack = Some((id.clone(), tx));
            (c, clip, id, at, rx)
        };
        let header = || {
            if self.st().paused { return Err(WireError::Cancelled) }
            let age = Some((now_ms() - at).clamp(0, DAY));
            Ok(Header { kind: Some(clip.kind.clone()), mime: Some(clip.mime.clone()), name: Some(clip.name.clone()), age, ..Header::id("clip", &id) })
        };
        let limit = Duration::from_secs_f64(5.0 + clip.data.len() as f64 / 1e6);
        let sent = timeout(limit, async {
            c.send_now(&clip.data, header).await?;
            acked.await.map_err(|_| WireError::Closed)
        }).await.unwrap_or(Err(WireError::Timeout));
        let mut s = self.st();
        let Some(l) = s.line(fp).filter(|l| l.holds(&c)) else { return false };
        l.syncing = false;
        match sent {
            Ok(()) => {
                l.has = Some(id.clone());
                if s.newest.id == id && std::mem::take(&mut s.newest.fresh) {
                    s.last = Some(item(&clip.kind, &clip.name, clip.data.len() as i64, true));
                    s.notice = None;
                    drop(s);
                    self.emit(Event::Changed);
                }
                true
            }
            Err(WireError::Cancelled) => false,
            Err(_) => {
                c.close();
                false
            }
        }
    }

    fn received(self: &Arc<Self>, fp: &str, id: String, at: i64, clip: Clip) {
        let used = {
            let mut s = self.st();
            if let Some(l) = s.line(fp) {
                l.has = Some(id.clone());
            }
            let new = !s.seen.contains(&id);
            if new {
                s.saw(&id);
            }
            new && !s.paused && at + 1000 >= s.newest.at
        };
        if used {
            let clip = Arc::new(clip);
            self.expire(&id);
            {
                let mut s = self.st();
                s.newest = Newest { id, at: at.max(s.newest.at), clip: Some(clip.clone()), fresh: false };
                s.last = Some(item(&clip.kind, &clip.name, clip.data.len() as i64, false));
                // Under the lock, so two devices' copies reach the clipboard in the order they were accepted.
                self.emit(Event::Clip(clip));
            }
            self.emit(Event::Changed);
            self.sync_all();
        } else {
            self.sync(fp);
        }
    }

    pub fn set_paused(self: &Arc<Self>, on: bool) {
        self.mark_paused(on);
        self.change(|s| {
            s.paused = on;
            s.newest.clip = None;
        });
        let all: Vec<_> = self.st().lines.iter().filter_map(|l| Some((l.peer.fingerprint.clone(), l.clip.clone()?))).collect();
        for (fp, c) in all {
            let me = self.clone();
            self.rt.spawn(async move {
                me.tell_paused(&fp, &c).await;
                me.move_files(&fp);
            });
        }
    }

    async fn tell_paused(&self, fp: &str, c: &FrameConn) {
        let _ = c.send_now(&[], || {
            let mut s = self.st();
            let ours = s.paused;
            // A version 1 phone has one pause for both sides, and forgets it when it restarts.
            let on = ours || s.line(fp).is_some_and(|l| l.peer.v < 2 && l.peer.paused);
            Ok(Header { on: Some(on), ..Header::new("pause") })
        }).await;
    }

    // Files

    /// Each device gets its own queue and its own ids, so cancelling one leaves the others alone.
    pub fn send_files(self: &Arc<Self>, paths: &[PathBuf], to: &[String]) {
        for fp in to {
            let files: Vec<_> = paths.iter().filter_map(|p| OutFile::new(p).ok()).collect();
            self.change(|s| {
                s.notice = (files.len() < paths.len()).then(|| "Folders can't be sent yet. Zip them first.".into());
                if let Some(l) = s.line(fp) {
                    l.outbox.extend(files);
                }
            });
            self.move_files(fp);
        }
    }

    /// Stops one transfer, or all of them.
    pub fn cancel_transfer(&self, id: Option<&str>) {
        let mut stopped = vec![];
        for l in &mut self.st().lines {
            for m in l.moves.extract_if(.., |m| id.is_none_or(|id| id == m.shown.id)) {
                l.outbox.retain(|f| f.id != m.shown.id);
                l.cancelled.insert(m.shown.id.clone());
                stopped.push((l.peer.fingerprint.clone(), m));
            }
        }
        for (fp, m) in stopped {
            if !m.shown.outgoing {
                let _ = std::fs::remove_file(transfer::part(&self.partial(&fp), &m.shown.id));
            }
            self.rt.spawn(async move {
                let _ = timeout(Duration::from_millis(500), m.conn.send(&Header::id("cancel", &m.shown.id), &[])).await;
                // Closing with unread data resets the connection, which can destroy the cancel in flight.
                sleep(Duration::from_millis(500)).await;
                m.conn.close();
            });
        }
        self.emit(Event::Changed);
    }

    /// The side that connects also opens file connections, so a listener can only ask.
    fn move_files(self: &Arc<Self>, fp: &str) {
        let (c, dials) = {
            let mut s = self.st();
            if s.paused { return }
            let Some(l) = s.line(fp) else { return };
            if l.outbox.is_empty() || l.sending || !l.heard || l.peer.paused { return }
            let Some(c) = l.clip.clone() else { return };
            let dials = l.peer.port.is_some();
            l.sending = dials;
            (c, dials)
        };
        let (me, fp) = (self.clone(), fp.to_string());
        self.rt.spawn(async move {
            if !dials {
                let _ = c.send(&Header::new("files"), &[]).await;
                return;
            }
            match me.reach(&fp, "file", Some("up")).await {
                Ok((c, _)) => {
                    me.send_outbox(&c, &fp).await;
                    me.leave(&fp, &c);
                }
                Err(_) => {
                    sleep(Duration::from_secs(2)).await;
                    me.line(&fp, |l| l.sending = false);
                    me.move_files(&fp);
                }
            }
        });
    }

    // Connections

    fn partials(&self) -> PathBuf {
        self.dir.join("partial")
    }

    fn partial(&self, fp: &str) -> PathBuf {
        self.partials().join(net::short(fp))
    }

    pub(crate) fn hello(&self, ch: &str) -> Header {
        let me = self.st().me.clone();
        Header { v: Some(2), ch: Some(ch.into()), name: Some(me.name), icon: Some(me.icon), ..Header::new("hello") }
    }

    /// Connects without saying anything yet. Returns the other side's fingerprint and address too.
    pub(crate) async fn connect(&self, host: &str, port: u16, expect: Option<String>) -> Result<(Arc<FrameConn>, String, String)> {
        let config = net::client(&self.id, expect.clone()).map_err(|_| WireError::Closed)?;
        let tcp = timeout(Duration::from_secs(4), TcpStream::connect((host, port))).await.map_err(|_| WireError::Timeout)?.map_err(|_| WireError::Closed)?;
        tune(&tcp);
        let ip = tcp.peer_addr().map_or(host.into(), |a| a.ip().to_string());
        let name = "twining".try_into().map_err(|_| WireError::Closed)?;
        let tls = timeout(Duration::from_secs(10), TlsConnector::from(config).connect(name, tcp)).await.map_err(|_| WireError::Timeout)?.map_err(|_| WireError::Closed)?;
        let fp = tls.get_ref().1.peer_certificates().and_then(|c| c.first()).map(|c| sha256_hex(c)).ok_or(WireError::Closed)?;
        if expect.is_some_and(|e| e != fp) {
            return Err(WireError::Closed);
        }
        Ok((FrameConn::new(TlsStream::Client(tls)), fp, ip))
    }

    /// Opens a channel to a paired computer, wherever it is now.
    async fn reach(&self, fp: &str, ch: &str, dir: Option<&str>) -> Result<(Arc<FrameConn>, Header)> {
        let targets = {
            let mut s = self.st();
            let near: Vec<_> = s.found.values().filter(|n| n.id.as_deref() == Some(net::short(fp))).flat_map(|n| n.hosts.iter().map(|h| (h.clone(), n.port)).collect::<Vec<_>>()).collect();
            let l = s.line(fp).ok_or(WireError::Closed)?;
            let port = l.peer.port.ok_or(WireError::Closed)?;
            let known = l.peer.hosts.iter().map(|h| (h.clone(), port));
            // Where it was last is right most of the time, and always for a file beside an open clip channel.
            if l.clip.is_some() { known.chain(near).collect::<Vec<_>>() } else { near.into_iter().chain(known).collect() }
        };
        let mut tried = HashSet::new();
        for (host, port) in targets {
            if !tried.insert((host.clone(), port)) { continue }
            let Ok((c, _, ip)) = self.connect(&host, port, Some(fp.into())).await else { continue };
            let hello = Header { dir: dir.map(Into::into), ..self.hello(ch) };
            let answer = async {
                c.send(&hello, &[]).await?;
                timeout(Duration::from_secs(10), c.next()).await.map_err(|_| WireError::Timeout)?
            }.await;
            match answer.map(|f| f.header) {
                Ok(h) if h.t == "welcome" => {
                    let moved = self.line(fp, |l| {
                        l.channels.push(c.clone());
                        let moved = l.peer.hosts.first() != Some(&ip) || l.peer.port != Some(port);
                        l.peer.hosts.retain(|h| *h != ip);
                        l.peer.hosts.insert(0, ip);
                        l.peer.hosts.truncate(4);
                        l.peer.port = Some(port);
                        moved
                    }).ok_or(WireError::Closed)?;
                    if moved {
                        self.save();
                    }
                    return Ok((c, h));
                }
                Ok(h) if h.t == "denied" => return Err(WireError::Denied),
                _ => c.close(),
            }
        }
        Err(WireError::Closed)
    }

    /// Keeps the link to a computer we connect to, until it is unpaired.
    pub(crate) fn dial(self: &Arc<Self>, fp: &str) {
        let Some((stop, nudge)) = self.line(fp, |l| (l.stop.clone(), l.nudge.clone())) else { return };
        let (me, fp) = (self.clone(), fp.to_string());
        self.rt.spawn(async move {
            let mut fails = 0;
            while !stop.is_cancelled() {
                match me.reach(&fp, "clip", None).await {
                    Ok((c, welcome)) => {
                        fails = 0;
                        me.meet(&fp, &welcome);
                        let _ = me.run_clip(&c, &fp).await;
                        me.leave(&fp, &c);
                        c.finish().await;
                        sleep(Duration::from_millis(500)).await;
                    }
                    Err(WireError::Denied) if !stop.is_cancelled() => {
                        let name = me.line(&fp, |l| l.name()).unwrap_or_default();
                        me.forget(&fp);
                        return me.change(|s| s.notice = Some(format!("{name} no longer recognises this computer. Pair again.")));
                    }
                    Err(_) => {
                        let wait = Duration::from_secs(WAITS[fails]);
                        fails = (fails + 1).min(WAITS.len() - 1);
                        tokio::select! {
                            _ = sleep(wait) => {}
                            _ = nudge.notified() => {}
                            _ = stop.cancelled() => {}
                        }
                    }
                }
            }
        });
    }

    async fn accept(self: Arc<Self>, tcp: TcpStream) {
        tune(&tcp);
        let Ok(Ok(tls)) = timeout(Duration::from_secs(10), self.tls.accept(tcp)).await else { return };
        let Some(fp) = tls.get_ref().1.peer_certificates().and_then(|c| c.first()).map(|c| sha256_hex(c)) else { return };
        let c = FrameConn::new(TlsStream::Server(tls));
        let _ = self.serve(&c, &fp).await;
        self.leave(&fp, &c);
        c.finish().await;
    }

    fn leave(&self, fp: &str, c: &Arc<FrameConn>) {
        self.line(fp, |l| l.channels.retain(|x| !Arc::ptr_eq(x, c)));
    }

    async fn serve(self: &Arc<Self>, c: &Arc<FrameConn>, fp: &str) -> Result<()> {
        let hello = timeout(Duration::from_secs(15), c.next()).await.map_err(|_| WireError::Timeout)??.header;
        if hello.t != "hello" {
            return Err(WireError::BadFrame);
        }
        if hello.ch.as_deref() == Some("pair") {
            return self.answer_pairing(c, fp, hello).await;
        }
        match self.gate.admit(fp, hello.secret.as_deref(), Instant::now()) {
            Verdict::Denied => return c.send(&Header::new("denied"), &[]).await,
            Verdict::Paired => self.remember(peer(fp, &hello)),
            Verdict::Known => self.meet(fp, &hello),
        }
        self.line(fp, |l| l.channels.push(c.clone())).ok_or(WireError::Closed)?;
        let welcome = Header { ch: None, t: "welcome".into(), ..self.hello("") };
        c.send(&welcome, &[]).await?;
        match (hello.ch.as_deref(), hello.dir.as_deref()) {
            (Some("clip"), _) => self.run_clip(c, fp).await?,
            (_, Some("down")) => {
                let free = self.line(fp, |l| !std::mem::replace(&mut l.sending, true));
                if free == Some(true) {
                    self.send_outbox(c, fp).await;
                }
            }
            _ => self.receive_files(c, fp).await,
        }
        Ok(())
    }

    /// Notes what a known device now calls itself.
    fn meet(&self, fp: &str, h: &Header) {
        let changed = self.line(fp, |l| {
            let old = l.peer.clone();
            if let Some(n) = h.name.as_deref().and_then(names::device) {
                l.peer.name = n;
            }
            if let Some(i) = &h.icon {
                l.peer.icon = i.clone();
            }
            if h.t != "me" {
                l.peer.v = h.v.unwrap_or(1);
            }
            l.peer != old
        });
        if changed == Some(true) {
            self.save();
            self.emit(Event::Changed);
        }
    }

    async fn run_clip(self: &Arc<Self>, c: &Arc<FrameConn>, fp: &str) -> Result<()> {
        transfer::sweep(&self.partials());
        let (old, v, dials) = self.line(fp, |l| {
            // A version 1 phone never says whether it is paused, so there is nothing to wait for.
            (l.heard, l.syncing, l.ack) = (l.peer.v < 2, false, None);
            (l.clip.replace(c.clone()), l.peer.v, l.peer.port.is_some())
        }).ok_or(WireError::Closed)?;
        if let Some(old) = old {
            old.close();
        }
        let alive = Arc::new(Notify::new());
        let r = tokio::select! {
            r = self.clip_loop(c, fp, v, &alive) => r,
            r = check(c, &alive), if dials => r,
        };
        let mine = self.line(fp, |l| {
            let mine = l.holds(c);
            if mine {
                (l.clip, l.ack, l.heard, l.syncing) = (None, None, false, false);
            }
            mine
        });
        if mine == Some(true) {
            self.emit(Event::Changed);
        }
        r
    }

    async fn clip_loop(self: &Arc<Self>, c: &Arc<FrameConn>, fp: &str, v: i64, alive: &Notify) -> Result<()> {
        self.tell_paused(fp, c).await;
        self.emit(Event::Changed);
        if v < 2 {
            self.sync(fp);
            self.move_files(fp);
        }
        loop {
            let f = c.next().await?;
            match f.header.t.as_str() {
                "clip" => {
                    let (Some(id), Some(kind)) = (f.header.id, f.header.kind.filter(|k| k == "text" || k == "image")) else { return Err(WireError::BadFrame) };
                    c.send(&Header::id("ack", &id), &[]).await?;
                    let name = if kind == "text" { "Text".into() } else { names::clean(f.header.name.as_deref().unwrap_or("Image")) };
                    let at = f.at - f.header.age.unwrap_or(0).clamp(0, DAY);
                    self.received(fp, id, at, Clip { kind, mime: f.header.mime.unwrap_or_default(), name, data: f.body });
                }
                "ack" => {
                    let tx = self.line(fp, |l| l.ack.take_if(|(id, _)| Some(&*id) == f.header.id.as_ref())).flatten();
                    if let Some((_, tx)) = tx {
                        let _ = tx.send(());
                    }
                }
                "pause" => {
                    let on = f.header.on.unwrap_or(false);
                    let (changed, echo) = {
                        let mut s = self.st();
                        let ours = s.paused;
                        let l = s.line(fp).ok_or(WireError::Closed)?;
                        l.heard = true;
                        (std::mem::replace(&mut l.peer.paused, on) != on, v < 2 && ours && !on)
                    };
                    if changed {
                        self.save();
                    }
                    self.emit(Event::Changed);
                    if echo {
                        self.tell_paused(fp, c).await;
                    }
                    self.sync(fp);
                    self.move_files(fp);
                }
                "me" => self.meet(fp, &f.header),
                "files" => {
                    let (me, fp) = (self.clone(), fp.to_string());
                    self.rt.spawn(async move {
                        if let Ok((c, _)) = me.reach(&fp, "file", Some("down")).await {
                            me.receive_files(&c, &fp).await;
                            me.leave(&fp, &c);
                            c.finish().await;
                        }
                    });
                }
                "ping" => c.send(&Header::new("pong"), &[]).await?,
                "pong" => alive.notify_one(),
                "unpair" => {
                    self.forget(fp);
                    return Ok(());
                }
                _ => {}
            }
        }
    }

    async fn send_outbox(self: &Arc<Self>, c: &Arc<FrameConn>, fp: &str) {
        let progress = self.progress(c, fp, true);
        let mut retry = false;
        while let Some(f) = self.line(fp, |l| l.outbox.first().cloned()).flatten() {
            let sent = transfer::send(&f, c, &*progress).await;
            let mut s = self.st();
            let Some(l) = s.line(fp) else { break };
            let queued = l.outbox.iter().any(|x| x.id == f.id);
            if matches!(sent, Err(WireError::Closed | WireError::Timeout)) {
                retry = queued;
                break;
            }
            l.outbox.retain(|x| x.id != f.id);
            l.moves.retain(|m| m.shown.id != f.id);
            let ok = sent.is_ok();
            match sent {
                Ok(()) => s.last = Some(item("file", &f.name, f.size, true)),
                Err(WireError::Cancelled) => {}
                Err(WireError::File(_)) => s.notice = Some(format!("Can't read {}.", f.name)),
                Err(_) => s.notice = Some(format!("{} changed while sending. Try again.", f.name)),
            }
            drop(s);
            self.emit(Event::Changed);
            if !ok { break }
        }
        if self.line(fp, |l| l.outbox.is_empty()) == Some(true) {
            let _ = c.send(&Header::new("bye"), &[]).await;
        }
        c.finish().await;
        self.line(fp, |l| {
            l.sending = false;
            l.moves.retain(|m| !Arc::ptr_eq(&m.conn, c));
        });
        self.emit(Event::Changed);
        if retry {
            sleep(Duration::from_secs(2)).await;
        }
        self.move_files(fp);
    }

    async fn receive_files(self: &Arc<Self>, c: &Arc<FrameConn>, fp: &str) {
        let (progress, partial, mut got) = (self.progress(c, fp, false), self.partial(fp), vec![]);
        let end = loop {
            match transfer::receive(c, &self.downloads(), &partial, &*progress).await {
                Ok(None) => break None,
                Err(e) => break Some(e),
                Ok(Some(path)) => {
                    let size = std::fs::metadata(&path).map_or(0, |m| m.len() as i64);
                    let name = path.file_name().unwrap_or_default().to_string_lossy().into_owned();
                    got.push(path.clone());
                    self.change(|s| {
                        s.last = Some(Item { path: Some(path), ..item("file", &name, size, false) });
                        if let Some(l) = s.line(fp) {
                            l.moves.retain(|m| !Arc::ptr_eq(&m.conn, c));
                        }
                    });
                }
            }
        };
        let cancelled = self.line(fp, |l| {
            l.moves.retain(|m| !Arc::ptr_eq(&m.conn, c));
            std::mem::take(&mut l.cancelled)
        }).unwrap_or_default();
        for id in &cancelled {
            let _ = std::fs::remove_file(transfer::part(&partial, id));
        }
        // Only goes if nothing in it is waiting to resume.
        let _ = std::fs::remove_dir(&partial);
        let notice = match end {
            Some(WireError::HashMismatch) => Some("A file arrived damaged and was discarded. Send it again.".into()),
            Some(WireError::File(_)) if cancelled.is_empty() => Some(format!("Can't save to {}. Check free space, or choose another folder in Settings.", self.downloads().file_name().unwrap_or_default().to_string_lossy())),
            _ => None,
        };
        if notice.is_some() {
            self.st().notice = notice;
        }
        if !got.is_empty() {
            self.emit(Event::Files(got));
        }
        self.emit(Event::Changed);
    }

    fn progress(self: &Arc<Self>, c: &Arc<FrameConn>, fp: &str, outgoing: bool) -> Box<transfer::Progress> {
        let (me, c, fp, at) = (self.clone(), c.clone(), fp.to_string(), Mutex::new(None::<Instant>));
        Box::new(move |id, name, done, total| {
            let now = Instant::now();
            {
                let mut at = at.lock().unwrap();
                if done < total && at.is_some_and(|t| now - t < Duration::from_millis(100)) { return }
                *at = Some(now);
            }
            if done >= total { return }
            let shown = me.line(&fp, |l| {
                if l.cancelled.contains(id) { return false }
                let device = l.peer.fingerprint.clone();
                match l.moves.iter_mut().find(|m| m.shown.id == id) {
                    Some(m) => {
                        let secs = (now - m.mark.0).as_secs_f64();
                        if secs > 0.5 {
                            m.shown.rate = (done - m.mark.1) as f64 / secs;
                            m.mark = (now, done);
                        }
                        m.shown.done = done;
                        m.conn = c.clone();
                    }
                    None => l.moves.push(Move {
                        shown: Moving { device, id: id.into(), name: name.into(), done, total, outgoing, rate: 0.0 },
                        conn: c.clone(),
                        mark: (now, done),
                    }),
                }
                true
            });
            if shown == Some(true) {
                me.emit(Event::Changed);
            }
        })
    }
}

fn tune(tcp: &TcpStream) {
    let _ = tcp.set_nodelay(true);
    let alive = socket2::TcpKeepalive::new().with_time(Duration::from_secs(120)).with_interval(Duration::from_secs(15));
    let _ = socket2::SockRef::from(tcp).set_tcp_keepalive(&alive);
}

/// Notices a computer that went to sleep or left, which TCP alone takes minutes to do.
async fn check(c: &FrameConn, alive: &Notify) -> Result<()> {
    loop {
        sleep(Duration::from_secs(30)).await;
        // Behind a large copy the answer has to wait its turn.
        let answered = timeout(Duration::from_secs(75), async {
            c.send(&Header::new("ping"), &[]).await?;
            alive.notified().await;
            Ok(())
        }).await;
        answered.map_err(|_| WireError::Timeout)??;
    }
}

fn end(l: Line) {
    l.stop.cancel();
    for c in l.channels.iter().chain(&l.clip) {
        c.close();
    }
}

pub(crate) fn peer(fp: &str, h: &Header) -> Peer {
    Peer {
        fingerprint: fp.into(),
        name: h.name.as_deref().and_then(names::device).unwrap_or("Phone".into()),
        icon: h.icon.clone().unwrap_or_default(),
        v: h.v.unwrap_or(1),
        ..Default::default()
    }
}

fn read<T: serde::de::DeserializeOwned>(p: &Path) -> Option<T> {
    serde_json::from_slice(&std::fs::read(p).ok()?).ok()
}

/// 1.2 had one device in `peer.json`. It is only read once, so an unpaired device can't come back from it.
fn load_peers(dir: &Path) -> std::io::Result<Vec<Peer>> {
    let (new, old) = (dir.join("peers.json"), dir.join("peer.json"));
    if !new.exists() {
        let Some(mut p) = read::<Peer>(&old).filter(|p| !p.fingerprint.is_empty()) else { return Ok(vec![]) };
        p.v = 1;
        write_private(&new, &serde_json::to_vec(&[p])?)?;
    }
    let _ = std::fs::remove_file(old);
    Ok(read(&new).unwrap_or_default())
}

fn item(kind: &str, name: &str, size: i64, outgoing: bool) -> Item {
    Item { kind: kind.into(), name: name.into(), size, outgoing, at: now_ms() as u64, path: None }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn only_computers_that_answer_are_listed() {
        let dir = std::env::temp_dir().join(format!("twining-near-{}", uuid::Uuid::new_v4()));
        let (hub, _events) = Hub::new(&dir, &dir, Me::default(), false, Handle::current()).unwrap();
        let (there, gone) = (TcpListener::bind("127.0.0.1:0").await.unwrap(), TcpListener::bind("127.0.0.1:0").await.unwrap());
        for (key, l) in [("there", &there), ("gone", &gone)] {
            let n = Nearby { key: key.into(), name: key.into(), ready: true, id: None, hosts: vec!["127.0.0.1".into()], port: l.local_addr().unwrap().port(), missed: None };
            hub.st().found.insert(key.into(), n);
        }
        drop(gone);
        let listed = || hub.snapshot().nearby.into_iter().map(|n| n.key).collect::<Vec<_>>();
        tokio::spawn(hub.clone().ask_around());
        hub.set_adding(true);
        assert!(listed().is_empty(), "listed before it answered");
        sleep(Duration::from_secs(4)).await;
        assert_eq!(listed(), ["there"]);
        drop(there);
        sleep(Duration::from_secs(12)).await;
        assert!(listed().is_empty(), "still listed after it closed");
        let _ = std::fs::remove_dir_all(&dir);
    }
}

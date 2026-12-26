use crate::conn::FrameConn;
use crate::frame::{Header, Result, WireError};
use crate::gate::{Gate, Peer, Verdict};
use crate::identity::{sha256_hex, write_private, Identity};
use crate::transfer::{self, OutFile};
use crate::{names, net};
use serde::Serialize;
use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::net::{TcpListener, TcpStream};
use tokio::runtime::Handle;
use tokio::sync::{mpsc, oneshot};
use tokio::time::{sleep, timeout};
use tokio_rustls::TlsAcceptor;

const PORT: u16 = 47811;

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
    pub id: String,
    pub name: String,
    pub done: i64,
    pub total: i64,
    pub outgoing: bool,
    pub rate: f64,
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
    Clip(Clip),
    Files(Vec<PathBuf>),
    Connected,
    Resumed,
}

#[derive(Serialize, Clone, Debug)]
pub struct Snapshot {
    pub link: Link,
    pub peer: Option<String>,
    pub paused: bool,
    pub last: Option<Item>,
    pub moving: Option<Moving>,
    pub notice: Option<String>,
    pub port: Option<u16>,
    pub busy: bool,
}

#[derive(Default)]
struct State {
    peer: Option<Peer>,
    paused: bool,
    last: Option<Item>,
    moving: Option<Moving>,
    notice: Option<String>,
    port: Option<u16>,
    clip: Option<Arc<FrameConn>>,
    channels: Vec<Arc<FrameConn>>,
    acks: HashMap<String, oneshot::Sender<bool>>,
    outbox: Vec<OutFile>,
    sending: bool,
    moving_conn: Option<Arc<FrameConn>>,
    cancelled: HashSet<String>,
    rate_mark: Option<(String, Instant, i64)>,
    mdns: Option<mdns_sd::ServiceDaemon>,
}

/// The computer's side of the link. Call from any thread; events arrive on the channel from `new`.
pub struct Hub {
    dir: PathBuf,
    downloads: Mutex<PathBuf>,
    name: String,
    fingerprint: String,
    gate: Arc<Gate>,
    tls: TlsAcceptor,
    rt: Handle,
    events: mpsc::UnboundedSender<Event>,
    state: Mutex<State>,
}

impl Hub {
    pub fn new(dir: &Path, downloads: &Path, name: &str, rt: Handle) -> std::io::Result<(Arc<Hub>, mpsc::UnboundedReceiver<Event>)> {
        let id = Identity::load_or_create(dir)?;
        let peer: Option<Peer> = std::fs::read(dir.join("peer.json")).ok().and_then(|b| serde_json::from_slice(&b).ok());
        let paused = peer.is_some() && dir.join("paused").exists();
        let gate = Arc::new(Gate::new(peer.as_ref().map(|p| p.fingerprint.clone())));
        let tls = net::tls(&id, gate.clone()).map_err(std::io::Error::other)?;
        let (events, rx) = mpsc::unbounded_channel();
        let hub = Hub {
            dir: dir.into(),
            downloads: Mutex::new(downloads.into()),
            name: name.into(),
            fingerprint: id.fingerprint,
            gate,
            tls: tls.into(),
            rt,
            events,
            state: Mutex::new(State { peer, paused, ..Default::default() }),
        };
        Ok((Arc::new(hub), rx))
    }

    fn st(&self) -> MutexGuard<'_, State> {
        self.state.lock().unwrap()
    }

    pub fn downloads(&self) -> PathBuf {
        self.downloads.lock().unwrap().clone()
    }

    pub fn set_downloads(&self, dir: &Path) {
        *self.downloads.lock().unwrap() = dir.into();
        self.emit(Event::Changed);
    }

    /// Kept on disk, so nothing is shared by surprise after a restart. The phone is told on every connection.
    fn mark_paused(&self, on: bool) {
        let mark = self.dir.join("paused");
        let _ = if on { std::fs::write(mark, "") } else { std::fs::remove_file(mark) };
    }

    fn emit(&self, e: Event) {
        let _ = self.events.send(e);
    }

    fn change(&self, f: impl FnOnce(&mut State)) {
        f(&mut self.st());
        self.emit(Event::Changed);
    }

    pub fn snapshot(&self) -> Snapshot {
        let s = self.st();
        Snapshot {
            link: if s.peer.is_none() { Link::Unpaired } else if s.clip.is_none() { Link::Searching } else { Link::Connected },
            peer: s.peer.as_ref().map(|p| p.name.clone()),
            paused: s.paused,
            last: s.last.clone(),
            moving: s.moving.clone(),
            notice: s.notice.clone(),
            port: s.port,
            busy: s.moving.is_some() || !s.outbox.is_empty(),
        }
    }

    pub fn start(self: &Arc<Self>, port: Option<u16>, advertise: bool) {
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
            let mdns = advertise.then(|| net::advertise(&me.name, port)).flatten();
            me.change(|s| (s.port, s.mdns) = (Some(port), mdns));
            loop {
                match l.accept().await {
                    Ok((tcp, _)) => drop(tokio::spawn(me.clone().accept(tcp))),
                    Err(_) => sleep(Duration::from_millis(200)).await,
                }
            }
        });
    }

    // Pairing

    pub fn open_pairing(&self) -> Option<String> {
        let port = { let s = self.st(); if s.peer.is_some() { return None } s.port? };
        Some(net::pair_link(&net::hosts(), port, &self.fingerprint, &self.gate.open_pairing(Instant::now()), &self.name))
    }

    pub fn close_pairing(&self) {
        self.gate.close_pairing();
    }

    pub fn unpair(&self) {
        let old = self.st().clip.clone();
        self.forget();
        if let Some(c) = old {
            self.rt.spawn(async move {
                let _ = timeout(Duration::from_secs(2), c.send(&Header::new("unpair"), &[])).await;
                c.finish().await;
            });
        }
    }

    fn forget(&self) {
        self.gate.forget();
        let _ = std::fs::remove_file(self.dir.join("peer.json"));
        self.mark_paused(false);
        transfer::clear(&self.partials(), |_| true);
        self.change(|s| {
            let clip = s.clip.take();
            for c in s.channels.drain(..).filter(|c| !clip.as_ref().is_some_and(|k| Arc::ptr_eq(k, c))) {
                c.close();
            }
            (s.peer, s.last, s.paused) = (None, None, false);
            s.outbox.clear();
            s.acks.clear();
        });
    }

    // Sending

    pub fn set_paused(self: &Arc<Self>, on: bool) {
        self.mark_paused(on);
        self.change(|s| s.paused = on);
        let (me, clip) = (self.clone(), self.st().clip.clone());
        self.rt.spawn(async move {
            if let Some(c) = clip {
                let _ = c.send(&Header { on: Some(on), ..Header::new("pause") }, &[]).await;
            }
            if !on {
                me.signal_files();
            }
        });
        if !on {
            self.emit(Event::Resumed);
        }
    }

    pub async fn send(&self, clip: &Clip) -> bool {
        let id = uuid::Uuid::new_v4().to_string();
        let (tx, rx) = oneshot::channel();
        let conn = {
            let mut s = self.st();
            let Some(c) = s.clip.clone().filter(|_| !s.paused) else { return false };
            s.acks.insert(id.clone(), tx);
            c
        };
        let h = Header { kind: Some(clip.kind.clone()), mime: Some(clip.mime.clone()), name: Some(clip.name.clone()), ..Header::id("clip", &id) };
        let limit = Duration::from_secs_f64(5.0 + clip.data.len() as f64 / 1e6);
        let ok = timeout(limit, async { conn.send(&h, &clip.data).await.is_ok() && rx.await == Ok(true) }).await == Ok(true);
        if ok {
            self.change(|s| {
                s.last = Some(item(&clip.kind, &clip.name, clip.data.len() as i64, true));
                s.notice = None;
            });
        } else {
            self.st().acks.remove(&id);
            conn.close();
        }
        ok
    }

    pub fn send_files(self: &Arc<Self>, paths: &[PathBuf]) {
        let files: Vec<_> = paths.iter().filter_map(|p| OutFile::new(p).ok()).collect();
        self.change(|s| {
            s.notice = (files.len() < paths.len()).then(|| "Folders can't be sent yet. Zip them first.".into());
            s.outbox.extend(files);
        });
        self.signal_files();
    }

    pub fn cancel_transfer(&self) {
        let (m, c) = {
            let mut s = self.st();
            let Some(m) = s.moving.take() else { return };
            if m.outgoing {
                s.outbox.retain(|f| f.id != m.id);
            }
            s.cancelled.insert(m.id.clone());
            (m, s.moving_conn.clone())
        };
        if !m.outgoing {
            let _ = std::fs::remove_file(transfer::part(&self.partials(), &m.id));
        }
        if let Some(c) = c {
            self.rt.spawn(async move {
                let _ = timeout(Duration::from_millis(500), c.send(&Header::id("cancel", &m.id), &[])).await;
                // Closing with unread data resets the connection, which can destroy the cancel in flight.
                sleep(Duration::from_millis(500)).await;
                c.close();
            });
        }
        self.emit(Event::Changed);
    }

    fn signal_files(&self) {
        let clip = {
            let s = self.st();
            if s.outbox.is_empty() || s.sending || s.paused { return }
            s.clip.clone()
        };
        if let Some(c) = clip {
            self.rt.spawn(async move { c.send(&Header::new("files"), &[]).await });
        }
    }

    // Connections

    fn partials(&self) -> PathBuf {
        self.dir.join("partial")
    }

    async fn accept(self: Arc<Self>, tcp: TcpStream) {
        let _ = tcp.set_nodelay(true);
        let alive = socket2::TcpKeepalive::new().with_time(Duration::from_secs(120)).with_interval(Duration::from_secs(15));
        let _ = socket2::SockRef::from(&tcp).set_tcp_keepalive(&alive);
        let Ok(Ok(tls)) = timeout(Duration::from_secs(10), self.tls.accept(tcp)).await else { return };
        let Some(fp) = tls.get_ref().1.peer_certificates().and_then(|c| c.first()).map(|c| sha256_hex(c)) else { return };
        let c = FrameConn::new(tls);
        let _ = self.serve(&c, &fp).await;
        self.st().channels.retain(|x| !Arc::ptr_eq(x, &c));
        c.finish().await;
    }

    async fn serve(self: &Arc<Self>, c: &Arc<FrameConn>, fp: &str) -> Result<()> {
        let hello = timeout(Duration::from_secs(15), c.next()).await.map_err(|_| WireError::Timeout)??.header;
        if hello.t != "hello" {
            return Err(WireError::BadFrame);
        }
        let verdict = self.gate.admit(fp, hello.secret.as_deref(), Instant::now());
        if verdict == Verdict::Denied {
            return c.send(&Header::new("denied"), &[]).await;
        }
        let known = self.st().peer.as_ref().map(|p| p.name.clone());
        if verdict == Verdict::Paired || known != hello.name {
            self.remember(Peer { fingerprint: fp.into(), name: hello.name.unwrap_or_else(|| "Phone".into()) });
        }
        self.st().channels.push(c.clone());
        c.send(&Header { name: Some(self.name.clone()), ..Header::new("welcome") }, &[]).await?;
        match (hello.ch.as_deref(), hello.dir.as_deref()) {
            (Some("clip"), _) => self.run_clip(c).await?,
            (_, Some("down")) => self.send_outbox(c).await,
            _ => self.receive_files(c).await,
        }
        Ok(())
    }

    fn remember(&self, p: Peer) {
        if let Ok(b) = serde_json::to_vec(&p) {
            let _ = write_private(&self.dir.join("peer.json"), &b);
        }
        self.change(|s| s.peer = Some(p));
    }

    async fn run_clip(self: &Arc<Self>, c: &Arc<FrameConn>) -> Result<()> {
        transfer::sweep(&self.partials());
        let (old, paused) = { let mut s = self.st(); (s.clip.replace(c.clone()), s.paused) };
        if let Some(old) = old {
            old.close();
        }
        let r = self.clip_loop(c, paused).await;
        let mine = {
            let mut s = self.st();
            let mine = s.clip.as_ref().is_some_and(|k| Arc::ptr_eq(k, c));
            if mine {
                s.clip = None;
                s.acks.clear();
            }
            mine
        };
        if mine {
            self.emit(Event::Changed);
        }
        r
    }

    async fn clip_loop(self: &Arc<Self>, c: &Arc<FrameConn>, paused: bool) -> Result<()> {
        c.send(&Header { on: Some(paused), ..Header::new("pause") }, &[]).await?;
        self.emit(Event::Changed);
        self.emit(Event::Connected);
        self.signal_files();
        loop {
            let f = c.next().await?;
            match f.header.t.as_str() {
                "clip" => {
                    let (Some(id), Some(kind)) = (f.header.id, f.header.kind.filter(|k| k == "text" || k == "image")) else { return Err(WireError::BadFrame) };
                    let name = if kind == "text" { "Text".into() } else { names::clean(f.header.name.as_deref().unwrap_or("Image")) };
                    let size = f.body.len() as i64;
                    self.emit(Event::Clip(Clip { kind: kind.clone(), mime: f.header.mime.unwrap_or_default(), name: name.clone(), data: f.body }));
                    self.change(|s| s.last = Some(item(&kind, &name, size, false)));
                    c.send(&Header::id("ack", &id), &[]).await?;
                }
                "ack" => {
                    let tx = f.header.id.and_then(|id| self.st().acks.remove(&id));
                    if let Some(tx) = tx {
                        let _ = tx.send(true);
                    }
                }
                "pause" => {
                    let on = f.header.on.unwrap_or(false);
                    self.mark_paused(on);
                    self.change(|s| s.paused = on);
                    if !on {
                        self.emit(Event::Resumed);
                        self.signal_files();
                    }
                }
                "ping" => c.send(&Header::new("pong"), &[]).await?,
                "unpair" => {
                    self.forget();
                    return Ok(());
                }
                _ => {}
            }
        }
    }

    async fn send_outbox(self: &Arc<Self>, c: &Arc<FrameConn>) {
        {
            let mut s = self.st();
            if s.sending { return }
            (s.sending, s.moving_conn) = (true, Some(c.clone()));
        }
        let progress = self.progress(true);
        let mut retry = false;
        loop {
            let Some(f) = self.st().outbox.first().cloned() else { break };
            let sent = transfer::send(&f, c, &*progress).await;
            let mut s = self.st();
            let queued = s.outbox.iter().any(|x| x.id == f.id);
            if matches!(sent, Err(WireError::Closed | WireError::Timeout)) {
                retry = queued;
                break;
            }
            s.outbox.retain(|x| x.id != f.id);
            s.moving = None;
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
        if self.st().outbox.is_empty() {
            let _ = c.send(&Header::new("bye"), &[]).await;
        }
        c.finish().await;
        self.change(|s| (s.sending, s.moving_conn, s.moving) = (false, None, None));
        if retry {
            sleep(Duration::from_secs(2)).await;
        }
        self.signal_files();
    }

    async fn receive_files(self: &Arc<Self>, c: &Arc<FrameConn>) {
        self.st().moving_conn = Some(c.clone());
        let (progress, mut got) = (self.progress(false), vec![]);
        let end = loop {
            match transfer::receive(c, &self.downloads(), &self.partials(), &*progress).await {
                Ok(None) => break None,
                Err(e) => break Some(e),
                Ok(Some(path)) => {
                    let size = std::fs::metadata(&path).map_or(0, |m| m.len() as i64);
                    let name = path.file_name().unwrap_or_default().to_string_lossy().into_owned();
                    got.push(path.clone());
                    self.change(|s| (s.last, s.moving) = (Some(Item { path: Some(path), ..item("file", &name, size, false) }), None));
                }
            }
        };
        let cancelled: Vec<_> = {
            let mut s = self.st();
            match end {
                Some(WireError::HashMismatch) => s.notice = Some("A file arrived damaged and was discarded. Send it again.".into()),
                Some(WireError::File(_)) if s.cancelled.is_empty() => s.notice = Some(format!("Can't save to {}. Check free space, or choose another folder in Settings.", self.downloads().file_name().unwrap_or_default().to_string_lossy())),
                _ => {}
            }
            if s.moving_conn.as_ref().is_some_and(|k| Arc::ptr_eq(k, c)) {
                (s.moving_conn, s.moving) = (None, None);
            }
            s.cancelled.drain().collect()
        };
        for id in cancelled {
            let _ = std::fs::remove_file(transfer::part(&self.partials(), &id));
        }
        if !got.is_empty() {
            self.emit(Event::Files(got));
        }
        self.emit(Event::Changed);
    }

    fn progress(self: &Arc<Self>, outgoing: bool) -> Box<transfer::Progress> {
        let (me, at) = (self.clone(), Mutex::new(None::<Instant>));
        Box::new(move |id, name, done, total| {
            let now = Instant::now();
            {
                let mut at = at.lock().unwrap();
                if done < total && at.is_some_and(|t| now - t < Duration::from_millis(100)) { return }
                *at = Some(now);
            }
            let mut s = me.st();
            if s.moving_conn.is_none() || s.cancelled.contains(id) || done >= total { return }
            let mut rate = s.moving.as_ref().filter(|m| m.id == id).map_or(0.0, |m| m.rate);
            match &s.rate_mark {
                Some((i, t, d)) if i == id => {
                    let secs = (now - *t).as_secs_f64();
                    if secs > 0.5 {
                        rate = (done - d) as f64 / secs;
                        s.rate_mark = Some((id.into(), now, done));
                    }
                }
                _ => s.rate_mark = Some((id.into(), now, done)),
            }
            s.moving = Some(Moving { id: id.into(), name: name.into(), done, total, outgoing, rate });
            drop(s);
            me.emit(Event::Changed);
        })
    }
}

fn item(kind: &str, name: &str, size: i64, outgoing: bool) -> Item {
    let at = SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_millis() as u64);
    Item { kind: kind.into(), name: name.into(), size, outgoing, at, path: None }
}

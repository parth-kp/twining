//! Several whole computers in one process, talking over real connections.
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio::runtime::Handle;
use tokio::time::sleep;
use twining_core::{sha256_hex, Clip, Event, Hub, Link, Me, Pairing};

struct Pc {
    hub: Arc<Hub>,
    dir: PathBuf,
    texts: Arc<Mutex<Vec<String>>>,
    files: Arc<Mutex<Vec<PathBuf>>>,
}

impl Drop for Pc {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.dir);
    }
}

fn open(dir: &Path, name: &str) -> Pc {
    let me = Me { name: name.into(), icon: "desktop".into() };
    let (hub, mut events) = Hub::new(dir, &dir.join("down"), me, false, Handle::current()).unwrap();
    let (texts, files) = (Arc::new(Mutex::new(vec![])), Arc::new(Mutex::new(vec![])));
    let (t, f) = (texts.clone(), files.clone());
    tokio::spawn(async move {
        while let Some(e) = events.recv().await {
            match e {
                Event::Clip(c) => t.lock().unwrap().push(String::from_utf8_lossy(&c.data).into_owned()),
                Event::Files(got) => f.lock().unwrap().extend(got),
                _ => {}
            }
        }
    });
    hub.start(Some(0));
    Pc { hub, dir: dir.into(), texts, files }
}

fn pc(name: &str) -> Pc {
    open(&std::env::temp_dir().join(format!("twining-{name}-{}", uuid::Uuid::new_v4())), name)
}

impl Pc {
    fn text(&self, s: &str) {
        self.hub.copied(Clip { kind: "text".into(), mime: "text/plain".into(), name: "Text".into(), data: s.into() }, now());
    }
    fn got(&self) -> Vec<String> {
        self.texts.lock().unwrap().clone()
    }
    fn id(&self, name: &str) -> String {
        self.hub.snapshot().devices.into_iter().find(|d| d.name == name).unwrap_or_else(|| panic!("no {name}")).id
    }
    fn sees(&self, name: &str) -> bool {
        self.hub.snapshot().devices.iter().any(|d| d.name == name && d.link == Link::Connected)
    }
    fn digits(&self) -> Option<String> {
        match self.hub.snapshot().pairing { Pairing::Compare { digits, .. } => Some(digits), _ => None }
    }
    async fn address(&self) -> String {
        until("a port", || self.hub.snapshot().port.is_some()).await;
        format!("127.0.0.1:{}", self.hub.snapshot().port.unwrap())
    }
}

fn now() -> i64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_millis() as i64
}

async fn until(what: &str, f: impl Fn() -> bool) {
    let end = Instant::now() + Duration::from_secs(15);
    while !f() {
        assert!(Instant::now() < end, "timed out: {what}");
        sleep(Duration::from_millis(10)).await;
    }
}

async fn pair(dialer: &Pc, listener: &Pc) {
    listener.address().await;
    listener.hub.open_pairing().unwrap();
    dialer.hub.pair_address(&listener.address().await);
    until("digits", || dialer.digits().is_some() && listener.digits().is_some()).await;
    assert_eq!(dialer.digits(), listener.digits());
    dialer.hub.agree();
    sleep(Duration::from_millis(100)).await;
    listener.hub.agree();
    let (d, l) = (dialer.hub.snapshot().me.name, listener.hub.snapshot().me.name);
    until("connected", || dialer.sees(&l) && listener.sees(&d)).await;
    listener.hub.close_pairing();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn a_copy_reaches_everyone_once() {
    let (a, b, c) = (pc("A"), pc("B"), pc("C"));
    pair(&a, &b).await;
    pair(&b, &c).await;
    a.text("down the chain");
    until("the end of the chain", || c.got() == ["down the chain"]).await;
    c.text("and back");
    until("the start of the chain", || a.got() == ["and back"]).await;
    pair(&c, &a).await;
    let all = [&a, &b, &c];
    for i in 0..10 {
        let t = format!("round {i}");
        all[i % 3].text(&t);
        until("the other two", || (1..3).all(|n| all[(i + n) % 3].got().contains(&t))).await;
    }
    sleep(Duration::from_millis(700)).await;
    for (i, x) in [&a, &b, &c].into_iter().enumerate() {
        let want: Vec<_> = (0..10).filter(|n| n % 3 != i).map(|n| format!("round {n}")).collect();
        let got: Vec<_> = x.got().into_iter().filter(|t| t.starts_with("round")).collect();
        assert_eq!(got, want);
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn catches_up_with_the_newest_only() {
    let (a, b) = (pc("A"), pc("B"));
    pair(&a, &b).await;
    b.text("before");
    until("before", || a.got() == ["before"]).await;
    a.hub.touch();
    a.text("one");
    until("one", || b.got() == ["one"]).await;
    a.hub.set_paused(true);
    until("b sees the pause", || b.hub.snapshot().devices[0].paused).await;
    a.text("a secret, while paused");
    b.text("while a is paused");
    sleep(Duration::from_millis(300)).await;
    a.hub.set_paused(false);
    until("b hears a again", || !b.hub.snapshot().devices[0].paused).await;
    until("a catches up", || a.got() == ["before", "while a is paused"]).await;
    sleep(Duration::from_millis(300)).await;
    assert_eq!(b.got(), ["one"], "nothing copied during a pause leaves");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn an_older_copy_never_replaces_a_newer_change() {
    let (a, b) = (pc("A"), pc("B"));
    a.address().await;
    pair(&a, &b).await;
    a.hub.unpair(&a.id("B"));
    until("both unpaired", || b.hub.snapshot().devices.is_empty()).await;
    let c = pc("C");
    pair(&a, &c).await;
    a.text("old");
    until("old", || c.got() == ["old"]).await;
    sleep(Duration::from_millis(1200)).await;
    b.hub.touch();
    pair(&a, &b).await;
    sleep(Duration::from_millis(400)).await;
    assert!(b.got().is_empty(), "b's own later change wins: {:?}", b.got());
    let d = pc("D");
    pair(&d, &a).await;
    until("a new device catches up", || d.got() == ["old"]).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn files_go_only_where_sent() {
    let (a, b, c, d) = (pc("A"), pc("B"), pc("C"), pc("D"));
    pair(&a, &b).await;
    pair(&c, &a).await;
    pair(&d, &a).await;
    let data: Vec<u8> = (0..12_000_000u32).map(|i| (i.wrapping_mul(2_654_435_761) >> 13) as u8).collect();
    let path = a.dir.join("big.bin");
    std::fs::write(&path, &data).unwrap();
    a.hub.send_files(&[path], &[a.id("B"), a.id("C")]);
    until("both files", || b.files.lock().unwrap().len() == 1 && c.files.lock().unwrap().len() == 1).await;
    for x in [&b, &c] {
        assert_eq!(sha256_hex(&std::fs::read(x.dir.join("down/big.bin")).unwrap()), sha256_hex(&data));
    }
    assert!(d.files.lock().unwrap().is_empty());
    until("idle", || !a.hub.snapshot().busy).await;
    let back = b.dir.join("back.txt");
    std::fs::write(&back, "hi").unwrap();
    b.hub.send_files(&[back], &[b.id("A")]);
    until("a file back", || a.files.lock().unwrap().len() == 1).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn unpairing_one_leaves_the_others() {
    let (a, b, c) = (pc("A"), pc("B"), pc("C"));
    pair(&a, &b).await;
    pair(&c, &a).await;
    a.hub.unpair(&a.id("B"));
    until("b knows", || b.hub.snapshot().link == Link::Unpaired).await;
    a.text("still here");
    until("c", || c.got() == ["still here"]).await;
    assert!(b.got().is_empty());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn names_travel_and_labels_stay() {
    let (a, b) = (pc("A"), pc("B"));
    pair(&a, &b).await;
    a.hub.set_me("Studio", "music");
    until("renamed", || b.hub.snapshot().devices[0].name == "Studio" && b.hub.snapshot().devices[0].icon == "music").await;
    let id = b.id("Studio");
    b.hub.set_label(&id, "Mine", "star");
    a.hub.set_me("Attic", "home");
    sleep(Duration::from_millis(300)).await;
    assert_eq!((b.hub.snapshot().devices[0].name.as_str(), b.hub.snapshot().devices[0].icon.as_str()), ("Mine", "star"));
    b.hub.set_label(&id, "", "home");
    assert_eq!((b.hub.snapshot().devices[0].name.as_str(), b.hub.snapshot().devices[0].icon.as_str()), ("Attic", "home"));
    let again = open(&a.dir, "ignored");
    assert_eq!(again.hub.snapshot().me, Me { name: "Attic".into(), icon: "home".into() });
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn saying_no_pairs_nothing() {
    let (a, b) = (pc("A"), pc("B"));
    let to = b.address().await;
    a.hub.pair_address(&to);
    until("closed screen", || matches!(a.hub.snapshot().pairing, Pairing::Failed { .. })).await;
    for no in [&a, &b] {
        b.hub.open_pairing().unwrap();
        let other = if Arc::ptr_eq(&no.hub, &a.hub) { &b } else { &a };
        a.hub.pair_address(&to);
        until("digits", || a.digits().is_some() && b.digits().is_some()).await;
        other.hub.agree();
        no.hub.stop_pairing();
        until("the other hears no", || matches!(other.hub.snapshot().pairing, Pairing::Failed { .. })).await;
        other.hub.stop_pairing();
    }
    assert!(a.hub.snapshot().devices.is_empty() && b.hub.snapshot().devices.is_empty());
    a.hub.open_pairing().unwrap();
    a.hub.pair_address(&a.address().await);
    until("itself", || matches!(a.hub.snapshot().pairing, Pairing::Failed { why } if why.contains("this computer"))).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn a_closed_computer_turns_strangers_away_quickly() {
    let (a, b) = (pc("A"), pc("B"));
    pair(&a, &b).await;
    let to = a.address().await;
    let mut slow = vec![];
    for _ in 0..4 {
        let strangers: Vec<_> = (0..12).map(|_| pc("C")).collect();
        let start = Instant::now();
        strangers.iter().for_each(|c| c.hub.pair_address(&to));
        for c in &strangers {
            until("a refusal", || matches!(c.hub.snapshot().pairing, Pairing::Failed { .. })).await;
            slow.push(start.elapsed().as_millis());
        }
    }
    slow.sort();
    println!("refusals took {slow:?} ms");
    assert!(*slow.last().unwrap() < 5000, "{slow:?}");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn picking_each_other_still_pairs() {
    for _ in 0..5 {
        let (a, b) = (pc("A"), pc("B"));
        let (to_a, to_b) = (a.address().await, b.address().await);
        a.hub.open_pairing().unwrap();
        b.hub.open_pairing().unwrap();
        a.hub.pair_address(&to_b);
        b.hub.pair_address(&to_a);
        until("digits", || a.digits().is_some() && a.digits() == b.digits()).await;
        a.hub.agree();
        b.hub.agree();
        until("connected", || a.sees("B") && b.sees("A")).await;
        assert_ne!(a.hub.snapshot().devices[0].dials, b.hub.snapshot().devices[0].dials);
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn a_1_2_pairing_is_imported_once() {
    let a = pc("A");
    let dir = a.dir.join("old");
    std::fs::create_dir_all(&dir).unwrap();
    let fp = "ab".repeat(32);
    std::fs::write(dir.join("peer.json"), format!(r#"{{"fingerprint":"{fp}","name":"Pixel 8"}}"#)).unwrap();
    let b = open(&dir, "B");
    let d = b.hub.snapshot().devices;
    assert_eq!((d.len(), d[0].name.as_str(), d[0].icon.as_str(), d[0].dials), (1, "Pixel 8", "phone", false));
    assert!(!dir.join("peer.json").exists());
    b.hub.unpair(&fp);
    std::fs::write(dir.join("peer.json"), format!(r#"{{"fingerprint":"{fp}","name":"Pixel 8"}}"#)).unwrap();
    assert!(open(&dir, "B").hub.snapshot().devices.is_empty(), "an unpaired phone stays unpaired");
}

//! Pairing two computers: each shows six digits, and people compare them.
use crate::conn::FrameConn;
use crate::frame::{Header, Result, WireError};
use crate::gate::Peer;
use crate::hub::{peer, Hub, PORT};
use crate::identity::{hex, sha256_hex};
use serde::Serialize;
use sha2::{Digest, Sha256};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::sync::Notify;
use tokio::time::{sleep, timeout};
use tokio_util::sync::CancellationToken;

const PATIENCE: Duration = Duration::from_secs(120);
const NOT_OPEN: &str = "Open “Add a device” in Twining on the other computer, then try again.";
const REFUSED: &str = "The other computer said no, or closed Twining. Nothing was paired.";

#[derive(Serialize, Clone, Debug, Default, PartialEq)]
#[serde(tag = "state", rename_all = "lowercase")]
pub enum Pairing {
    #[default]
    Idle,
    Connecting,
    Compare { digits: String, name: String },
    Waiting { name: String },
    Failed { why: String },
}

#[derive(Clone)]
pub(crate) struct Attempt {
    n: u64,
    /// The computer we picked, once its certificate is known. None when it picked us.
    target: Option<String>,
    picked: bool,
    agreed: Arc<Notify>,
    stop: CancellationToken,
}

impl Attempt {
    fn new(picked: bool) -> Self {
        Attempt { n: rand::random(), target: None, picked, agreed: Default::default(), stop: Default::default() }
    }
}

pub fn digits(listener: &[u8], dialer: &[u8], a: &[u8], b: &[u8]) -> String {
    let d = Sha256::new().chain_update("twining-pair").chain_update(listener).chain_update(dialer).chain_update(a).chain_update(b).finalize();
    format!("{:06}", u64::from_be_bytes(d[..8].try_into().unwrap()) % 1_000_000)
}

fn unhex(s: &str) -> Option<[u8; 32]> {
    let b: Vec<u8> = (0..s.len()).step_by(2).map(|i| s.get(i..i + 2).and_then(|x| u8::from_str_radix(x, 16).ok())).collect::<Option<_>>()?;
    b.try_into().ok()
}

fn nonce(h: &Header) -> Result<[u8; 32]> {
    h.nonce.as_deref().filter(|_| h.t == "nonce").and_then(unhex).ok_or(WireError::BadFrame)
}

fn raw(fp: &str) -> Result<[u8; 32]> {
    unhex(fp).ok_or(WireError::BadFrame)
}

async fn soon(c: &FrameConn) -> Result<Header> {
    Ok(timeout(Duration::from_secs(10), c.next()).await.map_err(|_| WireError::Timeout)??.header)
}

impl Hub {
    /// Pairs with a computer from the nearby list.
    pub fn pair_nearby(self: &Arc<Self>, key: &str) {
        if let Some((hosts, port)) = self.near(key) {
            self.pair_with(hosts, port);
        }
    }

    pub fn pair_address(self: &Arc<Self>, address: &str) {
        let (host, port) = match address.trim().rsplit_once(':') {
            Some((h, p)) => (h, p.parse().ok()),
            None => (address.trim(), Some(PORT)),
        };
        match port.filter(|_| !host.is_empty()) {
            Some(port) => self.pair_with(vec![host.into()], port),
            None => self.change(|s| s.pairing = Pairing::Failed { why: "That isn't an address. It looks like 192.168.1.20.".into() }),
        }
    }

    fn pair_with(self: &Arc<Self>, hosts: Vec<String>, port: u16) {
        let mine = Attempt::new(true);
        self.change(|s| {
            if let Some(old) = s.attempt.replace(mine.clone()) {
                old.stop.cancel();
            }
            s.pairing = Pairing::Connecting;
        });
        let me = self.clone();
        self.rt.spawn(async move {
            let r = tokio::select! {
                r = me.pick(&mine, &hosts, port) => r,
                _ = mine.stop.cancelled() => return,
                _ = sleep(PATIENCE) => Err(REFUSED),
            };
            // Both of us may have picked each other. The other one then connects to us in a moment.
            if r == Err(NOT_OPEN) {
                sleep(Duration::from_secs(2)).await;
            }
            me.finish(&mine, r.err());
        });
    }

    fn finish(&self, mine: &Attempt, why: Option<&str>) {
        self.change(|s| {
            if s.attempt.as_ref().is_some_and(|a| a.n == mine.n) {
                s.attempt = None;
                self.gate.close_pairing();
                s.pairing = why.map_or(Pairing::Idle, |w| Pairing::Failed { why: w.into() });
            }
        });
    }

    fn show(&self, mine: &Attempt, p: Pairing) {
        self.change(|s| {
            if s.attempt.as_ref().is_some_and(|a| a.n == mine.n) {
                s.pairing = p;
            }
        });
    }

    /// "They match".
    pub fn agree(&self) {
        self.change(|s| {
            if let (Pairing::Compare { name, .. }, Some(a)) = (&s.pairing, &s.attempt) {
                a.agreed.notify_one();
                s.pairing = Pairing::Waiting { name: name.clone() };
            }
        });
    }

    pub fn stop_pairing(&self) {
        self.change(|s| {
            if let Some(a) = s.attempt.take() {
                a.stop.cancel();
            }
            s.pairing = Pairing::Idle;
        });
    }

    async fn pick(self: &Arc<Self>, mine: &Attempt, hosts: &[String], port: u16) -> std::result::Result<(), &'static str> {
        const GONE: &str = "Can't reach that computer. Check both are on the same Wi-Fi.";
        let mut found = None;
        for h in hosts {
            found = self.connect(h, port, None).await.ok();
            if found.is_some() { break }
        }
        let (c, fp, ip) = found.ok_or(GONE)?;
        let _close = Closing(c.clone());
        if fp == self.id.fingerprint {
            return Err("That's this computer. Type the address the other one shows.");
        }
        if let Some(a) = self.st().attempt.as_mut().filter(|a| a.n == mine.n) {
            a.target = Some(fp.clone());
        }
        // A computer without its pairing screen open hangs up on an unknown certificate.
        c.send(&self.hello("pair"), &[]).await.map_err(|_| NOT_OPEN)?;
        let commit = soon(&c).await.ok().filter(|h| h.t == "commit").ok_or(NOT_OPEN)?;
        let mut p = Peer { v: 2, hosts: vec![ip], port: Some(port), ..peer(&fp, &commit) };
        if commit.name.is_none() {
            p.name = "Computer".into();
        }
        let a: [u8; 32] = rand::random();
        let compare = async {
            c.send(&Header { nonce: Some(hex(&a)), ..Header::new("nonce") }, &[]).await?;
            let b = nonce(&soon(&c).await?)?;
            if commit.sha256 != Some(sha256_hex(&b)) {
                return Err(WireError::BadFrame);
            }
            Ok(digits(&raw(&fp)?, &raw(&self.id.fingerprint)?, &a, &b))
        }.await;
        self.show(mine, Pairing::Compare { digits: compare.map_err(|_| REFUSED)?, name: p.name.clone() });
        let mut answer = Box::pin(c.next());
        tokio::select! {
            _ = mine.agreed.notified() => {}
            _ = &mut answer => return Err(REFUSED),
        }
        c.send(&Header::new("match"), &[]).await.map_err(|_| REFUSED)?;
        match answer.await {
            Ok(f) if f.header.t == "paired" => {
                self.remember(p);
                self.dial(&fp);
                Ok(())
            }
            _ => Err(REFUSED),
        }
    }

    /// Another computer picked this one.
    pub(crate) async fn answer_pairing(self: &Arc<Self>, c: &Arc<FrameConn>, fp: &str, hello: Header) -> Result<()> {
        let mine = Attempt::new(false);
        // We may be picking this same computer right now, and only its certificate will tell.
        for _ in 0..50 {
            if !self.st().attempt.as_ref().is_some_and(|a| a.picked && a.target.is_none()) { break }
            sleep(Duration::from_millis(20)).await;
        }
        let accepted = self.gate.is_open(Instant::now()) && {
            let mut s = self.st();
            let yields = |a: &Attempt| a.picked && a.target.as_deref() == Some(fp) && self.id.fingerprint.as_str() > fp;
            let ok = s.attempt.as_ref().is_none_or(yields);
            if ok {
                if let Some(old) = s.attempt.replace(mine.clone()) {
                    old.stop.cancel();
                }
                s.pairing = Pairing::Connecting;
            }
            ok
        };
        if !accepted {
            return c.send(&Header::new("denied"), &[]).await;
        }
        let r = tokio::select! {
            r = self.compare(&mine, c, fp, &hello) => r,
            _ = mine.stop.cancelled() => return Ok(()),
            _ = sleep(PATIENCE) => Err(WireError::Timeout),
        };
        self.finish(&mine, r.is_err().then_some(REFUSED));
        r
    }

    async fn compare(self: &Arc<Self>, mine: &Attempt, c: &Arc<FrameConn>, fp: &str, hello: &Header) -> Result<()> {
        let b: [u8; 32] = rand::random();
        c.send(&Header { t: "commit".into(), v: None, ch: None, sha256: Some(sha256_hex(&b)), ..self.hello("") }, &[]).await?;
        let a = nonce(&soon(c).await?)?;
        c.send(&Header { nonce: Some(hex(&b)), ..Header::new("nonce") }, &[]).await?;
        let p = Peer { v: 2, ..peer(fp, hello) };
        self.show(mine, Pairing::Compare { digits: digits(&raw(&self.id.fingerprint)?, &raw(fp)?, &a, &b), name: p.name.clone() });
        let theirs = async {
            match c.next().await?.header.t.as_str() {
                "match" => Ok(()),
                _ => Err(WireError::BadFrame),
            }
        };
        tokio::try_join!(theirs, async {
            mine.agreed.notified().await;
            Ok(())
        })?;
        self.remember(p);
        c.send(&Header::new("paired"), &[]).await?;
        // The other side hangs up once it has read that.
        let _ = timeout(Duration::from_secs(2), c.next()).await;
        Ok(())
    }
}

struct Closing(Arc<FrameConn>);

impl Drop for Closing {
    fn drop(&mut self) {
        self.0.close();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn vector() {
        assert_eq!(digits(&[0x11; 32], &[0x22; 32], &[0x33; 32], &[0x44; 32]), "650758");
        assert_eq!(unhex(&hex(&[7; 32])), Some([7; 32]));
        assert!(unhex("0g").is_none() && unhex("é").is_none() && unhex(&"00".repeat(31)).is_none());
    }
}

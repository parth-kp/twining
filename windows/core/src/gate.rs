use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::sync::Mutex;
use std::time::{Duration, Instant};

pub const LIFETIME: Duration = Duration::from_secs(120);

#[derive(Serialize, Deserialize, Clone, Debug, Default, PartialEq)]
#[serde(default)]
pub struct Peer {
    pub fingerprint: String,
    pub name: String,
    pub icon: String,
    pub v: i64,
    /// What this computer calls it, if not what it calls itself.
    pub label: Option<String>,
    pub own_icon: Option<String>,
    /// Only a version 1 phone needs this kept: it forgets that it was paused.
    pub paused: bool,
    pub hosts: Vec<String>,
    /// Set when we are the one who connects.
    pub port: Option<u16>,
}

#[derive(Debug, PartialEq)]
pub enum Verdict {
    Known,
    Paired,
    Denied,
}

/// Decides who may connect.
#[derive(Debug)]
pub struct Gate(Mutex<Inner>);

#[derive(Debug)]
struct Inner {
    pinned: HashSet<String>,
    secret: Option<(String, Instant)>,
}

impl Gate {
    pub fn new(pinned: impl IntoIterator<Item = String>) -> Self {
        Gate(Mutex::new(Inner { pinned: pinned.into_iter().collect(), secret: None }))
    }

    pub fn open_pairing(&self, now: Instant) -> String {
        let secret = URL_SAFE_NO_PAD.encode(rand::random::<[u8; 16]>());
        self.0.lock().unwrap().secret = Some((secret.clone(), now + LIFETIME));
        secret
    }

    pub fn close_pairing(&self) {
        self.0.lock().unwrap().secret = None;
    }

    pub fn is_open(&self, now: Instant) -> bool {
        self.0.lock().unwrap().secret.as_ref().is_some_and(|(_, end)| now < *end)
    }

    pub fn pin(&self, fingerprint: &str) {
        self.0.lock().unwrap().pinned.insert(fingerprint.into());
    }

    pub fn forget(&self, fingerprint: &str) {
        self.0.lock().unwrap().pinned.remove(fingerprint);
    }

    /// During the TLS handshake, before the peer has shown a secret.
    pub fn may_handshake(&self, fingerprint: &str, now: Instant) -> bool {
        let g = self.0.lock().unwrap();
        g.pinned.contains(fingerprint) || g.secret.as_ref().is_some_and(|(_, end)| now < *end)
    }

    pub fn admit(&self, fingerprint: &str, offered: Option<&str>, now: Instant) -> Verdict {
        let mut g = self.0.lock().unwrap();
        let good = matches!((&g.secret, offered), (Some((s, end)), Some(o)) if now < *end && same(s.as_bytes(), o.as_bytes()));
        if good {
            g.secret = None;
            g.pinned.insert(fingerprint.into());
            return Verdict::Paired;
        }
        if g.pinned.contains(fingerprint) { Verdict::Known } else { Verdict::Denied }
    }
}

fn same(a: &[u8], b: &[u8]) -> bool {
    a.len() == b.len() && a.iter().zip(b).fold(0, |d, (x, y)| d | (x ^ y)) == 0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn code_works_once_and_expires() {
        let (g, now) = (Gate::new([]), Instant::now());
        assert!(!g.may_handshake("a", now));
        let s = g.open_pairing(now);
        assert!(g.may_handshake("a", now));
        assert_eq!(g.admit("a", Some("wrong"), now), Verdict::Denied);
        assert_eq!(g.admit("a", None, now), Verdict::Denied);
        assert_eq!(g.admit("a", Some(&s), now + LIFETIME), Verdict::Denied);
        assert_eq!(g.admit("a", Some(&s), now), Verdict::Paired);
        assert_eq!(g.admit("b", Some(&s), now), Verdict::Denied);
        assert_eq!(g.admit("a", None, now), Verdict::Known);
        assert!(!g.may_handshake("b", now));
        let s = g.open_pairing(now);
        assert_eq!(g.admit("c", Some(&s), now), Verdict::Paired);
        g.forget("a");
        assert!(!g.may_handshake("a", now) && g.may_handshake("c", now));
    }

    #[test]
    fn closing_the_panel_ends_pairing() {
        let (g, now) = (Gate::new([]), Instant::now());
        let s = g.open_pairing(now);
        g.close_pairing();
        assert!(!g.may_handshake("a", now));
        assert_eq!(g.admit("a", Some(&s), now), Verdict::Denied);
    }
}

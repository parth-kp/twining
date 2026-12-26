use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use serde::{Deserialize, Serialize};
use std::sync::Mutex;
use std::time::{Duration, Instant};

pub const LIFETIME: Duration = Duration::from_secs(120);

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq)]
pub struct Peer {
    pub fingerprint: String,
    pub name: String,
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
    pinned: Option<String>,
    secret: Option<(String, Instant)>,
}

impl Gate {
    pub fn new(pinned: Option<String>) -> Self {
        Gate(Mutex::new(Inner { pinned, secret: None }))
    }

    pub fn open_pairing(&self, now: Instant) -> String {
        let secret = URL_SAFE_NO_PAD.encode(rand::random::<[u8; 16]>());
        self.0.lock().unwrap().secret = Some((secret.clone(), now + LIFETIME));
        secret
    }

    pub fn close_pairing(&self) {
        self.0.lock().unwrap().secret = None;
    }

    pub fn forget(&self) {
        *self.0.lock().unwrap() = Inner { pinned: None, secret: None };
    }

    /// During the TLS handshake, before the peer has shown a secret.
    pub fn may_handshake(&self, fingerprint: &str, now: Instant) -> bool {
        let g = self.0.lock().unwrap();
        g.pinned.as_deref() == Some(fingerprint) || g.secret.as_ref().is_some_and(|(_, end)| now < *end)
    }

    pub fn admit(&self, fingerprint: &str, offered: Option<&str>, now: Instant) -> Verdict {
        let mut g = self.0.lock().unwrap();
        if g.pinned.as_deref() == Some(fingerprint) {
            return Verdict::Known;
        }
        let good = matches!((&g.secret, offered), (Some((s, end)), Some(o)) if now < *end && same(s.as_bytes(), o.as_bytes()));
        if !good {
            return Verdict::Denied;
        }
        *g = Inner { pinned: Some(fingerprint.into()), secret: None };
        Verdict::Paired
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
        let (g, now) = (Gate::new(None), Instant::now());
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
        g.forget();
        assert!(!g.may_handshake("a", now));
    }

    #[test]
    fn closing_the_panel_ends_pairing() {
        let (g, now) = (Gate::new(None), Instant::now());
        let s = g.open_pairing(now);
        g.close_pairing();
        assert!(!g.may_handshake("a", now));
        assert_eq!(g.admit("a", Some(&s), now), Verdict::Denied);
    }
}

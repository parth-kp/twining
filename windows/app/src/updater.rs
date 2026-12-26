use base64::{prelude::BASE64_STANDARD, Engine};
use ring::signature::{UnparsedPublicKey, ED25519};
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::{Duration, Instant};

/// The public half of the key that signs every release. The Mac app has the same one.
const KEY: &str = "N6tiOL3hzrFJkubCDJG40+ixnhU+qNYINGXDneu9EeE=";
const FEED: &str = "https://github.com/parth-kp/twining/releases/latest/download/update.json";
pub const VERSION: &str = env!("CARGO_PKG_VERSION");

#[derive(Deserialize)]
struct Envelope {
    payload: String,
    sig: String,
}

#[derive(Deserialize)]
struct Manifest {
    windows: Option<Release>,
}

#[derive(Deserialize, Debug, PartialEq)]
pub struct Release {
    version: String,
    url: String,
    sha256: String,
}

#[derive(Serialize, Clone, Default, PartialEq, Debug)]
#[serde(rename_all = "lowercase", tag = "state", content = "detail")]
pub enum Status {
    #[default]
    Idle,
    Checking,
    Current,
    Ready(String),
    Failed(String),
}

#[derive(Default)]
pub struct Updater {
    status: Mutex<Status>,
    checked: Mutex<Option<Instant>>,
    dir: PathBuf,
}

impl Updater {
    pub fn new(dir: &Path) -> Self {
        let dir = dir.join("update");
        let _ = std::fs::remove_dir_all(&dir);
        Updater { dir, ..Default::default() }
    }

    pub fn status(&self) -> Status {
        self.status.lock().unwrap().clone()
    }

    pub fn due(&self) -> bool {
        !matches!(self.status(), Status::Ready(_) | Status::Checking) && self.checked.lock().unwrap().is_none_or(|t| t.elapsed() > Duration::from_secs(86_400))
    }

    /// Blocks. `changed` runs whenever the status does.
    pub fn check(&self, changed: impl Fn()) {
        {
            let mut s = self.status.lock().unwrap();
            if *s == Status::Checking { return }
            *s = Status::Checking;
        }
        *self.checked.lock().unwrap() = Some(Instant::now());
        changed();
        let new = self.fetch().unwrap_or_else(|why| Status::Failed(why.into()));
        *self.status.lock().unwrap() = new;
        changed();
    }

    fn fetch(&self) -> Result<Status, &'static str> {
        const LATER: &str = "Couldn't check. Try again later.";
        let Some(r) = open(&get(FEED, 1 << 20).ok_or(LATER)?, KEY)? else { return Ok(Status::Current) };
        if number(&r.version) <= number(VERSION) {
            return Ok(Status::Current);
        }
        let data = get(&r.url, 100 << 20).ok_or(LATER)?;
        if twining_core::sha256_hex(&data) != r.sha256 {
            return Err("The download was damaged. Try again.");
        }
        std::fs::create_dir_all(&self.dir).and_then(|()| std::fs::write(self.file(), data)).map_err(|_| "Couldn't save the update. Check free space.")?;
        Ok(Status::Ready(r.version))
    }

    fn file(&self) -> PathBuf {
        self.dir.join("Twining-Setup.exe")
    }

    /// Windows asks for permission first. False if that was refused. On true the app must quit, and the installer reopens it.
    pub fn install(&self) -> bool {
        launch(&self.file())
    }
}

/// The Windows part of a signed manifest, or None if that release has none.
fn open(data: &[u8], key: &str) -> Result<Option<Release>, &'static str> {
    const BAD: &str = "The update isn't signed by Twining, so it was ignored.";
    let e: Envelope = serde_json::from_slice(data).map_err(|_| BAD)?;
    let (key, sig) = (BASE64_STANDARD.decode(key).map_err(|_| BAD)?, BASE64_STANDARD.decode(e.sig).map_err(|_| BAD)?);
    UnparsedPublicKey::new(&ED25519, key).verify(e.payload.as_bytes(), &sig).map_err(|_| BAD)?;
    Ok(serde_json::from_str::<Manifest>(&e.payload).map_err(|_| BAD)?.windows)
}

fn number(v: &str) -> Vec<u32> {
    v.split('.').map(|p| p.parse().unwrap_or(0)).collect()
}

fn get(url: &str, limit: u64) -> Option<Vec<u8>> {
    use ureq::tls::{RootCerts, TlsConfig, TlsProvider};
    let tls = TlsConfig::builder().provider(TlsProvider::NativeTls).root_certs(RootCerts::PlatformVerifier).build();
    let config = ureq::Agent::config_builder().https_only(true).timeout_global(Some(Duration::from_secs(300))).tls_config(tls).build();
    ureq::Agent::new_with_config(config).get(url).call().ok()?.body_mut().with_config().limit(limit).read_to_vec().ok()
}

#[cfg(windows)]
fn launch(setup: &Path) -> bool {
    use windows_sys::Win32::UI::{Shell::ShellExecuteW, WindowsAndMessaging::SW_SHOWNORMAL};
    let wide = |s: &std::ffi::OsStr| std::os::windows::ffi::OsStrExt::encode_wide(s).chain([0]).collect::<Vec<u16>>();
    let (verb, file, args) = (wide("runas".as_ref()), wide(setup.as_os_str()), wide("/P /R /UPDATE /ARGS --updated".as_ref()));
    // Anything above 32 means it started.
    unsafe { ShellExecuteW(std::ptr::null_mut(), verb.as_ptr(), file.as_ptr(), args.as_ptr(), std::ptr::null(), SW_SHOWNORMAL) as isize > 32 }
}

#[cfg(not(windows))]
fn launch(_: &Path) -> bool {
    false
}

#[cfg(test)]
mod tests {
    use super::*;
    use ring::signature::{Ed25519KeyPair, KeyPair};

    #[test]
    fn only_our_signature_counts() {
        let ours = Ed25519KeyPair::from_seed_unchecked(&[7; 32]).unwrap();
        let key = BASE64_STANDARD.encode(ours.public_key());
        let payload = r#"{"mac":{},"windows":{"version":"9.0.0","url":"https://example.com/x.exe","sha256":"ab"}}"#;
        let wrap = |p: &str| serde_json::json!({ "payload": p, "sig": BASE64_STANDARD.encode(ours.sign(payload.as_bytes())) }).to_string();
        assert_eq!(open(wrap(payload).as_bytes(), &key).unwrap().unwrap().version, "9.0.0");
        assert!(open(wrap(&payload.replace("ab", "cd")).as_bytes(), &key).is_err());
        assert!(open(wrap(payload).as_bytes(), KEY).is_err());
        assert!(number("1.10.0") > number("1.9.2"));
    }

    /// Runs a real installer the way the Update button does, so it only runs when asked.
    #[test]
    fn the_installer_starts() {
        if let Some(setup) = std::env::var_os("TWINING_REAL_SETUP") {
            assert!(launch(Path::new(&setup)));
        }
    }

    /// Reads the public feed, so it only runs when asked.
    #[test]
    fn the_real_feed_is_ours() {
        if std::env::var_os("TWINING_REAL_FEED").is_some() {
            open(&get(FEED, 1 << 20).expect("reachable"), KEY).expect("signed by us");
        }
    }
}

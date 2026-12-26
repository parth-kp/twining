use base64::{engine::general_purpose::STANDARD, Engine};
use rcgen::{date_time_ymd, CertificateParams, DnType, KeyPair, PKCS_ECDSA_P256_SHA256};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{io, io::Write, path::Path};

pub fn hex(b: &[u8]) -> String {
    b.iter().map(|x| format!("{x:02x}")).collect()
}

pub fn sha256_hex(b: &[u8]) -> String {
    hex(&Sha256::digest(b))
}

pub struct Identity {
    pub key: Vec<u8>,
    pub cert: Vec<u8>,
    pub fingerprint: String,
}

#[derive(Serialize, Deserialize)]
struct Stored {
    key: String,
    cert: String,
}

impl Identity {
    pub fn load_or_create(dir: &Path) -> io::Result<Identity> {
        let file = dir.join("identity.json");
        if let Some(id) = std::fs::read(&file).ok().and_then(|b| parse(&b)) {
            return Ok(id);
        }
        let (key, cert) = make().map_err(io::Error::other)?;
        std::fs::create_dir_all(dir)?;
        write_private(&file, &serde_json::to_vec(&Stored { key: STANDARD.encode(&key), cert: STANDARD.encode(&cert) })?)?;
        Ok(Identity { fingerprint: sha256_hex(&cert), key, cert })
    }
}

fn parse(b: &[u8]) -> Option<Identity> {
    let s: Stored = serde_json::from_slice(b).ok()?;
    let (key, cert) = (STANDARD.decode(s.key).ok()?, STANDARD.decode(s.cert).ok()?);
    Some(Identity { fingerprint: sha256_hex(&cert), key, cert })
}

fn make() -> Result<(Vec<u8>, Vec<u8>), rcgen::Error> {
    let key = KeyPair::generate_for(&PKCS_ECDSA_P256_SHA256)?;
    let mut p = CertificateParams::default();
    p.distinguished_name.push(DnType::CommonName, "Twining");
    p.not_before = date_time_ymd(2025, 1, 1);
    p.not_after = date_time_ymd(2049, 12, 31);
    let cert = p.self_signed(&key)?;
    Ok((key.serialize_der(), cert.der().to_vec()))
}

/// On Windows the folder is under LocalAppData, which only this user can read.
pub fn write_private(path: &Path, data: &[u8]) -> io::Result<()> {
    let tmp = path.with_file_name(format!(".{}", uuid::Uuid::new_v4()));
    let mut o = std::fs::OpenOptions::new();
    o.write(true).create_new(true);
    #[cfg(unix)]
    std::os::unix::fs::OpenOptionsExt::mode(&mut o, 0o600);
    let mut f = o.open(&tmp)?;
    f.write_all(data)?;
    f.sync_all()?;
    drop(f);
    std::fs::rename(&tmp, path)
}

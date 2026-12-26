use crate::conn::FrameConn;
use crate::frame::{Header, Result, WireError};
use crate::{identity::hex, names};
use sha2::{Digest, Sha256};
use std::time::Duration;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use tokio::task::block_in_place;

const CHUNK: i64 = 256 << 10;

#[derive(Clone, Debug)]
pub struct OutFile {
    pub id: String,
    pub path: PathBuf,
    pub name: String,
    pub size: i64,
}

impl OutFile {
    pub fn new(path: &Path) -> Result<Self> {
        let m = fs::metadata(path).map_err(WireError::File)?;
        let name = path.file_name().map(|n| n.to_string_lossy().into_owned());
        match name {
            Some(name) if m.is_file() => Ok(OutFile { id: uuid::Uuid::new_v4().to_string(), path: path.into(), name, size: m.len() as i64 }),
            _ => Err(WireError::NotAFile),
        }
    }
}

/// id, name, done, total
pub type Progress = dyn Fn(&str, &str, i64, i64) + Send + Sync;

pub async fn send(f: &OutFile, c: &Arc<FrameConn>, progress: &Progress) -> Result<()> {
    let mut file = File::open(&f.path).map_err(WireError::File)?;
    let offer = Header { name: Some(f.name.clone()), total: Some(f.size), ..Header::id("offer", &f.id) };
    c.send(&offer, &[]).await?;
    let offset = reply("accept", &f.id, c).await?.offset.filter(|o| (0..=f.size).contains(o)).ok_or(WireError::BadFrame)?;

    // Reads while we send, so a cancel from the other side stops us mid-file.
    let (rc, id) = (c.clone(), f.id.clone());
    let done = tokio::spawn(async move { reply("done", &id, &rc).await });
    let sent = async {
        let (mut hash, mut at, mut buf) = (Sha256::new(), 0, vec![0; CHUNK as usize]);
        while at < f.size {
            if done.is_finished() {
                return Err(WireError::Closed);
            }
            let limit = if at < offset { CHUNK.min(offset - at) } else { CHUNK }.min(f.size - at) as usize;
            let n = block_in_place(|| {
                let n = file.read(&mut buf[..limit])?;
                hash.update(&buf[..n]);
                io::Result::Ok(n)
            }).map_err(WireError::File)?;
            if n == 0 {
                return Err(WireError::HashMismatch);
            }
            if at >= offset {
                c.send(&Header::id("chunk", &f.id), &buf[..n]).await?;
            }
            at += n as i64;
            progress(&f.id, &f.name, at, f.size);
        }
        c.send(&Header { sha256: Some(hex(&hash.finalize())), ..Header::id("end", &f.id) }, &[]).await
    }.await;
    match sent {
        // A cancel makes the phone hang up, so our write can fail before we have read why.
        Err(WireError::Closed) => match done.await {
            Ok(Err(WireError::Cancelled)) => Err(WireError::Cancelled),
            _ => Err(WireError::Closed),
        },
        Err(e) => {
            done.abort();
            Err(e)
        }
        Ok(()) => match done.await.map_err(|_| WireError::Closed)??.ok {
            Some(true) => Ok(()),
            _ => Err(WireError::HashMismatch),
        },
    }
}

pub fn part(partials: &Path, id: &str) -> PathBuf {
    partials.join(format!("{id}.part"))
}

/// Half-received files are kept so they can resume. After a day the sender isn't coming back for them.
pub fn sweep(partials: &Path) {
    let old = |age| age > Duration::from_secs(86_400);
    clear(partials, old);
    for d in fs::read_dir(partials).into_iter().flatten().flatten() {
        clear(&d.path(), old);
    }
}

pub fn clear(partials: &Path, unwanted: impl Fn(Duration) -> bool) {
    for f in fs::read_dir(partials).into_iter().flatten().flatten() {
        let age = f.metadata().and_then(|m| m.modified()).ok().and_then(|t| t.elapsed().ok()).unwrap_or_default();
        if unwanted(age) {
            let _ = fs::remove_file(f.path());
        }
    }
}

/// Returns None when the sender says bye.
pub async fn receive(c: &FrameConn, dir: &Path, partials: &Path, progress: &Progress) -> Result<Option<PathBuf>> {
    let offer = c.next().await?.header;
    if offer.t == "bye" {
        return Ok(None);
    }
    let (Some(id), Some(total)) = (offer.id, offer.total) else { return Err(WireError::BadFrame) };
    if offer.t != "offer" || uuid::Uuid::parse_str(&id).is_err() || total < 0 {
        return Err(WireError::BadFrame);
    }
    let name = names::clean(offer.name.as_deref().unwrap_or(""));
    let part = part(partials, &id);
    let (mut file, mut hash, mut at) = block_in_place(|| open(&part, dir, partials, total)).map_err(WireError::File)?;
    c.send(&Header { offset: Some(at), ..Header::id("accept", &id) }, &[]).await?;
    loop {
        let f = c.next().await?;
        if f.header.id.as_deref() != Some(&id) {
            return Err(WireError::BadFrame);
        }
        match f.header.t.as_str() {
            "chunk" => {
                at += f.body.len() as i64;
                if at > total {
                    return Err(WireError::BadFrame);
                }
                block_in_place(|| {
                    hash.update(&f.body);
                    file.write_all(&f.body)
                }).map_err(WireError::File)?;
                progress(&id, &name, at, total);
            }
            "end" => {
                drop(file);
                let ok = at == total && f.header.sha256 == Some(hex(&hash.finalize()));
                let out = if ok {
                    Some(block_in_place(|| keep(&part, &name, dir)).map_err(WireError::File)?)
                } else {
                    let _ = fs::remove_file(&part);
                    None
                };
                c.send(&Header { ok: Some(ok), ..Header::id("done", &id) }, &[]).await?;
                return out.map(Some).ok_or(WireError::HashMismatch);
            }
            "cancel" => {
                drop(file);
                let _ = fs::remove_file(&part);
                return Err(WireError::Cancelled);
            }
            _ => return Err(WireError::BadFrame),
        }
    }
}

fn open(part: &Path, dir: &Path, partials: &Path, total: i64) -> io::Result<(File, Sha256, i64)> {
    fs::create_dir_all(partials)?;
    fs::create_dir_all(dir)?;
    let mut file = OpenOptions::new().read(true).append(true).create(true).open(part)?;
    let (mut hash, mut at, mut buf) = (Sha256::new(), 0, vec![0; 1 << 20]);
    loop {
        match file.read(&mut buf)? {
            0 => break,
            n => {
                hash.update(&buf[..n]);
                at += n as i64;
            }
        }
    }
    if at > total {
        drop(file);
        file = OpenOptions::new().write(true).truncate(true).open(part)?;
        (hash, at) = (Sha256::new(), 0);
    }
    Ok((file, hash, at))
}

/// Downloads can be on another drive, where a rename isn't possible.
fn keep(part: &Path, name: &str, dir: &Path) -> io::Result<PathBuf> {
    let out = names::free(name, dir);
    if let Err(e) = fs::rename(part, &out) {
        if e.kind() != io::ErrorKind::CrossesDevices {
            return Err(e);
        }
        if let Err(e) = fs::copy(part, &out) {
            let _ = fs::remove_file(&out);
            return Err(e);
        }
        let _ = fs::remove_file(part);
    }
    Ok(out)
}

async fn reply(t: &str, id: &str, c: &FrameConn) -> Result<Header> {
    let h = c.next().await?.header;
    match h.t.as_str() {
        "cancel" => Err(WireError::Cancelled),
        x if x == t && h.id.as_deref() == Some(id) => Ok(h),
        _ => Err(WireError::BadFrame),
    }
}

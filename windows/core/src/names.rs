use std::path::{Path, PathBuf};

/// A name that is safe to create on Windows, whatever the other side sent.
pub fn clean(raw: &str) -> String {
    let last = raw.split(['/', '\\']).rfind(|p| !p.is_empty()).unwrap_or("");
    let s: String = last.chars().map(|c| if c.is_control() || "<>:\"|?*".contains(c) { '_' } else { c }).collect();
    let mut s = tidy(&s);
    if s.len() > 200 {
        let (stem, ext) = split(&s);
        let ext: String = ext.chars().take(20).collect();
        let mut stem = stem.to_string();
        while stem.len() > 170 {
            stem.pop();
        }
        s = tidy(&join(&stem, &ext));
    }
    if s.is_empty() {
        return "file".into();
    }
    let device = s.split('.').next().unwrap().trim_end().to_uppercase();
    let numbered = device.strip_prefix("COM").or(device.strip_prefix("LPT")).is_some_and(|n| n.chars().count() == 1 && "123456789¹²³".contains(n));
    if numbered || ["CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$"].contains(&device.as_str()) {
        s.insert(0, '_');
    }
    s
}

/// Device names have to fit in one mDNS label.
pub fn device(raw: &str) -> Option<String> {
    let mut s: String = raw.chars().map(|c| if c.is_control() { ' ' } else { c }).collect::<String>().trim().into();
    while s.len() > 63 {
        s.pop();
    }
    let s = s.trim_end();
    (!s.is_empty()).then(|| s.into())
}

fn tidy(s: &str) -> String {
    s.trim().trim_start_matches('.').trim_end_matches(['.', ' ']).trim_start().to_string()
}

fn split(s: &str) -> (&str, &str) {
    match s.rfind('.') {
        Some(i) if i > 0 => (&s[..i], &s[i + 1..]),
        _ => (s, ""),
    }
}

fn join(stem: &str, ext: &str) -> String {
    if ext.is_empty() { stem.into() } else { format!("{stem}.{ext}") }
}

pub fn free(name: &str, dir: &Path) -> PathBuf {
    let (stem, ext) = split(name);
    let mut path = dir.join(name);
    for n in 2.. {
        if path.symlink_metadata().is_err() {
            break;
        }
        path = dir.join(join(&format!("{stem} {n}"), ext));
    }
    path
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn device_names_fit() {
        assert_eq!(device("  Ann's\nPC "), Some("Ann's PC".into()));
        assert_eq!(device(" \n"), None);
        let long = device(&"é".repeat(60)).unwrap();
        assert_eq!((long.len(), long.chars().count()), (62, 31));
    }

    #[test]
    fn names() {
        for (raw, want) in [
            ("../../evil/a.bin", "a.bin"), ("..\\..\\a.bin", "a.bin"), ("", "file"), ("...", "file"), (".bashrc", "bashrc"),
            ("a:b?.txt", "a_b_.txt"), ("note.txt. . ", "note.txt"), ("CON", "_CON"), ("nul.txt", "_nul.txt"), ("com1.log", "_com1.log"),
            ("COM10.txt", "COM10.txt"), ("Console.txt", "Console.txt"), ("été 👋.png", "été 👋.png"), ("a\u{0}\n.txt", "a__.txt"),
        ] {
            assert_eq!(clean(raw), want, "{raw:?}");
        }
        let long = clean(&format!("{}.jpeg", "é".repeat(400)));
        assert!(long.len() <= 200 && long.ends_with(".jpeg"));
    }
}

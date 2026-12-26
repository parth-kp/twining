use std::path::PathBuf;
use twining_core::Clip;

pub enum Content {
    Nothing,
    /// Another app has the clipboard open. Ask again shortly.
    Busy,
    Clip(Clip),
    Files(Vec<PathBuf>),
}

pub trait Board: Send + Sync {
    /// Changes whenever anything is copied. Cheap, and doesn't touch the contents.
    fn count(&self) -> u32;
    fn read(&self) -> Content;
    fn write(&self, clip: &Clip) -> bool;
    fn write_files(&self, files: &[PathBuf]) -> bool;
}

pub fn system() -> Box<dyn Board> {
    #[cfg(windows)]
    if std::env::var_os("TWINING_BOARD").is_none() {
        return Box::new(windows::System::new());
    }
    Box::new(Private::default())
}

/// Stands in for the real clipboard in tests and when running on another system.
#[derive(Default)]
struct Private(std::sync::atomic::AtomicU32);

impl Board for Private {
    fn count(&self) -> u32 {
        self.0.load(std::sync::atomic::Ordering::SeqCst)
    }
    fn read(&self) -> Content {
        Content::Nothing
    }
    fn write(&self, _: &Clip) -> bool {
        self.0.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
        true
    }
    fn write_files(&self, _: &[PathBuf]) -> bool {
        self.0.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
        true
    }
}

#[cfg(windows)]
mod windows {
    use super::{Board, Clip, Content};
    use clipboard_win::{formats::{CF_DIB, CF_HDROP, CF_UNICODETEXT}, options::NoClear, raw, Clipboard};
    use image::{codecs::bmp::BmpDecoder, codecs::bmp::BmpEncoder, DynamicImage, ImageFormat};
    use std::{io::Cursor, path::PathBuf};

    const LIMIT: usize = 64 << 20;

    pub struct System {
        png: u32,
        exclude: u32,
        ignore: u32,
        history: u32,
    }

    fn named(name: &str) -> u32 {
        raw::register_format(name).map_or(0, |n| n.get())
    }

    impl System {
        pub fn new() -> Self {
            System {
                png: named("PNG"),
                exclude: named("ExcludeClipboardContentFromMonitorProcessing"),
                ignore: named("Clipboard Viewer Ignore"),
                history: named("CanIncludeInClipboardHistory"),
            }
        }

        /// Password managers mark what they copy with these.
        fn secret(&self) -> bool {
            let mut v = vec![];
            raw::is_format_avail(self.exclude) || raw::is_format_avail(self.ignore)
                || (raw::is_format_avail(self.history) && raw::get_vec(self.history, &mut v).is_ok() && v.iter().take(4).all(|b| *b == 0))
        }

        fn png(&self) -> Option<Vec<u8>> {
            let mut v = vec![];
            if raw::is_format_avail(self.png) && raw::get_vec(self.png, &mut v).is_ok() && v.starts_with(b"\x89PNG") {
                return Some(v);
            }
            v.clear();
            raw::get_vec(CF_DIB, &mut v).ok()?;
            let img = DynamicImage::from_decoder(BmpDecoder::new_without_file_header(Cursor::new(v)).ok()?).ok()?;
            let mut out = Cursor::new(vec![]);
            // Many apps leave the alpha channel at zero, which would make the picture invisible.
            DynamicImage::ImageRgb8(img.to_rgb8()).write_to(&mut out, ImageFormat::Png).ok()?;
            Some(out.into_inner())
        }
    }

    impl Board for System {
        fn count(&self) -> u32 {
            raw::seq_num().map_or(0, |n| n.get())
        }

        /// Text before images: Excel and Word add a picture of the text they copy.
        fn read(&self) -> Content {
            let Ok(_open) = Clipboard::new_attempts(10) else { return Content::Busy };
            if self.secret() {
                return Content::Nothing;
            }
            if raw::is_format_avail(CF_HDROP) {
                let mut files = vec![];
                let _ = raw::get_file_list_path(&mut files);
                files.retain(|f| f.is_file());
                return if files.is_empty() { Content::Nothing } else { Content::Files(files) };
            }
            if raw::is_format_avail(CF_UNICODETEXT) {
                let mut v = vec![];
                if raw::get_string(&mut v).is_ok() && !v.is_empty() {
                    let text = String::from_utf8_lossy(&v).replace("\r\n", "\n").into_bytes();
                    return if text.len() > LIMIT { Content::Nothing } else { Content::Clip(Clip { kind: "text".into(), mime: "text/plain".into(), name: "Text".into(), data: text }) };
                }
            }
            match self.png() {
                Some(data) if data.len() <= LIMIT => Content::Clip(Clip { kind: "image".into(), mime: "image/png".into(), name: "Image.png".into(), data }),
                _ => Content::Nothing,
            }
        }

        fn write(&self, clip: &Clip) -> bool {
            if clip.kind == "text" {
                let text = String::from_utf8_lossy(&clip.data).replace("\r\n", "\n").replace('\n', "\r\n");
                let Ok(_open) = Clipboard::new_attempts(10) else { return false };
                return raw::set_string(&text).is_ok();
            }
            let Ok(img) = image::load_from_memory(&clip.data) else { return false };
            let mut png = Cursor::new(vec![]);
            let mut bmp = vec![];
            if clip.mime == "image/png" { png = Cursor::new(clip.data.clone()) } else if img.write_to(&mut png, ImageFormat::Png).is_err() { return false }
            if DynamicImage::ImageRgb8(img.to_rgb8()).write_with_encoder(BmpEncoder::new(&mut bmp)).is_err() { return false }
            let Ok(_open) = Clipboard::new_attempts(10) else { return false };
            let _ = raw::empty();
            // A DIB is a BMP file without its 14-byte file header.
            raw::set_without_clear(CF_DIB, &bmp[14..]).is_ok() & raw::set_without_clear(self.png, png.get_ref()).is_ok()
        }

        fn write_files(&self, files: &[PathBuf]) -> bool {
            let names: Vec<String> = files.iter().map(|f| f.to_string_lossy().into_owned()).collect();
            let Ok(_open) = Clipboard::new_attempts(10) else { return false };
            let _ = raw::empty();
            raw::set_file_list_with::<NoClear>(&names, NoClear).is_ok()
        }
    }

    #[cfg(test)]
    mod tests {
        use super::*;

        /// One test, because they would share the one real clipboard. For CI only.
        #[test]
        fn real_clipboard() {
            if std::env::var_os("TWINING_REAL_CLIPBOARD").is_none() {
                return;
            }
            let b = System::new();
            let clip = |kind: &str, mime: &str, data: Vec<u8>| Clip { kind: kind.into(), mime: mime.into(), name: "x".into(), data };
            let before = b.count();
            assert!(b.write(&clip("text", "text/plain", "héllo 👋\nline two".into())));
            assert_ne!(before, b.count());
            assert!(matches!(b.read(), Content::Clip(c) if c.kind == "text" && c.data == "héllo 👋\nline two".as_bytes()));

            let mut img = image::RgbImage::new(37, 11);
            img.put_pixel(3, 4, image::Rgb([200, 10, 30]));
            let mut png = Cursor::new(vec![]);
            DynamicImage::ImageRgb8(img.clone()).write_to(&mut png, ImageFormat::Png).unwrap();
            assert!(b.write(&clip("image", "image/png", png.into_inner())));
            let Content::Clip(c) = b.read() else { panic!("no image") };
            assert_eq!(image::load_from_memory(&c.data).unwrap().to_rgb8(), img);
            {
                let _open = Clipboard::new_attempts(10).unwrap();
                let mut dib = vec![];
                raw::get_vec(CF_DIB, &mut dib).unwrap();
                raw::empty().unwrap();
                raw::set_without_clear(CF_DIB, &dib).unwrap();
            }
            let Content::Clip(c) = b.read() else { panic!("no image from the bitmap alone") };
            assert_eq!(image::load_from_memory(&c.data).unwrap().to_rgb8(), img);

            let file = std::env::temp_dir().join("twining é.txt");
            std::fs::write(&file, "hi").unwrap();
            assert!(b.write_files(std::slice::from_ref(&file)));
            assert!(matches!(b.read(), Content::Files(f) if f == [file]));

            for (name, data) in [("ExcludeClipboardContentFromMonitorProcessing", &[1u8, 0, 0, 0]), ("CanIncludeInClipboardHistory", &[0; 4])] {
                {
                    let _open = Clipboard::new_attempts(10).unwrap();
                    raw::set_string("hunter2").unwrap();
                    raw::set_without_clear(named(name), data).unwrap();
                }
                assert!(matches!(b.read(), Content::Nothing), "{name}");
            }
        }
    }
}

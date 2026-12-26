//! Headless computer side for interop tests: twining-peer <state dir> <downloads dir> [port]
//! stdin: text <s> | image <path> | file <path> | pause | resume | cancel | unpair | pair | quit
use std::{io::BufRead, path::Path, sync::Arc};
use twining_core::{sha256_hex, Clip, Event, Hub};

fn pair(hub: &Hub) {
    println!("QR {}", hub.open_pairing().unwrap_or("none".into()));
}

fn main() -> std::io::Result<()> {
    let args: Vec<String> = std::env::args().collect();
    let rt = tokio::runtime::Runtime::new()?;
    let (hub, mut events) = Hub::new(Path::new(&args[1]), Path::new(&args[2]), "Test PC", rt.handle().clone())?;
    hub.start(Some(args.get(3).and_then(|p| p.parse().ok()).unwrap_or(0)), false);
    let (h, handle) = (hub.clone(), rt.handle().clone());
    std::thread::spawn(move || {
        for line in std::io::stdin().lock().lines().map_while(Result::ok) {
            let (cmd, arg) = line.split_once(' ').unwrap_or((&line, ""));
            let send = |kind: &str, mime: &str, name: &str, data: Vec<u8>| {
                let (h, c): (Arc<Hub>, _) = (h.clone(), Clip { kind: kind.into(), mime: mime.into(), name: name.into(), data });
                handle.spawn(async move { println!("SENT {}", h.send(&c).await) });
            };
            match cmd {
                "text" => send("text", "text/plain", "Text", arg.into()),
                "image" => send("image", "image/png", "Image.png", std::fs::read(arg).unwrap()),
                "file" => h.send_files(&[arg.into()]),
                "pause" => h.set_paused(true),
                "resume" => h.set_paused(false),
                "cancel" => h.cancel_transfer(),
                "unpair" => h.unpair(),
                "pair" => pair(&h),
                _ => break,
            }
        }
        std::process::exit(0);
    });
    let (mut said, mut announced) = (String::new(), false);
    while let Some(e) = events.blocking_recv() {
        match e {
            Event::Changed => {
                let s = hub.snapshot();
                let last = s.last.map_or("-".into(), |l| format!("{}:{}:{}", l.name, l.size, if l.outgoing { "out" } else { "in" }));
                let line = format!("STATE {} paused={} last={last}", format!("{:?}", s.link).to_lowercase(), s.paused);
                if line != said {
                    println!("{line}");
                    said = line;
                }
                if let (Some(p), false) = (s.port, announced) {
                    announced = true;
                    println!("PORT {p}");
                    if s.peer.is_none() {
                        pair(&hub);
                    }
                }
            }
            Event::Clip(c) => println!("CLIP {} {} {}", c.kind, c.data.len(), if c.kind == "text" { String::from_utf8_lossy(&c.data).into() } else { sha256_hex(&c.data) }),
            Event::Files(f) => f.iter().for_each(|p| println!("FILE {}", p.display())),
            _ => {}
        }
    }
    Ok(())
}

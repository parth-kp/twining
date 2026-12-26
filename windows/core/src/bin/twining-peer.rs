//! Headless computer side for interop tests: twining-peer <state dir> <downloads dir> [port]
//! stdin: text <s> | image <path> | file <path> | fileto <device> <path> | touch | pause | resume | cancel | unpair |
//! unpairone <device> | pair | look | pick <name> | dial <host> <port> | yes | no | name <s> | icon <s> | quit
use std::{io::BufRead, path::Path, sync::Arc};
use twining_core::{sha256_hex, Clip, Event, Hub, Link, Me, Pairing};

fn pair(hub: &Hub) {
    println!("QR {}", hub.open_pairing().unwrap_or("none".into()));
}

fn device(hub: &Hub, name: &str) -> String {
    hub.snapshot().devices.into_iter().find(|d| d.name == name).map_or(String::new(), |d| d.id)
}

fn main() -> std::io::Result<()> {
    let args: Vec<String> = std::env::args().collect();
    let rt = tokio::runtime::Runtime::new()?;
    let me = Me { name: std::env::var("TWINING_NAME").unwrap_or("Test PC".into()), icon: "desktop".into() };
    let visible = std::env::var("TWINING_NEARBY").is_ok();
    let (hub, mut events) = Hub::new(Path::new(&args[1]), Path::new(&args[2]), me, visible, rt.handle().clone())?;
    hub.start(Some(args.get(3).and_then(|p| p.parse().ok()).unwrap_or(0)));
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
                "file" => {
                    let all = h.snapshot().devices;
                    let on: Vec<_> = all.iter().filter(|d| d.link == Link::Connected || all.len() == 1).map(|d| d.id.clone()).collect();
                    h.send_files(&[arg.into()], &on);
                }
                "fileto" => {
                    let at = arg.find(" /").or(arg.find(' ')).unwrap_or(0);
                    h.send_files(&[arg[at..].trim().into()], &[device(&h, &arg[..at])]);
                }
                "touch" => h.touch(),
                "pause" => h.set_paused(true),
                "resume" => h.set_paused(false),
                "cancel" => h.cancel_transfer(None),
                "unpair" => h.snapshot().devices.iter().for_each(|d| h.unpair(&d.id)),
                "unpairone" => h.unpair(&device(&h, arg)),
                "pair" => pair(&h),
                "look" => h.set_adding(true),
                "pick" => h.snapshot().nearby.iter().filter(|n| n.name == arg).take(1).for_each(|n| h.pair_nearby(&n.key)),
                "dial" => h.pair_address(&arg.replace(' ', ":")),
                "yes" => h.agree(),
                "no" => h.stop_pairing(),
                "name" => h.set_me(arg, ""),
                "icon" => h.set_me("", arg),
                _ => break,
            }
        }
        h.quit();
        std::process::exit(0);
    });
    let (mut said, mut announced, mut listed, mut pairing) = (String::new(), false, String::new(), Pairing::Idle);
    let mut near = String::new();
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
                let mut all: Vec<_> = s.devices.iter().map(|d| format!("{}={}{}", d.name, format!("{:?}", d.link).to_lowercase(), if d.paused { ":paused" } else { "" })).collect();
                all.sort();
                let all = all.join(",");
                if all != listed {
                    println!("DEVICES {all}");
                    listed = all;
                }
                let all = s.nearby.iter().filter(|n| n.ready).map(|n| n.name.clone()).collect::<Vec<_>>().join(",");
                if all != near {
                    println!("NEARBY {all}");
                    near = all;
                }
                if s.pairing != pairing {
                    match &s.pairing {
                        Pairing::Compare { digits, .. } => println!("DIGITS {digits}"),
                        Pairing::Failed { why } => println!("PAIRFAIL {why}"),
                        _ => {}
                    }
                    pairing = s.pairing;
                }
                if let (Some(p), false) = (s.port, announced) {
                    announced = true;
                    println!("PORT {p}");
                    if s.devices.is_empty() {
                        pair(&hub);
                    }
                }
            }
            Event::Clip(c) => println!("CLIP {} {} {}", c.kind, c.data.len(), if c.kind == "text" { String::from_utf8_lossy(&c.data).into() } else { sha256_hex(&c.data) }),
            Event::Files(f) => f.iter().for_each(|p| println!("FILE {}", p.display())),
            Event::Paired => {}
        }
    }
    Ok(())
}

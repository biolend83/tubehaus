//! feeds saved SABR answers (one file each, named so they sort in order, the first 3 letters of the name the
//! stream) through the parser: `cargo run --example ump_replay --no-default-features -- <dir>`
use thplay::sabr::{Event, Session, Setup};
use std::collections::HashMap;

fn main() {
    let dir = std::env::args().nth(1).expect("a folder of answers");
    let mut files: Vec<_> = std::fs::read_dir(&dir).unwrap().filter_map(|e| e.ok()).map(|e| e.path()).collect();
    files.sort();
    let mut sessions: HashMap<String, Session> = HashMap::new();
    for f in files {
        let name = f.file_stem().unwrap().to_string_lossy().into_owned();
        let stream = name.split('-').nth(1).unwrap_or("").to_string();
        let s = sessions.entry(stream).or_insert_with(|| Session::new(Setup::default()));
        let body = std::fs::read(&f).unwrap();
        let ev = s.answer(&body, 100);
        let mut segs = Vec::new();
        let mut bytes = 0;
        for e in &ev {
            match e {
                Event::Segment(g) => { segs.push(format!("{}{}{}", g.id.itag, if g.init { "i" } else { "#" }, g.number)); bytes += g.data.len(); }
                Event::Init(i) => segs.push(format!("init {} {} end#{}", i.id.itag, i.mime.split(';').next().unwrap_or(""), i.end_segment)),
                other => segs.push(format!("{other:?}")),
            }
        }
        let (a, v) = s.ahead(0);
        println!("{name}: {} B, media {bytes} B, policy {:?}, ahead@0 a={a} v={}, {}", body.len(), s.policy, if v == i64::MAX { -1 } else { v }, segs.join(" "));
    }
}

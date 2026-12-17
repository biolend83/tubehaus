//! (cargo run --release --no-default-features --features token --example sabr_live -- <video id> <common dir> [secs] [speed])
//! a whole playback with no app around it: the watch page, n and the PO token by [thplay::token] (BotGuard in embedded
//! QuickJS), then the SABR conversation by [thplay::sabr], the playhead moving at [speed]x. The server picks the
//! formats (nothing pinned), as for YouTube's own player. HTTPS_PROXY is used when set.
use std::io::Read;
use std::time::{Duration, Instant};
use thplay::sabr::{Event, PlayerState, Session};
use thplay::token::{Sources, Tokens};

fn main() {
    let a: Vec<String> = std::env::args().collect();
    let vid = a.get(1).map(String::as_str).unwrap_or("kJQP7kiw5Fk");
    let common = std::path::PathBuf::from(a.get(2).map(String::as_str).unwrap_or("../../common"));
    let secs: u64 = a.get(3).and_then(|s| s.parse().ok()).unwrap_or(90);
    let speed: f64 = a.get(4).and_then(|s| s.parse().ok()).unwrap_or(4.0);

    let t0 = Instant::now();
    let tokens = Tokens::start(Sources::from_dir(&common.join("sabr"), &common.join("ejs")).expect("the JavaScript"));
    // COLD=1: start at once on a cold-start token, the real one swapped in when BotGuard is done; COLD=2: never swapped
    let cold: u8 = std::env::var("COLD").ok().and_then(|s| s.parse().ok()).unwrap_or(0);
    let v = match if cold > 0 { tokens.video_now(vid, "en", "US") } else { tokens.video(vid, "en", "US") } { Ok(v) => v, Err(e) => { println!("no video: {e}"); std::process::exit(1) } };
    println!("{:?} ({} s): token {} B, config {} B, client {} {}, {} formats, ready in {:.1}s",
        v.title, v.length_s, v.po_token.len(), v.ustreamer.len(), v.client_name, v.client_version, v.formats.len(), t0.elapsed().as_secs_f64());
    let mut s = Session::new(v.setup("Windows", "10.0"));
    let (real_tx, real_rx) = std::sync::mpsc::channel();
    if cold == 1 {
        let (t, id) = (tokens.clone(), vid.to_string());
        std::thread::spawn(move || { let _ = real_tx.send(t.mint(&id)); });
    }

    let mut agent = ureq::AgentBuilder::new().timeout(Duration::from_secs(30));
    if let Ok(p) = std::env::var("HTTPS_PROXY") { agent = agent.proxy(ureq::Proxy::new(p).unwrap()); }
    let agent = agent.build();
    let start = Instant::now();
    let (mut media, mut segs, mut reqs, mut remints) = (0usize, [0usize; 2], 0, 0);
    let mut audio_itag = 0;
    let mut status = Vec::new();
    loop {
        let head = (start.elapsed().as_millis() as f64 * speed) as i64;
        let wait = s.wait_ms(head);
        if wait > 0 { std::thread::sleep(Duration::from_millis((wait as f64 / speed.max(1.0)).min(5000.0) as u64)); continue; }
        if s.done() || start.elapsed().as_secs() > secs { break; }
        if let Ok(r) = real_rx.try_recv() {
            match r { Ok(t) => { println!("  t={:.1}s real token {} B in place of the cold one", start.elapsed().as_secs_f64(), t.len()); s.setup.po_token = t; } Err(e) => println!("  no real token: {e}") }
        }
        let p = PlayerState { position_ms: head, viewport: (426, 240), ..Default::default() };
        let u = s.url();
        let b = s.request(&p);
        reqs += 1;
        let t = Instant::now();
        let r = match agent.post(&u).send_bytes(&b) { Ok(r) => r, Err(e) => { println!("request failed: {e}"); break; } };
        let mut got = Vec::new();
        r.into_reader().take(256 << 20).read_to_end(&mut got).unwrap();
        for e in s.answer(&got, t.elapsed().as_millis() as i64) {
            match e {
                Event::Init(i) => { if i.mime.starts_with("audio") { audio_itag = i.id.itag; } println!("  init {} {} ({} segments)", i.id.itag, i.mime.split(';').next().unwrap_or(""), i.end_segment); }
                Event::Segment(g) => { if !g.init { segs[(g.id.itag != audio_itag) as usize] += 1; } media += g.data.len(); }
                Event::Protection(n) => {
                    if status.last() != Some(&n) { status.push(n); println!("  t={:.1}s rn{} protection {n}", start.elapsed().as_secs_f64(), s.rn - 1); }
                    // turned down: a token from a new challenge, as the apps do
                    if n == 3 && remints < 3 {
                        remints += 1;
                        tokens.refused();
                        match tokens.mint(vid) { Ok(t) => { println!("  refused: new token {} B", t.len()); s.setup.po_token = t; } Err(e) => println!("  refused, no new token: {e}") }
                    }
                }
                other => println!("  {other:?}"),
            }
        }
        if reqs <= 3 || reqs % 10 == 0 {
            let (aa, va) = s.ahead(head);
            println!("rn{} t={:.1}s head={}s got {} B, ahead a={}ms v={}ms, bw {} kbps",
                s.rn - 1, start.elapsed().as_secs_f64(), head / 1000, got.len(), aa, if va == i64::MAX { -1 } else { va }, s.bandwidth / 1000);
        }
    }
    println!("end: {:.1}s, {reqs} requests, segments sound {} picture {}, media {} B, protection {:?}, new tokens {remints}, done {}",
        start.elapsed().as_secs_f64(), segs[0], segs[1], media, status, s.done());
}

//! (cargo run --release --no-default-features --features live --example sabr_live -- …)
//! the Rust SABR against YouTube itself, from one request the app's JS made (its address, with n worked out, and its
//! body, holding the player answer's config and a PO token): `sabr_live <cap-url.txt> <cap-body.bin> [secs] [speed]`.
//! The server picks the formats (nothing pinned), as for YouTube's own player. HTTPS_PROXY is used when set.
use std::io::Read;
use std::time::{Duration, Instant};
use thplay::sabr::{pb, Event, PlayerState, Session, Setup};

fn main() {
    let a: Vec<String> = std::env::args().collect();
    let url = std::fs::read_to_string(&a[1]).unwrap();
    let body = std::fs::read(&a[2]).unwrap();
    let secs: u64 = a.get(3).and_then(|s| s.parse().ok()).unwrap_or(90);
    let speed: f64 = a.get(4).and_then(|s| s.parse().ok()).unwrap_or(4.0);

    // what the JS put in: the config (5) and the streamer context's client info and token (19.1, 19.2)
    let f = pb::fields(&body);
    let ustreamer = pb::get(&f, 5).unwrap().bytes().to_vec();
    let sc = pb::fields(pb::get(&f, 19).unwrap().bytes());
    let pot = pb::get(&sc, 2).map(|v| v.bytes().to_vec()).unwrap_or_default();
    let ci = pb::fields(pb::get(&sc, 1).unwrap().bytes());
    let base = url.split('&').filter(|p| !["cpn=", "cver=", "rn=", "alr="].iter().any(|k| p.starts_with(k))).collect::<Vec<_>>().join("&");
    let cver = url.split('&').find_map(|p| p.strip_prefix("cver=")).unwrap_or("2.20261210.10.00").to_string();
    let mut s = Session::new(Setup {
        url: base, ustreamer, po_token: pot, cpn: "thplayRustTest01".into(), client_version: cver,
        client_name: pb::get(&ci, 16).map_or(1, |v| v.int() as i32),
        os_name: "Windows".into(), os_version: "10.0".into(), hl: "en_US".into(),
    });
    println!("token {} B, config {} B", s.setup.po_token.len(), s.setup.ustreamer.len());

    let mut agent = ureq::AgentBuilder::new().timeout(Duration::from_secs(30));
    if let Ok(p) = std::env::var("HTTPS_PROXY") { agent = agent.proxy(ureq::Proxy::new(p).unwrap()); }
    let agent = agent.build();
    let start = Instant::now();
    let (mut media, mut segs, mut reqs) = (0usize, [0usize; 2], 0);
    let mut audio_itag = 0;
    let mut status = Vec::new();
    loop {
        let head = (start.elapsed().as_millis() as f64 * speed) as i64;
        let wait = s.wait_ms(head);
        if wait > 0 { std::thread::sleep(Duration::from_millis((wait as f64 / speed.max(1.0)).min(5000.0) as u64)); continue; }
        if s.done() || start.elapsed().as_secs() > secs { break; }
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
                Event::Protection(n) => { if status.last() != Some(&n) { status.push(n); } }
                other => println!("  {other:?}"),
            }
        }
        let (aa, va) = s.ahead(head);
        println!("rn{} t={:.1}s head={}s got {} B, ahead a={}ms v={}ms, policy target {} backoff {}, bw {} kbps",
            s.rn - 1, start.elapsed().as_secs_f64(), head / 1000, got.len(), aa, if va == i64::MAX { -1 } else { va },
            s.policy.video_readahead_ms, s.policy.backoff_ms, s.bandwidth / 1000);
    }
    println!("end: {:.1}s, {reqs} requests, segments sound {} picture {}, media {} B, protection {:?}, done {}",
        start.elapsed().as_secs_f64(), segs[0], segs[1], media, status, s.done());
}

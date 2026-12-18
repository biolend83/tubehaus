//! thcore METHOD 'JSON ARGS'  — one engine call, the answer as JSON on stdout (for checks against the Kotlin engine)

fn main() {
    let a: Vec<String> = std::env::args().collect();
    if a.len() < 2 {
        eprintln!("thcore METHOD '{{\"arg\": ...}}'   e.g. thcore search '{{\"q\":\"lofi\"}}'");
        std::process::exit(2);
    }
    let args: serde_json::Value = serde_json::from_str(a.get(2).map(String::as_str).unwrap_or("{}")).expect("args must be JSON");
    {
        let mut c = tubehaus::host::CONFIG.lock().unwrap();
        c.hl = std::env::var("THCORE_HL").unwrap_or_else(|_| "ko".into());
        c.gl = std::env::var("THCORE_GL").unwrap_or_else(|_| "KR".into());
        c.dir = std::env::var_os("THCORE_DIR").map(Into::into);
    }
    if let Ok(d) = std::env::var("THCORE_DIR") { tubehaus::store::open(&d); }
    // thcore seq '[["method", {args}], ...]': several calls in one run, each answer on its own line
    if a[1] == "seq" {
        for c in args.as_array().cloned().unwrap_or_default() {
            let t = std::time::Instant::now();
            let m = c[0].as_str().unwrap_or("");
            match tubehaus::call(m, &c[1]) {
                Ok(v) => { let s = v.to_string(); println!("{m} ({} ms): {}", t.elapsed().as_millis(), if s.len() > 600 { format!("{}… ({} bytes)", &s[..s.char_indices().nth(600).map_or(s.len(), |x| x.0)], s.len()) } else { s }); }
                Err(e) => println!("{m}: ERROR {}: {}", e.kind, e.message),
            }
        }
        let _ = tubehaus::call("flush", &serde_json::json!({}));
        return;
    }
    let repeat: usize = std::env::var("THCORE_REPEAT").ok().and_then(|s| s.parse().ok()).unwrap_or(1);
    // THCORE_WARM: as the app starts (thn_init): visitor, connection and script ready before the first call
    if std::env::var_os("THCORE_WARM").is_some() {
        tubehaus::host::warm();
        std::thread::sleep(std::time::Duration::from_millis(1500));
    }
    for i in 1..repeat {
        let t = std::time::Instant::now();
        let r = tubehaus::call(&a[1], &args);
        eprintln!("run {i}: {} in {} ms", if r.is_ok() { "ok" } else { "failed" }, t.elapsed().as_millis());
    }
    let t = std::time::Instant::now();
    match tubehaus::call(&a[1], &args) {
        Ok(v) => {
            let _ = tubehaus::call("flush", &serde_json::json!({}));
            println!("{v}");
            eprintln!("ok in {} ms", t.elapsed().as_millis());
        }
        Err(e) => {
            eprintln!("{}: {}", e.kind, e.message);
            std::process::exit(1);
        }
    }
}

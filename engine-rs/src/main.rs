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
    let t = std::time::Instant::now();
    match tubehaus::call(&a[1], &args) {
        Ok(v) => {
            println!("{v}");
            eprintln!("ok in {} ms", t.elapsed().as_millis());
        }
        Err(e) => {
            eprintln!("{}: {}", e.kind, e.message);
            std::process::exit(1);
        }
    }
}

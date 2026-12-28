//! log.txt, beside the library: what went wrong in this run (log-before.txt: in the one before it, which may have ended
//! badly). A window has no console to say it to.
use std::fs::File;
use std::io::Write;
use std::path::Path;
use std::sync::{Mutex, OnceLock, PoisonError};

/// Letters of one run, at most.
const MOST: usize = 2_000_000;

static LOG: OnceLock<Mutex<(File, usize)>> = OnceLock::new();

pub fn open(at: &Path) {
    let _ = std::fs::rename(at, at.with_file_name("log-before.txt"));
    if let Ok(f) = File::create(at) { let _ = LOG.set(Mutex::new((f, MOST))); }
    let usual = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |p| { write(&format!("[panic] {p}")); usual(p); }));
}

pub fn write(line: &str) {
    let Some(l) = LOG.get() else { return eprintln!("{line}") };
    let mut l = l.lock().unwrap_or_else(PoisonError::into_inner);
    if l.1 < line.len() { return; }
    l.1 -= line.len();
    let _ = writeln!(l.0, "{line}");
}

/// As eprintln!, into the log.
macro_rules! log { ($($x:tt)*) => { $crate::log::write(&format!($($x)*)) }; }
pub(crate) use log;

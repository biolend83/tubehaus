//! Linux: some graphics drivers can't follow the way WebKitGTK draws, and the page's process ends or the window never shows
//! a thing. A start that didn't get as far as a page makes the next one ask less of the driver, step by step, and the step
//! that worked is kept until TubeHaus is a newer one, whose engine may do better.
use std::cell::Cell;
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

/// Each step sets what the ones before it do, and this.
const STEPS: [&[(&str, &str)]; 4] = [
    &[],
    // finished pictures go to the window through ordinary memory; the graphics card still draws them
    &[("__NV_DISABLE_EXPLICIT_SYNC", "1"), ("WEBKIT_DMABUF_RENDERER_FORCE_SHM", "1")],
    // the processor draws
    &[("WEBKIT_DISABLE_DMABUF_RENDERER", "1"), ("WEBKIT_DISABLE_COMPOSITING_MODE", "1")],
    // and not over Wayland
    &[("GDK_BACKEND", "x11")],
];
/// A window closed this soon says nothing about the driver.
const SOON: Duration = Duration::from_secs(10);
const VERSION: &str = env!("CARGO_PKG_VERSION");

pub struct Graphics { file: PathBuf, step: usize, began: Instant, up: Cell<bool> }

/// The step to start with, from what the last start left: "version step well|badly". `least`: what this computer is known to need.
fn step(kept: &str, least: usize) -> usize {
    let w: Vec<&str> = kept.split_whitespace().collect();
    let [version, at, how] = w[..] else { return least };
    if version != VERSION { return least; }
    let at = at.parse::<usize>().unwrap_or(0) + usize::from(how == "badly");
    at.clamp(least, STEPS.len() - 1)
}

impl Graphics {
    /// Before there is a second thread, and before anything is drawn.
    pub fn choose(data: &Path) -> Self {
        let set = |k: &str| std::env::var_os(k).is_some_and(|v| !v.is_empty());
        // (NVIDIA's own driver under Wayland is the one that is known for it)
        let least = usize::from(set("WAYLAND_DISPLAY") && Path::new("/proc/driver/nvidia/version").exists());
        let file = data.join("graphics.txt");
        let asked = std::env::var("TUBEHAUS_GRAPHICS").ok().and_then(|s| s.parse::<usize>().ok()).map(|n| n.min(STEPS.len() - 1));
        let step = asked.unwrap_or_else(|| step(&std::fs::read_to_string(&file).unwrap_or_default(), least));
        for &(k, v) in STEPS[..=step].iter().copied().flatten() {
            // what the person has set themselves stays, and X11 needs a server that speaks it
            if set(k) || (k == "GDK_BACKEND" && !set("DISPLAY")) { continue; }
            // SAFETY: this is the only thread so far
            unsafe { std::env::set_var(k, v); }
        }
        if step > 0 { crate::log::log!("[graphics] step {step}"); }
        let me = Self { file, step, began: Instant::now(), up: Cell::new(false) };
        // until a page says otherwise
        me.keep("badly");
        me
    }

    fn keep(&self, how: &str) { let _ = std::fs::write(&self.file, format!("{VERSION} {} {how}", self.step)); }

    /// A page is there.
    pub fn well(&self) { if !self.up.replace(true) { self.keep("well"); } }

    /// Its process keeps ending.
    pub fn badly(&self) { self.up.set(true); self.keep("badly"); }

    /// The window is closed.
    pub fn closed(&self) { if self.began.elapsed() < SOON { self.well(); } }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_start_that_failed_asks_for_less() {
        let of = |s: &str| step(&format!("{VERSION} {s}"), 0);
        assert_eq!([of("0 well"), of("0 badly"), of("1 badly"), of("2 well"), of("3 badly")], [0, 1, 2, 2, 3]);
        assert_eq!((step("", 0), step("", 1), step("0.1 3 well", 0), of("x badly badly"), of("0 well x")), (0, 1, 0, 0, 0));
        assert_eq!(step(&format!("{VERSION} 0 well"), 1), 1);
    }
}

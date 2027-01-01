//! The screen doesn't go dark while a video plays, and the computer doesn't fall asleep while a song does.

/// Asked for by one thread, which keeps it: Windows remembers it by the thread.
#[derive(Default)]
pub struct Awake {
    on: bool,
    /// only sound plays: the computer stays awake, its screen may go dark
    pub dark: bool,
    /// the system's small program that holds it (macOS, Linux) for as long as `cat` runs: until its input is closed, which
    /// happens here, or when this program ends
    #[cfg(not(windows))]
    holder: Option<std::process::Child>,
}

impl Awake {
    pub fn set(&mut self, on: bool) {
        if self.on == on { return; }
        self.on = on;
        self.tell(on);
    }

    #[cfg(windows)]
    fn tell(&mut self, on: bool) {
        #[link(name = "kernel32")]
        extern "system" { fn SetThreadExecutionState(flags: u32) -> u32; }
        const CONTINUOUS: u32 = 0x8000_0000;
        const SYSTEM: u32 = 1;
        const DISPLAY: u32 = 2;
        unsafe { SetThreadExecutionState(if !on { CONTINUOUS } else if self.dark { CONTINUOUS | SYSTEM } else { CONTINUOUS | SYSTEM | DISPLAY }) };
    }

    #[cfg(not(windows))]
    fn tell(&mut self, on: bool) {
        if let Some(mut c) = self.holder.take() { drop(c.stdin.take()); let _ = c.wait(); }
        if !on { return; }
        let mut c = if cfg!(target_os = "macos") {
            let mut c = std::process::Command::new("caffeinate");
            c.args(if self.dark { &["-i", "cat"][..] } else { &["-d", "-i", "cat"][..] });
            c
        } else {
            let mut c = std::process::Command::new("systemd-inhibit");
            c.args([if self.dark { "--what=sleep" } else { "--what=idle" }, "--who=TubeHaus", if self.dark { "--why=Music is playing" } else { "--why=A video is playing" }, "cat"]);
            c
        };
        use std::process::Stdio;
        self.holder = c.stdin(Stdio::piped()).stdout(Stdio::null()).stderr(Stdio::null()).spawn().ok();
    }
}

#[cfg(not(windows))]
impl Drop for Awake {
    fn drop(&mut self) { self.set(false); }
}

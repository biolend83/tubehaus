//! The engine until now (server/, in Python), for what isn't written in Rust yet. It runs beside this program, for it
//! alone; every address `serve` answers itself is one it is no longer asked for.
use std::io::{BufRead, BufReader, Write};
use std::process::{Child, Command, Stdio};

use crate::place::Place;

pub struct Old {
    child: Child,
    pub port: u16,
}

impl Old {
    /// `window`: the port this program answers at, where it asks for videos; `deliver`: the one for SABR streams.
    pub fn start(place: &Place, key: &str, window: u16, deliver: u16) -> std::io::Result<Self> {
        let port = crate::serve::free_port()?;
        let beside = place.files.join(if cfg!(windows) { "py/python.exe" } else { "py/bin/python3" });
        let python = if beside.is_file() { beside } else { if cfg!(windows) { "python" } else { "python3" }.into() };
        let mut c = Command::new(python);
        c.arg(place.files.join("app.py")).arg(port.to_string()).arg(key).arg(place.data.join("library"));
        c.env("PYTHONUTF8", "1").env("PYTHONUNBUFFERED", "1").env("TUBEHAUS_WINDOW", window.to_string()).env("TUBEHAUS_SABR", deliver.to_string());
        // its end of stdin is held open here: when this program ends, however it ends, so does it
        c.stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::piped());
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            c.creation_flags(0x0800_0000); // no console window
        }
        let mut child = c.spawn()?;
        let log = std::sync::Arc::new(std::sync::Mutex::new(std::fs::File::create(place.data.join("log.txt"))?));
        let ends: [Option<Box<dyn std::io::Read + Send>>; 2] =
            [child.stdout.take().map(|o| Box::new(o) as _), child.stderr.take().map(|o| Box::new(o) as _)];
        for out in ends.into_iter().flatten() {
            let log = log.clone();
            std::thread::spawn(move || {
                let mut left = 2_000_000usize;
                for line in BufReader::new(out).lines().map_while(Result::ok) {
                    if left > line.len() {
                        left -= line.len();
                        let _ = writeln!(log.lock().unwrap(), "{line}");
                    }
                }
            });
        }
        Ok(Self { child, port })
    }
}

impl Drop for Old {
    fn drop(&mut self) {
        drop(self.child.stdin.take());
        for _ in 0..30 {
            if matches!(self.child.try_wait(), Ok(Some(_))) {
                return;
            }
            std::thread::sleep(std::time::Duration::from_millis(50));
        }
        let _ = self.child.kill();
    }
}

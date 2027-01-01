//! What the window was doing when it stood still. Everything it does by itself is timed; what takes long enough to be seen is
//! told in the log, with the place in the program where it was begun.
use std::panic::Location;
use std::time::Instant;

/// Longer than this is seen.
const SEEN: u128 = 300;

pub struct Took { file: &'static str, line: u32, since: Instant }

impl Took {
    pub fn at(l: &'static Location<'static>) -> Took { Took { file: l.file(), line: l.line(), since: Instant::now() } }
    pub fn by(name: &'static str) -> Took { Took { file: name, line: 0, since: Instant::now() } }
}

impl Drop for Took {
    fn drop(&mut self) {
        let ms = self.since.elapsed().as_millis();
        if ms < SEEN { return; }
        let file = self.file.rsplit(['/', '\\']).next().unwrap_or(self.file);
        crate::bridge::note(&if self.line > 0 { format!("[window] {ms} ms in {file}:{}", self.line) } else { format!("[window] {ms} ms in {file}") });
    }
}

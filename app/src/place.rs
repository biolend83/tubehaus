//! Where things are: the program's own files, and this person's.
use std::path::{Path, PathBuf};

pub struct Place {
    /// js/, server/ejs/ (app/pack.mjs): beside the program, or where a Mac app and a Linux package have them
    pub files: PathBuf,
    /// the library, and what the window remembers
    pub data: PathBuf,
}

impl Place {
    pub fn find() -> Self {
        let exe = std::env::current_exe().ok().and_then(|p| p.parent().map(Path::to_path_buf)).unwrap_or_default();
        let files = std::env::var_os("TUBEHAUS_FILES").map(PathBuf::from).unwrap_or_else(|| {
            ["", "../Resources", "../share/tubehaus", "../lib/tubehaus"].iter().map(|p| exe.join(p)).find(|p| p.join("js/sabr-lite.js").is_file()).unwrap_or(exe)
        });
        let data = std::env::var_os("TUBEHAUS_DATA").map_or_else(Self::home, PathBuf::from);
        Self { files, data }
    }

    fn home() -> PathBuf {
        let var = |k: &str| std::env::var_os(k).map(PathBuf::from);
        let user = var("HOME").or_else(|| var("USERPROFILE")).unwrap_or_default();
        let base = if cfg!(windows) {
            var("LOCALAPPDATA").unwrap_or(user)
        } else if cfg!(target_os = "macos") {
            user.join("Library/Application Support")
        } else {
            var("XDG_DATA_HOME").unwrap_or_else(|| user.join(".local/share"))
        };
        base.join("TubeHaus Next")
    }
}

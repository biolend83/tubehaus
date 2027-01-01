//! TubeHaus Music as an app of its own, as far as the system is concerned: a shortcut that starts only the music, and on
//! Windows a name and a picture of its own on the taskbar, so it isn't put together with TubeHaus there. The setup makes the
//! same shortcut (../../windows/setup.iss); this is for who carries the program about without one.

/// what the music window starts with
pub const START: &str = "--music";
/// what is said once it is there
pub const MADE: &str = if cfg!(windows) { "TubeHaus Music is on your desktop and in the Start menu now" } else { "TubeHaus Music is among your apps now" };

#[cfg(windows)]
mod system {
    use windows::core::{Interface, HSTRING, PCWSTR};
    use windows::Win32::Foundation::{HWND, PROPERTYKEY};
    use windows::Win32::Storage::EnhancedStorage::{PKEY_AppUserModel_ID, PKEY_AppUserModel_RelaunchCommand, PKEY_AppUserModel_RelaunchDisplayNameResource, PKEY_AppUserModel_RelaunchIconResource};
    use windows::Win32::System::Com::StructuredStorage::PROPVARIANT;
    use windows::Win32::System::Com::{CoCreateInstance, CoInitializeEx, CoTaskMemFree, IPersistFile, CLSCTX_INPROC_SERVER, COINIT_APARTMENTTHREADED};
    use windows::Win32::UI::Shell::PropertiesSystem::{IPropertyStore, SHGetPropertyStoreForWindow};
    use windows::Win32::UI::Shell::{FOLDERID_Desktop, FOLDERID_Programs, IShellLinkW, SHGetKnownFolderPath, ShellLink, KF_FLAG_DEFAULT};

    pub const CAN: bool = true;
    /// (the setup's shortcut says the same: a window and its shortcut belong together by it)
    const NAME: &str = "TubeHaus.Music";
    /// the picture's number in the program (windows/app.rc)
    const PICTURE: i32 = 2;

    fn put(to: &IPropertyStore, key: &PROPERTYKEY, v: &str) -> windows::core::Result<()> { unsafe { to.SetValue(key, &PROPVARIANT::from(v)) } }

    pub fn name(w: &slint::Window) -> bool {
        let Some(h) = crate::playing::handle(w) else { return false };
        if let Err(e) = named(HWND(h as *mut core::ffi::c_void)) { crate::bridge::note(&format!("the music window's name: {e}")); }
        // (named or not: it isn't tried again)
        true
    }

    fn named(h: HWND) -> Result<(), String> {
        let me = std::env::current_exe().map_err(|e| e.to_string())?;
        let me = me.display();
        (|| -> windows::core::Result<()> { unsafe {
            let p: IPropertyStore = SHGetPropertyStoreForWindow(h)?;
            // pinned to the taskbar, this is what it starts
            put(&p, &PKEY_AppUserModel_RelaunchCommand, &format!("\"{me}\" {}", super::START))?;
            put(&p, &PKEY_AppUserModel_RelaunchDisplayNameResource, "TubeHaus Music")?;
            put(&p, &PKEY_AppUserModel_RelaunchIconResource, &format!("{me},-{PICTURE}"))?;
            // (last: with it the others are read)
            put(&p, &PKEY_AppUserModel_ID, NAME)?;
            p.Commit()
        } })().map_err(|e| e.to_string())
    }

    /// On the desktop and in the Start menu. (On a thread of its own.)
    pub fn make() -> Result<(), String> {
        let me = std::env::current_exe().map_err(|e| e.to_string())?;
        let (path, folder) = (HSTRING::from(me.as_path()), HSTRING::from(me.parent().unwrap_or(&me)));
        (|| -> windows::core::Result<()> { unsafe {
            let _ = CoInitializeEx(None, COINIT_APARTMENTTHREADED);
            let l: IShellLinkW = CoCreateInstance(&ShellLink, None, CLSCTX_INPROC_SERVER)?;
            l.SetPath(&path)?;
            l.SetArguments(&HSTRING::from(super::START))?;
            l.SetWorkingDirectory(&folder)?;
            l.SetDescription(&HSTRING::from("TubeHaus Music"))?;
            l.SetIconLocation(&path, -PICTURE)?;
            let p: IPropertyStore = l.cast()?;
            put(&p, &PKEY_AppUserModel_ID, NAME)?;
            p.Commit()?;
            let file: IPersistFile = l.cast()?;
            for at in [&FOLDERID_Programs, &FOLDERID_Desktop] {
                let dir = SHGetKnownFolderPath(at, KF_FLAG_DEFAULT, None)?;
                let said = dir.to_string();
                CoTaskMemFree(Some(dir.0 as *const core::ffi::c_void));
                let to = HSTRING::from(format!("{}\\TubeHaus Music.lnk", said.map_err(|_| windows::core::Error::from_hresult(windows::Win32::Foundation::E_FAIL))?));
                file.Save(PCWSTR(to.as_ptr()), true)?;
            }
            Ok(())
        } })().map_err(|e| e.to_string())
    }
}

#[cfg(all(unix, not(target_os = "macos")))]
mod system {
    use std::path::PathBuf;

    pub const CAN: bool = true;
    pub fn name(_: &slint::Window) -> bool { true }

    /// Among the apps of this person: a .desktop file and its picture.
    pub fn make() -> Result<(), String> {
        let share = std::env::var_os("XDG_DATA_HOME").map(PathBuf::from).filter(|p| p.is_absolute())
            .or_else(|| std::env::var_os("HOME").map(|h| PathBuf::from(h).join(".local/share"))).ok_or("no home")?;
        // (an AppImage is where it lies, not where it is unpacked while it runs)
        let me = std::env::var_os("APPIMAGE").map(PathBuf::from).map_or_else(std::env::current_exe, Ok).map_err(|e| e.to_string())?;
        let (pictures, apps) = (share.join("icons/hicolor/512x512/apps"), share.join("applications"));
        let put = || -> std::io::Result<()> {
            std::fs::create_dir_all(&pictures)?;
            std::fs::create_dir_all(&apps)?;
            std::fs::write(pictures.join("tubehaus-music.png"), include_bytes!("../music.png"))?;
            std::fs::write(apps.join("tubehaus-music.desktop"), super::entry(&me.to_string_lossy()))
        };
        put().map_err(|e| e.to_string())
    }
}

// (on a Mac the Dock holds programs, not the ways to start one)
#[cfg(target_os = "macos")]
mod system {
    pub const CAN: bool = false;
    pub fn name(_: &slint::Window) -> bool { true }
    pub fn make() -> Result<(), String> { Err("not on a Mac".into()) }
}

pub use system::{make, name, CAN};

/// The .desktop file. A path in Exec is quoted, and a few letters in it twice (the Desktop Entry Specification).
#[cfg(any(test, all(unix, not(target_os = "macos"))))]
fn entry(program: &str) -> String {
    let mut p = String::new();
    for c in program.chars() {
        match c { '"' | '`' | '$' => { p.push_str("\\\\"); p.push(c); } '\\' => p.push_str("\\\\\\\\"), '%' => p.push_str("%%"), c => p.push(c) }
    }
    format!("[Desktop Entry]\nType=Application\nName=TubeHaus Music\nComment=Music without ads or an account\nExec=\"{p}\" {START}\nIcon=tubehaus-music\nCategories=AudioVideo;Audio;Player;\n")
}

#[cfg(test)]
mod tests {
    #[test]
    fn a_path_with_odd_letters() {
        assert!(super::entry("/opt/TubeHaus/tubehaus").contains("\nExec=\"/opt/TubeHaus/tubehaus\" --music\n"));
        assert!(super::entry("/home/a $b/100%/t").contains("Exec=\"/home/a \\\\$b/100%%/t\" --music"));
    }
}

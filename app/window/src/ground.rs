//! The window's frame in the colour of the ground the pages lie on, so the title bar and the app are one (Windows 11;
//! Windows 10 knows only light and dark, and the other systems draw their frames as they like).
use crate::Ui;

/// Looked at ten times a second, and only told to the system when the colour or the window is another one.
pub(crate) fn keep(u: &Ui) {
    #[cfg(windows)]
    system::keep(u);
    #[cfg(not(windows))]
    let _ = u;
}

#[cfg(windows)]
mod system {
    use crate::{Theme, Ui};
    use slint::ComponentHandle;
    use std::cell::Cell;
    use windows::Win32::Foundation::HWND;
    use windows::Win32::Graphics::Dwm::{DwmSetWindowAttribute, DWMWA_BORDER_COLOR, DWMWA_CAPTION_COLOR, DWMWA_TEXT_COLOR, DWMWA_USE_IMMERSIVE_DARK_MODE, DWMWINDOWATTRIBUTE};

    /// a window, its ground, the words on it, whether it is dark
    type Told = (isize, u32, u32, bool);
    thread_local! { static TOLD: Cell<[Told; 2]> = const { Cell::new([(0, 0, 0, false); 2]) }; }

    /// (blue, green, red, as Windows counts)
    fn number(c: slint::Color) -> u32 { u32::from(c.red()) | u32::from(c.green()) << 8 | u32::from(c.blue()) << 16 }

    fn set(h: HWND, what: DWMWINDOWATTRIBUTE, v: u32) {
        // (an older Windows doesn't know some of them: its frame stays as it is)
        let _ = unsafe { DwmSetWindowAttribute(h, what, (&v as *const u32).cast(), 4) };
    }

    pub fn keep(u: &Ui) {
        let mut told = TOLD.get();
        let of = |t: Theme, h: Option<isize>| h.map(|h| (h, number(t.get_room()), number(t.get_on_surface()), t.get_dark()));
        let now = [of(u.w.global::<Theme>(), crate::playing::handle(u.w.window())), of(u.music.w.global::<Theme>(), crate::playing::handle(u.music.w.window()))];
        for (old, new) in told.iter_mut().zip(now) {
            let Some(new) = new.filter(|n| n != old) else { continue };
            let h = HWND(new.0 as *mut core::ffi::c_void);
            set(h, DWMWA_USE_IMMERSIVE_DARK_MODE, new.3.into());
            set(h, DWMWA_CAPTION_COLOR, new.1);
            set(h, DWMWA_BORDER_COLOR, new.1);
            set(h, DWMWA_TEXT_COLOR, new.2);
            *old = new;
        }
        TOLD.set(told);
    }
}

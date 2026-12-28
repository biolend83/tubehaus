//! The icon beside the clock. With it the window can be closed and TubeHaus goes on: the sound, the saves, and what it
//! says by itself.
use std::sync::{Arc, Mutex, PoisonError};

use tray_icon::menu::{Menu, MenuEvent, MenuItem, PredefinedMenuItem};
use tray_icon::{Icon, MouseButton, MouseButtonState, TrayIcon, TrayIconBuilder, TrayIconEvent};

/// 32 by 32, red green blue and how solid: the app's icon at that size.
const PICTURE: &[u8; 32 * 32 * 4] = include_bytes!("../windows/tray.rgba");
/// What the menu's lines are, until the page has said them in the person's language.
pub const LINES: [(&str, &str); 4] = [("show", "Open TubeHaus"), ("play", "Play / pause"), ("next", "Next video"), ("quit", "Quit")];

pub struct Tray { _icon: TrayIcon, lines: Vec<MenuItem> }

impl Tray {
    /// `tell` hears the first word of a line that was pressed. On the main thread, once the event loop is there.
    pub fn new(words: &[String], tell: impl Fn(&str) + Send + 'static) -> Result<Self, String> {
        let said = |e: &dyn std::fmt::Display| e.to_string();
        let menu = Menu::new();
        let mut lines = Vec::new();
        for (i, (id, word)) in LINES.iter().enumerate() {
            let line = MenuItem::with_id(*id, words.get(i).map_or(*word, String::as_str), true, None);
            if *id == "quit" { menu.append(&PredefinedMenuItem::separator()).map_err(|e| said(&e))?; }
            menu.append(&line).map_err(|e| said(&e))?;
            lines.push(line);
        }
        let tell = Arc::new(Mutex::new(tell));
        let also = tell.clone();
        MenuEvent::set_event_handler(Some(Arc::new(move |e: MenuEvent| (also.lock().unwrap_or_else(PoisonError::into_inner))(&e.id().0))));
        TrayIconEvent::set_event_handler(Some(move |e: TrayIconEvent| {
            if let TrayIconEvent::Click { button: MouseButton::Left, button_state: MouseButtonState::Up, .. } = e { (tell.lock().unwrap_or_else(PoisonError::into_inner))("show"); }
        }));
        let icon = Icon::from_rgba(PICTURE.to_vec(), 32, 32).map_err(|e| said(&e))?;
        let icon = TrayIconBuilder::new().with_tooltip("TubeHaus").with_icon(icon).with_menu(Box::new(menu)).with_menu_on_left_click(false).build().map_err(|e| said(&e))?;
        Ok(Self { _icon: icon, lines })
    }

    pub fn words(&self, words: &[String]) { for (l, w) in self.lines.iter().zip(words) { l.set_text(w); } }
}

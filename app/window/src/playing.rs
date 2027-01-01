//! The system's own card of what is playing, and the keyboard's media keys, which go the same way: Windows' media controls
//! (WindowsMediaSession.kt), MPRIS over D-Bus on Linux, Now Playing on a Mac (MacMediaControls.kt). A button pressed there
//! does what the player's own does.
use std::time::{Duration, Instant};

use slint::ComponentHandle;

use crate::{with, Ui};

/// What the card shows.
#[derive(Clone, Default, PartialEq, Debug)]
pub struct Card { pub title: String, pub author: String, pub picture: String, pub music: bool, pub playing: bool, pub live: bool, pub len_ms: i64 }

/// What was pressed on it.
#[derive(Clone, Copy, PartialEq, Debug)]
#[allow(dead_code)]
pub enum Press { Play, Pause, Toggle, Stop, Next, Previous, Open, Seek(i64), By(i64) }

#[derive(Default)]
pub struct Playing {
    system: Option<system::Controls>,
    /// it can't be had on this system: not asked for again
    without: bool,
    shown: Option<Card>,
    due: Option<Instant>,
    /// where it was when the card last heard, and when that was
    told: Option<(i64, Instant)>,
    /// the card is the music window's
    of_music: bool,
}

pub fn pressed(p: Press) { let _ = slint::invoke_from_event_loop(move || with(move |u| u.pressed(p))); }

impl Ui {
    /// Four times a second is enough: only a change is told.
    pub fn playing_tick(&mut self) {
        if self.playing.without || self.playing.due.is_some_and(|t| Instant::now() < t) { return; }
        self.playing.due = Some(Instant::now() + Duration::from_millis(250));
        let card = self.card();
        if card.is_none() && self.playing.shown.is_none() { return; }
        let pos = if self.song_front() { self.song_place().0 } else { self.whereabouts().0 };
        // (the card counts on by itself: told again only after a jump)
        let moved = match (&card, self.playing.told) {
            (Some(c), Some((was, at))) => { let there = was + if c.playing { at.elapsed().as_millis() as i64 } else { 0 }; (there - pos).abs() > 1500 }
            _ => true,
        };
        if card == self.playing.shown && (!moved || card.is_none()) { return; }
        // (on Windows the card belongs to a window: to the one that plays)
        let music = card.as_ref().map_or(self.playing.of_music, |c| c.music);
        if cfg!(windows) && music != self.playing.of_music {
            if let Some(mut s) = self.playing.system.take() { let _ = s.show(None, 0, 1.0); }
        }
        self.playing.of_music = music;
        if self.playing.system.is_none() {
            match system::Controls::new(if music { self.music.w.window() } else { self.w.window() }) {
                Ok(c) => self.playing.system = Some(c),
                // (the window isn't there yet: a moment later)
                Err(None) => return,
                Err(Some(e)) => { crate::bridge::note(&format!("media controls: {e}")); self.playing.without = true; return; }
            }
        }
        let speed = if music { 1.0 } else { self.player_speed_now() };
        if let Some(s) = &mut self.playing.system {
            if let Err(e) = s.show(card.as_ref(), pos, speed) { crate::bridge::note(&format!("media controls: {e}")); }
        }
        self.playing.told = card.as_ref().map(|_| (pos, Instant::now()));
        self.playing.shown = card;
    }

    /// The song is what the system's buttons are about, and not the video: it was begun last.
    pub(crate) fn song_front(&self) -> bool { self.music.playing_song && (self.steady.front || self.player.stream().is_none()) }

    pub fn card(&self) -> Option<Card> {
        // (a song is there also while it is waited for: its buttons work)
        if let (true, Some(n)) = (self.song_front(), &self.music.now) {
            return Some(Card { title: n.title.clone(), author: n.artist.clone(), picture: crate::thumbs::https(&crate::music::cover(n)), music: true, playing: self.song_sounds(), live: false, len_ms: self.song_place().1 });
        }
        let (s, st) = (self.player.stream()?, self.player.state());
        if st.ended { return None; }
        Some(Card {
            title: self.title(&self.watch.video.title), author: self.watch.video.author.clone(), picture: format!("https://i.ytimg.com/vi/{}/hqdefault.jpg", s.id),
            music: false, playing: st.playing || st.buffering, live: s.live, len_ms: if s.live { 0 } else { st.len_ms },
        })
    }

    pub(crate) fn pressed(&mut self, p: Press) {
        if self.song_front() {
            let (at, len) = self.song_place();
            match p {
                Press::Open => self.music_open(None),
                Press::Play => self.song_play(true),
                Press::Pause | Press::Stop => self.song_play(false),
                Press::Toggle => self.song_toggle(),
                Press::Next => self.music_next(),
                Press::Previous => self.music_prev(),
                Press::Seek(ms) => self.seek_song(ms.clamp(0, len.max(0))),
                Press::By(ms) => self.seek_song((at + ms).clamp(0, len.max(0))),
            }
            return;
        }
        if p == Press::Open { self.come(); return; }
        if self.player.stream().is_none() { return; }
        let (at, len) = self.whereabouts();
        match p {
            Press::Play => self.player.play(),
            Press::Pause | Press::Stop => self.player.pause(),
            Press::Toggle => self.player.toggle(),
            Press::Next => self.next(),
            Press::Previous => self.previous(),
            Press::Seek(ms) => self.seek_to(ms.clamp(0, len.max(0))),
            Press::By(ms) => self.seek_to((at + ms).clamp(0, len.max(0))),
            Press::Open => {}
        }
    }
}

/// The window, as Windows names it. None: it isn't there yet.
#[cfg(windows)]
pub(crate) fn handle(w: &slint::Window) -> Option<isize> {
    use slint::winit_030::{winit::raw_window_handle::{HasWindowHandle, RawWindowHandle}, WinitWindowAccessor};
    w.with_winit_window(|w| w.window_handle().ok().and_then(|h| match h.as_raw() { RawWindowHandle::Win32(h) => Some(h.hwnd.get()), _ => None })).flatten()
}

// ---------------------------------------------------------------------------------------------- Windows

#[cfg(windows)]
mod system {
    use windows::core::{factory, HSTRING};
    use windows::Foundation::{TypedEventHandler, Uri};
    use windows::Media::{MediaPlaybackStatus, MediaPlaybackType, SystemMediaTransportControls, SystemMediaTransportControlsButton as Button, SystemMediaTransportControlsButtonPressedEventArgs};
    use windows::Storage::Streams::RandomAccessStreamReference;
    use windows::Win32::Foundation::HWND;
    use windows::Win32::System::WinRT::ISystemMediaTransportControlsInterop;

    use super::{pressed, Card, Press};

    /// Told from a thread of its own: Windows answers when it likes, now and then after seconds, and the window stood still
    /// for as long with every video.
    pub struct Controls { to: std::sync::mpsc::Sender<Option<Card>> }

    impl Controls {
        pub fn new(w: &slint::Window) -> Result<Self, Option<String>> {
            let hwnd = super::handle(w).ok_or(None)?;
            let _t = crate::still::Took::by("media controls");
            let mut its = Its::at(HWND(hwnd as *mut core::ffi::c_void)).map_err(|e| Some(e.to_string()))?;
            let (to, from) = std::sync::mpsc::channel::<Option<Card>>();
            std::thread::Builder::new().name("media card".into()).spawn(move || {
                let _ = unsafe { windows::Win32::System::WinRT::RoInitialize(windows::Win32::System::WinRT::RO_INIT_MULTITHREADED) };
                while let Ok(mut c) = from.recv() {
                    // (only what is so now)
                    while let Ok(newer) = from.try_recv() { c = newer; }
                    if let Err(e) = its.tell(c.as_ref()) { crate::bridge::note(&format!("media controls: {e}")); }
                }
            }).map_err(|e| Some(e.to_string()))?;
            Ok(Self { to })
        }

        pub fn show(&mut self, c: Option<&Card>, _: i64, _: f64) -> Result<(), String> { self.to.send(c.cloned()).map_err(|e| e.to_string()) }
    }

    struct Its { to: SystemMediaTransportControls, token: i64, shown: Option<(String, String, String, bool)> }
    // (Windows lets any thread use it)
    unsafe impl Send for Its {}

    impl Its {

        fn at(hwnd: HWND) -> windows::core::Result<Self> {
            let made = factory::<SystemMediaTransportControls, ISystemMediaTransportControlsInterop>()?;
            let to: SystemMediaTransportControls = unsafe { made.GetForWindow(hwnd) }?;
            to.SetIsPlayEnabled(true)?;
            to.SetIsPauseEnabled(true)?;
            to.SetIsStopEnabled(true)?;
            to.SetIsNextEnabled(true)?;
            to.SetIsPreviousEnabled(true)?;
            let token = to.ButtonPressed(&TypedEventHandler::<SystemMediaTransportControls, SystemMediaTransportControlsButtonPressedEventArgs>::new(|_, a| {
                let b = a.ok()?.Button()?;
                let p = if b == Button::Play { Press::Play } else if b == Button::Pause { Press::Pause } else if b == Button::Stop { Press::Stop }
                    else if b == Button::Next { Press::Next } else if b == Button::Previous { Press::Previous } else { return Ok(()) };
                pressed(p);
                Ok(())
            }))?;
            Ok(Self { to, token, shown: None })
        }

        fn tell(&mut self, c: Option<&Card>) -> windows::core::Result<()> {
            let up = self.to.DisplayUpdater()?;
            let Some(c) = c else {
                self.shown = None;
                up.ClearAll()?;
                up.Update()?;
                self.to.SetPlaybackStatus(MediaPlaybackStatus::Closed)?;
                return self.to.SetIsEnabled(false);
            };
            self.to.SetIsEnabled(true)?;
            let what = (c.title.clone(), c.author.clone(), c.picture.clone(), c.music);
            if self.shown.as_ref() != Some(&what) {
                up.ClearAll()?;
                if c.music {
                    up.SetType(MediaPlaybackType::Music)?;
                    let m = up.MusicProperties()?;
                    m.SetTitle(&HSTRING::from(&c.title))?;
                    m.SetArtist(&HSTRING::from(&c.author))?;
                } else {
                    up.SetType(MediaPlaybackType::Video)?;
                    let v = up.VideoProperties()?;
                    v.SetTitle(&HSTRING::from(&c.title))?;
                    v.SetSubtitle(&HSTRING::from(&c.author))?;
                }
                // (a picture that can't be had is no reason to show nothing)
                if let Ok(p) = Uri::CreateUri(&HSTRING::from(&c.picture)).and_then(|u| RandomAccessStreamReference::CreateFromUri(&u)) { let _ = up.SetThumbnail(&p); }
                up.Update()?;
                self.shown = Some(what);
            }
            self.to.SetPlaybackStatus(if c.playing { MediaPlaybackStatus::Playing } else { MediaPlaybackStatus::Paused })
        }
    }

    impl Drop for Its {
        fn drop(&mut self) {
            let _ = self.to.RemoveButtonPressed(self.token);
            let _ = self.tell(None);
        }
    }
}

// ---------------------------------------------------------------------------------------------- Linux

/// MPRIS (org.mpris.MediaPlayer2), spoken over a socket to the session's D-Bus: what the desktop's card, `playerctl` and the
/// media keys of GNOME and KDE ask for. Only the few messages that takes, so no library is needed for it.
#[cfg(all(unix, not(target_os = "macos")))]
mod system {
    use std::io::{Read, Write};
    use std::os::unix::net::UnixStream;
    use std::sync::{Arc, Mutex, PoisonError};
    use std::time::{Duration, Instant};

    use super::bus::{Msg, Out, Val};
    use super::{pressed, Card, Press};

    #[derive(Default)]
    struct Now { card: Option<Card>, pos: i64, at: Option<Instant>, speed: f64, n: u64 }

    pub struct Controls { to: Arc<Mutex<UnixStream>>, now: Arc<Mutex<Now>> }

    const PATH: &str = "/org/mpris/MediaPlayer2";
    const PLAYER: &str = "org.mpris.MediaPlayer2.Player";
    const ROOT: &str = "org.mpris.MediaPlayer2";
    const PROPS: &str = "org.freedesktop.DBus.Properties";

    fn sent(to: &Arc<Mutex<UnixStream>>, m: &Out) -> std::io::Result<()> { to.lock().unwrap_or_else(PoisonError::into_inner).write_all(&m.bytes()) }

    /// The socket of this session, and who we are said to it.
    fn connect() -> std::io::Result<UnixStream> {
        let bad = |s: &str| std::io::Error::other(s.to_owned());
        let at = std::env::var("DBUS_SESSION_BUS_ADDRESS").ok().or_else(|| std::env::var("XDG_RUNTIME_DIR").ok().map(|d| format!("unix:path={d}/bus"))).ok_or_else(|| bad("no session bus"))?;
        let parts = at.split(';').filter_map(|a| a.strip_prefix("unix:")).flat_map(|a| a.split(',').filter_map(|p| p.split_once('=')).map(|(k, v)| (k.to_owned(), v.to_owned())).collect::<Vec<_>>());
        let mut s = None;
        for (k, v) in parts {
            s = match k.as_str() {
                "path" => UnixStream::connect(&v).ok(),
                #[cfg(target_os = "linux")]
                "abstract" => {
                    use std::os::linux::net::SocketAddrExt;
                    std::os::unix::net::SocketAddr::from_abstract_name(v.as_bytes()).and_then(|a| UnixStream::connect_addr(&a)).ok()
                }
                _ => None,
            };
            if s.is_some() { break; }
        }
        let mut s = s.ok_or_else(|| bad("the session bus doesn't answer"))?;
        s.set_read_timeout(Some(Duration::from_secs(3)))?;
        extern "C" { fn getuid() -> u32; }
        let uid: String = unsafe { getuid() }.to_string().bytes().map(|b| format!("{b:02x}")).collect();
        s.write_all(format!("\0AUTH EXTERNAL {uid}\r\n").as_bytes())?;
        let (mut said, mut b) = (Vec::new(), [0u8; 1]);
        while !said.ends_with(b"\r\n") { s.read_exact(&mut b)?; said.push(b[0]); if said.len() > 1000 { return Err(bad("not a bus")); } }
        if !said.starts_with(b"OK") { return Err(bad("the session bus said no")); }
        s.write_all(b"BEGIN\r\n")?;
        s.set_read_timeout(None)?;
        Ok(s)
    }

    impl Controls {
        pub fn new(_: &slint::Window) -> Result<Self, Option<String>> { Self::begin().map_err(|e| Some(e.to_string())) }

        fn begin() -> std::io::Result<Self> {
            let s = connect()?;
            let mut from = s.try_clone()?;
            let me = Self { to: Arc::new(Mutex::new(s)), now: Arc::default() };
            let bus = |name: &str| Out::call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", name);
            sent(&me.to, &bus("Hello"))?;
            // (a second window's has a name of its own)
            sent(&me.to, &bus("RequestName").with(&[Val::S(format!("{ROOT}.tubehaus.instance{}", std::process::id())), Val::U(4)]))?;
            let (to, now) = (me.to.clone(), me.now.clone());
            std::thread::Builder::new().name("mpris".into()).spawn(move || while let Ok(m) = Msg::read(&mut from) {
                if m.kind != 1 { continue; }
                let a = answer(&m, &now);
                if m.quiet { continue; }
                if sent(&to, &a).is_err() { return; }
            })?;
            Ok(me)
        }

        pub fn show(&mut self, c: Option<&Card>, pos: i64, speed: f64) -> Result<(), String> {
            let (changed, all, jumped) = {
                let mut n = self.now.lock().unwrap_or_else(PoisonError::into_inner);
                let changed = n.card.as_ref() != c;
                if n.card.as_ref().map(|x| &x.title) != c.map(|x| &x.title) { n.n += 1; }
                n.card = c.cloned();
                n.pos = pos;
                n.at = Some(Instant::now());
                n.speed = speed;
                (changed, player(&n), !changed)
            };
            let r = if changed {
                // (where it is isn't among what is said to have changed: it is asked for)
                let said: Vec<(String, Val)> = all.into_iter().filter(|(k, _)| k != "Position").collect();
                sent(&self.to, &Out::signal(PATH, PROPS, "PropertiesChanged").with(&[Val::S(PLAYER.into()), Val::Dict(said), Val::Strs(vec![])]))
            } else if jumped { sent(&self.to, &Out::signal(PATH, PLAYER, "Seeked").with(&[Val::X(pos * 1000)])) } else { Ok(()) };
            r.map_err(|e| e.to_string())
        }
    }

    impl Drop for Controls {
        // (the thread's read ends with it, and the bus lets go of the name)
        fn drop(&mut self) { let _ = self.to.lock().unwrap_or_else(PoisonError::into_inner).shutdown(std::net::Shutdown::Both); }
    }

    fn root() -> Vec<(String, Val)> {
        vec![("CanQuit".into(), Val::B(false)), ("CanRaise".into(), Val::B(true)), ("HasTrackList".into(), Val::B(false)), ("Identity".into(), Val::S("TubeHaus".into())),
            ("DesktopEntry".into(), Val::S("tubehaus".into())), ("SupportedUriSchemes".into(), Val::Strs(vec![])), ("SupportedMimeTypes".into(), Val::Strs(vec![]))]
    }

    fn player(n: &Now) -> Vec<(String, Val)> {
        let there = n.card.is_some();
        let c = n.card.clone().unwrap_or_default();
        let pos = n.pos + if c.playing { n.at.map_or(0, |t| (t.elapsed().as_millis() as f64 * n.speed) as i64) } else { 0 };
        let mut meta = vec![("mpris:trackid".to_owned(), Val::O(if there { format!("{PATH}/track{}", n.n) } else { format!("{PATH}/TrackList/NoTrack") }))];
        if there {
            meta.push(("xesam:title".into(), Val::S(c.title.clone())));
            meta.push(("xesam:artist".into(), Val::Strs(vec![c.author.clone()])));
            if !c.picture.is_empty() { meta.push(("mpris:artUrl".into(), Val::S(c.picture.clone()))); }
            if c.len_ms > 0 { meta.push(("mpris:length".into(), Val::X(c.len_ms * 1000))); }
        }
        vec![
            ("PlaybackStatus".into(), Val::S(if !there { "Stopped" } else if c.playing { "Playing" } else { "Paused" }.into())), ("Metadata".into(), Val::Dict(meta)),
            ("Position".into(), Val::X(pos.max(0) * 1000)), ("Rate".into(), Val::D(1.0)), ("MinimumRate".into(), Val::D(1.0)), ("MaximumRate".into(), Val::D(1.0)), ("Volume".into(), Val::D(1.0)),
            ("CanControl".into(), Val::B(true)), ("CanPlay".into(), Val::B(there)), ("CanPause".into(), Val::B(there)), ("CanGoNext".into(), Val::B(there)), ("CanGoPrevious".into(), Val::B(there)),
            ("CanSeek".into(), Val::B(there && !c.live)),
        ]
    }

    const WAYS: &str = "<!DOCTYPE node PUBLIC \"-//freedesktop//DTD D-BUS Object Introspection 1.0//EN\" \"http://www.freedesktop.org/standards/dbus/1.0/introspect.dtd\"><node>\
        <interface name=\"org.mpris.MediaPlayer2\"><method name=\"Raise\"/><method name=\"Quit\"/><property name=\"Identity\" type=\"s\" access=\"read\"/><property name=\"CanRaise\" type=\"b\" access=\"read\"/></interface>\
        <interface name=\"org.mpris.MediaPlayer2.Player\"><method name=\"Play\"/><method name=\"Pause\"/><method name=\"PlayPause\"/><method name=\"Stop\"/><method name=\"Next\"/><method name=\"Previous\"/>\
        <method name=\"Seek\"><arg type=\"x\" direction=\"in\"/></method><method name=\"SetPosition\"><arg type=\"o\" direction=\"in\"/><arg type=\"x\" direction=\"in\"/></method>\
        <property name=\"PlaybackStatus\" type=\"s\" access=\"read\"/><property name=\"Metadata\" type=\"a{sv}\" access=\"read\"/><property name=\"Position\" type=\"x\" access=\"read\"/></interface></node>";

    /// What a message asks for, done or told.
    fn answer(m: &Msg, now: &Arc<Mutex<Now>>) -> Out {
        let done = || Out::reply(m);
        let all = |of: &str| if of == ROOT { root() } else { player(&now.lock().unwrap_or_else(PoisonError::into_inner)) };
        match (m.of.as_str(), m.name.as_str()) {
            ("org.freedesktop.DBus.Introspectable", _) => done().with(&[Val::S(WAYS.into())]),
            ("org.freedesktop.DBus.Peer", _) => done(),
            (PROPS, "GetAll") => { let of = m.text(0); done().with(&[Val::Dict(all(&of))]) }
            (PROPS, "Get") => {
                let (of, name) = (m.text(0), m.text(1));
                match all(&of).into_iter().find(|(k, _)| *k == name) { Some((_, v)) => done().with(&[Val::V(Box::new(v))]), None => Out::refuse(m, "org.freedesktop.DBus.Error.UnknownProperty") }
            }
            (PROPS, "Set") => done(),
            (_, "Raise") => { pressed(Press::Open); done() }
            (_, "Quit") => done(),
            (_, n) => {
                let p = match n {
                    "Play" => Press::Play, "Pause" => Press::Pause, "PlayPause" => Press::Toggle, "Stop" => Press::Stop, "Next" => Press::Next, "Previous" => Press::Previous,
                    "Seek" => Press::By(m.long(0) / 1000),
                    "SetPosition" => Press::Seek(m.long(1) / 1000),
                    _ => return Out::refuse(m, "org.freedesktop.DBus.Error.UnknownMethod"),
                };
                pressed(p);
                done()
            }
        }
    }
}

/// D-Bus messages as they are on the wire: only the kinds of values MPRIS has.
#[cfg(any(test, all(unix, not(target_os = "macos"))))]
#[allow(dead_code)]
mod bus {
    use std::io::{Error, ErrorKind, Read, Result};
    use std::sync::atomic::{AtomicU32, Ordering};

    #[derive(Clone, Debug, PartialEq)]
    pub enum Val { B(bool), U(u32), X(i64), D(f64), S(String), O(String), Strs(Vec<String>), V(Box<Val>), Dict(Vec<(String, Val)>) }

    impl Val {
        fn sign(&self) -> &'static str {
            match self { Val::B(_) => "b", Val::U(_) => "u", Val::X(_) => "x", Val::D(_) => "d", Val::S(_) => "s", Val::O(_) => "o", Val::Strs(_) => "as", Val::V(_) => "v", Val::Dict(_) => "a{sv}" }
        }
        fn put(&self, b: &mut Vec<u8>) {
            match self {
                Val::B(x) => { pad(b, 4); b.extend(u32::from(*x).to_le_bytes()); }
                Val::U(x) => { pad(b, 4); b.extend(x.to_le_bytes()); }
                Val::X(x) => { pad(b, 8); b.extend(x.to_le_bytes()); }
                Val::D(x) => { pad(b, 8); b.extend(x.to_le_bytes()); }
                Val::S(s) | Val::O(s) => text(b, s),
                Val::Strs(all) => list(b, 4, |b| for s in all { text(b, s); }),
                Val::V(v) => variant(b, v),
                Val::Dict(all) => list(b, 8, |b| for (k, v) in all { pad(b, 8); text(b, k); variant(b, v); }),
            }
        }
    }

    fn pad(b: &mut Vec<u8>, to: usize) { while b.len() % to != 0 { b.push(0); } }
    fn text(b: &mut Vec<u8>, s: &str) { pad(b, 4); let s = s.replace('\0', ""); b.extend((s.len() as u32).to_le_bytes()); b.extend(s.as_bytes()); b.push(0); }
    fn sign(b: &mut Vec<u8>, s: &str) { b.push(s.len() as u8); b.extend(s.as_bytes()); b.push(0); }
    fn variant(b: &mut Vec<u8>, v: &Val) { sign(b, v.sign()); v.put(b); }
    /// Its length goes in front, counted from its first entry (which starts at a multiple of `at`).
    fn list(b: &mut Vec<u8>, at: usize, f: impl FnOnce(&mut Vec<u8>)) {
        pad(b, 4);
        let len = b.len();
        b.extend([0; 4]);
        pad(b, at);
        let from = b.len();
        f(b);
        let n = (b.len() - from) as u32;
        b[len..len + 4].copy_from_slice(&n.to_le_bytes());
    }

    /// One to be sent.
    pub struct Out { kind: u8, heads: Vec<(u8, Val, bool)>, body: Vec<Val> }

    impl Out {
        fn new(kind: u8, heads: Vec<(u8, Val)>) -> Self { Self { kind, heads: heads.into_iter().map(|(k, v)| (k, v, false)).collect(), body: vec![] } }
        pub fn call(to: &str, path: &str, of: &str, name: &str) -> Self { Self::new(1, vec![(1, Val::O(path.into())), (2, Val::S(of.into())), (3, Val::S(name.into())), (6, Val::S(to.into()))]) }
        pub fn signal(path: &str, of: &str, name: &str) -> Self { Self::new(4, vec![(1, Val::O(path.into())), (2, Val::S(of.into())), (3, Val::S(name.into()))]) }
        pub fn reply(m: &Msg) -> Self { Self::new(2, vec![(5, Val::U(m.serial)), (6, Val::S(m.from.clone()))]) }
        pub fn refuse(m: &Msg, name: &str) -> Self { Self::new(3, vec![(4, Val::S(name.into())), (5, Val::U(m.serial)), (6, Val::S(m.from.clone()))]) }
        pub fn with(mut self, all: &[Val]) -> Self { self.body = all.to_vec(); self }

        pub fn bytes(&self) -> Vec<u8> {
            static SERIAL: AtomicU32 = AtomicU32::new(1);
            let mut body = Vec::new();
            for v in &self.body { v.put(&mut body); }
            let mut b = vec![b'l', self.kind, 0, 1];
            b.extend((body.len() as u32).to_le_bytes());
            b.extend(SERIAL.fetch_add(1, Ordering::Relaxed).to_le_bytes());
            list(&mut b, 8, |b| {
                for (k, v, _) in &self.heads { pad(b, 8); b.push(*k); variant(b, v); }
                if !self.body.is_empty() { pad(b, 8); b.push(8); sign(b, "g"); sign(b, &self.body.iter().map(Val::sign).collect::<String>()); }
            });
            pad(&mut b, 8);
            b.extend(body);
            b
        }
    }

    /// One that came.
    #[derive(Default, Debug)]
    pub struct Msg { pub kind: u8, pub quiet: bool, pub serial: u32, pub of: String, pub name: String, pub from: String, args: Vec<Val> }

    struct At<'a> { b: &'a [u8], i: usize, big: bool }

    impl At<'_> {
        fn to(&mut self, n: usize) { while self.i % n != 0 { self.i += 1; } }
        fn take(&mut self, n: usize) -> Option<&[u8]> { let r = self.b.get(self.i..self.i.checked_add(n)?)?; self.i += n; Some(r) }
        fn u32(&mut self) -> Option<u32> { self.to(4); let big = self.big; let a: [u8; 4] = self.take(4)?.try_into().ok()?; Some(if big { u32::from_be_bytes(a) } else { u32::from_le_bytes(a) }) }
        fn i64(&mut self) -> Option<i64> { self.to(8); let big = self.big; let a: [u8; 8] = self.take(8)?.try_into().ok()?; Some(if big { i64::from_be_bytes(a) } else { i64::from_le_bytes(a) }) }
        fn text(&mut self) -> Option<String> { let n = self.u32()? as usize; let s = String::from_utf8_lossy(self.take(n)?).into_owned(); self.take(1)?; Some(s) }
        fn sign(&mut self) -> Option<String> { let n = self.take(1)?[0] as usize; let s = String::from_utf8_lossy(self.take(n)?).into_owned(); self.take(1)?; Some(s) }
        /// None: a kind of value nobody sends a player.
        fn val(&mut self, sign: &str) -> Option<Val> {
            Some(match sign {
                "s" => Val::S(self.text()?), "o" => Val::O(self.text()?), "g" => Val::S(self.sign()?), "u" | "i" => Val::U(self.u32()?), "b" => Val::B(self.u32()? != 0),
                "x" | "t" => Val::X(self.i64()?), "d" => Val::D(f64::from_bits(self.i64()? as u64)),
                "v" => { let s = self.sign()?; Val::V(Box::new(self.val(&s)?)) }
                _ => return None,
            })
        }
    }

    impl Msg {
        pub fn text(&self, i: usize) -> String { match self.args.get(i) { Some(Val::S(s) | Val::O(s)) => s.clone(), _ => String::new() } }
        pub fn long(&self, i: usize) -> i64 { match self.args.get(i) { Some(Val::X(n)) => *n, _ => 0 } }

        pub fn read(from: &mut impl Read) -> Result<Self> {
            let bad = || Error::new(ErrorKind::InvalidData, "not a message");
            let mut head = [0u8; 16];
            from.read_exact(&mut head)?;
            let big = head[0] == b'B';
            let n = |i: usize| { let a = [head[i], head[i + 1], head[i + 2], head[i + 3]]; if big { u32::from_be_bytes(a) } else { u32::from_le_bytes(a) } };
            let (body, serial, fields) = (n(4) as usize, n(8), n(12) as usize);
            if body > 1 << 24 || fields > 1 << 20 { return Err(bad()); }
            let mut b = vec![0u8; (fields + 7) / 8 * 8 + body];
            from.read_exact(&mut b)?;
            let mut m = Msg { kind: head[1], quiet: head[2] & 1 != 0, serial, ..Default::default() };
            let mut signs = String::new();
            // (counted from the message's start, 16 bytes in: the same multiples of 8)
            let mut at = At { b: &b, i: 0, big };
            while at.i < fields {
                at.to(8);
                let Some(k) = at.take(1).map(|x| x[0]) else { break };
                let s = at.sign().ok_or_else(bad)?;
                let v = at.val(&s).ok_or_else(bad)?;
                match (k, v) { (2, Val::S(s)) => m.of = s, (3, Val::S(s)) => m.name = s, (7, Val::S(s)) => m.from = s, (8, Val::S(s)) => signs = s, _ => {} }
            }
            let mut at = At { b: &b[(fields + 7) / 8 * 8..], i: 0, big };
            for c in signs.chars() { match at.val(c.encode_utf8(&mut [0; 4])) { Some(v) => m.args.push(v), None => break } }
            Ok(m)
        }
    }

    #[cfg(test)]
    mod tests {
        use super::*;

        #[test]
        fn a_message_and_back() {
            let b = Out::call("org.x", "/org/x", "org.x.Y", "Get").with(&[Val::S("one".into()), Val::X(-5), Val::V(Box::new(Val::B(true)))]).bytes();
            let m = Msg::read(&mut &b[..]).unwrap();
            assert_eq!((m.kind, m.of.as_str(), m.name.as_str(), m.text(0).as_str(), m.long(1)), (1, "org.x.Y", "Get", "one", -5));
            assert_eq!(m.args[2], Val::V(Box::new(Val::B(true))));
            // what is longer than it says, or cut off, is no message
            assert!(Msg::read(&mut &b[..b.len() - 1]).is_err());
        }

        #[test]
        fn a_list_counts_from_its_first_entry() {
            let mut b = Vec::new();
            Val::Dict(vec![("a".into(), Val::U(1))]).put(&mut b);
            // 4 of length, 4 to a multiple of 8, then "a", the kind and the number
            assert_eq!(u32::from_le_bytes([b[0], b[1], b[2], b[3]]) as usize, b.len() - 8);
        }
    }
}

// ---------------------------------------------------------------------------------------------- macOS

/// Now Playing and the media keys (MPNowPlayingInfoCenter, MPRemoteCommandCenter), asked for by name through the Objective-C
/// runtime, which every Mac has.
#[cfg(target_os = "macos")]
#[allow(non_upper_case_globals)]
mod system {
    use std::ffi::{c_char, c_void, CString};
    use std::sync::Once;

    use super::{pressed, Card, Press};

    type Id = *mut c_void;
    type Sel = *const c_void;

    #[link(name = "objc")]
    extern "C" {
        fn objc_getClass(name: *const c_char) -> Id;
        fn sel_registerName(name: *const c_char) -> Sel;
        fn objc_msgSend();
        fn objc_allocateClassPair(of: Id, name: *const c_char, extra: usize) -> Id;
        fn objc_registerClassPair(class: Id);
        fn class_addMethod(class: Id, name: Sel, f: *const c_void, types: *const c_char) -> i8;
        fn objc_autoreleasePoolPush() -> *mut c_void;
        fn objc_autoreleasePoolPop(pool: *mut c_void);
    }
    #[link(name = "Foundation", kind = "framework")]
    extern "C" {}
    #[link(name = "MediaPlayer", kind = "framework")]
    extern "C" {
        static MPMediaItemPropertyTitle: Id;
        static MPMediaItemPropertyArtist: Id;
        static MPMediaItemPropertyPlaybackDuration: Id;
        static MPNowPlayingInfoPropertyElapsedPlaybackTime: Id;
        static MPNowPlayingInfoPropertyPlaybackRate: Id;
        static MPNowPlayingInfoPropertyIsLiveStream: Id;
    }

    fn sel(name: &str) -> Sel { let n = CString::new(name).unwrap_or_default(); unsafe { sel_registerName(n.as_ptr()) } }
    fn class(name: &str) -> Id { let n = CString::new(name).unwrap_or_default(); unsafe { objc_getClass(n.as_ptr()) } }

    // (objc_msgSend is called as the function the method is: each with its own arguments)
    unsafe fn ask(to: Id, name: &str) -> Id { let f: unsafe extern "C" fn(Id, Sel) -> Id = std::mem::transmute(objc_msgSend as *const c_void); f(to, sel(name)) }
    unsafe fn ask1(to: Id, name: &str, a: Id) -> Id { let f: unsafe extern "C" fn(Id, Sel, Id) -> Id = std::mem::transmute(objc_msgSend as *const c_void); f(to, sel(name), a) }
    unsafe fn ask2(to: Id, name: &str, a: Id, b: Id) -> Id { let f: unsafe extern "C" fn(Id, Sel, Id, Id) -> Id = std::mem::transmute(objc_msgSend as *const c_void); f(to, sel(name), a, b) }
    unsafe fn ask_sel(to: Id, name: &str, a: Id, b: Sel) { let f: unsafe extern "C" fn(Id, Sel, Id, Sel) = std::mem::transmute(objc_msgSend as *const c_void); f(to, sel(name), a, b) }
    unsafe fn number(x: f64) -> Id { let f: unsafe extern "C" fn(Id, Sel, f64) -> Id = std::mem::transmute(objc_msgSend as *const c_void); f(class("NSNumber"), sel("numberWithDouble:"), x) }
    unsafe fn text(s: &str) -> Id { let c = CString::new(s.replace('\0', "")).unwrap_or_default(); let f: unsafe extern "C" fn(Id, Sel, *const c_char) -> Id = std::mem::transmute(objc_msgSend as *const c_void); f(class("NSString"), sel("stringWithUTF8String:"), c.as_ptr()) }
    unsafe fn state(to: Id, n: u64) { let f: unsafe extern "C" fn(Id, Sel, u64) = std::mem::transmute(objc_msgSend as *const c_void); f(to, sel("setPlaybackState:"), n) }

    extern "C" fn on_play(_: Id, _: Sel, _: Id) -> i64 { pressed(Press::Play); 0 }
    extern "C" fn on_pause(_: Id, _: Sel, _: Id) -> i64 { pressed(Press::Pause); 0 }
    extern "C" fn on_toggle(_: Id, _: Sel, _: Id) -> i64 { pressed(Press::Toggle); 0 }
    extern "C" fn on_next(_: Id, _: Sel, _: Id) -> i64 { pressed(Press::Next); 0 }
    extern "C" fn on_previous(_: Id, _: Sel, _: Id) -> i64 { pressed(Press::Previous); 0 }
    extern "C" fn on_place(_: Id, _: Sel, e: Id) -> i64 {
        let f: unsafe extern "C" fn(Id, Sel) -> f64 = unsafe { std::mem::transmute(objc_msgSend as *const c_void) };
        pressed(Press::Seek((unsafe { f(e, sel("positionTime")) } * 1000.0) as i64));
        0
    }

    /// The system's buttons, each to its own function. Once: they are the program's, not the window's.
    fn listen() {
        static ONCE: Once = Once::new();
        ONCE.call_once(|| unsafe {
            let name = CString::new("TubeHausMediaButtons").unwrap_or_default();
            let made = objc_allocateClassPair(class("NSObject"), name.as_ptr(), 0);
            if made.is_null() { return; }
            let all: [(&str, &str, extern "C" fn(Id, Sel, Id) -> i64); 6] = [
                ("playCommand", "thPlay:", on_play), ("pauseCommand", "thPause:", on_pause), ("togglePlayPauseCommand", "thToggle:", on_toggle),
                ("nextTrackCommand", "thNext:", on_next), ("previousTrackCommand", "thPrevious:", on_previous), ("changePlaybackPositionCommand", "thPlace:", on_place),
            ];
            let types = CString::new("q@:@").unwrap_or_default();
            for (_, s, f) in &all { class_addMethod(made, sel(s), *f as *const c_void, types.as_ptr()); }
            objc_registerClassPair(made);
            let me = ask(made, "new");
            let centre = ask(class("MPRemoteCommandCenter"), "sharedCommandCenter");
            if centre.is_null() { return; }
            for (c, s, _) in &all { ask_sel(ask(centre, c), "addTarget:action:", me, sel(s)); }
        });
    }

    pub struct Controls;

    impl Controls {
        pub fn new(_: &slint::Window) -> Result<Self, Option<String>> {
            if class("MPNowPlayingInfoCenter").is_null() { return Err(Some("not on this Mac".into())); }
            listen();
            Ok(Self)
        }

        pub fn show(&mut self, c: Option<&Card>, pos: i64, speed: f64) -> Result<(), String> {
            unsafe {
                let pool = objc_autoreleasePoolPush();
                let centre = ask(class("MPNowPlayingInfoCenter"), "defaultCenter");
                if let Some(c) = c {
                    let d = ask(class("NSMutableDictionary"), "dictionary");
                    let put = |k: Id, v: Id| { ask2(d, "setObject:forKey:", v, k); };
                    put(MPMediaItemPropertyTitle, text(&c.title));
                    put(MPMediaItemPropertyArtist, text(&c.author));
                    if c.len_ms > 0 { put(MPMediaItemPropertyPlaybackDuration, number(c.len_ms as f64 / 1000.0)); }
                    if c.live { put(MPNowPlayingInfoPropertyIsLiveStream, number(1.0)); }
                    put(MPNowPlayingInfoPropertyElapsedPlaybackTime, number(pos as f64 / 1000.0));
                    put(MPNowPlayingInfoPropertyPlaybackRate, number(if c.playing { speed } else { 0.0 }));
                    ask1(centre, "setNowPlayingInfo:", d);
                    // 1 playing, 2 paused, 3 stopped
                    state(centre, if c.playing { 1 } else { 2 });
                } else {
                    ask1(centre, "setNowPlayingInfo:", std::ptr::null_mut());
                    state(centre, 3);
                }
                objc_autoreleasePoolPop(pool);
            }
            Ok(())
        }
    }

    impl Drop for Controls { fn drop(&mut self) { let _ = self.show(None, 0, 1.0); } }
}

#[cfg(not(any(windows, unix)))]
mod system {
    pub struct Controls;
    impl Controls {
        pub fn new(_: &slint::Window) -> Result<Self, Option<String>> { Err(Some("not on this system".into())) }
        pub fn show(&mut self, _: Option<&super::Card>, _: i64, _: f64) -> Result<(), String> { Ok(()) }
    }
}

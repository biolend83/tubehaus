//! The music tab, after MusicScreens.kt and MusicPages.kt: Home (Quick picks from the last song, Listen again,
//! Liked songs, the albums and artists opened), search, the library, an album, an artist, and Now playing with
//! its lyrics and queue. Songs play as sound only (Settings → Music), one after the other, then as a radio.

use std::sync::Arc;

use serde_json::{json, Value};
use slint::{ComponentHandle, Image, Model, ModelRc, VecModel};

use crate::models::*;
use crate::pages::{opt, shuffle_vec, AskFor, Menu};
use crate::{bg, dur, engine, tr, trs, with, AppWindow, Img, Screen, Slot, Ui};
use crate::{CardItem, LyricLine, Music, MusicSection, SongItem};

#[derive(Default)]
pub struct MusicState {
    pub now: Option<Song>,
    pub playing_song: bool,
    pub queue: Vec<Song>,
    pub at: usize,
    pub shuffle: bool,
    /// 0 off, 1 the whole queue, 2 this song
    pub repeat: i32,
    pub radio: bool,
    /// the lyrics: ms (-1 when not timed), line
    pub lyrics: Vec<(i64, String)>,
    pub lyric_at: i32,
    /// the page's songs and cards, as the sections cut them
    pub songs: Vec<Song>,
    pub cards: Vec<Card>,
    pub sections: Vec<(String, usize, usize)>,
    pub radio_id: String,
    pub gen: u64,
}

fn model<T: Clone + 'static>(v: Vec<T>) -> ModelRc<T> { ModelRc::new(VecModel::from(v)) }

fn songs_of(v: &Value) -> Vec<Song> { serde_json::from_value(v.clone()).unwrap_or_default() }
fn cards_of(v: &Value) -> Vec<Card> { serde_json::from_value(v.clone()).unwrap_or_default() }
fn metas_songs(v: &Value) -> Vec<Song> { v.as_array().map(|a| a.iter().map(Song::from_meta).collect()).unwrap_or_default() }

/// the page being built: sections over one list of songs and one of cards
#[derive(Default)]
struct Build {
    songs: Vec<Song>,
    cards: Vec<Card>,
    sections: Vec<MusicSection>,
}

impl Build {
    fn songs(&mut self, kind: &str, title: &str, note: &str, s: Vec<Song>) {
        if s.is_empty() { return; }
        self.sections.push(MusicSection { kind: kind.into(), title: title.into(), note: note.into(), start: self.songs.len() as i32, count: s.len() as i32, actions: "".into() });
        self.songs.extend(s);
    }
    fn cards(&mut self, title: &str, c: Vec<Card>) {
        if c.is_empty() { return; }
        self.sections.push(MusicSection { kind: "cards".into(), title: title.into(), note: "".into(), start: self.cards.len() as i32, count: c.len() as i32, actions: "".into() });
        self.cards.extend(c);
    }
    fn plain(&mut self, kind: &str, title: &str, note: &str) {
        self.sections.push(MusicSection { kind: kind.into(), title: title.into(), note: note.into(), start: 0, count: 0, actions: "".into() });
    }
}

impl Ui {
    fn liked_song(&self, id: &str) -> bool {
        self.music_data["liked"].as_array().map(|a| a.iter().any(|s| s["id"].as_str() == Some(id))).unwrap_or(false)
    }

    fn song_item(&self, s: &Song, number: i32) -> SongItem {
        let mut line = vec![];
        if !s.artist.is_empty() { line.push(s.artist.clone()); }
        if !s.album.is_empty() { line.push(s.album.clone()); }
        if s.length_sec > 0 { line.push(dur(s.length_sec)); }
        SongItem {
            id: s.id.clone().into(), title: s.title.clone().into(), line: line.join(" · ").into(), cover: Image::default(),
            liked: self.liked_song(&s.id), playing: self.music.playing_song && self.music.now.as_ref().map(|n| n.id == s.id).unwrap_or(false), number,
        }
    }

    /// puts [b] on the page
    fn set_build(&mut self, b: Build, numbered: bool) {
        let m_win = self.w.clone_strong(); let m = m_win.global::<Music>();
        let items: Vec<SongItem> = b.songs.iter().enumerate().map(|(i, s)| self.song_item(s, if numbered { i as i32 + 1 } else { 0 })).collect();
        self.songs.set_vec(items);
        for (i, s) in b.songs.iter().enumerate() { self.image(&cover(s), Img::Row(Slot::Songs, i, s.id.clone(), false)); }
        self.cards.set_vec(b.cards.iter().map(|c| CardItem { id: c.id.clone().into(), title: c.title.clone().into(), subtitle: c.subtitle.clone().into(), art: Image::default(), kind: c.kind.clone().into(), round: c.kind == "artist" }).collect::<Vec<_>>());
        for (i, c) in b.cards.iter().enumerate() { self.image(&c.art, Img::Row(Slot::Cards, i, c.id.clone(), false)); }
        self.music.sections = b.sections.iter().map(|s| (s.kind.to_string(), s.start as usize, s.count as usize)).collect();
        m.set_sections(model(b.sections));
        self.music.songs = b.songs;
        self.music.cards = b.cards;
    }

    pub fn show_music(&mut self, s: Screen) {
        self.music.gen = self.gen;
        let m_win = self.w.clone_strong(); let m = m_win.global::<Music>();
        m.set_page(match &s { Screen::MusicSearch => "search", Screen::MusicLib => "library", Screen::Album(_) => "album", Screen::Artist(_) => "artist", Screen::NowPlaying => "now", _ => "home" }.into());
        m.set_loading(false);
        m.set_error("".into());
        m.set_empty("".into());
        m.set_title("".into());
        m.set_subtitle("".into());
        m.set_about("".into());
        m.set_cover(Image::default());
        m.set_round_cover(false);
        m.set_searches(model(self.music_data["searches"].as_array().map(|a| a.iter().filter_map(|q| q.as_str().map(|q| q.into())).collect()).unwrap_or_default()));
        self.set_build(Build::default(), false);
        let gen = self.gen;
        match s {
            Screen::Music => {
                let h = chrono_hour();
                m.set_greeting(tr(match h { 0..=4 => "Late-night music", 5..=11 => "Good morning", 12..=17 => "Afternoon music", _ => "Music for tonight" }));
                let recent = metas_songs(&self.music_data["recent"]);
                let b = self.music_home(&recent, vec![]);
                self.set_build(b, false);
                if let Some(seed) = recent.first().cloned() {
                    m.set_loading(true);
                    let id = seed.id.clone();
                    bg(move || engine::call::<Vec<Song>>("musicRadio", json!({ "id": id })).unwrap_or_default(), move |u, r| {
                        if u.gen != gen { return; }
                        u.w.global::<Music>().set_loading(false);
                        let picks: Vec<Song> = r.into_iter().filter(|s| s.id != seed.id).take(20).collect();
                        let recent = metas_songs(&u.music_data["recent"]);
                        let b = u.music_home(&recent, picks);
                        u.set_build(b, false);
                        u.music.radio_id = seed.id.clone();
                    });
                } else {
                    m.set_empty(tr("Search for a song, an artist or an album"));
                }
            }
            Screen::MusicSearch => {
                let q = m.get_query().to_string();
                if q.trim().is_empty() {
                    let mut b = Build::default();
                    if self.music_data["searches"].as_array().map(|a| !a.is_empty()).unwrap_or(false) { b.plain("searches", &trs("Recent searches"), ""); }
                    self.set_build(b, false);
                    return;
                }
                m.set_loading(true);
                bg(move || engine::call_raw("musicSearch", json!({ "q": q })), move |u, r| {
                    if u.gen != gen { return; }
                    let m_win = u.w.clone_strong(); let m = m_win.global::<Music>();
                    m.set_loading(false);
                    match r {
                        Ok(r) => {
                            let mut b = Build::default();
                            b.cards(&trs("Artists"), cards_of(&r["artists"]));
                            b.cards(&trs("Albums"), cards_of(&r["albums"]));
                            b.songs("songs", &trs("Songs"), "", songs_of(&r["songs"]));
                            if b.sections.is_empty() { m.set_empty(tr("Nothing found")); }
                            u.set_build(b, false);
                        }
                        Err(e) => m.set_error(e.text.into()),
                    }
                });
            }
            Screen::MusicLib => {
                let mut b = Build::default();
                let lists: Vec<Card> = self.lib["playlists"].as_object().map(|o| o.iter().filter(|(_, p)| p["music"].as_bool().unwrap_or(false)).map(|(k, p)| Card {
                    id: k.clone(), title: p["title"].as_str().unwrap_or("").into(),
                    subtitle: trs("{n} songs").replace("{n}", &p["items"].as_array().map(|a| a.len()).unwrap_or(0).to_string()),
                    art: p["items"][0]["id"].as_str().map(|id| format!("https://i.ytimg.com/vi/{id}/hqdefault.jpg")).unwrap_or_default(),
                    kind: "local".into(),
                }).collect()).unwrap_or_default();
                b.cards(&trs("Playlists"), lists);
                let liked = metas_songs(&self.music_data["liked"]);
                let n = liked.len().to_string();
                b.songs("songs", &trs("Liked songs"), &n, liked);
                let saved = metas_songs(&self.music_data["saved"]);
                let n = saved.len().to_string();
                b.songs("songs", &trs("Saved songs"), &n, saved);
                b.cards(&trs("Albums and artists you opened"), cards_of(&self.music_data["opened"]));
                let recent: Vec<Song> = metas_songs(&self.music_data["recent"]).into_iter().take(50).collect();
                b.songs("songs", &trs("Listen again"), "", recent);
                if b.sections.is_empty() { m.set_empty(tr("Songs you like and play show up here")); }
                self.set_build(b, false);
            }
            Screen::Album(id) => {
                m.set_loading(true);
                bg(move || engine::call_raw("album", json!({ "id": id })), move |u, r| {
                    if u.gen != gen { return; }
                    let m_win = u.w.clone_strong(); let m = m_win.global::<Music>();
                    m.set_loading(false);
                    match r {
                        Ok(a) => {
                            m.set_title(a["title"].as_str().unwrap_or("").into());
                            let sub = [a["subtitle"].as_str().unwrap_or(""), a["info"].as_str().unwrap_or("")].iter().filter(|x| !x.is_empty()).cloned().collect::<Vec<_>>().join(" · ");
                            m.set_subtitle(sub.into());
                            let art = a["art"].as_str().unwrap_or("").to_string();
                            u.image(&art, Img::MusicCover);
                            let mut songs = songs_of(&a["songs"]);
                            for s in songs.iter_mut() { if s.art.is_empty() { s.art = art.clone(); } }
                            let mut b = Build::default();
                            b.songs("songs", "", "", songs);
                            u.set_build(b, true);
                        }
                        Err(e) => m.set_error(e.text.into()),
                    }
                });
            }
            Screen::Artist(id) => {
                m.set_loading(true);
                m.set_round_cover(true);
                bg(move || engine::call_raw("artist", json!({ "id": id })), move |u, r| {
                    if u.gen != gen { return; }
                    let m_win = u.w.clone_strong(); let m = m_win.global::<Music>();
                    m.set_loading(false);
                    match r {
                        Ok(a) => {
                            m.set_title(a["name"].as_str().unwrap_or("").into());
                            m.set_subtitle(a["audience"].as_str().unwrap_or("").into());
                            m.set_about(a["about"].as_str().unwrap_or("").into());
                            u.image(a["art"].as_str().unwrap_or(""), Img::MusicCover);
                            u.music.radio_id = a["radioId"].as_str().or(a["shuffleId"].as_str()).unwrap_or("").to_string();
                            let mut b = Build::default();
                            b.songs("songs", &trs("Songs"), "", songs_of(&a["songs"]));
                            if let Some(sh) = a["shelves"].as_array() {
                                for s in sh { b.cards(s["title"].as_str().unwrap_or(""), cards_of(&s["cards"])); }
                            }
                            u.set_build(b, false);
                        }
                        Err(e) => m.set_error(e.text.into()),
                    }
                });
            }
            Screen::NowPlaying => self.fill_now(),
            _ => {}
        }
    }

    fn music_home(&self, recent: &[Song], picks: Vec<Song>) -> Build {
        let mut b = Build::default();
        if let Some(seed) = recent.first() {
            b.songs("quick", &trs("Quick picks"), &trs("Based on ‘{0}’").replace("{0}", &seed.title), picks);
        }
        b.songs("quick", &trs("Listen again"), "", recent.iter().take(20).cloned().collect());
        let liked = metas_songs(&self.music_data["liked"]);
        let n = liked.len().to_string();
        b.songs("songs", &trs("Liked songs"), &n, liked.into_iter().take(10).collect());
        b.cards(&trs("Albums and artists you opened"), cards_of(&self.music_data["opened"]));
        b
    }

    // ------------------------------------------------------------------ playing
    /// plays [list] from [at] on
    pub fn play_songs(&mut self, mut list: Vec<Song>, at: usize, shuffled: bool, radio: bool) {
        if list.is_empty() { return; }
        let mut at = at.min(list.len() - 1);
        if shuffled {
            let first = list.remove(at);
            shuffle_vec(&mut list);
            list.insert(0, first);
            at = 0;
        }
        self.music.queue = list;
        self.music.shuffle = shuffled;
        self.music.radio = radio;
        self.play_song(at);
    }

    pub fn play_song(&mut self, i: usize) {
        let Some(s) = self.music.queue.get(i).cloned() else { return };
        if self.shorts.active { self.leave_shorts(); }
        if !self.music.playing_song { self.left_watch(); }
        self.player.stop();
        self.music.at = i;
        self.music.now = Some(s.clone());
        self.music.playing_song = true;
        self.music.lyrics.clear();
        self.music.lyric_at = -1;
        self.wgen += 1;
        self.watch.video = s.video();
        self.watch.counted_start = false;
        self.watch.pending_ms = 0;
        self.watch.last_pos = 0;
        self.watch.cues.clear();
        self.watch.sponsor.clear();
        self.watch.chapters.clear();
        self.watch.ended_handled = false;
        let wg = self.wgen;
        let _ = engine::call_raw("rememberSong", json!({ "song": s.meta() }));
        let id = s.id.clone();
        bg(move || engine::call::<Stream>("stream", json!({ "id": id })), move |u, r| {
            if u.wgen != wg { return; }
            match r {
                Ok(st) => {
                    let st = Arc::new(st);
                    u.watch.stream = Some(st.clone());
                    let one = u.music.repeat == 2;
                    u.play_stream(st, true, one);
                }
                Err(e) => {
                    // a song that won't play: the next one (MusicPlayer.kt tries on)
                    u.toast(&format!("{}: {}", trs("Can't play this song"), e.text));
                    let next = u.music.at + 1;
                    if next < u.music.queue.len() { u.play_song(next); }
                }
            }
        });
        let song = json!({ "id": s.id, "title": s.title, "artist": s.artist, "artistId": s.artist_id, "album": s.album, "albumId": s.album_id, "lengthSec": s.length_sec, "art": s.art });
        bg(move || engine::call_raw("lyrics", json!({ "song": song })).unwrap_or(Value::Null), move |u, r| {
            if u.wgen != wg { return; }
            let synced = r["synced"].as_bool().unwrap_or(false);
            u.music.lyrics = r["lines"].as_array().map(|a| a.iter().map(|l| (if synced { l["ms"].as_i64().unwrap_or(0) } else { -1 }, l["text"].as_str().unwrap_or("").to_string())).collect()).unwrap_or_default();
            u.fill_lyrics();
        });
        self.image(&cover(&s), Img::NowCover);
        self.fill_now();
        self.update_mini();
        // the queue when the radio runs out
        if self.music.radio && i + 3 >= self.music.queue.len() { self.more_radio(); }
    }

    fn more_radio(&mut self) {
        let Some(last) = self.music.queue.last().cloned() else { return };
        bg(move || engine::call::<Vec<Song>>("musicRadio", json!({ "id": last.id })).unwrap_or_default(), move |u, r| {
            for s in r { if !u.music.queue.iter().any(|q| q.id == s.id) { u.music.queue.push(s); } }
            u.fill_music_queue();
        });
    }

    pub fn music_next(&mut self, user: bool) {
        let n = self.music.queue.len();
        if n == 0 { return; }
        if !user && self.music.repeat == 2 { self.player.seek(0); self.player.play(); return; }
        if self.music.at + 1 < n { self.play_song(self.music.at + 1); return; }
        if self.music.repeat == 1 { self.play_song(0); return; }
        // the end of the queue: a radio from the last song
        self.music.radio = true;
        let at = self.music.at;
        let last = self.music.queue[at].id.clone();
        bg(move || engine::call::<Vec<Song>>("musicRadio", json!({ "id": last })).unwrap_or_default(), move |u, r| {
            let before = u.music.queue.len();
            for s in r { if !u.music.queue.iter().any(|q| q.id == s.id) { u.music.queue.push(s); } }
            if u.music.queue.len() > before && u.music.at == at { u.play_song(at + 1); }
        });
    }

    pub fn music_prev(&mut self) {
        if self.player.state().pos_ms > 3000 || self.music.at == 0 { self.player.seek(0); return; }
        self.play_song(self.music.at - 1);
    }

    pub fn music_ended(&mut self) { self.music_next(false); }

    fn fill_now(&mut self) {
        let m_win = self.w.clone_strong(); let m = m_win.global::<Music>();
        m.set_has_now(self.music.now.is_some() && self.music.playing_song);
        if let Some(s) = self.music.now.clone() {
            let mut it = self.song_item(&s, 0);
            it.cover = m.get_now().cover;
            if m.get_now().id.as_str() != s.id { it.cover = Image::default(); }
            m.set_now(it);
        }
        m.set_shuffle(self.music.shuffle);
        m.set_repeat(self.music.repeat);
        self.fill_lyrics();
        self.fill_music_queue();
    }

    fn fill_music_queue(&mut self) {
        let items: Vec<SongItem> = self.music.queue.iter().enumerate().map(|(i, s)| { let mut it = self.song_item(s, 0); it.playing = i == self.music.at; it }).collect();
        let same = self.music_queue_model.row_count() == items.len() && items.iter().enumerate().all(|(i, it)| self.music_queue_model.row_data(i).map(|r| r.id == it.id).unwrap_or(false));
        if same {
            for (i, it) in items.into_iter().enumerate() {
                if let Some(mut r) = self.music_queue_model.row_data(i) { if r.playing != it.playing { r.playing = it.playing; self.music_queue_model.set_row_data(i, r); } }
            }
            return;
        }
        self.music_queue_model.set_vec(items);
        for (i, s) in self.music.queue.clone().iter().enumerate() { self.image(&cover(s), Img::Row(Slot::MusicQueue, i, s.id.clone(), false)); }
    }

    fn fill_lyrics(&mut self) {
        let m_win = self.w.clone_strong(); let m = m_win.global::<Music>();
        m.set_lyrics(model(self.music.lyrics.iter().map(|(ms, t)| LyricLine { text: t.clone().into(), ms: *ms as i32 }).collect()));
        m.set_lyric_at(self.music.lyric_at);
        m.set_lyrics_note(if self.music.lyrics.is_empty() { tr("No lyrics found for this song") } else { "".into() });
    }

    pub fn lyrics_tick(&mut self, pos: i64) {
        if self.music.lyrics.first().map(|l| l.0 < 0).unwrap_or(true) { return; }
        let shift = self.num("lyricsShift", 0.0) as i64;
        let at = self.music.lyrics.iter().rposition(|l| l.0 <= pos + shift).map(|i| i as i32).unwrap_or(-1);
        if at != self.music.lyric_at {
            self.music.lyric_at = at;
            self.w.global::<Music>().set_lyric_at(at);
        }
    }

    /// the section a song of the page is in: its songs, where the song is among them
    fn section_of(&self, i: usize) -> (Vec<Song>, usize) {
        for (k, start, count) in &self.music.sections {
            if (k == "songs" || k == "quick") && i >= *start && i < start + count {
                return (self.music.songs[*start..start + count].to_vec(), i - start);
            }
        }
        (self.music.songs.clone(), i)
    }

    fn like_song(&mut self, s: &Song) {
        let on = !self.liked_song(&s.id);
        let _ = engine::call_raw("likeSong", json!({ "song": s.meta(), "on": on }));
        self.refresh_store(true);
        for i in 0..self.songs.row_count() {
            if let Some(mut r) = self.songs.row_data(i) { if r.id.as_str() == s.id { r.liked = on; self.songs.set_row_data(i, r); } }
        }
        self.fill_now();
    }

    pub fn song_menu_chose(&mut self, s: Song, k: &str) {
        match k {
            "next" => { let at = (self.music.at + 1).min(self.music.queue.len()); self.music.queue.insert(at, s); self.fill_music_queue(); self.toast(&trs("Plays next")); }
            "queue" => { self.music.queue.push(s); self.fill_music_queue(); self.toast(&trs("Added to the queue")); }
            "radio" => { let id = s.id.clone(); bg(move || engine::call::<Vec<Song>>("musicRadio", json!({ "id": id })).unwrap_or_default(), move |u, r| { let mut l = vec![s]; l.extend(r); u.play_songs(l, 0, false, true); }); }
            "album" if !s.album_id.is_empty() => self.go(Screen::Album(s.album_id)),
            "artist" if !s.artist_id.is_empty() => self.go(Screen::Artist(s.artist_id)),
            "like" => self.like_song(&s),
            "add" => { let p = self.w.global::<crate::Popup>(); let (x, y) = (p.get_at_x(), p.get_at_y()); self.add_to_menu(s.video(), x, y); }
            "video" => self.watch_video_of(s),
            "share" => { crate::copy_text(&format!("https://music.youtube.com/watch?v={}", s.id)); self.toast(&trs("Link copied")); }
            _ => {}
        }
    }

    fn song_menu(&mut self, s: Song, x: f32, y: f32) {
        let mut items = vec![
            opt("next", &trs("Play next"), "queue-music"),
            opt("queue", &trs("Add to queue"), "playlist-play"),
            opt("radio", &trs("Start radio"), "explore"),
            opt("like", &trs(if self.liked_song(&s.id) { "Unlike" } else { "Like" }), "favorite"),
            opt("add", &trs("Save to playlist"), "library-add"),
            opt("video", &trs("Watch video"), "music-video"),
        ];
        if !s.album_id.is_empty() { items.push(opt("album", &trs("Go to album"), "album")); }
        if !s.artist_id.is_empty() { items.push(opt("artist", &trs("Go to artist"), "person")); }
        items.push(opt("share", &trs("Copy video URL"), "share"));
        self.popup(Menu::Song(s), items, x, y);
    }

    /// the song's music video, on the watch page
    fn watch_video_of(&mut self, s: Song) {
        let id = s.id.clone();
        bg(move || engine::call::<Option<String>>("musicVideoOf", json!({ "id": id })).ok().flatten(), move |u, r| {
            let vid = r.unwrap_or_else(|| s.id.clone());
            u.player.stop();
            u.music.playing_song = false;
            u.open_video(Video { id: vid, title: s.title.clone(), author: s.artist.clone(), ..Default::default() }, None);
        });
    }

    fn open_card(&mut self, c: CardItem) {
        let Some(card) = self.music.cards.iter().find(|x| x.id.as_str() == c.id.as_str()).cloned() else { return };
        if card.kind != "local" { let _ = engine::call_raw("rememberCard", json!({ "card": card })); }
        match card.kind.as_str() {
            "artist" => self.go(Screen::Artist(card.id)),
            "local" => self.go(Screen::Local(card.id)),
            "playlist" => self.go(Screen::Playlist { id: card.id, title: card.title }),
            _ => self.go(Screen::Album(card.id)),
        }
    }
}

fn cover(s: &Song) -> String {
    if !s.art.is_empty() { s.art.clone() } else { format!("https://i.ytimg.com/vi/{}/hqdefault.jpg", s.id) }
}

fn chrono_hour() -> u32 {
    // the local hour, from the system's clock and time zone
    #[cfg(windows)]
    {
        #[repr(C)]
        struct St { y: u16, mo: u16, dw: u16, d: u16, h: u16, mi: u16, s: u16, ms: u16 }
        extern "system" { fn GetLocalTime(t: *mut St); }
        let mut t = St { y: 0, mo: 0, dw: 0, d: 0, h: 0, mi: 0, s: 0, ms: 0 };
        unsafe { GetLocalTime(&mut t) };
        t.h as u32
    }
    #[cfg(not(windows))]
    { ((crate::now_secs() / 3600) % 24) as u32 }
}

pub fn wire(w: &AppWindow) {
    let m = w.global::<Music>();
    m.on_search(|q| {
        let q = q.to_string();
        with(move |u| {
            let q = q.trim().to_string();
            u.w.global::<Music>().set_query(q.clone().into());
            if !q.is_empty() { let _ = engine::call_raw("rememberMusicSearch", json!({ "q": q })); u.refresh_store(true); }
            if matches!(u.stack.last(), Some(Screen::MusicSearch)) { u.show(Screen::MusicSearch); } else { u.go(Screen::MusicSearch); }
        })
    });
    m.on_play(|i| with(move |u| {
        let (list, at) = u.section_of(i as usize);
        u.play_songs(list, at, false, false);
    }));
    m.on_play_section(|si, shuffled| with(move |u| {
        let Some((_, start, count)) = u.music.sections.iter().filter(|s| s.0 == "songs" || s.0 == "quick").nth(si.max(0) as usize).cloned()
            .or_else(|| u.music.sections.get(si.max(0) as usize).cloned()) else { return };
        let list = u.music.songs[start..(start + count).min(u.music.songs.len())].to_vec();
        u.play_songs(list, 0, shuffled, false);
    }));
    m.on_section_action(|_, a| {
        let a = a.to_string();
        with(move |u| match a.as_str() {
            "radio" => {
                let id = u.music.radio_id.clone();
                if id.is_empty() { return; }
                bg(move || engine::call::<Vec<Song>>("musicRadio", json!({ "id": id })).unwrap_or_default(), move |u, r| u.play_songs(r, 0, false, true));
            }
            "new" => u.ask(AskFor::NewPlaylist(None, true), "New playlist", "", true, "Create", false),
            _ => {}
        })
    });
    m.on_open_card(|c| with(move |u| u.open_card(c)));
    m.on_like(|i| with(move |u| {
        let s = if i < 0 { u.music.now.clone() } else { u.music.songs.get(i as usize).cloned() };
        if let Some(s) = s { u.like_song(&s); }
    }));
    m.on_song_menu(|i, x, y| with(move |u| { if let Some(s) = u.music.songs.get(i as usize).cloned() { u.song_menu(s, x, y); } }));
    m.on_play_queue(|i| with(move |u| u.play_song(i as usize)));
    m.on_seek_lyric(|ms| with(move |u| if ms >= 0 { u.player.seek(ms as i64); u.player.play(); }));
    m.on_toggle_shuffle(|| with(|u| {
        u.music.shuffle = !u.music.shuffle;
        if u.music.shuffle && u.music.queue.len() > 1 {
            let at = u.music.at;
            let cur = u.music.queue.remove(at);
            shuffle_vec(&mut u.music.queue);
            u.music.queue.insert(0, cur);
            u.music.at = 0;
        }
        u.fill_now();
    }));
    m.on_cycle_repeat(|| with(|u| {
        u.music.repeat = (u.music.repeat + 1) % 3;
        u.player.set_loop(u.music.repeat == 2);
        u.w.global::<Music>().set_repeat(u.music.repeat);
    }));
    m.on_watch_video(|| with(|u| if let Some(s) = u.music.now.clone() { u.watch_video_of(s) }));
    m.on_retry(|| with(|u| { let s = u.stack.last().cloned().unwrap_or(Screen::Music); u.show(s); }));
    m.on_forget_search(|q| {
        let q = q.to_string();
        with(move |u| {
            let m_win = u.w.clone_strong(); let m = m_win.global::<Music>();
            let left: Vec<slint::SharedString> = m.get_searches().iter().filter(|s| s.as_str() != q).collect();
            m.set_searches(model(left));
        })
    });
}

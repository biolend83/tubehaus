//! Music mode: the window given over to music. Its front page (YouTube Music's shelves and mixes beside what you
//! played), Explore, playlists, suggestions while typing, and the way in and out. The page itself is music.rs's.

use serde_json::{json, Value};
use slint::{ComponentHandle, SharedString};

use crate::models::*;
use crate::music::{cards_of, metas_songs, model, songs_of, Build};
use crate::{bg, engine, tr, trs, with, AppWindow, Img, Screen, Ui};
use crate::{Music, PlaylistLink};

#[derive(Default)]
pub struct Mode {
    /// the mood picked on the front page (its params), "" for none
    mood: String,
    /// the front page's moods: title, params
    moods: Vec<(String, String)>,
    /// the mixes on the front page: id, its songs
    mixes: Vec<(String, Vec<Song>)>,
}

impl Screen {
    /// a page of music mode
    pub fn in_mode(&self) -> bool {
        matches!(self, Screen::Music | Screen::MusicExplore | Screen::MusicSearch | Screen::MusicLib | Screen::MusicPlaylist(_)
            | Screen::MusicList { .. } | Screen::Album(_) | Screen::Artist(_) | Screen::NowPlaying)
    }
}

/// where leaving the mode goes: the last page that isn't music's; with a song on, not one that would stop it
fn way_out(stack: &[Screen], song: bool) -> Vec<Screen> {
    let mut s = stack.to_vec();
    while s.last().is_some_and(|x| x.in_mode() || song && matches!(x, Screen::Watch(_) | Screen::Shorts)) { s.pop(); }
    s
}

fn text(v: &Value) -> &str { v.as_str().unwrap_or("") }

/// the engine's shelves, as sections; many songs go four rows high
fn shelves(b: &mut Build, v: &Value) {
    for s in v["shelves"].as_array().into_iter().flatten().take(14) {
        // (the engine's own titles are words of ours; YouTube's come back as they are)
        let title = trs(text(&s["title"]));
        if s["kind"] == "cards" {
            b.cards(&title, cards_of(&s["cards"]).into_iter().take(30).collect());
        } else {
            let songs: Vec<Song> = songs_of(&s["songs"]).into_iter().take(24).collect();
            let kind = if songs.len() > 8 { "quick" } else { "songs" };
            b.songs(kind, &title, text(&s["sub"]), songs);
        }
    }
}

impl Ui {
    /// into music mode, or out of it; the song plays on in the small player
    pub fn toggle_music_mode(&mut self) {
        if !self.stack.last().is_some_and(|s| s.in_mode()) {
            self.go(Screen::Music);
            return;
        }
        let song = self.music.playing_song && self.music.now.is_some();
        self.stack = way_out(&self.stack, song);
        match self.stack.last().cloned() {
            Some(s) => self.show(s),
            None => self.go(if self.flag("homeOff") { Screen::Subs } else { Screen::Home }),
        }
    }

    /// the side of the mode: what is lit, the way back, your music playlists
    pub(crate) fn mode_side(&mut self, s: &Screen) {
        let m = self.w.global::<Music>();
        m.set_lit(s.lit().into());
        m.set_can_back(self.stack.len() > 1);
        let mut lists: Vec<(String, String)> = self.lib["playlists"].as_object().map(|o| o.iter()
            .filter(|(_, p)| p["music"].as_bool().unwrap_or(false))
            .map(|(k, p)| (k.clone(), text(&p["title"]).to_string())).collect()).unwrap_or_default();
        lists.sort_by_key(|l| l.1.to_lowercase());
        m.set_lists(model(lists.into_iter().map(|(id, title)| PlaylistLink { id: id.into(), title: title.into() }).collect()));
    }

    pub(crate) fn mode_home(&mut self) {
        let h = crate::music::chrono_hour();
        let m_win = self.w.clone_strong(); let m = m_win.global::<Music>();
        m.set_greeting(tr(match h { 0..=4 => "Late-night music", 5..=11 => "Good morning", 12..=17 => "Afternoon music", _ => "Music for tonight" }));
        m.set_loading(true);
        m.set_mood_at(self.mode.moods.iter().position(|x| x.1 == self.mode.mood).map_or(-1, |i| i as i32));
        let mood = self.mode.mood.clone();
        if mood.is_empty() {
            let b = self.music_home(&metas_songs(&self.music_data["recent"]), vec![]);
            self.set_build(b, false);
        }
        let gen = self.gen;
        bg(move || {
            let front = engine::call_raw("musicFront", json!({ "mood": mood }));
            let mixes = if mood.is_empty() && front.is_ok() { engine::call_raw("musicMixes", json!({})).ok() } else { None };
            (front, mixes, mood)
        }, move |u, (front, mixes, mood)| {
            if u.gen != gen { return; }
            let front = match front {
                Ok(v) => v,
                Err(_) if mood.is_empty() => return u.radio_home(),
                Err(e) => {
                    let m = u.w.global::<Music>();
                    m.set_loading(false);
                    m.set_error(e.text.into());
                    return;
                }
            };
            u.w.global::<Music>().set_loading(false);
            if mood.is_empty() {
                u.mode.moods = front["moods"].as_array().into_iter().flatten()
                    .map(|x| (text(&x["title"]).to_string(), text(&x["params"]).to_string()))
                    .filter(|x| !x.0.is_empty() && !x.1.is_empty()).collect();
                u.w.global::<Music>().set_moods(model(u.mode.moods.iter().map(|x| SharedString::from(x.0.as_str())).collect()));
            }
            let mut b = Build::default();
            if mood.is_empty() {
                let recent = metas_songs(&u.music_data["recent"]);
                b.songs("quick", &trs("Listen again"), "", recent.into_iter().take(20).collect());
            }
            u.mode.mixes.clear();
            if let Some(mixes) = mixes {
                let mut cards = vec![];
                for x in mixes["mixes"].as_array().into_iter().flatten() {
                    let (id, songs) = (text(&x["id"]).to_string(), songs_of(&x["songs"]));
                    if id.is_empty() || songs.is_empty() { continue; }
                    let art = match text(&x["art"]) { "" => songs[0].art.clone(), a => a.to_string() };
                    cards.push(Card { id: id.clone(), title: trs(text(&x["title"])), subtitle: text(&x["sub"]).into(), art, kind: "mix".into() });
                    u.mode.mixes.push((id, songs));
                }
                b.cards(&trs("Mixes"), cards);
            }
            shelves(&mut b, &front);
            if mood.is_empty() {
                let liked = metas_songs(&u.music_data["liked"]);
                let n = liked.len().to_string();
                b.songs("songs", &trs("Liked songs"), &n, liked.into_iter().take(10).collect());
                b.cards(&trs("Albums and artists you opened"), cards_of(&u.music_data["opened"]));
            }
            if b.is_empty() { u.w.global::<Music>().set_empty(tr("Search for a song, an artist or an album")); }
            u.set_build(b, false);
        });
    }

    /// the front page without the engine's shelves: what you played, and a radio from the last song
    fn radio_home(&mut self) {
        let m = self.w.global::<Music>();
        m.set_moods(model(vec![]));
        let Some(seed) = metas_songs(&self.music_data["recent"]).into_iter().next() else {
            m.set_loading(false);
            m.set_empty(tr("Search for a song, an artist or an album"));
            return;
        };
        let (gen, id) = (self.gen, seed.id.clone());
        bg(move || engine::call::<Vec<Song>>("musicRadio", json!({ "id": id })).unwrap_or_default(), move |u, r| {
            if u.gen != gen { return; }
            u.w.global::<Music>().set_loading(false);
            let picks: Vec<Song> = r.into_iter().filter(|s| s.id != seed.id).take(20).collect();
            let b = u.music_home(&metas_songs(&u.music_data["recent"]), picks);
            u.set_build(b, false);
            u.music.radio_id = seed.id.clone();
        });
    }

    pub(crate) fn mode_explore(&mut self) {
        self.w.global::<Music>().set_loading(true);
        let gen = self.gen;
        bg(|| engine::call_raw("musicExplore", json!({})), move |u, r| {
            if u.gen != gen { return; }
            let m = u.w.global::<Music>();
            m.set_loading(false);
            match r {
                Ok(v) => {
                    let mut b = Build::default();
                    shelves(&mut b, &v);
                    if b.is_empty() { m.set_empty(tr("Nothing found")); }
                    u.set_build(b, false);
                }
                // a server from before the mode: no Explore
                Err(e) if e.kind == "UNAVAILABLE" => {
                    m.set_no_explore(true);
                    u.stack.pop();
                    u.go(Screen::Music);
                }
                Err(e) => m.set_error(e.text.into()),
            }
        });
    }

    /// a music playlist of yours
    pub(crate) fn mode_playlist(&mut self, id: &str) {
        let songs: Vec<Song> = self.local_list(id).into_iter().map(|v| Song {
            id: v.id, title: v.title, artist: v.author, artist_id: v.channel_id, length_sec: v.length_sec, ..Default::default()
        }).collect();
        let m = self.w.global::<Music>();
        m.set_title(self.local_title(id).into());
        m.set_subtitle(trs("{n} songs").replace("{n}", &songs.len().to_string()).into());
        if let Some(s) = songs.first() { self.image(&format!("https://i.ytimg.com/vi/{}/hqdefault.jpg", s.id), Img::MusicCover); }
        if songs.is_empty() { m.set_empty(tr("Songs you like and play show up here")); }
        let mut b = Build::default();
        b.songs("songs", "", "", songs);
        self.set_build(b, true);
    }

    /// a playlist of YouTube Music's
    pub(crate) fn mode_list(&mut self, id: String, title: String) {
        let m = self.w.global::<Music>();
        m.set_title(title.as_str().into());
        m.set_loading(true);
        let gen = self.gen;
        let asked = id.clone();
        bg(move || engine::call_raw("musicList", json!({ "id": asked })), move |u, r| {
            if u.gen != gen { return; }
            let m = u.w.global::<Music>();
            m.set_loading(false);
            match r {
                Ok(v) => {
                    if !text(&v["art"]).is_empty() { u.image(text(&v["art"]), Img::MusicCover); }
                    let mut b = Build::default();
                    b.songs("songs", "", "", songs_of(&v["songs"]));
                    shelves(&mut b, &v);
                    if b.is_empty() { m.set_empty(tr("Nothing found")); }
                    u.set_build(b, false);
                }
                // without the address: the list's ordinary page
                Err(e) if e.kind == "UNAVAILABLE" => {
                    u.stack.pop();
                    u.go(Screen::Playlist { id, title });
                }
                Err(e) => m.set_error(e.text.into()),
            }
        });
    }

    pub(crate) fn play_mix(&mut self, id: &str) {
        if let Some((_, songs)) = self.mode.mixes.iter().find(|x| x.0 == id) {
            let songs = songs.clone();
            self.play_songs(songs, 0, false, true);
        }
    }

    /// what to suggest for what is being typed
    fn mode_typed(&mut self, q: String) {
        if !matches!(self.stack.last(), Some(Screen::MusicSearch)) { return; }
        let m = self.w.global::<Music>();
        m.set_empty("".into());
        m.set_error("".into());
        if q.trim().is_empty() {
            let mut b = Build::default();
            if self.music_data["searches"].as_array().is_some_and(|a| !a.is_empty()) { b.plain("searches", &trs("Recent searches"), ""); }
            self.set_build(b, false);
            return;
        }
        let (gen, asked) = (self.gen, q.clone());
        bg(move || engine::call_raw("musicSuggest", json!({ "q": q })).unwrap_or_else(|_| {
            json!({ "words": engine::call::<Vec<String>>("suggestions", json!({ "q": q })).unwrap_or_default() })
        }), move |u, v| {
            let m = u.w.global::<Music>();
            if u.gen != gen || m.get_query().as_str() != asked { return; }
            m.set_words(model(v["words"].as_array().into_iter().flatten().filter_map(|w| w.as_str()).take(8).map(SharedString::from).collect()));
            let mut b = Build::default();
            b.plain("words", "", "");
            b.cards("", cards_of(&v["cards"]).into_iter().take(12).collect());
            b.songs("songs", &trs("Songs"), "", songs_of(&v["songs"]).into_iter().take(6).collect());
            u.set_build(b, false);
        });
    }
}

pub fn wire(w: &AppWindow) {
    let m = w.global::<Music>();
    m.on_toggle_mode(|| with(|u| u.toggle_music_mode()));
    m.on_go(|k| { let k = k.to_string(); with(move |u| u.go_key(&k)) });
    m.on_back(|| with(|u| u.back()));
    m.on_open_list(|id| { let id = id.to_string(); with(move |u| u.go(Screen::MusicPlaylist(id))) });
    m.on_typed(|q| { let q = q.to_string(); with(move |u| u.mode_typed(q)) });
    m.on_pick_mood(|i| with(move |u| {
        let Some(p) = u.mode.moods.get(i.max(0) as usize).map(|x| x.1.clone()) else { return };
        u.mode.mood = if u.mode.mood == p { String::new() } else { p };
        u.show(Screen::Music);
    }));
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn leaving() {
        let s = [Screen::Home, Screen::Watch("a".into()), Screen::Music, Screen::MusicLib];
        assert_eq!(way_out(&s, false), s[..2]);
        assert_eq!(way_out(&s, true), s[..1]);
        assert!(way_out(&s[2..], false).is_empty());
    }
}

//! What is done with a list of songs in TubeHaus Music: finding in it, sorting it, moving its songs about, keeping it on
//! this computer, writing it into a file; the lists that make themselves and the page with your numbers (heard.rs); and
//! the page that brings playlists in from other apps (carry.rs).
use std::collections::{HashMap, HashSet};

use serde_json::json;
use slint::{ComponentHandle, SharedString};

use crate::heard::{self, Kind};
use crate::models::*;
use crate::music::{cover, model, Build, Look, Page, IDEAS};
use crate::pages::opt;
use crate::{bg, carry, engine, keep, offline, tr, trs, Ui};
use crate::{CardItem, MenuOption, Music, MusicRow};

/// The ways to sort: what it is called in window.json, and on screen.
const ORDERS: [(&str, &str); 7] = [("", "Own order"), ("new", "Newest added"), ("title", "Title"), ("artist", "Artist"), ("album", "Album"), ("length", "Length"), ("plays", "Most played")];

/// The songs that have all the words in `find`, sorted `by` one of [ORDERS].
fn arrange(all: &[Song], by: &str, find: &str, plays: &HashMap<String, usize>) -> Vec<Song> {
    let find = find.to_lowercase();
    let words: Vec<&str> = find.split_whitespace().collect();
    let mut out: Vec<Song> = all.iter().filter(|s| has_words(s, &words)).cloned().collect();
    let name = |t: &str| t.trim_start_matches(|c: char| !c.is_alphanumeric()).to_lowercase();
    match by {
        "new" => out.reverse(),
        "title" => out.sort_by_cached_key(|s| name(&s.title)),
        "artist" => out.sort_by_cached_key(|s| (name(&s.artist), name(&s.album))),
        "album" => out.sort_by_cached_key(|s| (s.album.is_empty(), name(&s.album))),
        "length" => out.sort_by_key(|s| s.length_sec),
        "plays" => out.sort_by_key(|s| std::cmp::Reverse(plays.get(&s.id).copied().unwrap_or(0))),
        _ => {}
    }
    out
}

fn has_words(s: &Song, words: &[&str]) -> bool {
    if words.is_empty() { return true; }
    let t = format!("{} {} {}", s.title, s.artist, s.album).to_lowercase();
    words.iter().all(|w| t.contains(w))
}

/// Without the second and third of the same song, whichever video each of them is.
fn once_each(all: &[Song]) -> Vec<Song> {
    let flat = |t: &str| t.chars().filter(|c| c.is_alphanumeric()).flat_map(char::to_lowercase).collect::<String>();
    let mut had = HashSet::new();
    all.iter().filter(|s| {
        let t = flat(&s.title);
        t.is_empty() || had.insert((t, flat(s.artist.split(',').next().unwrap_or("").trim_end_matches(" - Topic"))))
    }).cloned().collect()
}

impl Ui {
    // ------------------------------------------------------------------ a playlist's songs on screen
    /// A playlist of yours as it is kept, each song with its album and that album's picture.
    pub(crate) fn local_songs(&self, id: &str) -> Vec<Song> {
        self.lib["playlists"][id]["items"].as_array().into_iter().flatten().map(|v| {
            let s = |k: &str| v[k].as_str().unwrap_or("").to_owned();
            Song { id: s("id"), title: s("title"), artist: s("author"), artist_id: s("authorId"), album: s("album"), album_id: s("albumId"), length_sec: v["len"].as_i64().unwrap_or(0), art: s("art") }
        }).filter(|s| !s.id.is_empty()).collect()
    }

    fn list_key(&self) -> String {
        match &self.music.list_of { Some(Page::Mine(id) | Page::List { id, .. }) => id.clone(), Some(Page::Liked) => "liked".into(), Some(Page::Saved) => "saved".into(), _ => String::new() }
    }

    /// Another list than before: nothing is looked for in it, and it is sorted as it was the last time.
    pub(crate) fn list_opens(&mut self, p: &Page) {
        if self.music.list_of.as_ref() == Some(p) { return; }
        self.music.list_of = Some(p.clone());
        self.music.whole.clear();
        self.music.w.global::<Music>().set_list_find("".into());
        let key = self.list_key();
        self.music.sort = if key.is_empty() { String::new() } else { keep::part("musicsort")[&key].as_str().unwrap_or("").to_owned() };
    }

    /// The list's songs, those that are looked for, in the order picked.
    pub(crate) fn show_songs(&mut self) {
        let w = self.music.w.clone_strong(); let m = w.global::<Music>();
        let (by, find) = (self.music.sort.clone(), m.get_list_find().trim().to_string());
        let plays = if by == "plays" { self.music.heard.plays() } else { HashMap::new() };
        let songs = arrange(&self.music.whole, &by, &find, &plays);
        m.set_sort_name(tr(self.order_name(&by)));
        m.set_can_pull(matches!(self.music.list_of, Some(Page::Mine(_))) && by.is_empty() && find.is_empty() && songs.len() > 1);
        m.set_list_count(songs.len() as i32);
        let mut b = Build::default().plain("head", "");
        m.set_has_tools(self.music.whole.len() > 4);
        m.set_sort_at(by.as_str().into());
        let some = !songs.is_empty() && find.is_empty();
        b.songs(Look::Table, "", "", songs, "");
        m.set_can_out(matches!(self.music.list_of, Some(Page::Mine(_))));
        if let (true, Some(Page::Mine(id))) = (some, self.music.list_of.clone()) { b.songs(Look::Rows, &trs("Recommended"), &trs("Like the songs in this playlist"), self.ideas(&id), "ideas"); }
        if !b.has_shelves() { b = b.plain("text", &trs(if self.music.whole.is_empty() { self.music.none } else { "Nothing found" })); }
        self.put(b, true);
    }

    /// Songs that go with those of a playlist of yours: what YouTube plays after two of them. They are asked for the first
    /// time the playlist is shown, and again once these are used up.
    fn ideas(&mut self, list: &str) -> Vec<Song> {
        if self.music.ideas.0 != list { self.music.ideas = (list.to_owned(), vec![], 0, false); }
        let (_, all, from, busy) = &self.music.ideas;
        let left: Vec<Song> = all.iter().skip(*from).filter(|s| !self.in_list(list, &s.id) && self.may_play(s)).take(IDEAS).cloned().collect();
        if left.len() < IDEAS / 2 && !busy {
            self.music.ideas.3 = true;
            let n = self.music.whole.len();
            // (one of the newest, and any)
            let seeds: Vec<String> = [n.saturating_sub(1 + crate::pages::some_number(n.min(5))), crate::pages::some_number(n)].into_iter().filter_map(|i| self.music.whole.get(i)).map(|s| s.id.clone()).collect();
            let list = list.to_owned();
            bg(move || {
                let two: Vec<Vec<Song>> = std::thread::scope(|t| {
                    let asked: Vec<_> = seeds.iter().map(|id| t.spawn(move || engine::call::<Vec<Song>>("musicRadio", json!({ "id": id })).unwrap_or_default())).collect();
                    asked.into_iter().map(|a| a.join().unwrap_or_default()).collect()
                });
                // one of each in turn
                let (mut out, mut had) = (vec![], HashSet::new());
                for i in 0..two.iter().map(Vec::len).max().unwrap_or(0) { for l in &two { if let Some(s) = l.get(i) { if had.insert(s.id.clone()) { out.push(s.clone()); } } } }
                out
            }, move |u, found| {
                if u.music.ideas.0 != list || found.is_empty() { return; }
                // (nearly all of them are in it already: that is that, or it would be asked for ever)
                let few = found.iter().filter(|s| !u.in_list(&list, &s.id) && u.may_play(s)).count() < IDEAS / 2;
                u.music.ideas = (list.clone(), found, 0, few);
                if u.music.on_page(&Page::Mine(list)) { u.show_songs(); }
            });
        }
        left
    }

    /// One of those into the playlist it stands under.
    pub(crate) fn add_idea(&mut self, i: usize) {
        let (Some(Page::Mine(list)), Some(s)) = (self.music.list_of.clone(), self.music.songs.get(i).cloned()) else { return };
        self.put_in(list, vec![s]);
    }

    /// Several out of a playlist at once.
    pub(crate) fn take_all_out(&mut self, songs: Vec<Song>) {
        let Some(Page::Mine(list)) = self.music.list_of.clone() else { return };
        let was = self.local_songs(&list);
        let out: Vec<Video> = songs.iter().filter(|s| self.in_list(&list, &s.id)).map(Song::video).collect();
        if out.is_empty() { return; }
        let of = list.clone();
        bg(move || { for v in out { engine::call_raw("setInList", json!({ "list": of, "video": v, "on": false }))?; } Ok::<_, engine::EngineError>(()) }, move |u, r| {
            u.list_changed();
            match r {
                Ok(()) => u.say_do(&trs("Removed from the playlist"), "Undo", move |u| u.as_it_was(list, was)),
                Err(e) => u.say(&trs(&e.text)),
            }
        });
    }

    /// Yours grow at their end, the liked and saved ones at their top.
    fn order_name(&self, by: &str) -> &'static str {
        if by == "new" && !matches!(self.music.list_of, Some(Page::Mine(_))) { return "Oldest first"; }
        ORDERS.iter().find(|o| o.0 == by).map_or("Own order", |o| o.1)
    }

    pub(crate) fn sort_menu(&self) -> Vec<MenuOption> {
        ORDERS.iter().map(|(k, _)| { let mut o = opt(k, &trs(self.order_name(k)), ""); o.on = *k == self.music.sort; o }).collect()
    }

    pub(crate) fn sort_list(&mut self, by: &str) {
        self.music.sort = by.to_owned();
        let (key, by) = (self.list_key(), by.to_owned());
        if !key.is_empty() { keep::change("musicsort", |v| { if !v.is_object() { *v = json!({}); } v[&key] = by.into(); }); }
        self.show_songs();
    }

    // ------------------------------------------------------------------ its songs moved about
    fn list_changed(&mut self) { self.refresh_store(true); self.music_store_changed(); }

    pub(crate) fn move_song(&mut self, from: usize, to: usize) {
        let Some(Page::Mine(id)) = self.music.list_of.clone() else { return };
        if from == to || from >= self.music.whole.len() || to >= self.music.whole.len() { return; }
        match engine::call_raw("movePlaylistItem", json!({ "id": id, "from": from, "to": to })) { Ok(_) => self.list_changed(), Err(e) => self.say(&trs(&e.text)) }
    }

    pub(crate) fn take_out(&mut self, list: String, s: Song) {
        let was = self.local_songs(&list);
        match engine::call_raw("setInList", json!({ "list": list, "video": s.video(), "on": false })) {
            Ok(_) => { self.list_changed(); self.say_do(&trs("Removed from the playlist"), "Undo", move |u| u.as_it_was(list, was)); }
            Err(e) => self.say(&trs(&e.text)),
        }
    }

    /// The playlist as it was: what was taken out comes back, each in its old place.
    fn as_it_was(&mut self, list: String, was: Vec<Song>) {
        let gone: Vec<Song> = was.iter().filter(|s| !self.in_list(&list, &s.id)).cloned().collect();
        bg(move || {
            engine::call_raw("putSongs", json!({ "id": list, "songs": gone }))?;
            let ids: Vec<&str> = was.iter().map(|s| s.id.as_str()).collect();
            // (a server from before this leaves them at the end)
            engine::call_raw("orderList", json!({ "id": list, "ids": ids })).or_else(|e| if e.kind == "UNAVAILABLE" { Ok(json!(true)) } else { Err(e) })
        }, |u, r| { u.list_changed(); if let Err(e) = r { u.say(&trs(&e.text)); } });
    }

    pub(crate) fn remove_doubles(&mut self, list: String) {
        let was = self.local_songs(&list);
        let left = once_each(&was);
        let n = was.len() - left.len();
        if n == 0 { self.say(&trs("No song is in it twice")); return; }
        let ids: Vec<String> = left.into_iter().map(|s| s.id).collect();
        match engine::call_raw("orderList", json!({ "id": list, "ids": ids })) {
            Ok(_) => { self.list_changed(); self.say_do(&trs("{n} duplicates removed").replace("{n}", &n.to_string()), "Undo", move |u| u.as_it_was(list, was)); }
            Err(e) => self.say(&trs(&e.text)),
        }
    }

    /// The list as a table that Spotify's and the others' converters read.
    pub(crate) fn write_list(&mut self) {
        let songs = if self.music.whole.is_empty() { self.head_songs() } else { self.music.whole.clone() };
        if songs.is_empty() { return; }
        let text = carry::to_table(&songs);
        let name = crate::more::file_name(&self.music.head.1);
        let d = rfd::AsyncFileDialog::new().set_file_name(format!("{name}.csv")).add_filter("CSV", &["csv"]).set_parent(&self.music.w.window().window_handle());
        crate::extra::pick(d.save_file(), move |_, f| bg(move || std::fs::write(f.path(), text), |u, r| match r {
            Ok(()) => u.say(&trs("Saved")),
            Err(e) => u.say(&format!("{} {e}", trs("Couldn't save it:"))),
        }));
    }

    /// A public playlist becomes one of yours.
    pub(crate) fn keep_list(&mut self, title: String, songs: Vec<Song>) {
        if songs.is_empty() { self.say(&trs("Nothing found")); return; }
        self.make_list(if title.is_empty() { trs("Imported playlist") } else { title }, songs);
    }

    // ------------------------------------------------------------------ on this computer
    /// 0 it isn't, 1 on its way, 2 it is
    pub(crate) fn kept_here(&self, id: &str) -> i32 { if self.music.saved_ids.contains(id) { 2 } else { i32::from(self.music.saving.contains(id)) } }

    pub(crate) fn save_songs(&mut self, songs: Vec<Song>, on: bool) {
        if on {
            let new: Vec<Song> = songs.into_iter().filter(|s| self.kept_here(&s.id) == 0).collect();
            if new.is_empty() { return; }
            self.say(&if new.len() == 1 { trs("Saving…") } else { trs("Saving {n} songs").replace("{n}", &new.len().to_string()) });
            offline::add(new);
            self.music.saving = offline::going();
            self.mark_songs();
            return;
        }
        let gone: HashSet<String> = songs.iter().map(|s| s.id.clone()).collect();
        offline::drop_these(&gone);
        self.music.saving = offline::going();
        bg(move || { for s in &songs { engine::call_raw("saveSong", json!({ "song": s, "on": false }))?; } Ok::<_, engine::EngineError>(()) }, |u, r| {
            u.list_changed();
            u.say(&match r { Ok(()) => trs("Removed from this computer"), Err(e) => trs(&e.text) });
        });
    }

    /// Another song is here; `end`: they are through, so many came and so many didn't, and why.
    pub(crate) fn songs_kept(&mut self, end: Option<(usize, usize, String)>) {
        self.music.saving = offline::going();
        self.list_changed();
        let Some((got, lost, why)) = end else { return };
        if !why.is_empty() { self.say(&trs(&why)); }
        else if lost > 0 { self.say(&trs("{n} songs couldn't be saved").replace("{n}", &lost.to_string())); }
        else if got > 0 { self.say(&trs("Saved. They play without a connection too")); }
    }

    /// The button beside Play: all of them here, or none of them.
    pub(crate) fn head_offline(&mut self) {
        let songs = self.head_songs();
        let on = songs.iter().any(|s| self.kept_here(&s.id) == 0);
        self.save_songs(songs, on);
    }

    // ------------------------------------------------------------------ lists that make themselves, and your numbers
    /// A card for each that has enough in it.
    pub(crate) fn own_cards(&mut self) -> Vec<Card> {
        let day = heard::today();
        [Kind::Repeat, Kind::Most, Kind::Lost].into_iter().filter_map(|k| {
            let l = self.music.heard.list(k, day);
            if l.len() < 5 { return None; }
            self.station(k.id(), l.iter().map(|x| cover(&x.0)));
            Some(Card { id: k.id().into(), title: trs(k.name()), subtitle: trs("{n} songs").replace("{n}", &l.len().to_string()), art: cover(&l[0].0), kind: "own".into() })
        }).collect()
    }

    pub(crate) fn own_songs_of(&mut self, k: Kind) -> Vec<Song> { self.music.heard.list(k, heard::today()).into_iter().map(|x| x.0).collect() }

    pub(crate) fn page_own(&mut self, k: Kind) {
        let songs = self.own_songs_of(k);
        self.music.w.global::<Music>().set_kind_line(tr(k.about()));
        self.page_kept(k.name(), songs);
    }

    pub(crate) fn page_stats(&mut self) {
        let day = heard::today();
        let span = self.music.span;
        let s = self.music.heard.since(match span { 0 => day.saturating_sub(27), 1 => day.saturating_sub(364), _ => 0 });
        let mut b = Build::default().plain("big", &trs("Your listening")).row(MusicRow { kind: "spans".into(), at: span, ..Default::default() });
        if s.plays == 0 { let b = b.plain("text", &trs("What you listen to is counted here, on this computer only")); return self.put(b, true); }
        let n = |v: String, what: &str| CardItem { title: v.into(), subtitle: tr(what), ..Default::default() };
        b = b.row(MusicRow { kind: "numbers".into(), cards: model(vec![
            n((s.sec / 60).to_string(), "Minutes"), n(s.plays.to_string(), "Plays"), n(s.count.to_string(), "Songs"), n(s.days.to_string(), "Days with music"),
        ]), ..Default::default() });
        let plays = |n: usize| trs("{n} plays").replace("{n}", &n.to_string());
        let (songs, notes) = s.songs.into_iter().take(50).map(|(s, n)| (s, plays(n))).unzip();
        b.noted(&trs("Top songs"), songs, notes);
        b.cards(Look::Cards, &trs("Top artists"), s.artists.into_iter().take(20).map(|(s, n)| Card {
            // (without an id of their own they are searched for)
            kind: if s.artist_id.is_empty() { "words" } else { "artist" }.into(), id: if s.artist_id.is_empty() { s.artist.clone() } else { s.artist_id.clone() },
            art: cover(&s), title: s.artist, subtitle: plays(n),
        }).collect(), "");
        b = b.plain("text", &trs("What you listen to is counted here, on this computer only"));
        self.put(b, true);
    }

    pub(crate) fn pick_span(&mut self, i: i32) { self.music.span = i; self.page_stats(); }

    // ------------------------------------------------------------------ found among your own
    pub(crate) fn mine_like(&self, q: &str) -> Vec<Song> {
        let q = q.to_lowercase();
        let words: Vec<&str> = q.split_whitespace().collect();
        if words.is_empty() { return vec![]; }
        let lists = self.lib["playlists"].as_object().into_iter().flatten().filter(|(_, p)| p["music"] == true).flat_map(|(k, _)| self.local_songs(k));
        let mut had = HashSet::new();
        ["liked", "saved", "recent"].iter().flat_map(|k| crate::music::metas_songs(&self.music_data[*k])).chain(lists)
            .filter(|s| has_words(s, &words) && had.insert(s.id.clone())).take(4).collect()
    }

    // ------------------------------------------------------------------ from other apps
    pub(crate) fn page_bring(&mut self) {
        let mut b = Build::default().plain("big", &trs("Bring in playlists")).row(MusicRow { kind: "bring".into(), note: self.music.bring_says.as_str().into(), on: self.music.bring_busy, ..Default::default() });
        let Some(j) = carry::now() else { return self.put(b, true) };
        let n = |t: &str, n: usize| trs(t).replace("{n}", &n.to_string());
        let mut lost = vec![];
        for (i, l) in j.lists.iter().enumerate() {
            let (done, missing) = (l.songs.iter().filter(|s| s.done).count(), l.songs.iter().filter(|s| s.done && !s.got.is_object()).count());
            let mut note = n("{n} songs", l.songs.len());
            if l.cut { note += &format!(" · {}", trs("A Spotify link shows only the first 100. All of them come with a file")); }
            if missing > 0 { note += &format!(" · {}", n("{n} not found", missing)); }
            lost.extend(l.songs.iter().filter(|s| s.done && !s.got.is_object()).map(|s| format!("{} {}", s.title, s.artist.split(',').next().unwrap_or("")).trim().to_owned()));
            b = b.row(MusicRow { kind: "bringlist".into(), title: if l.title.is_empty() { tr("Imported playlist") } else { l.title.as_str().into() }, note: note.into(), at: i as i32,
                on: l.take, new: l.put, more: l.liked || !l.id.is_empty(), shuffle: j.going, far: if l.songs.is_empty() { 0.0 } else { done as f32 / l.songs.len() as f32 }, ..Default::default() });
        }
        let (done, all) = carry::far(&j);
        let left = j.lists.iter().any(|l| l.take && !l.put);
        b = b.row(MusicRow { kind: "bringgo".into(), on: j.going, play: left, far: if all > 0 { done as f32 / all as f32 } else { 0.0 },
            title: if j.waiting { tr("No answer just now. It goes on by itself") } else if j.going || done > 0 { format!("{done} / {all}").into() } else { SharedString::default() }, ..Default::default() });
        if !lost.is_empty() {
            b = b.row(MusicRow { kind: "title".into(), title: n("{n} not found", lost.len()).into(), ..Default::default() });
            for q in lost.into_iter().take(300) { b = b.plain("lost", &q); }
        }
        self.put(b, true);
    }

    fn bring_again(&mut self) { self.bring_glance(true); }

    /// Five times a second: how far it is, at the side and on its page.
    pub(crate) fn bring_glance(&mut self, force: bool) {
        let g = carry::glance();
        if !force && g == self.music.bring_at { return; }
        let m = self.music.w.global::<Music>();
        m.set_bring_note(match g { Some((done, all, true)) => format!("{} {}%", trs("Bringing in"), if all > 0 { done * 100 / all } else { 0 }).into(), _ => "".into() });
        self.music.bring_at = g;
        if self.music.on_page(&Page::Bring) { self.page_bring(); }
    }

    /// Everything was looked for.
    pub(crate) fn brought(&mut self) {
        self.list_changed();
        self.bring_again();
        self.say_do(&trs("Your playlists are in the library"), "Open", |u| u.music_go(Page::Library));
    }

    /// A link that was pasted: the song plays, the album opens, another app's playlist is read. False: these are words.
    pub(crate) fn follow_link(&mut self, t: &str) -> bool {
        let Some(l) = carry::link(t) else { return false };
        match l {
            carry::Link::Song(id) => bg(move || (engine::call_raw("details", json!({ "id": id })), id), |u, (r, id)| match r {
                Ok(v) => {
                    let s = |k: &str| v[k].as_str().unwrap_or("").to_owned();
                    u.play_songs(vec![Song { id, title: s("title"), artist: s("author"), artist_id: s("channelId"), length_sec: v["lengthSec"].as_i64().unwrap_or(0), ..Default::default() }], 0, false, true);
                }
                Err(e) => u.say(&trs(&e.text)),
            }),
            carry::Link::List(id) => self.music_go(Page::List { id, title: String::new() }),
            carry::Link::Album(id) => self.music_go(Page::Album(id)),
            carry::Link::Artist(id) => self.music_go(Page::Artist(id)),
            carry::Link::Elsewhere(url) => { self.music_go(Page::Bring); self.bring_link(url); }
        }
        true
    }

    fn bring_link(&mut self, url: String) {
        if std::mem::replace(&mut self.music.bring_busy, true) { return; }
        self.music.bring_says.clear();
        self.bring_again();
        bg(move || carry::from_link(&url), |u, r| {
            u.music.bring_busy = false;
            match r { Ok(l) => { carry::offer(vec![l]); u.music.w.global::<Music>().set_bring_link("".into()); } Err(e) => u.music.bring_says = e }
            u.bring_again();
        });
    }

    /// What is pressed on that page.
    pub(crate) fn bring(&mut self, what: &str, i: usize) {
        match what {
            "read" => {
                let t = self.music.w.global::<Music>().get_bring_link().trim().to_string();
                match carry::link(&t) {
                    None => { self.music.bring_says = trs("Couldn't read this link. Is the playlist public?"); self.bring_again(); }
                    Some(carry::Link::Elsewhere(url)) => self.bring_link(url),
                    // (YouTube's own: nothing has to be looked for)
                    Some(carry::Link::List(id)) => {
                        self.music.w.global::<Music>().set_bring_link("".into());
                        self.say(&trs("Saving…"));
                        bg(move || engine::call_raw("musicList", json!({ "id": id })), |u, r| match r {
                            Ok(v) => u.keep_list(v["title"].as_str().unwrap_or("").to_owned(), crate::music::songs_of(&v["songs"])),
                            Err(e) => u.say(&trs(&e.text)),
                        });
                    }
                    Some(_) => { self.follow_link(&t); }
                }
            }
            "files" => {
                let d = rfd::AsyncFileDialog::new().set_parent(&self.music.w.window().window_handle())
                    .add_filter("Spotify, Apple Music, Exportify, TuneMyMusic, Soundiiz, M3U", &["csv", "json", "txt", "tsv", "m3u", "m3u8"]).add_filter("*", &["*"]);
                crate::extra::pick(d.pick_files(), |_, all| bg(move || {
                    all.iter().filter(|f| std::fs::metadata(f.path()).is_ok_and(|m| m.len() < 100_000_000)).filter_map(|f| {
                        let name = f.path().file_stem()?.to_string_lossy().into_owned();
                        Some(carry::from_file(&name, &carry::letters(&std::fs::read(f.path()).ok()?)))
                    }).flatten().collect::<Vec<_>>()
                }, |u, l| {
                    u.music.bring_says = if l.is_empty() { trs("Couldn't find anything to import in this file") } else { String::new() };
                    carry::offer(l);
                    u.bring_again();
                }));
            }
            "take" => { let on = carry::now().and_then(|j| j.lists.get(i).map(|l| !l.take)).unwrap_or(true); carry::take(i, on); self.bring_again(); }
            "begin" => { carry::begin(); self.bring_again(); }
            "stop" => { carry::stop(); self.bring_again(); }
            "clear" => { carry::forget(); self.music.bring_says.clear(); self.bring_again(); }
            "open" => if let Some(l) = carry::now().and_then(|j| j.lists.get(i).cloned()) { self.music_go(if l.liked { Page::Liked } else { Page::Mine(l.id) }); },
            _ => {}
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn s(id: &str, title: &str, by: &str, len: i64) -> Song { Song { id: id.into(), title: title.into(), artist: by.into(), length_sec: len, ..Default::default() } }
    fn ids(l: &[Song]) -> String { l.iter().map(|s| s.id.as_str()).collect() }

    #[test]
    fn found_and_sorted() {
        let all = [s("a", "“Zebra”", "Cher", 3), s("b", "Apple", "ABBA", 2), s("c", "mango", "Blur", 1)];
        let plays = HashMap::from([("c".to_string(), 4)]);
        for (by, want) in [("", "abc"), ("new", "cba"), ("title", "bca"), ("artist", "bca"), ("length", "cba"), ("plays", "cab")] { assert_eq!(ids(&arrange(&all, by, "", &plays)), want, "{by}"); }
        assert_eq!(ids(&arrange(&all, "", "ab ppl", &plays)), "b");
        assert_eq!(ids(&arrange(&all, "", "nothing", &plays)), "");
    }

    #[test]
    fn the_same_song_twice() {
        let all = [s("a", "Hey, You", "X, Y", 3), s("b", "hey you", "X - Topic", 3), s("c", "Hey You (Live)", "X", 3), s("d", "Hey you", "Z", 3)];
        assert_eq!(ids(&once_each(&all)), "acd");
    }
}

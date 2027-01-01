//! What stands beside the page in TubeHaus Music: your library at the left (playlists, and the albums, artists and public
//! playlists that were kept), who sings what plays at the right; songs picked with Ctrl and Shift, and songs pulled onto a
//! playlist.
//!
//! The albums and artists kept, what is pinned and when each was last opened are kept on this computer (window.json,
//! "musicshelf"); playlists and liked songs are in the library itself, like everywhere else.
use std::collections::{BTreeSet, HashMap, HashSet};
use std::rc::Rc;
use std::time::{SystemTime, UNIX_EPOCH};

use serde_json::{json, Value};
use slint::{Color, ComponentHandle, Image, Model, ModelRc, VecModel};

use crate::models::*;
use crate::music::{card_item, cover, text, Page};
use crate::pages::opt;
use crate::{art, bg, engine, keep, tr, trs, Img, Ui};
use crate::{CardItem, Credit, MenuOption, Music, MusicWindow};

const SHELF: &str = "musicshelf";
/// The artists' pictures that were found, so Home has them at once.
const FACES: &str = "musicfaces";
/// The ways the library is sorted.
pub(crate) const SORTS: [(&str, &str); 3] = [("", "Recents"), ("added", "Recently added"), ("name", "Name")];

/// A playlist's four covers on their way, which they are, and what they became.
#[derive(Default)]
pub(crate) struct Four { of: Vec<String>, came: [Option<Image>; 4], made: Option<Image> }

pub(crate) struct Beside {
    cards: Vec<Card>,
    model: Rc<VecModel<CardItem>>,
    fours: HashMap<String, Four>,
    /// the pictures in the circles of what makes itself: a mix, a radio
    stations: HashMap<String, Vec<String>>,
    /// the song whose makers are shown
    made_by: String,
    /// whose words and picture the panel at the right has
    singer: (String, String, String),
    hauled: Vec<Song>,
    pub(crate) picked: BTreeSet<usize>,
    last: usize,
}

impl Beside {
    pub(crate) fn new(w: &MusicWindow) -> Self {
        let model = Rc::new(VecModel::default());
        w.global::<Music>().set_side_list(ModelRc::from(model.clone()));
        Beside { cards: vec![], model, fours: HashMap::new(), stations: HashMap::new(), made_by: String::new(), singer: Default::default(), hauled: vec![], picked: BTreeSet::new(), last: 0 }
    }
}

fn now() -> i64 { SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_secs() as i64) }

/// Seconds, also out of milliseconds.
fn seconds(t: i64) -> i64 { if t > 100_000_000_000 { t / 1000 } else { t } }

fn shelf_change(f: impl FnOnce(&mut Value)) {
    keep::change(SHELF, |v| { if !v.is_object() { *v = json!({}); } f(v); });
}

fn strings(v: &Value) -> Vec<String> { v.as_array().into_iter().flatten().filter_map(|x| x.as_str()).map(str::to_owned).collect() }

/// One entry of the library: the card, when it came in, when it was opened last.
struct Entry { card: Card, added: i64, used: i64 }

/// In the order picked, what is pinned before the rest (in the order it was pinned).
fn in_order(mut all: Vec<Entry>, sort: &str, pins: &[String]) -> Vec<Card> {
    match sort {
        "name" => all.sort_by_cached_key(|e| e.card.title.to_lowercase()),
        "added" => all.sort_by_key(|e| std::cmp::Reverse(e.added)),
        _ => all.sort_by_key(|e| std::cmp::Reverse(e.used.max(e.added))),
    }
    let place = |e: &Entry| pins.iter().position(|p| *p == e.card.id).unwrap_or(usize::MAX);
    all.sort_by_key(place);
    all.into_iter().map(|e| e.card).collect()
}

/// The first four covers of a playlist that differ; fewer: none.
fn covers(songs: &[Song]) -> Vec<String> {
    let mut had = HashSet::new();
    let of: Vec<String> = songs.iter().take(60).map(cover).filter(|c| had.insert(c.clone())).take(4).collect();
    if of.len() == 4 { of } else { vec![] }
}

impl Ui {
    // ------------------------------------------------------------------ the library at the side
    fn shelf_cards(&self) -> Vec<(Card, i64)> {
        keep::part(SHELF)["cards"].as_array().into_iter().flatten()
            .filter_map(|c| Some((serde_json::from_value::<Card>(c.clone()).ok().filter(|c| !c.id.is_empty())?, c["at"].as_i64().unwrap_or(0)))).collect()
    }

    pub(crate) fn on_shelf(&self, id: &str) -> bool { keep::part(SHELF)["cards"].as_array().is_some_and(|a| a.iter().any(|c| c["id"] == id)) }

    /// An album, an artist or a public playlist into the library, or out of it.
    pub(crate) fn shelve(&mut self, c: &Card, on: bool) {
        let mut v = serde_json::to_value(c).unwrap_or_default();
        v["at"] = now().into();
        shelf_change(|s| {
            let mut all: Vec<Value> = s["cards"].as_array().cloned().unwrap_or_default();
            all.retain(|x| x["id"] != c.id.as_str());
            if on { all.insert(0, v); } else if let Some(p) = s["pins"].as_array_mut() { p.retain(|x| x != c.id.as_str()); }
            s["cards"] = all.into();
        });
        self.fill_side();
        let m = self.music.w.global::<Music>();
        if m.get_head_id().as_str() == c.id { m.set_kept(on); }
    }

    pub(crate) fn pinned(&self, id: &str) -> bool { strings(&keep::part(SHELF)["pins"]).iter().any(|p| p == id) }

    pub(crate) fn pin(&mut self, id: &str, on: bool) {
        shelf_change(|s| {
            let mut all = strings(&s["pins"]);
            all.retain(|p| p != id);
            if on { all.push(id.to_owned()); }
            s["pins"] = all.into();
        });
        self.fill_side();
    }

    /// It was opened or played: it goes to the top of the recent ones.
    pub(crate) fn used(&mut self, id: &str) {
        if !self.on_shelf(id) && !self.lib["playlists"][id].is_object() { return; }
        shelf_change(|s| {
            if !s["used"].is_object() { s["used"] = json!({}); }
            s["used"][id] = now().into();
            // (what was thrown away long ago isn't remembered for ever)
            if let Some(o) = s["used"].as_object_mut().filter(|o| o.len() > 600) {
                let mut at: Vec<i64> = o.values().filter_map(Value::as_i64).collect();
                at.sort_unstable();
                let from = at[at.len() - 400];
                o.retain(|_, t| t.as_i64().unwrap_or(0) >= from);
            }
        });
        self.fill_side();
    }

    /// Everything in the library, sorted, without what the chips and the field at the side leave out.
    fn side_cards(&self, only: &str, sort: &str, find: &str) -> Vec<Card> {
        let shelf = keep::part(SHELF);
        let used = |id: &str| shelf["used"][id].as_i64().unwrap_or(0);
        let lists = self.lib["playlists"].as_object();
        let mut all: Vec<Entry> = self.my_lists().into_iter().map(|mut c| {
            c.subtitle = format!("{} · {}", trs("Playlist"), c.subtitle);
            let added = lists.and_then(|l| l.get(&c.id)).map_or(0, |p| seconds(p["updated"].as_i64().unwrap_or(0)));
            Entry { used: used(&c.id), added, card: c }
        }).collect();
        all.extend(self.shelf_cards().into_iter().map(|(mut c, added)| {
            if c.subtitle.is_empty() || c.kind == "artist" { c.subtitle = trs(match c.kind.as_str() { "artist" => "Artist", "album" => "Album", _ => "Playlist" }); }
            Entry { used: used(&c.id), added, card: c }
        }));
        let words = find.to_lowercase();
        all.retain(|e| {
            let kind = match only { "playlists" => matches!(e.card.kind.as_str(), "local" | "playlist"), "albums" => e.card.kind == "album", "artists" => e.card.kind == "artist", _ => true };
            kind && (words.is_empty() || format!("{} {}", e.card.title, e.card.subtitle).to_lowercase().contains(&words))
        });
        in_order(all, sort, &strings(&shelf["pins"]))
    }

    /// Your liked songs and those on this computer, as cards.
    pub(crate) fn kept_cards(&self) -> Vec<Card> {
        [("liked", "Liked songs"), ("saved", "Saved songs")].into_iter().filter_map(|(k, name)| {
            let n = self.music_data[k].as_array().map_or(0, Vec::len);
            if n == 0 && k == "saved" { return None; }
            Some(Card { id: k.into(), title: trs(name), subtitle: format!("{} · {}", trs("Playlist"), trs("{n} songs").replace("{n}", &n.to_string())), art: String::new(), kind: k.into() })
        }).collect()
    }

    /// What was opened last, whatever the side leaves out.
    pub(crate) fn recent_cards(&self) -> Vec<Card> { self.side_cards("", "", "") }

    pub(crate) fn fill_side(&mut self) {
        let w = self.music.w.clone_strong(); let m = w.global::<Music>();
        let shelf = keep::part(SHELF);
        let (only, sort, find) = (m.get_side_only().to_string(), text(&shelf["sort"]).to_owned(), m.get_side_find().trim().to_string());
        m.set_side_sort(tr(SORTS.iter().find(|s| s.0 == sort).map_or("Recents", |s| s.1)));
        let mut cards = if find.is_empty() && matches!(only.as_str(), "" | "playlists") { self.kept_cards() } else { vec![] };
        cards.extend(self.side_cards(&only, &sort, &find));
        let pins = strings(&shelf["pins"]);
        let model = self.music.beside.model.clone();
        let have: HashMap<String, Image> = model.iter().filter(|c| c.art.size().width > 0).map(|c| (c.id.to_string(), c.art)).collect();
        let items: Vec<CardItem> = cards.iter().map(|c| {
            let mut x = card_item(c);
            x.pinned = pins.contains(&c.id);
            if let Some(a) = self.four_of(&c.id).or_else(|| have.get(&c.id).cloned()) { x.art = a; }
            x
        }).collect();
        self.music.beside.cards = cards;
        // what is the same stays: the list isn't drawn anew for every song that is liked
        if model.row_count() == items.len() {
            for (i, x) in items.into_iter().enumerate() { if model.row_data(i).as_ref() != Some(&x) { model.set_row_data(i, x); self.side_seen(i); } }
        } else { model.set_vec(items); }
    }

    /// That row came on screen: its picture.
    pub(crate) fn side_seen(&mut self, i: usize) {
        let Some(c) = self.music.beside.cards.get(i).cloned() else { return };
        if c.kind == "local" && self.ask_four(&c.id) { return; }
        if self.music.beside.model.row_data(i).is_some_and(|x| x.art.size().width > 0) { return; }
        self.image(&c.art, Img::Kept(c.id));
    }

    pub(crate) fn side_card(&self, c: &CardItem) -> Option<Card> { self.music.beside.cards.iter().find(|x| x.id.as_str() == c.id.as_str() && x.kind.as_str() == c.kind.as_str()).cloned() }

    pub(crate) fn side_sort(&mut self, by: &str) { shelf_change(|s| s["sort"] = by.into()); self.fill_side(); }

    pub(crate) fn side_sorts(&self) -> Vec<MenuOption> {
        let shelf = keep::part(SHELF);
        SORTS.iter().map(|(k, name)| { let mut o = opt(k, &trs(name), ""); o.on = *k == text(&shelf["sort"]); o }).collect()
    }

    // ------------------------------------------------------------------ four covers in one
    fn four_of(&self, id: &str) -> Option<Image> { self.music.beside.fours.get(id)?.made.clone() }

    /// A playlist of yours, as its card is drawn: true when its four covers are there or on their way.
    pub(crate) fn ask_four(&mut self, id: &str) -> bool {
        let of = covers(&self.local_songs(id));
        if of.is_empty() { self.music.beside.fours.remove(id); return false; }
        self.ask_made(id, of)
    }

    /// What is in the circles of that card: the first in the middle, and two others or none.
    pub(crate) fn station(&mut self, id: &str, of: impl IntoIterator<Item = String>) {
        let mut had = HashSet::new();
        let mut of: Vec<String> = of.into_iter().filter(|u| !u.is_empty() && had.insert(u.clone())).take(3).collect();
        if of.len() == 2 { of.pop(); }
        self.music.beside.stations.insert(id.to_owned(), of);
    }

    pub(crate) fn ask_station(&mut self, id: &str) -> bool {
        let Some(of) = self.music.beside.stations.get(id).filter(|o| !o.is_empty()).cloned() else { return false };
        self.ask_made(id, of)
    }

    fn ask_made(&mut self, id: &str, of: Vec<String>) -> bool {
        let f = self.music.beside.fours.entry(id.to_owned()).or_default();
        if f.of == of {
            if let Some(img) = f.made.clone() { self.put_four(id, img); }
            return true;
        }
        *f = Four { of: of.clone(), ..Four::default() };
        for (k, url) in of.iter().enumerate() { self.image(url, Img::Four(id.to_owned(), k, url.clone())); }
        true
    }

    fn put_four(&mut self, id: &str, img: Image) {
        for list in [self.music.beside.model.clone()].into_iter().chain(self.music.card_models(id)) {
            for k in 0..list.row_count() {
                if let Some(mut x) = list.row_data(k).filter(|x| x.id.as_str() == id && x.art != img) { x.art = img.clone(); list.set_row_data(k, x); }
            }
        }
        let m = self.music.w.global::<Music>();
        // (a circle of faces is a card's, not a page's)
        if m.get_head_id().as_str() == id && !self.music.beside.stations.contains_key(id) { m.set_tint(art::tint(&img)); m.set_cover(img); }
    }

    /// A picture came for what is in this file.
    pub(crate) fn put_beside(&mut self, to: &Img, img: Image) {
        match to {
            Img::Kept(id) => {
                let model = &self.music.beside.model;
                if let Some(k) = (0..model.row_count()).find(|&k| model.row_data(k).is_some_and(|x| x.id.as_str() == id)) {
                    if let Some(mut x) = model.row_data(k) { x.art = img; model.set_row_data(k, x); }
                }
            }
            Img::Four(id, k, url) => {
                let Some(f) = self.music.beside.fours.get_mut(id).filter(|f| f.of.get(*k) == Some(url)) else { return };
                f.came[*k] = Some(img);
                let made = if f.of.len() == 4 {
                    let [Some(a), Some(b), Some(c), Some(d)] = f.came.clone() else { return };
                    art::four(&[a, b, c, d])
                } else { art::station(&f.came) };
                let Some(made) = made else { return };
                if f.came.iter().flatten().count() == f.of.len() { f.came = Default::default(); }
                f.made = Some(made.clone());
                self.put_four(id, made);
            }
            Img::Singer(id) => if self.music.beside.singer.0 == *id { self.music.w.global::<Music>().set_singer_art(img); },
            _ => {}
        }
    }

    // ------------------------------------------------------------------ who sings what plays
    /// Who wrote, arranged and made it, and the label's own line.
    fn fill_credits(&mut self) {
        let Some(id) = self.music.now.as_ref().map(|s| s.id.clone()) else { return };
        if id == self.music.beside.made_by { return; }
        self.music.beside.made_by.clone_from(&id);
        self.music.w.global::<Music>().set_credits(Default::default());
        bg(move || (crate::bridge::credits(&id), id), |u, (r, id)| {
            if u.music.beside.made_by != id { return; }
            // (no answer: the next look asks again)
            let Some(v) = r else { u.music.beside.made_by.clear(); return };
            let m = u.music.w.global::<Music>();
            m.set_credits(crate::music::model(v["people"].as_array().into_iter().flatten().map(|p| Credit {
                name: text(&p["name"]).into(),
                did: p["roles"].as_array().into_iter().flatten().map(|r| trs(text(r))).collect::<Vec<_>>().join(" · ").into(),
            }).collect()));
            m.set_credits_line([text(&v["label"]), text(&v["date"])].into_iter().filter(|t| !t.is_empty()).collect::<Vec<_>>().join("\n").into());
        });
    }

    /// Another song, or the panel was opened: its artist's picture and words, asked for only while they are looked at.
    pub(crate) fn fill_singer(&mut self) {
        let w = self.music.w.clone_strong(); let m = w.global::<Music>();
        if (m.get_side() != "now" && m.get_page() != "now") || !self.music.playing_song { return; }
        self.fill_credits();
        let Some(id) = self.music.now.as_ref().map(|s| s.artist_id.clone()) else { return };
        m.set_singer_followed(!id.is_empty() && self.lib["subs"][id.as_str()].is_object());
        if id == self.music.beside.singer.0 { return; }
        self.music.beside.singer = (id.clone(), String::new(), String::new());
        m.set_singer("".into());
        m.set_singer_art(Image::default());
        if id.is_empty() { return; }
        bg(move || (engine::call_raw("artist", json!({ "id": id })), id), |u, (r, id)| {
            if u.music.beside.singer.0 != id { return; }
            // (without an answer the panel is there without this part; the next song asks again)
            let Ok(a) = r else { u.music.beside.singer.0.clear(); return };
            let m = u.music.w.global::<Music>();
            m.set_singer(text(&a["name"]).into());
            m.set_singer_line(text(&a["audience"]).into());
            m.set_singer_about(text(&a["about"]).into());
            let face = text(&a["art"]).to_owned();
            u.image(&face, Img::Singer(id.clone()));
            u.music.beside.singer = (id, text(&a["name"]).into(), face);
        });
    }

    pub(crate) fn follow_singer(&mut self) { let (id, name, face) = self.music.beside.singer.clone(); self.follow_artist(id, name, face); }

    /// An artist is followed, or no longer: their channel is subscribed to, and they are in the library.
    pub(crate) fn follow_artist(&mut self, id: String, name: String, face: String) {
        if id.is_empty() { return; }
        let on = !self.lib["subs"][id.as_str()].is_object();
        if let Err(e) = engine::call_raw("subscribe", json!({ "id": id, "name": name, "thumb": face, "on": on })) { self.say(&trs(&e.text)); return; }
        self.refresh_store(true);
        self.shelve(&Card { id: id.clone(), title: name, subtitle: String::new(), art: face, kind: "artist".into() }, on);
        let m = self.music.w.global::<Music>();
        if m.get_head_id().as_str() == id { m.set_followed(on); }
        if self.music.beside.singer.0 == id { m.set_singer_followed(on); }
    }

    // ------------------------------------------------------------------ the artists' pictures
    pub(crate) fn face(&self, id: &str) -> String { keep::part(FACES)[id].as_str().unwrap_or("").to_owned() }

    /// Of the artists on the page whose picture isn't known: a few are asked for, one after the other.
    pub(crate) fn ask_faces(&mut self) {
        let ids: Vec<String> = self.music.cards.iter().filter(|c| c.kind == "artist" && c.art.is_empty()).map(|c| c.id.clone()).take(6).collect();
        if ids.is_empty() { return; }
        bg(move || ids.into_iter().filter_map(|id| {
            let a = engine::call_raw("artist", json!({ "id": id })).ok()?;
            Some((id, text(&a["art"]).to_owned())).filter(|x| !x.1.is_empty())
        }).collect::<Vec<_>>(), |u, found| {
            keep::change(FACES, |v| {
                if !v.as_object().is_some_and(|o| o.len() < 400) { *v = json!({}); }
                for (id, url) in &found { v[id.as_str()] = url.as_str().into(); }
            });
            for (id, url) in found {
                let Some(i) = u.music.cards.iter().position(|c| c.id == id) else { continue };
                u.music.cards[i].art.clone_from(&url);
                u.image(&url, Img::Card(i, id));
            }
        });
    }

    // ------------------------------------------------------------------ songs picked, and pulled
    pub(crate) fn pick_song(&mut self, i: usize, range: bool) {
        if i >= self.music.songs.len() { return; }
        let b = &mut self.music.beside;
        if range && !b.picked.is_empty() { b.picked.extend(b.last.min(i)..=b.last.max(i)); }
        else if !b.picked.remove(&i) { b.picked.insert(i); }
        b.last = i;
        self.picks_show();
    }

    /// Ctrl+A on a list of songs.
    pub(crate) fn pick_all(&mut self) {
        if !self.music.w.global::<Music>().get_has_head() { return; }
        self.music.beside.picked = (0..self.head_songs().len()).collect();
        self.picks_show();
    }

    pub(crate) fn picks_show(&mut self) {
        let n = self.music.beside.picked.len();
        let m = self.music.w.global::<Music>();
        m.set_picked(n as i32);
        m.set_picked_says(trs("{n} songs").replace("{n}", &n.to_string()).into());
        self.mark_songs();
    }

    pub(crate) fn picks_drop(&mut self) { if !self.music.beside.picked.is_empty() { self.music.beside.picked.clear(); self.picks_show(); } }

    fn picks(&self) -> Vec<Song> { self.music.beside.picked.iter().filter_map(|i| self.music.songs.get(*i)).cloned().collect() }

    pub(crate) fn picks_do(&mut self, what: &str, x: f32, y: f32) {
        let songs = self.picks();
        if songs.is_empty() && what != "none" { return; }
        match what {
            "play" => self.play_songs(songs, 0, false, false),
            "next" => self.queue_in(songs, true),
            "queue" => self.queue_in(songs, false),
            // (they stay picked while the menu is open)
            "add" => { self.add_menu(songs, x, y); return; }
            "like" => self.like_all(songs),
            "save" => self.save_songs(songs, true),
            "out" => self.take_all_out(songs),
            _ => {}
        }
        self.picks_drop();
    }

    fn like_all(&mut self, songs: Vec<Song>) {
        let new: Vec<Song> = songs.into_iter().filter(|s| !self.liked_song(&s.id)).collect();
        if !new.is_empty() {
            if let Err(e) = engine::call_raw("likeSongs", json!({ "songs": new })) { self.say(&trs(&e.text)); return; }
            self.refresh_store(true);
            self.music_store_changed();
        }
        self.say(&trs("Added to your liked songs"));
    }

    /// A song is being pulled; one of those that are picked: all of them.
    pub(crate) fn haul_song(&mut self, i: usize) {
        let songs = if self.music.beside.picked.contains(&i) { self.picks() } else { self.music.songs.get(i).cloned().into_iter().collect() };
        let m = self.music.w.global::<Music>();
        m.set_haul(match songs.as_slice() { [] => return, [s] => s.title.as_str().into(), all => trs("{n} songs").replace("{n}", &all.len().to_string()).into() });
        m.set_haul_at("".into());
        m.set_haul_on(true);
        self.music.beside.hauled = songs;
    }

    /// Let go: over a playlist at the side they go into it.
    pub(crate) fn drop_song(&mut self) {
        let songs = std::mem::take(&mut self.music.beside.hauled);
        let to = { let m = self.music.w.global::<Music>(); let to = m.get_haul_at().to_string(); m.set_haul_at("".into()); m.set_haul_on(false); to };
        if songs.is_empty() || to.is_empty() { return; }
        if to == "liked" { self.like_all(songs); } else { self.put_in(to, songs); }
        self.picks_drop();
    }

    pub(crate) fn song_go(&mut self, i: usize, to: &str) {
        let Some(s) = self.music.songs.get(i).cloned() else { return };
        match to {
            "album" if !s.album_id.is_empty() => self.music_go(Page::Album(s.album_id)),
            "artist" if !s.artist_id.is_empty() => self.music_go(Page::Artist(s.artist_id)),
            _ => {}
        }
    }
}

/// The colour behind Liked songs and Saved songs.
pub(crate) fn of_ours() -> Color { Color::from_rgb_u8(0x12, 0x8C, 0x80) }

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_library_in_order() {
        let e = |id: &str, title: &str, added, used| Entry { card: Card { id: id.into(), title: title.into(), ..Default::default() }, added, used };
        let all = || vec![e("a", "b side", 1, 9), e("b", "Abba", 5, 0), e("c", "Cher", 3, 4)];
        let ids = |sort, pins: &[&str]| in_order(all(), sort, &pins.iter().map(|p| (*p).to_string()).collect::<Vec<_>>()).into_iter().map(|c| c.id).collect::<String>();
        assert_eq!((ids("", &[]), ids("added", &[]), ids("name", &[])), ("abc".into(), "bca".into(), "bac".into()));
        assert_eq!(ids("name", &["c", "a"]), "cab");
        assert_eq!((seconds(1_790_000_000_000), seconds(1_790_000_000)), (1_790_000_000, 1_790_000_000));
    }

    #[test]
    fn four_that_differ() {
        let s = |id: &str| Song { id: id.into(), art: format!("{id}.jpg"), ..Default::default() };
        assert!(covers(&[s("a"), s("a"), s("b"), s("c")]).is_empty());
        assert_eq!(covers(&[s("a"), s("a"), s("b"), s("c"), s("d"), s("e")]), ["a.jpg", "b.jpg", "c.jpg", "d.jpg"]);
    }
}

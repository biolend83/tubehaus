//! What was listened to, on this computer only: which song on which day. From it come the lists that make themselves (On
//! repeat, Most played, Not heard lately) and the page with your numbers. Nothing of it is sent anywhere, and nothing is
//! written while the history is off.
use std::collections::HashMap;

use serde_json::{json, Value};

use crate::models::Song;
use crate::{engine, keep};

/// So many plays are kept, the newest.
const MOST: usize = 30_000;
const MONTH: u32 = 30;

#[derive(Default)]
pub struct Heard { songs: HashMap<String, Song>, plays: Vec<(u32, String)>, read: bool }

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Kind { Repeat, Most, Lost }

impl Kind {
    pub fn of(id: &str) -> Option<Self> { Some(match id { "repeat" => Self::Repeat, "most" => Self::Most, "lost" => Self::Lost, _ => return None }) }
    pub fn id(self) -> &'static str { match self { Self::Repeat => "repeat", Self::Most => "most", Self::Lost => "lost" } }
    pub fn name(self) -> &'static str { match self { Self::Repeat => "On repeat", Self::Most => "Most played", Self::Lost => "Not heard lately" } }
    pub fn about(self) -> &'static str {
        match self {
            Self::Repeat => "What you played most in the last 30 days",
            Self::Most => "What you played most of all",
            Self::Lost => "You used to play these, and haven't for a month",
        }
    }
}

/// The day, counted from 1970.
pub fn today() -> u32 { (std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |d| d.as_secs()) / 86_400) as u32 }

/// It was listened to: half of it, or half a minute.
pub fn enough(ms: i64, len_ms: i64) -> bool { ms >= 30_000 || (len_ms > 0 && ms * 2 >= len_ms) }

impl Heard {
    /// From its file, the first time it is needed.
    pub fn open(&mut self) {
        if std::mem::replace(&mut self.read, true) { return; }
        let Some(v) = std::fs::read(keep::beside("heard.json")).ok().and_then(|b| serde_json::from_slice::<Value>(&b).ok()) else { return };
        self.take(&v);
    }

    fn take(&mut self, v: &Value) {
        self.songs = v["songs"].as_array().into_iter().flatten().map(Song::from_meta).filter(|s| !s.id.is_empty()).map(|s| (s.id.clone(), s)).collect();
        self.plays = v["plays"].as_array().into_iter().flatten().filter_map(|p| Some((p[0].as_u64()? as u32, p[1].as_str()?.to_owned()))).filter(|p| self.songs.contains_key(&p.1)).collect();
    }

    fn said(&self) -> Value { json!({ "songs": self.songs.values().map(Song::meta).collect::<Vec<_>>(), "plays": self.plays }) }

    pub fn add(&mut self, s: &Song, day: u32) {
        self.open();
        self.songs.insert(s.id.clone(), s.clone());
        self.plays.push((day, s.id.clone()));
        if self.plays.len() > MOST {
            self.plays.drain(..MOST / 10);
            let left: std::collections::HashSet<&str> = self.plays.iter().map(|p| p.1.as_str()).collect();
            self.songs.retain(|k, _| left.contains(k.as_str()));
        }
        let v = self.said();
        // (one after the other, so an older one never comes last)
        engine::later(move || if let Err(e) = keep::write(&keep::beside("heard.json"), v.to_string().as_bytes()) { crate::bridge::note(&format!("heard.json: {e}")); });
    }

    pub fn forget(&mut self) {
        *self = Self { read: true, ..Self::default() };
        engine::later(|| { let _ = std::fs::remove_file(keep::beside("heard.json")); });
    }

    /// How often each was played from that day on; as often: the one heard last is first.
    fn counted(&self, from: u32) -> Vec<(&str, usize)> {
        let mut n: HashMap<&str, (usize, usize)> = HashMap::new();
        for (i, (_, id)) in self.plays.iter().enumerate().filter(|p| p.1.0 >= from) { let x = n.entry(id).or_default(); *x = (x.0 + 1, i); }
        let mut all: Vec<_> = n.into_iter().collect();
        all.sort_by(|a, b| b.1.cmp(&a.1));
        all.into_iter().map(|(id, (n, _))| (id, n)).collect()
    }

    fn songs_of(&self, l: Vec<(&str, usize)>, most: usize) -> Vec<(Song, usize)> {
        l.into_iter().filter_map(|(id, n)| Some((self.songs.get(id)?.clone(), n))).take(most).collect()
    }

    /// How often each was played in all.
    pub fn plays(&mut self) -> HashMap<String, usize> {
        self.open();
        self.counted(0).into_iter().map(|(id, n)| (id.to_owned(), n)).collect()
    }

    pub fn list(&mut self, k: Kind, day: u32) -> Vec<(Song, usize)> {
        self.open();
        let month = day.saturating_sub(MONTH);
        match k {
            Kind::Repeat => self.songs_of(self.counted(month).into_iter().filter(|x| x.1 > 1).collect(), 50),
            Kind::Most => self.songs_of(self.counted(0), 100),
            Kind::Lost => {
                let lately: std::collections::HashSet<&str> = self.plays.iter().filter(|p| p.0 >= month).map(|p| p.1.as_str()).collect();
                self.songs_of(self.counted(0).into_iter().filter(|x| x.1 > 2 && !lately.contains(x.0)).collect(), 100)
            }
        }
    }

    /// Since a day: the plays, how many songs, the days there was music, and the songs and artists played most.
    pub fn since(&mut self, from: u32) -> Since {
        self.open();
        let songs = self.songs_of(self.counted(from), usize::MAX);
        let mut by: Vec<(Song, usize)> = vec![];
        let mut at: HashMap<String, usize> = HashMap::new();
        for (s, n) in &songs {
            let name = s.artist.split(',').next().unwrap_or("").trim().to_owned();
            if name.is_empty() { continue; }
            match at.get(&name) { Some(i) => by[*i].1 += n, None => { at.insert(name.clone(), by.len()); by.push((Song { artist: name, ..s.clone() }, *n)); } }
        }
        by.sort_by_key(|x| std::cmp::Reverse(x.1));
        let days: std::collections::HashSet<u32> = self.plays.iter().map(|p| p.0).filter(|d| *d >= from).collect();
        let sec = songs.iter().map(|(s, n)| s.length_sec * *n as i64).sum();
        Since { plays: songs.iter().map(|x| x.1).sum(), count: songs.len(), days: days.len(), sec, artists: by, songs }
    }
}

pub struct Since {
    pub plays: usize,
    pub count: usize,
    pub days: usize,
    pub sec: i64,
    pub songs: Vec<(Song, usize)>,
    /// (a song of theirs, with only their name)
    pub artists: Vec<(Song, usize)>,
}

#[cfg(test)]
mod tests {
    use super::*;

    fn song(id: &str, by: &str) -> Song { Song { id: id.into(), title: id.into(), artist: by.into(), length_sec: 60, ..Default::default() } }

    fn some() -> Heard {
        let mut h = Heard { read: true, ..Default::default() };
        for (id, by) in [("a", "X"), ("b", "X, Y"), ("c", "Z")] { h.songs.insert(id.into(), song(id, by)); }
        h.plays = [(10, "c"), (11, "c"), (12, "c"), (100, "a"), (100, "b"), (101, "a")].map(|(d, i)| (d, i.to_string())).to_vec();
        h
    }
    fn ids(l: &[(Song, usize)]) -> Vec<(&str, usize)> { l.iter().map(|x| (x.0.id.as_str(), x.1)).collect() }

    #[test]
    fn lists_that_make_themselves() {
        let mut h = some();
        assert_eq!(ids(&h.list(Kind::Repeat, 101)), [("a", 2)]);
        assert_eq!(ids(&h.list(Kind::Most, 101)), [("c", 3), ("a", 2), ("b", 1)]);
        assert_eq!(ids(&h.list(Kind::Lost, 101)), [("c", 3)]);
        assert!(h.list(Kind::Lost, 30).is_empty());
    }

    #[test]
    fn your_numbers() {
        let s = some().since(50);
        assert_eq!((s.plays, s.count, s.days, s.sec), (3, 2, 2, 180));
        assert_eq!(s.artists.iter().map(|a| (a.0.artist.as_str(), a.1)).collect::<Vec<_>>(), [("X", 3)]);
    }

    #[test]
    fn written_and_read() {
        let (a, mut b) = (some(), Heard::default());
        b.take(&a.said());
        assert_eq!((b.plays, b.songs.len()), (a.plays, 3));
        assert!(enough(30_000, 200_000) && enough(20_000, 39_000) && !enough(20_000, 200_000));
    }
}

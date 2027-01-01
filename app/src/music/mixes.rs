//! Supermix, Replay and Discover, made from the listening: the same for a day.
use std::collections::HashSet;
use std::hash::{DefaultHasher, Hash, Hasher};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use futures_util::future::join_all;
use serde_json::{Value, json};

use super::shelves::Heard;
use super::{At, Music};
use crate::youtube::tree::{is_video, list, str};

const DAY: Duration = Duration::from_secs(86_400);

/// An order that looks shuffled and is the same for the same `seed`.
fn mixed(mut songs: Vec<Value>, seed: u64) -> Vec<Value> {
    songs.sort_by_cached_key(|s| {
        let mut h = DefaultHasher::new();
        (seed, str(&s["id"])).hash(&mut h);
        h.finish()
    });
    songs
}

/// One of each list in turn, every song once, `most` at the most.
fn woven(lists: &[Vec<Value>], most: usize) -> Vec<Value> {
    let mut seen = HashSet::new();
    let longest = lists.iter().map(Vec::len).max().unwrap_or(0);
    (0..longest).flat_map(|i| lists.iter().filter_map(move |l| l.get(i)))
        .filter(|s| seen.insert(str(&s["id"]).to_owned())).take(most).cloned().collect()
}

fn mix(id: &str, title: &str, songs: Vec<Value>) -> Option<Value> {
    if songs.len() < 8 { return None; }
    let mut names: Vec<&str> = Vec::new();
    for name in songs.iter().map(|s| str(&s["artist"])) {
        if names.len() < 3 && !name.is_empty() && !names.contains(&name) { names.push(name); }
    }
    let cover = songs.iter().map(|s| str(&s["art"])).find(|a| !a.is_empty()).map_or_else(
        || songs.first().map_or_else(String::new, |s| format!("https://i.ytimg.com/vi/{}/mqdefault.jpg", str(&s["id"]))),
        str::to_owned,
    );
    Some(json!({ "id": id, "title": title, "sub": names.join(", "), "art": cover, "songs": songs }))
}

impl Music {
    pub(super) async fn mixes(&self, heard: &Heard, at: At<'_>) -> Value {
        let day = SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_secs() / DAY.as_secs());
        let key = format!("mixes {} {} {day}", at.hl, at.gl);
        if let Some(v) = self.young(&key, DAY) { return Value::clone(&v); }
        let known = self.only_songs(woven(&[heard.recent.clone(), heard.likes.clone()], 200), 4, at).await;
        let had: HashSet<&str> = known.iter().map(|s| str(&s["id"])).collect();
        let known = mixed(known.iter().filter(|s| is_video(str(&s["id"]))).cloned().collect(), day);
        // six songs of the day to start radios from: three for each of the two mixes that go further
        let radios = join_all(known.iter().take(6).map(|s| self.radio(str(&s["id"]), at))).await;
        let (near, far) = radios.split_at(radios.len().min(3));
        let mut parts = near.to_vec();
        parts.push(known.clone());
        let new: Vec<Value> = woven(if far.is_empty() { near } else { far }, 200)
            .into_iter().filter(|s| !had.contains(str(&s["id"]))).take(40).collect();
        let replay = mixed(known.clone(), day.wrapping_add(1)).into_iter().take(40).collect();
        let made = [
            mix("supermix", "Supermix", woven(&parts, 50)),
            mix("replay", "Replay", replay),
            mix("discover", "Discover", new),
        ];
        let out = json!({ "mixes": made.into_iter().flatten().collect::<Vec<_>>() });
        // nothing yet, or YouTube gave no radio: asked again next time
        if list(&out["mixes"]).is_empty() || radios.iter().all(Vec::is_empty) { return out; }
        Value::clone(&self.keep(key, out))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn woven_once_and_steady() {
        let s = |id: &str| json!({ "id": id });
        assert_eq!(woven(&[vec![s("a"), s("b")], vec![s("a"), s("c")]], 9), [s("a"), s("b"), s("c")]);
        let all = vec![s("a"), s("b"), s("c")];
        assert_eq!(mixed(all.clone(), 7), mixed(all, 7));
    }
}

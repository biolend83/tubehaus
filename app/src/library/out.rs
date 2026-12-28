//! The library as files for elsewhere: a whole backup, which can be taken in again, Invidious' export, the CSV Google
//! Takeout uses for subscriptions, and OPML for feed readers.
use serde_json::{Value, json};

use super::State;
use crate::youtube::tree::{escape, list, str};
use crate::youtube::words::{date, now};

pub struct File { pub name: String, pub kind: &'static str, pub body: String }

fn cell(s: &str) -> String { if s.contains([',', '"', '\n', '\r']) { format!("\"{}\"", s.replace('"', "\"\"")) } else { s.to_owned() } }

/// `shorts`: what the recommendations have learned.
pub fn file(format: &str, d: &State, shorts: Value) -> File {
    let day = date(now());
    let channels = || d["subs"].as_object().into_iter().flatten().map(|(id, s)| (id.as_str(), match str(&s["name"]) { "" => id.as_str(), n => n }));
    let ids = |v: &Value| list(v).iter().map(|x| x["id"].clone()).collect::<Vec<_>>();
    match format {
        "invidious" => {
            let lists: Vec<Value> = d["playlists"].as_object().into_iter().flatten().map(|(_, p)| {
                json!({ "title": str(&p["title"]), "description": "", "privacy": "Private", "videos": ids(&p["items"]) })
            }).collect();
            let all = json!({ "subscriptions": channels().map(|c| c.0).collect::<Vec<_>>(), "watch_history": ids(&d["hist"]), "preferences": {}, "playlists": lists });
            File { name: format!("invidious-export-{day}.json"), kind: "application/json", body: serde_json::to_string_pretty(&all).unwrap_or_default() }
        }
        "csv" => {
            let rows: String = channels().map(|(id, name)| format!("{id},http://www.youtube.com/channel/{id},{}\n", cell(name))).collect();
            File { name: format!("subscriptions-{day}.csv"), kind: "text/csv; charset=utf-8", body: format!("Channel Id,Channel Url,Channel Title\n{rows}") }
        }
        "opml" => {
            let rows: String = channels().map(|(id, name)| {
                let name = escape(name);
                format!("\n      <outline text=\"{name}\" title=\"{name}\" type=\"rss\" xmlUrl=\"https://www.youtube.com/feeds/videos.xml?channel_id={id}\"/>")
            }).collect();
            let body = format!("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<opml version=\"1.1\">\n  <head><title>TubeHaus subscriptions</title></head>\n  <body>\n    <outline text=\"YouTube\" title=\"YouTube\">{rows}\n    </outline>\n  </body>\n</opml>\n");
            File { name: format!("subscriptions-{day}.opml"), kind: "text/x-opml; charset=utf-8", body }
        }
        _ => {
            let mut all = json!({ "format": "tubehaus-backup", "version": 1, "exported": now() });
            for (k, v) in d { all[k.as_str()] = v.clone(); }
            all["shorts"] = shorts;
            File { name: format!("tubehaus-backup-{day}.json"), kind: "application/json", body: all.to_string() }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::library::bring::Found;

    #[test]
    fn every_file_can_be_taken_in_again() {
        let id = "UCabcdefghijklmnopqrstuv";
        let d = crate::library::complete(json!({ "subs": { id: { "name": "A, \"B\" & <C>" } }, "hist": [{ "id": "aaaaaaaaaaa", "title": "One", "at": 5 }] }));
        for (format, read) in [("", "tubehaus"), ("invidious", "invidious"), ("csv", "csv"), ("opml", "opml")] {
            let f = file(format, &d, json!({}));
            let got = Found::read(&f.body, &f.name);
            assert_eq!(got.format, read);
            assert_eq!(str(&got.subs[id]["name"]), if format == "invidious" { id } else { "A, \"B\" & <C>" }, "{format}");
        }
    }
}

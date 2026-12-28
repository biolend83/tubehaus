//! What a watch page's answer has beside the video: its most replayed parts, and the songs in it.
use serde_json::{Value, json};

use super::tree::{all, is_video, list, num, str, txt};

/// How much each of a hundred equal parts is replayed (0 to 1), how many seconds they are together, and where the peak is.
/// Without points when the video hasn't any.
pub fn heat(next: &Value) -> Value {
    let tenth = |ms: i64| (ms as f64 / 100.0).round() / 10.0;
    for m in list(&next["frameworkUpdates"]["entityBatchUpdate"]["mutations"]) {
        let l = &m["payload"]["macroMarkersListEntity"]["markersList"];
        if l["markerType"] != "MARKER_TYPE_HEATMAP" { continue; }
        let marks: Vec<&Value> = list(&l["markers"]).iter().take(400).filter(|m| m.is_object()).collect();
        let points: Vec<f64> = marks.iter().map(|m| {
            let n = &m["intensityScoreNormalized"];
            let n = n.as_f64().or_else(|| n.as_str()?.parse().ok()).unwrap_or(0.0);
            (n * 1000.0).round().clamp(0.0, 1000.0) / 1000.0
        }).collect();
        let end = marks.iter().map(|m| num(&m["startMillis"]).unwrap_or(0) + num(&m["durationMillis"]).unwrap_or(0)).max().unwrap_or(0);
        let peak = num(&l["markersDecoration"]["timedMarkerDecorations"][0]["decorationTimeMillis"]).filter(|n| *n >= 0).map(tenth);
        if points.len() >= 10 && end > 0 { return json!({ "heat": points, "span": tenth(end), "peak": peak }); }
    }
    json!({ "heat": [], "span": 0, "peak": null })
}

/// Pictures come from here only.
const COVERS: [&str; 4] = ["lh3.googleusercontent.com", "yt3.googleusercontent.com", "yt3.ggpht.com", "i.ytimg.com"];

/// Whether a list of cards is the "Music" one, and not chapters or people: by its button's icon (the headings are in the
/// asked language), or, when it comes without the button, by its square cards.
fn is_music(cards: &Value) -> bool {
    let icon = &cards["footerButton"]["buttonViewModel"]["iconName"];
    if !icon.is_null() { return icon == "MUSIC"; }
    let c = list(&cards["cards"]);
    !c.is_empty() && c.iter().all(|c| c["videoAttributeViewModel"]["imageStyle"] == "VIDEO_ATTRIBUTE_IMAGE_STYLE_SQUARE")
}

/// The songs YouTube names below a video.
pub fn music(next: &Value) -> Vec<Value> {
    all(&next["engagementPanels"], "horizontalCardListRenderer").into_iter().filter(|c| is_music(c)).flat_map(|c| list(&c["cards"])).filter_map(|c| {
        let v = &c["videoAttributeViewModel"];
        let song = txt(&v["title"]);
        if song.is_empty() { return None; }
        let cover = str(&v["image"]["sources"][0]["url"]);
        let known = cover.strip_prefix("https://").and_then(|u| u.split_once('/')).is_some_and(|(h, _)| COVERS.contains(&h));
        let mut out = json!({ "song": song, "artist": txt(&v["subtitle"]), "album": txt(&v["secondarySubtitle"]), "cover": if known { cover } else { "" } });
        // the song itself, where the card opens one
        let id = &v["onTap"]["innertubeCommand"]["watchEndpoint"]["videoId"];
        if is_video(str(id)) { out["videoId"] = id.clone(); }
        Some(out)
    }).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn replayed(n: i64, peak: &Value) -> Value {
        let marks: Vec<_> = (0..n).map(|i| json!({ "startMillis": (i * 2000).to_string(), "durationMillis": "2000", "intensityScoreNormalized": (i % 10) as f64 / 9.0 })).collect();
        let l = json!({ "markerType": "MARKER_TYPE_HEATMAP", "markers": marks, "markersDecoration": { "timedMarkerDecorations": [{ "decorationTimeMillis": peak }] } });
        json!({ "frameworkUpdates": { "entityBatchUpdate": { "mutations": [{ "payload": { "somethingElse": {} } }, { "payload": { "macroMarkersListEntity": { "markersList": l } } }] } } })
    }

    #[test]
    fn most_replayed() {
        let h = heat(&replayed(100, &json!("2140")));
        assert_eq!((list(&h["heat"]).len(), &h["heat"][9], &h["heat"][1], &h["span"], &h["peak"]), (100, &json!(1.0), &json!(0.111), &json!(200.0), &json!(2.1)));
        assert_eq!(heat(&replayed(3, &json!("2140")))["heat"], json!([]));
        assert!(heat(&replayed(100, &Value::Null))["peak"].is_null());
    }

    #[test]
    fn songs_and_not_people() {
        let card = |cover: &str, id: &str| json!({ "videoAttributeViewModel": { "title": "Song", "subtitle": "Artist", "image": { "sources": [{ "url": cover }] },
            "imageStyle": "VIDEO_ATTRIBUTE_IMAGE_STYLE_SQUARE", "onTap": { "innertubeCommand": { "watchEndpoint": { "videoId": id } } } } });
        let page = |icon: Value, c: Value| json!({ "engagementPanels": [{ "horizontalCardListRenderer": { "cards": [c], "footerButton": { "buttonViewModel": { "iconName": icon } } } }] });
        let got = music(&page(json!("MUSIC"), card("https://yt3.ggpht.com/a", "dQw4w9WgXcQ")));
        assert_eq!(got, [json!({ "song": "Song", "artist": "Artist", "album": "", "cover": "https://yt3.ggpht.com/a", "videoId": "dQw4w9WgXcQ" })]);
        let odd = music(&page(Value::Null, card("https://example.org/a.jpg", "../etc/pass")));
        assert_eq!((&odd[0]["cover"], &odd[0]["videoId"]), (&json!(""), &Value::Null));
        assert!(music(&page(json!("PERSON"), card("", ""))).is_empty());
    }
}

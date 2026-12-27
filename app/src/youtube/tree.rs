//! Finding things in YouTube's answers: deep trees whose shape differs from page to page. A missing step is Null, so a
//! path can be written out (`v["a"]["b"]`) and asked once at its end.
use serde_json::{Value, json};

pub const NONE: &Value = &Value::Null;

/// The first of these that is there and not empty.
pub fn either<'a>(these: &[&'a Value]) -> &'a Value {
    these.iter().copied().find(|v| !empty(v)).unwrap_or(NONE)
}

pub fn empty(v: &Value) -> bool {
    match v {
        Value::Null | Value::Bool(false) => true,
        Value::String(s) => s.is_empty(),
        Value::Array(a) => a.is_empty(),
        Value::Object(o) => o.is_empty(),
        _ => false,
    }
}

pub fn list(v: &Value) -> &[Value] { v.as_array().map_or(&[], Vec::as_slice) }

pub fn str(v: &Value) -> &str { v.as_str().unwrap_or("") }

/// A number, also when it is written as text.
pub fn num(v: &Value) -> Option<i64> { v.as_i64().or_else(|| v.as_str()?.trim().parse().ok()) }

/// YouTube's text in any of its forms: plain, simpleText, runs, or a view model's content.
pub fn txt(v: &Value) -> String {
    if let Some(s) = v.as_str().or_else(|| v["simpleText"].as_str()) { return s.to_owned(); }
    if let Some(runs) = v["runs"].as_array() { return runs.iter().map(|r| str(&r["text"])).collect(); }
    str(&v["content"]).to_owned()
}

/// Everything stored under `key` below `v`, in the page's order; not looked for inside `skip`.
pub fn all_but<'a>(v: &'a Value, key: &str, skip: &[&str]) -> Vec<&'a Value> {
    fn walk<'a>(v: &'a Value, key: &str, skip: &[&str], out: &mut Vec<&'a Value>) {
        match v {
            Value::Array(a) => a.iter().for_each(|x| walk(x, key, skip, out)),
            Value::Object(o) => for (k, x) in o {
                if k == key { out.push(x) } else if !skip.contains(&k.as_str()) { walk(x, key, skip, out) }
            },
            _ => {}
        }
    }
    let mut out = Vec::new();
    walk(v, key, skip, &mut out);
    out
}

pub fn all<'a>(v: &'a Value, key: &str) -> Vec<&'a Value> { all_but(v, key, &[]) }

/// The first of `all`, without looking further.
pub fn first<'a>(v: &'a Value, key: &str) -> &'a Value {
    fn walk<'a>(v: &'a Value, key: &str) -> Option<&'a Value> {
        match v {
            Value::Array(a) => a.iter().find_map(|x| walk(x, key)),
            Value::Object(o) => o.iter().find_map(|(k, x)| if k == key { Some(x) } else { walk(x, key) }),
            _ => None,
        }
    }
    walk(v, key).unwrap_or(NONE)
}

fn word(s: &str) -> bool { s.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-') }

pub fn is_video(s: &str) -> bool { s.len() == 11 && word(s) }

pub fn is_channel(s: &str) -> bool { s.len() == 24 && s.starts_with("UC") && word(s) }

pub fn is_name(s: &str) -> bool { !s.is_empty() && word(s) }

/// The channel a text links to.
pub fn channel_in(v: &Value) -> String {
    all(v, "browseId").into_iter().filter_map(Value::as_str).find(|i| is_channel(i)).unwrap_or("").to_owned()
}

/// A byline: the channel's name and id.
pub fn byline(v: &Value) -> (String, String) { (txt(v), channel_in(v)) }

pub fn https(u: &str) -> String { if u.starts_with("//") { format!("https:{u}") } else { u.to_owned() } }

/// {url, width, height} of a picture's sizes, the smallest first.
pub fn sizes(v: &Value) -> Vec<Value> {
    let mut out: Vec<Value> = list(either(&[&v["thumbnails"], &v["sources"]])).iter()
        .filter(|s| !str(&s["url"]).is_empty())
        .map(|s| json!({ "url": https(str(&s["url"])), "width": num(&s["width"]).unwrap_or(0), "height": num(&s["height"]).unwrap_or(0) }))
        .collect();
    out.sort_by_key(|s| s["width"].as_i64());
    out
}

/// The sizes of the first picture anywhere below: newer pages nest them deeper.
pub fn picture(v: &Value) -> Vec<Value> {
    let here = sizes(v);
    if !here.is_empty() { return here; }
    ["sources", "thumbnails"].iter().flat_map(|k| all(v, k).into_iter().map(|a| sizes(&json!({ "sources": a })))).find(|s| !s.is_empty()).unwrap_or_default()
}

/// The biggest one's address.
pub fn biggest(sizes: &[Value]) -> String { sizes.last().map_or("", |s| str(&s["url"])).to_owned() }

/// A channel's picture in the six sizes the pages know.
pub fn faces(url: &str) -> Vec<Value> {
    let url = https(url);
    if url.is_empty() { return Vec::new(); }
    // the size is in the address: ...=s88-c-k...
    let Some((before, rest)) = url.split_once("=s").filter(|(_, r)| r.starts_with(|c: char| c.is_ascii_digit())) else {
        return vec![json!({ "url": url, "width": 176, "height": 176 })];
    };
    let after = rest.trim_start_matches(|c: char| c.is_ascii_digit());
    [32, 48, 76, 100, 176, 512].iter().map(|s| json!({ "url": format!("{before}=s{s}{after}"), "width": s, "height": s })).collect()
}

pub fn faces_of(v: &Value) -> Vec<Value> { faces(&v.as_str().map_or_else(|| biggest(&picture(v)), str::to_owned)) }

/// The "load more" that goes on with this list: the last one in it.
pub fn more(v: &Value) -> Option<String> {
    let of = |kind| all(v, kind).into_iter().filter_map(|c| first(c, "token").as_str()).next_back().map(str::to_owned);
    of("continuationItemViewModel").or_else(|| of("continuationItemRenderer"))
}

pub fn escape(s: &str) -> String { s.replace('&', "&amp;").replace('<', "&lt;").replace('>', "&gt;").replace('"', "&quot;") }

/// Where a link in a text goes: not through YouTube's redirect page.
pub fn straight(u: &str) -> String {
    if !u.contains("youtube.com/redirect") { return u.to_owned(); }
    let q = u.split_once('?').map_or("", |x| x.1);
    url::form_urlencoded::parse(q.as_bytes()).find(|(k, _)| k == "q").map_or_else(|| u.to_owned(), |(_, v)| v.into_owned())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn paths_and_searches() {
        let v = json!({ "a": { "b": [{ "t": 1 }, { "x": { "t": 2 } }] }, "t": 3, "menu": { "t": 4 } });
        assert_eq!(all_but(&v, "t", &["menu"]), [&json!(1), &json!(2), &json!(3)]);
        assert_eq!(first(&v, "t"), &json!(1));
        assert!(v["a"]["no"]["further"].is_null());
        assert_eq!(first(&v, "none"), NONE);
    }

    #[test]
    fn a_picture_in_six_sizes() {
        let f = faces("//yt3.ggpht.com/abc=s88-c-k");
        assert_eq!((f.len(), str(&f[0]["url"])), (6, "https://yt3.ggpht.com/abc=s32-c-k"));
        assert_eq!(faces("https://x/y.jpg").len(), 1);
        assert!(faces("").is_empty());
    }

    #[test]
    fn links_go_where_they_say() {
        assert_eq!(straight("https://www.youtube.com/redirect?event=x&q=https%3A%2F%2Fa.b%2Fc%3Fd%3D1"), "https://a.b/c?d=1");
        assert_eq!(straight("https://a.b/?q=1"), "https://a.b/?q=1");
    }
}

//! What people write: comments, and the chat beside a live stream.
use std::collections::HashMap;
use std::time::{Duration, Instant};

use base64::Engine;
use base64::engine::general_purpose::URL_SAFE;
use serde_json::{Value, json};

use super::ask::{Got, Place, Trouble};
use super::lists::{Asked, Lists, asked};
use super::tree::{NONE, all, empty, escape, faces, first, https, list, num, sizes, str, txt};
use super::words::{ago, count};
use crate::sabr::pb::W;

/// How YouTube says a comment was changed, after its age.
const EDITED: [&str; 3] = ["(edited)", "(수정됨)", "(modificato)"];

/// What asks for a video's first page of comments, as YouTube's own page builds it: no other request is needed to find it.
fn token(id: &str, newest: bool) -> String {
    let mut w = W::default();
    w.msg(2, |w| {
        w.str(2, id);
        w.int(25, 0);
        w.int(28, 1);
        w.msg(36, |w| { w.int(5, -1); w.int(8, 0); });
        w.msg(40, |w| { w.int(1, 4); w.str(3, "https://www.youtube.com"); w.str(4, ""); });
    });
    w.int(3, 6);
    w.msg(6, |w| {
        w.str(1, "");
        w.msg(4, |w| { w.str(4, id); w.int(6, i64::from(newest)); });
        w.int(5, 20);
    });
    URL_SAFE.encode(w.0)
}

fn comment(c: &Value, item: &Value, model: &Value) -> Value {
    let (about, tools, who) = (&c["properties"], &c["toolbar"], &c["author"]);
    let when = str(&about["publishedTime"]);
    let edited = EDITED.iter().find(|e| when.contains(*e));
    let text = str(&about["content"]["content"]);
    let channel = str(&who["channelId"]);
    let mut out = json!({
        "authorId": channel, "authorUrl": format!("/channel/{channel}"), "author": str(&who["displayName"]), "verified": who["isVerified"] == true,
        "authorThumbnail": https(str(&who["avatarThumbnailUrl"])), "authorThumbnails": faces(str(&who["avatarThumbnailUrl"])),
        "authorIsChannelOwner": who["isCreator"] == true, "isSponsor": !empty(&who["sponsorBadgeUrl"]),
        "likeCount": count(str(&tools["likeCountNotliked"])).unwrap_or(0), "isPinned": !empty(&model["pinnedText"]),
        "commentId": about["commentId"], "content": text, "contentHtml": escape(text).replace('\n', "<br>"), "isEdited": edited.is_some(),
        "published": ago(when), "publishedText": edited.map_or_else(|| when.to_owned(), |e| when.replace(e, "").trim_end().to_owned()),
    });
    if !empty(&tools["creatorThumbnailUrl"]) || !empty(&tools["heartActiveTooltip"]) {
        out["creatorHeart"] = json!({ "creatorThumbnail": https(str(&tools["creatorThumbnailUrl"])), "creatorName": "" });
    }
    let replies = count(str(&tools["replyCount"])).unwrap_or(0);
    if replies > 0 && let Some(t) = first(&item["commentThreadRenderer"]["replies"], "token").as_str() {
        out["replies"] = json!({ "replyCount": replies, "continuation": t });
    }
    out
}

/// A page of comments, and what asks for the next. What each says comes apart from where it stands.
fn comments(d: &Value) -> (Vec<Value>, Option<String>) {
    let said: HashMap<&str, &Value> = list(&d["frameworkUpdates"]["entityBatchUpdate"]["mutations"]).iter()
        .map(|m| &m["payload"]["commentEntityPayload"]).filter_map(|c| Some((c["properties"]["commentId"].as_str()?, c))).collect();
    let items: Vec<&Value> = list(&d["onResponseReceivedEndpoints"]).iter().flat_map(|e| {
        let new = list(&e["reloadContinuationItemsCommand"]["continuationItems"]);
        if new.is_empty() { list(&e["appendContinuationItemsAction"]["continuationItems"]) } else { new }
    }).collect();
    let out = items.iter().filter_map(|i| {
        let thread = &i["commentThreadRenderer"];
        let model = if thread.is_null() { &i["commentViewModel"] } else { &thread["commentViewModel"]["commentViewModel"] };
        Some(comment(said.get(model["commentId"].as_str()?)?, i, model))
    }).collect();
    let next = items.last().and_then(|i| first(&i["continuationItemRenderer"], "token").as_str()).map(str::to_owned);
    (out, next)
}

fn page(id: &str, d: &Value, many: Option<i64>) -> Value {
    let (found, next) = comments(d);
    let mut out = json!({ "videoId": id, "comments": found });
    if let Some(n) = many { out["commentCount"] = n.into(); }
    if let Some(t) = next { out["continuation"] = t.into(); }
    out
}

/// How many there are, over the first page.
fn how_many(d: &Value) -> Option<i64> { count(&txt(first(&d["onResponseReceivedEndpoints"][0], "countText"))) }

fn said(action: &Value, at: i64) -> Option<Value> {
    let item = &action["addChatItemAction"]["item"];
    let m = [&item["liveChatTextMessageRenderer"], &item["liveChatPaidMessageRenderer"]].into_iter().find(|m| !empty(m))?;
    // an ordinary emoji's id is the emoji itself; a channel's or YouTube's own is a picture: its short name
    let text: String = list(&m["message"]["runs"]).iter().map(|r| match (str(&r["text"]), &r["emoji"]) {
        ("", e) if e["isCustomEmoji"] != true && !empty(&e["emojiId"]) => str(&e["emojiId"]),
        ("", e) => str(&e["shortcuts"][0]),
        (t, _) => t,
    }).collect();
    let photo = sizes(&m["authorPhoto"]).last().map_or_else(String::new, |s| str(&s["url"]).to_owned());
    Some(json!({ "id": str(&m["id"]), "author": txt(&m["authorName"]), "text": text, "photo": photo, "offsetMs": at, "paid": txt(&m["purchaseAmountText"]) }))
}

fn chat(d: &Value) -> Value {
    let c = &d["continuationContents"]["liveChatContinuation"];
    let mut items = Vec::new();
    for a in list(&c["actions"]) {
        let again = &a["replayChatItemAction"];
        if again.is_null() {
            items.extend(said(a, 0));
        } else {
            let at = num(&again["videoOffsetTimeMsec"]).unwrap_or(0);
            items.extend(list(&again["actions"]).iter().filter_map(|x| said(x, at)));
        }
    }
    let on = &c["continuations"][0];
    let next = ["invalidationContinuationData", "timedContinuationData", "liveChatReplayContinuationData", "reloadContinuationData"]
        .iter().map(|k| &on[*k]).find(|v| !v.is_null()).unwrap_or(NONE);
    json!({ "items": items, "next": next["continuation"], "waitMs": num(&next["timeoutMs"]).filter(|n| *n > 0).unwrap_or(5000).clamp(1000, 20_000) })
}

impl Lists {
    pub async fn comments(&self, id: &str, q: &Asked, at: &Place) -> Got<Value> {
        let on = |t: String| async move { self.ask.call("next", json!({ "continuation": t }), at).await };
        if let Some(t) = q.get("continuation").filter(|t| !t.is_empty()) { return Ok(page(id, &on(t.clone()).await?, None)); }
        let off = || Trouble::gone("Comments are turned off");
        if self.kept().silent.get(id).is_some_and(|t| t.elapsed() < Duration::from_secs(600)) { return Err(off()); }
        let newest = matches!(asked(q, "sort_by").to_lowercase().as_str(), "new" | "newest");
        if let Ok(d) = on(token(id, newest)).await {
            let out = page(id, &d, how_many(&d));
            if !empty(&out["comments"]) { return Ok(out); }
        }
        // none that way (turned off, or YouTube changed how it is asked): as the watch page has it
        let d = self.ask.call("next", json!({ "videoId": id }), at).await?;
        let watch = &d["contents"]["twoColumnWatchNextResults"];
        let panel = list(&d["engagementPanels"]).iter().map(|p| &p["engagementPanelSectionListRenderer"]).find(|p| p["panelIdentifier"] == "engagement-panel-comments-section").unwrap_or(NONE);
        let part = all(watch, "itemSectionRenderer").into_iter().find(|s| s["sectionIdentifier"] == "comment-item-section").unwrap_or(NONE);
        let Some(t) = [&panel["content"], part].into_iter().find_map(|v| first(v, "token").as_str()) else {
            // kept only from a whole watch page, not a consent or bot one; and not of a stream or premiere with its chat
            // beside it, whose comments may open when it ends
            if !empty(watch) && empty(&watch["conversationBar"]) { self.now_silent(id); }
            return Err(off());
        };
        let mut d = on(t.to_owned()).await?;
        let many = how_many(&d);
        let other = first(first(&d["onResponseReceivedEndpoints"][0], "sortFilterSubMenuRenderer"), "subMenuItems");
        if newest && let Some(t) = first(&other[1], "token").as_str().map(str::to_owned) { d = on(t).await?; }
        Ok(page(id, &d, many))
    }

    fn now_silent(&self, id: &str) {
        let mut k = self.kept();
        k.silent.retain(|_, t| t.elapsed() < Duration::from_secs(600));
        k.silent.insert(id.to_owned(), Instant::now());
    }

    /// A piece of a live chat. Live: the newest lines, and how long to wait before asking again. Again later: the lines
    /// around `t` ms into the video, each with its time.
    pub async fn chat(&self, q: &Asked, at: &Place) -> Got<Value> {
        let t = asked(q, "continuation");
        if !(20..=2000).contains(&t.len()) || !t.bytes().all(|b| b.is_ascii_alphanumeric() || b"_%=-".contains(&b)) { return Err(Trouble::new(400, "No chat token")); }
        let again = matches!(asked(q, "replay"), "1" | "true");
        let from = asked(q, "t").parse::<u64>().unwrap_or(0);
        let body = json!({ "continuation": t, "currentPlayerState": again.then(|| json!({ "playerOffsetMs": from.to_string() })) });
        Ok(chat(&self.ask.call(if again { "live_chat/get_live_chat_replay" } else { "live_chat/get_live_chat" }, body, at).await?))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_first_pages_token() {
        // what our Python makes for the same video
        assert_eq!(token("dQw4w9WgXcQ", false), "EkMSC2RRdzR3OVdnWGNRyAEA4AEBogINKP___________wFAAMICHQgEGhdodHRwczovL3d3dy55b3V0dWJlLmNvbSIAGAYyFQoAIg8iC2RRdzR3OVdnWGNRMAAoFA==");
        assert_eq!(token("dQw4w9WgXcQ", true), "EkMSC2RRdzR3OVdnWGNRyAEA4AEBogINKP___________wFAAMICHQgEGhdodHRwczovL3d3dy55b3V0dWJlLmNvbSIAGAYyFQoAIg8iC2RRdzR3OVdnWGNRMAEoFA==");
    }

    #[test]
    fn a_comment_and_whether_it_was_changed() {
        let d = |when: &str| json!({
            "frameworkUpdates": { "entityBatchUpdate": { "mutations": [{ "payload": { "commentEntityPayload": {
                "properties": { "commentId": "c1", "publishedTime": when, "content": { "content": "a <b>\nc" } }, "toolbar": { "replyCount": "2", "likeCountNotliked": "1.5K" } } } }] } },
            "onResponseReceivedEndpoints": [{ "reloadContinuationItemsCommand": { "continuationItems": [
                { "commentThreadRenderer": { "commentViewModel": { "commentViewModel": { "commentId": "c1" } }, "replies": { "token": "more" } } },
                { "continuationItemRenderer": { "token": "next" } }] } }],
        });
        for (when, edited, shown) in [("2 giorni fa (modificato)", true, "2 giorni fa"), ("2일 전(수정됨)", true, "2일 전"), ("3 days ago (edited)", true, "3 days ago"), ("2 giorni fa", false, "2 giorni fa")] {
            let (c, next) = comments(&d(when));
            assert_eq!((c[0]["isEdited"].as_bool(), str(&c[0]["publishedText"]), next.as_deref()), (Some(edited), shown, Some("next")));
            assert_eq!((str(&c[0]["contentHtml"]), c[0]["likeCount"].as_i64(), str(&c[0]["replies"]["continuation"])), ("a &lt;b&gt;<br>c", Some(1500), "more"));
        }
    }

    #[test]
    fn chat_lines_with_their_times() {
        let line = json!({ "addChatItemAction": { "item": { "liveChatTextMessageRenderer": { "id": "1", "authorName": { "simpleText": "me" },
            "message": { "runs": [{ "text": "hi " }, { "emoji": { "emojiId": "🔥", "shortcuts": [":fire:"] } },
                { "emoji": { "emojiId": "UCx/1", "shortcuts": [":wave:"], "isCustomEmoji": true } }] } } } } });
        let c = chat(&json!({ "continuationContents": { "liveChatContinuation": {
            "actions": [{ "replayChatItemAction": { "videoOffsetTimeMsec": "4200", "actions": [line] } }, { "somethingElse": {} }],
            "continuations": [{ "timedContinuationData": { "timeoutMs": 500, "continuation": "go" } }] } } }));
        assert_eq!((str(&c["items"][0]["text"]), c["items"][0]["offsetMs"].as_i64(), list(&c["items"]).len()), ("hi 🔥:wave:", Some(4200), 1));
        assert_eq!((str(&c["next"]), c["waitMs"].as_i64()), ("go", Some(1000)));
    }
}

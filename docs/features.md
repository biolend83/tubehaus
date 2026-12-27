## Why TubeHaus

<table>
<tr>
<td width="50%" valign="top">

**⚡ Instant, and always the best picture**<br>
A video starts in about a sixth of a second, pages you've seen open from a cache that refreshes in the background, and the videos you're likely to open next are looked up before you click. Quality never drops on its own: 60 fps first, the codec your device decodes in hardware, a buffer sized for 8K.

</td>
<td width="50%" valign="top">

**🔒 Server mode keeps devices off Google**<br>
Video, thumbnails and pages all come through your server: no Google cookies or YouTube scripts in your browser. When the server routes YouTube traffic through WARP, YouTube sees a Cloudflare WARP address instead of your home. Standalone apps connect to YouTube directly, and an empty `HT_YT_PROXY` means the server connects directly.

</td>
</tr>
<tr>
<td valign="top">

**🎙️ Captions for live streams**<br>
YouTube has none. TubeHaus writes them on the fly with [whisper.cpp](https://github.com/ggml-org/whisper.cpp), a few seconds ahead of playback, on one CPU core. Live streams themselves don't stall: segments are fetched ahead with exact timing.

</td>
<td valign="top">

**📺 Made for the TV, too**<br>
A TV mode driven by the remote's arrows, OK and Back, and **Send to TV**: pick a video on the phone and it starts on the TV, no Chromecast needed. **Watch together** keeps everyone in a room on the same second. **Listen together**, in the full music player, does it for songs: one list, and everyone goes on to the same next one.

</td>
</tr>
<tr>
<td valign="top">

**🌿 Calm mode**<br>
One switch turns YouTube back into a tool: Home shows only new videos from your subscriptions, Shorts, trending and recommendations disappear, nothing autoplays, comments stay folded. Search still works.

</td>
<td valign="top">

**🧠 Shorts that learn, on your server**<br>
How long you watched, looped, liked or swiped away becomes a score per channel and topic in a small file on your server. Every fourth Short is something new. The scores never leave the server; reset them any time. With *Personal recommendations* switched on for your account, the same profile also learns from regular videos and orders Home. Off by default.

</td>
</tr>
<tr>
<td valign="top">

**🚫 No clickbait, no sponsor reads**<br>
[DeArrow](https://dearrow.ajay.app) titles and thumbnails chosen by people instead of the uploader, [SponsorBlock](https://sponsor.ajay.app) skips with "Jump to the highlight", and dislike counts from Return YouTube Dislike.

</td>
<td valign="top">

**💾 Keep it, in full quality**<br>
1080p and 4K come as separate video and audio; the server fetches both and merges them with ffmpeg. Subtitles are translated for videos without your language.

</td>
</tr>
<tr>
<td valign="top">

**☁️ Happy on a cheap cloud VM**<br>
Cloud addresses often get "Sign in to confirm you're not a bot". TubeHaus goes out through **Cloudflare WARP in proxy mode**, takes a fresh visitor identity, then a new WARP address when YouTube walls it off.

</td>
<td valign="top">

**🌍 18 languages**<br>
한국어 · English · 日本語 · 简体中文 · Español · Português · Français · Deutsch · Русский · हिन्दी · Bahasa Indonesia · Türkçe · বাংলা · Tiếng Việt · Polski · Українська · Italiano · العربية. View counts and dates follow each language's own style.

</td>
</tr>
</table>

<details>
<summary><b>Everything else it does</b></summary>

- YouTube's layout throughout: home, search, channels, playlists, subscriptions, history, library, trending, and YouTube's own topic pages (Music, Live, News, Gaming, Sports, Learning, Fashion & beauty) shelf by shelf
- A player on [Shaka Player](https://github.com/shaka-project/shaka-player) (DASH/HLS): chapters, storyboard seek previews, the **"Most replayed"** wave over the progress bar, speed, sleep timer, stats, mini player, theater and ambient modes, Media Session (lock screen and Bluetooth keys)
- One library for every device: subscriptions with an RSS-based feed, watch history, resume positions, Watch Later, likes, playlists
- Comments, transcripts, the exact upload time on hover
- Import from Google Takeout, Invidious, NewPipe, FreeTube, OPML or a TubeHaus backup; export to all of them. A `.txt` of video links, one per line, imports as a playlist

Optional lookups the browser makes itself: SponsorBlock and DeArrow (both by a hash prefix, not the video ID) and Return YouTube Dislike. DeArrow's thumbnails come through the server, so DeArrow sees the server rather than each viewer.

*(Formerly HomeTube, renamed to avoid a clash with an unrelated project of the same name.)*

</details>

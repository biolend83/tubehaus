## Fast, with its own YouTube engine

Since 1.6 the server no longer sits on Invidious. It talks to YouTube itself, so the stack is **three containers lighter** (no Invidious, no companion, no PostgreSQL). It's also quick: a video starts on the streams alone and the title, description and related videos fill in a moment later, answers are kept and refreshed in the background, the stream connections to YouTube stay open, and a video's comments are fetched as it opens.

| | TubeHaus 1.6.3 | Invidious |
|---|---|---|
| **A video starts playing** | **0.16 s** `▇▇` | 1.29 s `▇▇▇▇▇▇▇▇▇▇▇▇▇` |
| The whole video page (title, description, related) | **0.59 s** `▇▇▇▇▇▇` | 1.29 s `▇▇▇▇▇▇▇▇▇▇▇▇▇` |
| A channel | **0.38 s** `▇▇▇▇` | 0.66 s `▇▇▇▇▇▇▇` |
| A channel's videos | **0.28 s** `▇▇▇` | 0.61 s `▇▇▇▇▇▇` |
| A search | **0.56 s** `▇▇▇▇▇▇` | 0.56 s `▇▇▇▇▇▇` |
| Comments, once the video is open | **0.002 s** `▏` | 0.16 s `▇▇` |
| **Anything opened again** | **0.002 s** `▏` | – |
| Each piece of the stream | **0.07 s** `▇` | – |

Medians of 10–12 first visits each, on one server through the same WARP address (TubeHaus measured 2026-11-17; Invidious in the 1.6.0 comparison, before it left the server). A search or channel is mostly YouTube's own time, so it can't go much lower; what TubeHaus adds is that the video plays before the page is complete, the next clicks are fetched while you look, and nothing is fetched twice. Stream pieces reuse open connections (a new one takes 0.17 s).

Hovering a video or showing search results already fetches the first few, so a click usually lands on a page that is ready. It still answers in [Invidious](https://invidious.io)' API format, so the web app, the apps' server mode and other tools that speak that API keep working. Up to 1.5 TubeHaus was built on Invidious and [invidious-companion](https://github.com/iv-org/invidious-companion), and much of what it knows about YouTube was learned from them: thank you, Invidious team. Updating from 1.5? See [below](#quick-start-docker).

<div align="center">
<img src="docs/tour.gif" alt="TubeHaus: Home, a search, a video and its &quot;at a glance&quot; panel" width="860">
</div>

## How it compares

FreeTube and NewPipe are great, mature projects, and TubeHaus owes a lot to them. The difference is mostly where it runs and how it looks:

| | **TubeHaus** | **FreeTube** | **NewPipe** |
|---|---|---|---|
| **Runs on** | Android phones and Android TV / Google TV, Windows, macOS, Linux, iPad/iPhone (sideloaded), and any browser through the server | Windows, macOS, Linux | Android phones and tablets |
| **Looks like** | YouTube itself: same layout, same keyboard shortcuts | Its own design | Its own design |
| **Google account** | Not needed | Not needed | Not needed |
| **Home screen** | Recommendations learned on the device from what you watch, like, skip and hide; nothing leaves it. On your own server, the web app can order Home by your account's scores (opt-in) | Subscriptions, trending and popular | Subscriptions feed and trending |
| **One library on several devices** | Optional: connect the apps to your own TubeHaus server | Export and import a file | Export and import a file |
| **SponsorBlock and DeArrow** | Both built in | Both built in | Not in the official app (the Tubular fork has SponsorBlock) |
| **On a TV** | Made for the remote: a TV layout with arrow-key navigation | No TV version | Works, but made for phones |
| **Track record** | Young (2026), beta, one maintainer | Since 2018, large community | Since 2015, large community, on F-Droid |

**When to pick something else:** for a desktop app with the longest track record, FreeTube is excellent. For an Android phone only, with a long history and F-Droid, NewPipe is excellent. TubeHaus is for one YouTube-like app on the TV, the phone, the PC and the iPad, optionally sharing one library.

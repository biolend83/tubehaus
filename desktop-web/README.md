# TubeHaus for the desktop, as a window around the web app

The pages are `web/`, the engine is `server/`, both as they are. New here:

- `app.py`: the two in one program, for this computer only (127.0.0.1, and a key only the window has)
- `window.cs`: the window (WebView2, the browser engine Windows already has), no title bar of its own
- `desk.css`, `desk.js`: what the window adds to the page: its buttons, back and forward, darker colours, the quality that plays
- `build.ps1`: builds it with the compiler that comes with Windows; Python and WebView2's files come from python.org and nuget.org, checked by hash

A prototype. Not there yet: SABR without deno, the old app's library, downloads that need ffmpeg, tray, updates, macOS and Linux.

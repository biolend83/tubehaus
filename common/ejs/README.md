yt-dlp's EJS solver (https://github.com/yt-dlp/ejs), release 0.9.0, Unlicense (meriyah: ISC, astring: MIT, bundled).
Its source is in lite/src; `npm ci && node build.mjs` in lite/ makes both .min.js files, byte for byte as released, with our lines around.
It reads YouTube's player script and answers its `n` and signature challenges; the Android app runs it in a
hidden WebView (Cipher.kt / WebSolver.kt) for the videos only the TV client serves (made for kids, some labels).

    yt.solver.lib.min.js   sha256 e6fe4b2737342acc9d89fa5f92d396327f70e4eb440502559dd10698db4eeb92 (as released; one line added at the end)
    yt.solver.core.min.js  sha256 0d53402acfb7633a0cef0f7721a4c6afcaf535e69b9929b3735cd91d86b4d304 (as released; require/structuredClone given before it, jsc = its default export after it)

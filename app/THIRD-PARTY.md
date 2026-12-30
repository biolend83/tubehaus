# Code from others in this program

TubeHaus for the desktop is free software under the GNU General Public License v3; what it takes
from the server (`server/ejs/`) is under the licences named below.

| Where | From | Copyright | License |
| --- | --- | --- | --- |
| `js/sabr-lite.js` | our token page with jsdom, googlevideo, BgUtils and others | see `js/sabr-lite.LICENSES.txt` | MIT and others, listed there |
| `server/ejs/yt.solver.*.js` | [yt-dlp/ejs](https://github.com/yt-dlp/ejs) | see `server/ejs/README.md` | Unlicense, with MIT and ISC parts |
| the program | [FFmpeg](https://ffmpeg.org) 7.1.1, as `player/build-ffmpeg.sh` makes it | the FFmpeg developers | LGPL 2.1 or later |
| the program | [dav1d](https://code.videolan.org/videolan/dav1d) 1.5.1 | VideoLAN and dav1d authors | BSD 2-Clause |
| the program | [Slint](https://slint.dev) | SixtyFPS GmbH | GPL 3 |
| the program | [Pretendard](https://github.com/orioncactus/pretendard), the font | Kil Hyung-jin | SIL Open Font License 1.1 (`window/fonts/Pretendard-OFL.txt`) |
| the program | [Material Symbols](https://github.com/google/material-design-icons), the icons | Google | Apache 2.0 |

The Rust packages it is built with are named, with their versions, in `Cargo.lock`.

<div align="center">

## 💖 Thank you, supporters

TubeHaus is free for everyone, with nothing locked. Supporters keep it going, and get **new versions to try first**, **a monthly note on what's coming** and **their name right here**.

**Supporters:** **Sebastian Horst** · **Slakesnake** · **Shivank** · **IndieSupporter8274** · **ClouddancerCH** · **Clint Olson** · **Buzzd** · **ciccio** · **Chris Borowski** · **Frieder** · **RedScho** · **Jhvn T** · **SkyfaR** · **billi379b** · **füsi** · **Juju-956701** · **Tacco** · and everyone who gave anonymously &nbsp;·&nbsp; [full list](SUPPORTERS.md)

[![Support TubeHaus on Ko-fi](https://ko-fi.com/img/githubbutton_sm.svg)](https://ko-fi.com/tubehaus_official)

</div>

> [!CAUTION]
> # ⚠️ Beware of fake TubeHaus downloads
> ## The only official TubeHaus is **[github.com/biolend83/tubehaus](https://github.com/biolend83/tubehaus)**
> Copies such as **`github.com/tubehaus/tubehaus`** are **not mine**. They copy this page but swap the downloads for their own **`TubeHaus-x64.7z`** and **`TubeHaus-Linux-x64.run`**, which may be malware.
>
> - TubeHaus has **never** shipped a `.7z` or `.run` file. Download only from **[this repository's Releases](https://github.com/biolend83/tubehaus/releases)** (or the stores listed below).
> - **If you ran one of those files:** delete it, run a full malware scan, and change the passwords you used on that computer.
> - Seen another copy? Please tell us on [Discord](https://discord.gg/GX88xUZMgm) or in an issue.

<div align="center">

# TubeHaus for Linux

**YouTube on your own terms — and everything runs on your computer.**

No server, no account, no Google sign-in, no tracking. The app talks to YouTube directly,
keeps your subscriptions, history and playlists on the device, and works out recommendations
there too.

Have a TubeHaus server at home? Connect it in Settings and your library is shared with your other
devices and the web version (optional).

**[⬇ .deb (Debian, Ubuntu, Mint)](https://github.com/biolend83/tubehaus/releases/download/app-v2.10.0/TubeHaus-2.10.0-linux-amd64.deb)** · **[⬇ .rpm (Fedora, openSUSE)](https://github.com/biolend83/tubehaus/releases/download/app-v2.10.0/TubeHaus-2.10.0-linux-x86_64.rpm)** · **[⬇ tar.gz (Arch, CachyOS, any distro)](https://github.com/biolend83/tubehaus/releases/download/app-v2.10.0/TubeHaus-2.10.0-linux-x64.tar.gz)** (2.7.0)

ARM64 (Raspberry Pi 4/5 and others): [.deb](https://github.com/biolend83/tubehaus/releases/download/app-v2.10.0/TubeHaus-2.10.0-linux-arm64.deb) · [.rpm](https://github.com/biolend83/tubehaus/releases/download/app-v2.10.0/TubeHaus-2.10.0-linux-aarch64.rpm) · [tar.gz](https://github.com/biolend83/tubehaus/releases/download/app-v2.10.0/TubeHaus-2.10.0-linux-arm64.tar.gz)

[Android](https://github.com/biolend83/tubehaus/tree/android-app) · [Windows](https://github.com/biolend83/tubehaus/tree/windows-app) · [macOS](https://github.com/biolend83/tubehaus/tree/mac-app) · **Linux** · [iPad / iPhone](https://github.com/biolend83/tubehaus/tree/ios-app) · [Web app (self-hosted)](https://github.com/biolend83/tubehaus) · [All releases](https://github.com/biolend83/tubehaus/releases)

<img src="docs/home.jpg" alt="TubeHaus home screen on Linux" width="800">

</div>

## Disclaimer

> [!CAUTION]
> **TubeHaus is independent, free, open-source software. It is not affiliated with, endorsed by or sponsored by YouTube or Google.** "YouTube" is a trademark of Google LLC.
>
> - TubeHaus does not host, store or distribute any videos. They come straight from YouTube to your own device (the app) or to a server you run yourself (the server version).
> - **Downloaded videos are for your own personal viewing.** Their copyright belongs to their owners. If you share, upload, sell or otherwise distribute them, that is entirely your own responsibility, and the authors are not liable for it.
> - It is provided "as is", without warranty of any kind, as the license says. The authors and contributors are not responsible for how it is used or for anything that results from using it.
> - You are responsible for using it in line with the laws where you live and the terms of the services you connect to.
> - The app talks only to YouTube (for videos), GitHub (to check for updates) and, if you connect one, your own TubeHaus server. The maintainer runs no server for it.
> - **Rights holders:** if you believe something in this repository infringes your rights, [open an issue](https://github.com/biolend83/tubehaus/issues/new) with the details (or ask there for a private contact). It will be looked at and, where justified, removed promptly.

## What it does

- **Offline downloads** — save a video in the quality you pick and watch it without internet
  (Library → Downloads). Nothing is converted: the app keeps YouTube's own files.
- **Android TV / Google TV** — the Android APK runs on TVs too: it shows on the TV's home
  screen, the remote moves a highlighted selection from card to card, and videos fill the screen
  (OK pauses, left and right jump 10 seconds, hold OK on a card for its menu).
- **Home that learns on your device** — built from videos related to what you watched, new uploads
  from your subscriptions and the topics you like, with room for something new so it doesn't
  collapse into one subject. Settings → *What TubeHaus learned about you* shows every score and
  lets you change or wipe it.
- **Shorts with their own engine** — learns from skipping, finishing, looping and likes.
- **Subscriptions without an account** — from each channel's public feed, sorted into groups if
  you like (a tab each, like PocketTube's). Import from YouTube (Google Takeout), NewPipe, FreeTube,
  Invidious, PocketTube (with its groups), TubeHaus or OPML.
- **A real player** — adaptive quality up to 4K/8K (AV1, VP9, H.264 picked by what your hardware
  decodes), captions with auto-translate, speed, resume where you stopped.
  - Android: background play with notification controls, picture-in-picture, opens YouTube links.
  - Windows, macOS and Linux: mpv with GPU decoding, the same controls as on the phone plus a
    volume bar, keyboard shortcuts (space/K, arrows, J/L, F, M) and the mouse wheel for Shorts.
- **Comments beside the video** — in a side panel next to the video, which keeps playing.
- **Calm mode** — no view counts, no Shorts, nothing starts by itself.
- **Focus switches** — hide thumbnails, comments, Shorts or related videos, and turn off the home
  feed or the subscription feed, each on its own (Settings → Focus).
- **Sync with your own TubeHaus server (optional)** — Settings → *TubeHaus server*: subscriptions,
  history and resume points, watch later, likes and playlists stay the same on your phone, TV,
  computer and the web version. Changes wait while you're offline. Without a server the app works
  on its own, as before.
- **Your data moves freely** — export a TubeHaus backup (also readable by the TubeHaus web app),
  Invidious, CSV or OPML.

## How it works

The app has its own small YouTube engine (`common/src/app/tubehaus/engine`). It calls InnerTube,
the JSON API YouTube's own apps use: the web client for search, channels, playlists, related
videos and comments; for streams, clients whose answers carry ready-to-play URLs. Videos never go
through a TubeHaus server. If you connect your own (Settings → *TubeHaus server*), only your library
(subscriptions, history, playlists) is synced with it.

One set of Kotlin sources (`common/src`) is compiled twice: by the Android app with Jetpack
Compose and by the desktop app with Compose for Desktop. Only the player differs —
ExoPlayer (Media3) on Android, libmpv on Windows, macOS and Linux.

## Install

TubeHaus plays with your system's mpv library when it has one; if not, it downloads mpv by itself the first time a video opens (2.0.0 and later). Installing it as below is still fine, and lets your distribution keep it updated. Builds for x86-64 and ARM64; on ARM64 the files end in `-linux-arm64.deb`, `-linux-aarch64.rpm` and `-linux-arm64.tar.gz`.

**Debian, Ubuntu, Mint, Pop!_OS**
```sh
sudo apt install libmpv2 ./TubeHaus-2.10.0-linux-amd64.deb
```

**Fedora, openSUSE**
```sh
sudo dnf install mpv-libs ./TubeHaus-2.10.0-linux-x86_64.rpm
```

**Arch, CachyOS, Manjaro, and anything else**
```sh
sudo pacman -S mpv            # or your distro's mpv / libmpv package
tar xzf TubeHaus-2.10.0-linux-x64.tar.gz
./TubeHaus/bin/TubeHaus
```

The app checks for a newer version once a day and offers it (Settings → *Check for updates*).
The Linux build is new and hasn't been tested on many distros yet: reports are welcome in the
[issues](https://github.com/biolend83/tubehaus/issues).

## Build

JDK 21+ and libmpv (see above).

```sh
./gradlew :desktop:run               # run from source
./gradlew :desktop:packageDeb        # or packageRpm, packageAppImage (needs a JDK with jpackage)
```

## License

GPL-3.0.

The Pretendard font the apps use (`common/fonts`) is copyright (c) 2021 Kil Hyung-jin
(https://github.com/orioncactus/pretendard), under the SIL Open Font License 1.1: see
`common/fonts/Pretendard-OFL.txt`, which also ships inside the apps next to the font.

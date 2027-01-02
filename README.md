<div align="center">

<img src="docs/icon.svg" width="96" height="96" alt="">

# TubeHaus

</div>

YouTube as you know it, without Google looking over your shoulder.

No Google account. No ads. No tracking. Your subscriptions, history, playlists, and people stay on your device or on a server you control.

<div align="center">

# 👉 [tube.haus](https://tube.haus) 👈

### Try it right now in your browser: nothing to install, no server of your own

**[▶ Open tube.haus](https://tube.haus)** &nbsp;·&nbsp; free &nbsp;·&nbsp; up to 4K &nbsp;·&nbsp; no ads &nbsp;·&nbsp; sign up, or just go in as a guest

Your account keeps your subscriptions, history and playlists on tube.haus.

</div>


**[⬇ Get the app](#get-the-app)** · **[🖥️ Run the server](#run-the-server)** · **[📖 Documentation](#documentation)** · **[❓ FAQ](#faq)** · **[💬 Discord](https://discord.gg/GX88xUZMgm)** · **English** · [日本語](README.ja.md) · [한국어](README.ko.md) · [Tiếng Việt](README.vi.md)

[![GitHub stars](https://img.shields.io/github/stars/biolend83/tubehaus?style=flat-square)](https://github.com/biolend83/tubehaus/stargazers)
[![GitHub forks](https://img.shields.io/github/forks/biolend83/tubehaus?style=flat-square)](https://github.com/biolend83/tubehaus/forks)
[![Latest release](https://img.shields.io/github/v/release/biolend83/tubehaus?style=flat-square&label=latest%20release)](https://github.com/biolend83/tubehaus/releases)
[![License](https://img.shields.io/github/license/biolend83/tubehaus?style=flat-square)](LICENSE)
[![Last commit](https://img.shields.io/github/last-commit/biolend83/tubehaus?style=flat-square)](https://github.com/biolend83/tubehaus/commits)
[![Check](https://github.com/biolend83/tubehaus/actions/workflows/check.yml/badge.svg)](https://github.com/biolend83/tubehaus/actions/workflows/check.yml)
![Docker: amd64 | arm64](https://img.shields.io/badge/docker-amd64%20%7C%20arm64-2496ED?logo=docker&logoColor=white)
[![Featured in selfh.st Weekly](https://img.shields.io/badge/featured%20in-selfh.st%20weekly-2ea44f)](https://selfh.st/weekly/2026-10-23/)
[![Discord](https://img.shields.io/badge/discord-join%20the%20chat-5865F2?logo=discord&logoColor=white)](https://discord.gg/GX88xUZMgm)
[![Ko-fi](https://img.shields.io/badge/ko--fi-support-FF5E5B?logo=ko-fi&logoColor=white)](https://ko-fi.com/tubehaus_official)
[![Liberapay](https://img.shields.io/badge/liberapay-donate-F6C915?logo=liberapay&logoColor=black)](https://liberapay.com/tubehaus_official)

<img src="docs/devices.jpg" alt="TubeHaus on Android TV, iPad and an Android phone" width="860">


> [!WARNING]
> **Do not buy $TUBEHAUS.** TubeHaus has no coin or token, and never will. $TUBEHAUS on pump.fun was made by someone else, without asking, and is not official. Its creator fees are registered to my GitHub account, but I will not claim them. I don't buy, sell or promote it, and I have no part in it. It is not an investment and can fall to zero at any time.
>
> **Official downloads only:** get TubeHaus from this page or GitHub Releases. Files named `TubeHaus-x64.7z` or `TubeHaus-Linux-x64.run` are not official. TubeHaus has never shipped a `.7z` or `.run` file.


<div align="center">

## 💖 Thank you, supporters

TubeHaus is free for everyone, with nothing locked. Supporters keep it going, and get **new versions to try first**, **a monthly note on what's coming** and **their name right here**.

**Supporters:** **Sebastian Horst** · **Slakesnake** · **Shivank** · **IndieSupporter8274** · **ClouddancerCH** · **Clint Olson** · **Buzzd** · **ciccio** · **Chris Borowski** · **Frieder** · **RedScho** · **Jhvn T** · **SkyfaR** · **billi379b** · **füsi** · **Juju-956701** · **Tacco** · and everyone who gave anonymously &nbsp;·&nbsp; [full list](SUPPORTERS.md)

[![Support TubeHaus on Ko-fi](https://ko-fi.com/img/githubbutton_sm.svg)](https://ko-fi.com/tubehaus_official) &nbsp; [![Donate to TubeHaus on Liberapay](https://liberapay.com/assets/widgets/donate.svg)](https://liberapay.com/tubehaus_official)

</div>


## At a glance

- Watch without a Google account, ads, or tracking.
- Use the app on its own, or connect it to your own server for one household library.
- Keep subscriptions, history, playlists, downloads, and people under your control.
- Import Google Takeout, or start fresh with interests you pick.

## App or server?

| Just want to watch? | Want one library for the house? |
|---|---|
| Install the app. No server needed. | Run the server, then connect the apps to it. |
| Best for phone, TV, Windows, macOS, Linux, iPhone, and iPad. | Best for shared people, web access, and one library across devices. |
| First success: install, open, play a video. | First success: start Docker, enter the setup code, play a video. |

App and server release separately, so the app version may not match the server version. When asking for help, report both versions if you use both.

## Get the app

| Platform | Recommended download | Notes |
|---|---|---|
| Android / Android TV | [APK](https://github.com/biolend83/tubehaus/releases/download/app-v3.1.2/TubeHaus-3.1.2.apk) | Android 8+. On Android TV, Downloader code **3155410**. Updates with Obtainium |
| Windows | [MSI](https://github.com/biolend83/tubehaus/releases/download/app-v3.1.2/TubeHaus-3.1.2.msi) | Or `scoop bucket add tubehaus https://github.com/biolend83/tubehaus` then `scoop install tubehaus` |
| macOS | [Apple Silicon](https://github.com/biolend83/tubehaus/releases/download/app-v3.1.2/TubeHaus-3.1.2-mac-arm64.dmg) · [Intel](https://github.com/biolend83/tubehaus/releases/download/app-v3.1.2/TubeHaus-3.1.2-mac-x64.dmg) | Or `brew tap biolend83/tubehaus https://github.com/biolend83/tubehaus && brew trust biolend83/tubehaus && brew install --cask tubehaus` |
| Linux | [.deb](https://github.com/biolend83/tubehaus/releases/download/app-v3.1.2/TubeHaus-3.1.2-linux-amd64.deb) · [.rpm](https://github.com/biolend83/tubehaus/releases/download/app-v3.1.2/TubeHaus-3.1.2-linux-x86_64.rpm) · [.flatpak](https://github.com/biolend83/tubehaus/releases/download/app-v3.1.2/TubeHaus-3.1.2-linux-x86_64.flatpak) | ARM64, AppImage, Flatpak, Snap, and tar.gz in all files; Arch: `packaging/aur` |
| iPhone / iPad | [.ipa](https://github.com/biolend83/tubehaus/releases/download/app-v3.1.2/TubeHaus-3.1.2-ipad.ipa) | iOS 16+, beta, sideload with Sideloadly or BeamIPA and your Apple ID; free Apple ID re-signs every 7 days |
| Apple TV | [Apple TV beta .ipa](https://github.com/biolend83/tubehaus/releases/download/app-v3.1.2/TubeHaus-AppleTV-beta.ipa) | Beta sideload |

All files, Windows portable, and ARM builds: on the [releases page](https://github.com/biolend83/tubehaus/releases), in the newest release whose tag starts with `app-v` (tags starting with `v` are the server).

First run: open the app, pick your interests or import Google Takeout, then play one normal video. If playback fails, check **Settings > Playback method** is set to **Auto** before changing anything else.

Only download TubeHaus from this page or GitHub Releases. If a site offers a `.7z` or `.run` file, it is not an official TubeHaus download.

## Run the server

Most people who want a server should use Docker Compose.

```bash
git clone https://github.com/biolend83/tubehaus.git
cd tubehaus
cp .env.example .env
# edit .env: set TUBEHAUS_SITE to your domain or LAN address
docker compose pull
docker compose up -d
```

Then open the server in your browser. On first start, TubeHaus asks for a setup code. Get it from the logs:

```bash
docker compose logs tubehaus
```

Enter the setup code, create the first account, and play one normal video before changing advanced settings.

### Which server setup?

| Setup | Use it when | Notes |
|---|---|---|
| Docker Compose | Normal self-hosting | Recommended default |
| Home compose | LAN-only household use | Simpler, fewer public-instance features |
| Public compose | Other people will use it | Accounts, domain, and HTTPS matter |
| Umbrel / CasaOS / Unraid | You already use that store | Check the packaged version before installing |
| Proxmox / LXC / Termux | You know why you want it | Advanced, see docs |

Ports depend on the setup. Use the port shown by your compose file or store page instead of guessing from another guide.

Full server guides:

- Deployment shapes: [docs/deployment.md](docs/deployment.md)
- Household access, LAN, VPN, and internet exposure: [docs/household-access.md](docs/household-access.md)
- Reverse proxy: [docs/reverse-proxy.md](docs/reverse-proxy.md)
- Flisk: [docs/flisk.md](docs/flisk.md)
- Public instance: [docs/public-instance.md](docs/public-instance.md)
- Configuration: [docs/configuration.md](docs/configuration.md)
- Updating and backups: [docs/operations.md](docs/operations.md)

## First success checklist

1. Install the app or start the server.
2. If using a server, enter the setup code from `docker compose logs tubehaus`.
3. Connect the app to the server only if you want one shared library.
4. Play one normal video all the way through the first minute.
5. Try search, subscriptions, and one Short.
6. If something fails, note the exact error before changing settings.

Asking for help? Include app version, server version if you use one, device, Android/iOS/Windows/macOS/Linux version, standalone or connected to a server, and what you already tried. For crashes, include the crash report the app offers.

## Why TubeHaus

- **No Google account:** subscriptions, history, and playlists live in TubeHaus, not in a signed-in YouTube account.
- **People, not one shared feed:** each person can have their own Home, history, subscriptions, and settings.
- **Focused Home:** keep Home close to what a person watches and subscribes to, or use Discover when they want exploring.
- **Quality you choose:** set a quality cap in Settings, or pick a quality for the current video in the player.
- **Downloads and offline:** save videos for later where the app and server setup support it.
- **Import and export:** bring in Google Takeout data, and keep your library portable.
- **Your server, your rules:** run the server at home, on a VPS, or not at all.

Long feature list: [docs/features.md](docs/features.md)
Comparison with other clients: [docs/comparison.md](docs/comparison.md)
How the YouTube engine works: [docs/how-it-works.md](docs/how-it-works.md)


## Documentation

Start here:

- App install notes: see [Get the app](#get-the-app)
- Server deployment: [docs/deployment.md](docs/deployment.md)
- Household access: [docs/household-access.md](docs/household-access.md)
- Reverse proxy: [docs/reverse-proxy.md](docs/reverse-proxy.md)
- Configuration: [docs/configuration.md](docs/configuration.md)
- Updating and backups: [docs/operations.md](docs/operations.md)
- Troubleshooting: [docs/troubleshooting.md](docs/troubleshooting.md)
- Public instance: [docs/public-instance.md](docs/public-instance.md)
- Architecture: [docs/architecture.md](docs/architecture.md)
- How it works: [docs/how-it-works.md](docs/how-it-works.md)
- Security model: [docs/security.md](docs/security.md)
- Comparison and benchmark history: [docs/comparison.md](docs/comparison.md)
- Roadmap: [docs/roadmap.md](docs/roadmap.md)
- Thanks and credits: [docs/thanks.md](docs/thanks.md)

## FAQ

**Do I need a server?**  
No. The app works standalone. The server is for a shared household library, web access, and connecting several devices to the same people and library.

**Do I need a Google account?**  
No. TubeHaus does not sign in to YouTube as you.

**Why are the app and server versions different?**  
They release separately. Report the app version and server version separately when asking for help.

**Where is the setup code?**  
On first server start, in the logs:

```bash
docker compose logs tubehaus
```

**Can I import my YouTube data?**  
Yes, Google Takeout import can bring in subscriptions, history, playlists, likes, and related library data. It does not import YouTube's recommendation model, so Home learns from what you watch in TubeHaus.

**Why does Home show unrelated videos at first?**  
A fresh person has little TubeHaus watch history. Pick interests, subscribe to channels, watch normally, hide what you do not want, and try Focused Home in **Settings > Home page**.

**Do age-restricted videos play?**  
Usually not. TubeHaus never uses a signed-in Google account to pass an age check.

**What if playback buffers or stops?**  
Note the exact error, app version, server version if any, device, network, and whether **Settings > Playback method** is Auto. Try one known normal video before changing advanced settings.

**Is TubeHaus affiliated with YouTube or Google?**  
No.

## Support

Discord: https://discord.gg/GX88xUZMgm

GitHub issues: https://github.com/biolend83/tubehaus/issues

Discussions: https://github.com/biolend83/tubehaus/discussions

Releases: https://github.com/biolend83/tubehaus/releases

When asking for help, include:

- App version
- Server version, if you use a server
- Device model and operating system version
- Standalone app, or connected to your own server
- Exact steps, expected result, and actual result
- Screenshot or screen recording when the problem is visual
- Crash report, if the app offers one
- For playback problems, the video link and the quality shown in the player

One bug per issue or thread helps maintainers confirm and fix it faster.

## Security

Please report security problems privately instead of opening a public issue with exploit details.

Report privately through [GitHub private vulnerability reporting](https://github.com/biolend83/tubehaus/security/advisories/new).

Short version:

- Standalone app requests go from your device to YouTube.
- Server playback can keep household devices from talking to YouTube directly, depending on setup.
- If you expose a server to the internet, use accounts, HTTPS, updates, and backups.
- Do not run a public instance unless you understand the visitor, account, bandwidth, and abuse limits.

Full security model: [docs/security.md](docs/security.md)

## Contributing

Contributions are welcome. Start with [CONTRIBUTING.md](CONTRIBUTING.md).

Useful help includes:

- First answers in Discord #help and #bug-reports
- Sorting new GitHub issues
- Testing on real devices: Android, Android TV, iPhone, iPad, Apple TV, Windows, macOS, Linux
- Reproducing bugs with version, device, steps, screenshots, and logs
- Docs and README fixes
- Translations

Bug fixes and translations can go straight to a pull request. Feature ideas need maintainer decision first. Pull requests should link the issue, say how they were tested, and disclose whether an AI tool helped.


## Thanks

**Supporters** keep TubeHaus going on [Ko-fi](https://ko-fi.com/tubehaus_official) (it stays free, nothing is locked): they get new versions to try first and a monthly note on what's coming. See [SUPPORTERS.md](SUPPORTERS.md).

People who made TubeHaus better, with code, translations, testing or ideas:

**Code and design**
- <img src="https://github.com/onedge.png?size=48" width="24" height="24" alt=""> [@onedge](https://github.com/onedge): a Translate link on comments, translated on the device itself (iPhone, iPad, Mac); what plays in Control Center and on the lock screen with the media keys (iPad, macOS); "Back to music" in the music player (#49 to #52, #68, #69, #73 to #75)
- <img src="https://github.com/Aaqibhafeezkhan.png?size=48" width="24" height="24" alt=""> [@Aaqibhafeezkhan](https://github.com/Aaqibhafeezkhan): the house-and-play icon, remembering the playback speed, an nginx example, Spanish polish (#28, #29, #30, #31)
- <img src="https://github.com/bh-official.png?size=48" width="24" height="24" alt=""> [@bh-official](https://github.com/bh-official): the exact upload date on hover, and tests for exact upload times (#26, #27)
- <img src="https://github.com/eran3d.png?size=48" width="24" height="24" alt=""> [@eran3d](https://github.com/eran3d): iPhone and iPad start in the original audio track instead of a dub (#80)
- <img src="https://github.com/Neatly9509.png?size=48" width="24" height="24" alt=""> [@Neatly9509](https://github.com/Neatly9509): iPhone playback with Safari's own player and the top safe area, server captions with no lost lines after a pause, and caption settings (#41, #53, #54)
- <img src="https://github.com/odykyi.png?size=48" width="24" height="24" alt=""> [@odykyi](https://github.com/odykyi): running the whole stack with Flisk (#40, #42), and recommending TubeHaus in a YouTube Community thread (#43)
- <img src="https://github.com/adebayomoses.png?size=48" width="24" height="24" alt=""> [@adebayomoses](https://github.com/adebayomoses): unit tests for the sidx parser (#48)
- <img src="https://github.com/onyks-os.png?size=48" width="24" height="24" alt=""> [@onyks-os](https://github.com/onyks-os): the first contribution, fixing the install instructions (#1)

**Translations**
- <img src="https://github.com/SakarPaisen.png?size=48" width="24" height="24" alt=""> [@SakarPaisen](https://github.com/SakarPaisen): Turkish (#8)
- <img src="https://github.com/rahul05ranjan.png?size=48" width="24" height="24" alt=""> [@rahul05ranjan](https://github.com/rahul05ranjan): Bengali, and a Hindi review by a native speaker (#16, #17)

**Ideas and bug reports**
- <img src="https://github.com/JamesMowery.png?size=48" width="24" height="24" alt=""> [@JamesMowery](https://github.com/JamesMowery): import from file and data export (which became v0.4.0), the wrong posted time on new videos, and a bigger volume slider (#14, #15, #20, #32)
- <img src="https://github.com/DEDSECex0dus.png?size=48" width="24" height="24" alt=""> [@DEDSECex0dus](https://github.com/DEDSECex0dus): fifteen reports and ideas from daily use, from Linux resets, crashes and RAM use to picture-in-picture, a drag-and-drop queue and custom themes (#63 to #67, #70 to #72, #77 to #79, #82, #84, #85, #87)
- <img src="https://github.com/DarekRobert.png?size=48" width="24" height="24" alt=""> [@DarekRobert](https://github.com/DarekRobert): old videos showing as "just now" with 0 views in the subscription feed (#33)
- <img src="https://github.com/attiamohammed.png?size=48" width="24" height="24" alt=""> [@attiamohammed](https://github.com/attiamohammed): the APK for self-hosted servers (#34)
- <img src="https://github.com/JonnyWalker115.png?size=48" width="24" height="24" alt=""> [@JonnyWalker115](https://github.com/JonnyWalker115): search history (#35)
- <img src="https://github.com/krrishroy.png?size=48" width="24" height="24" alt=""> [@krrishroy](https://github.com/krrishroy): an app crash and freeze (#44)
- <img src="https://github.com/dachronos.png?size=48" width="24" height="24" alt=""> [@dachronos](https://github.com/dachronos): mpv not being recognized, and choosing the audio device (#45, #46)
- <img src="https://github.com/iamprabhuantony.png?size=48" width="24" height="24" alt=""> [@iamprabhuantony](https://github.com/iamprabhuantony): "mpv is missing" (#61)
- <img src="https://github.com/teruis.png?size=48" width="24" height="24" alt=""> [@teruis](https://github.com/teruis): an AppImage package and translated subtitles (#62)
- <img src="https://github.com/MrCableYolo.png?size=48" width="24" height="24" alt=""> [@MrCableYolo](https://github.com/MrCableYolo): "This video is not available" (#76)
- <img src="https://github.com/hilloIsTheBest.png?size=48" width="24" height="24" alt=""> [@hilloIsTheBest](https://github.com/hilloIsTheBest): OIDC sign-in (#81)
- <img src="https://github.com/karimabousleiman.png?size=48" width="24" height="24" alt=""> [@karimabousleiman](https://github.com/karimabousleiman): ended live stream recordings failing in the web player (#86)
- <img src="https://github.com/arcastro.png?size=48" width="24" height="24" alt=""> [@arcastro](https://github.com/arcastro): opening YouTube links in TubeHaus (#88)

**Testing and feedback on Reddit** (mostly [r/DigitalEscapeTools](https://www.reddit.com/r/DigitalEscapeTools/))
- [u/Proper_Witness9173](https://www.reddit.com/user/Proper_Witness9173/): brightness and volume swipes, the tablet layout, comments beside the video, picture-in-picture and most of 0.3.8
- [u/DryYam2258](https://www.reddit.com/user/DryYam2258/): the first Mac tester; asked for text size, removing subscriptions and channel pictures, and suggested subscription groups
- [u/Gloomy_Acadia_445](https://www.reddit.com/user/Gloomy_Acadia_445/): asked for Linux, which led to the .deb, .rpm and tar.gz builds
- [u/Victor_Orbis35](https://www.reddit.com/user/Victor_Orbis35/): reported "mpv is missing" on Windows, which turned out to be a missing Vulkan runtime (fixed in 0.3.5)
- [u/ValerieAnne84](https://www.reddit.com/user/ValerieAnne84/): crashes and D-pad trouble on Android TV (onn 4K Pro)
- [u/Low-Term5893](https://www.reddit.com/user/Low-Term5893/): testing on an Android smart TV
- [u/Training_Constant_84](https://www.reddit.com/user/Training_Constant_84/): ran the Docker server and on Kubernetes behind Authentik, and reported downloads in the wrong audio language
- [u/human-rights-4-all](https://www.reddit.com/user/human-rights-4-all/): asked for Invidious to be credited up front, which it now is

Opened a useful issue, sent a pull request or tested an app? You belong here too.

## Credits

- [Invidious](https://github.com/iv-org/invidious) and [invidious-companion](https://github.com/iv-org/invidious-companion) (AGPL-3.0): the backend this sat on until 1.5, and the API format it still answers in
- [Shaka Player](https://github.com/shaka-project/shaka-player) (Apache-2.0): bundled in `web/y/lib/`
- QR codes for invites after [Project Nayuki's QR Code generator](https://www.nayuki.io/page/qr-code-generator-library) (MIT): shortened and changed in `web/y/qr.js`, which keeps its notice
- Layout after [varun-jasti/Youtube-UI-UX](https://github.com/varun-jasti/Youtube-UI-UX) (MIT); progress bar and volume after [pncsoares/youtube-video-player-clone](https://github.com/pncsoares/youtube-video-player-clone) (MIT)
- Icons: Material Symbols (Apache-2.0)
- [whisper.cpp](https://github.com/ggml-org/whisper.cpp) (MIT), [SponsorBlock](https://sponsor.ajay.app), [DeArrow](https://dearrow.ajay.app), [Return YouTube Dislike](https://returnyoutubedislike.com)
- Cloudflare WARP

## Disclaimer

> [!CAUTION]
> **TubeHaus is independent, free, open-source software. It is not affiliated with, endorsed by or sponsored by YouTube or Google.** "YouTube" is a trademark of Google LLC.
>
> TubeHaus does not host, store or distribute any videos. Downloaded videos are for your own personal viewing. It is provided "as is", without warranty of any kind, as the license says. You are responsible for using it in line with the laws where you live and the terms of the services you connect to. The maintainer does not run a public instance or any other service for it.

## License

TubeHaus is free software under the GNU Affero General Public License v3. See [LICENSE](LICENSE).

TubeHaus is not affiliated with YouTube or Google.

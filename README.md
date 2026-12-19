<!--
DRAFT ONLY - not posted, not a PR.
Inspired by Open WebUI README structure: pitch, demo, install, docs links, support.
Do not copy Open WebUI text.
Placeholders marked TODO need maintainer assets, links, or version confirmation.
-->

# TubeHaus

YouTube as you know it, without Google looking over your shoulder.

No Google account. No ads. No tracking. Your subscriptions, history, playlists, and people stay on your device or on a server you control.

**[Get the app](#get-the-app)** · **[Run the server](#run-the-server)** · **[Documentation](#documentation)** · **[FAQ](#faq)** · **[Discord](#support)**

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

<img src="docs/devices.jpg" alt="TubeHaus on Android TV, iPad and an Android phone" width="860">

<!-- TODO maintainer asset: optional demo GIF can replace or sit below devices.jpg, see capture plan below. -->

> [!WARNING]
> **Do not buy $TUBEHAUS.** TubeHaus has no coin or token, and never will. $TUBEHAUS on pump.fun was made by someone else, without asking, and is not official. Its creator fees are registered to my GitHub account, but I will not claim them. I don't buy, sell or promote it, and I have no part in it. It is not an investment and can fall to zero at any time.
>
> **Official downloads only:** get TubeHaus from this page or GitHub Releases. Files named `TubeHaus-x64.7z` or `TubeHaus-Linux-x64.run` are not official. TubeHaus has never shipped a `.7z` or `.run` file.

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
| Android / Android TV | [APK](https://github.com/biolend83/tubehaus/releases/download/app-v3.0.0/TubeHaus-3.0.0.apk) | Android 8+. On Android TV, Downloader code **3155410**. Updates with Obtainium |
| Windows | MSI pending in 3.0.0 release assets | Or `scoop bucket add tubehaus https://github.com/biolend83/tubehaus` then `scoop install tubehaus` |
| macOS | DMG pending in 3.0.0 release assets | Or `brew tap biolend83/tubehaus https://github.com/biolend83/tubehaus && brew trust biolend83/tubehaus && brew install --cask tubehaus` |
| Linux | [.flatpak](https://github.com/biolend83/tubehaus/releases/download/app-v3.0.0/TubeHaus-3.0.0-linux-x86_64.flatpak) · DEB/RPM pending in 3.0.0 release assets | ARM64, AppImage, Flatpak, Snap, and tar.gz in all files; Arch: `packaging/aur` |
| iPhone / iPad | [.ipa](https://github.com/biolend83/tubehaus/releases/download/app-v3.0.0/TubeHaus-3.0.0-ipad.ipa) | iOS 16+, beta, sideload with Sideloadly or BeamIPA and your Apple ID; free Apple ID re-signs every 7 days |
| Apple TV | [Apple TV beta .ipa](https://github.com/biolend83/tubehaus/releases/download/app-v3.0.0/TubeHaus-AppleTV-beta.ipa) | Beta sideload |

All files, Windows portable, and ARM builds: [latest app release](https://github.com/biolend83/tubehaus/releases/tag/app-v3.0.0).

First run: open the app, pick your interests or import Google Takeout, then play one normal video. If playback fails, check **Settings > Playback method** is set to **Auto** before changing anything else.

Only download TubeHaus from this page or GitHub Releases. If a site offers a `.7z` or `.run` file, it is not an official TubeHaus download.

## Run the server

Most people who want a server should use Docker Compose.

```bash
git clone https://github.com/biolend83/tubehaus.git
cd tubehaus
cp .env.example .env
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

- Deployment shapes: `docs/deployment.md` <!-- TODO create/link -->
- Household access, LAN, VPN, and internet exposure: `docs/household-access.md` <!-- TODO create/link -->
- Reverse proxy: `docs/reverse-proxy.md` <!-- TODO create/link -->
- Flisk: `docs/flisk.md` <!-- TODO create/link -->
- Public instance: `docs/public-instance.md` <!-- TODO create/link -->
- Configuration: `docs/configuration.md` <!-- TODO create/link -->
- Updating and backups: `docs/operations.md` <!-- TODO create/link -->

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

Long feature list: `docs/features.md` <!-- TODO create/link -->
Comparison with other clients: `docs/comparison.md` <!-- TODO create/link -->
How the YouTube engine works: `docs/how-it-works.md` <!-- TODO create/link -->

## Demo GIF capture plan

<!-- Maintainer asset plan, remove this section from final README once GIF exists. -->

Goal: one short loop that proves TubeHaus is a real YouTube replacement in under 10 seconds.

Capture specs:

- Length: 8 to 12 seconds, loop cleanly.
- Size: 1280x720 preferred, 960x540 acceptable if file size is large.
- Frame rate: 24 or 30 fps.
- File size target: under 8 MB, hard limit 15 MB.
- Format: GIF for README compatibility, or WebP/MP4 only if GitHub rendering is verified.
- No personal data: use a fresh test person, no real subscriptions, history, server address, account name, notifications, or private videos.
- No copyrighted thumbnail wall close-ups longer than needed; use normal browsing speed.
- Dark mode preferred if it matches current screenshots.
- Add captions only if needed: "Pick a person", "Play", "Switch person", "Your library stays yours".

Suggested shot list:

1. Home feed already loaded, cursor or finger taps a video.
2. Video plays, quality menu opens briefly, 1080p or 2160p selected.
3. Back to Home, switch person, Home changes.
4. Open Library or Subscriptions, show playlists/history belong to that person.
5. End on TubeHaus logo or Home feed so loop feels natural.

Alt text for final image:

```markdown
![TubeHaus demo: opening a video, choosing quality, switching person, and viewing the library](docs/assets/tubehaus-demo.gif)
```

TODO maintainer asset: record GIF, confirm file path, confirm no private data, confirm file size.

## Documentation

Start here:

- App install notes: TODO link
- Server deployment: `docs/deployment.md` <!-- TODO create/link -->
- Household access: `docs/household-access.md` <!-- TODO create/link -->
- Reverse proxy: `docs/reverse-proxy.md` <!-- TODO create/link -->
- Configuration: `docs/configuration.md` <!-- TODO create/link -->
- Updating and backups: `docs/operations.md` <!-- TODO create/link -->
- Troubleshooting: `docs/troubleshooting.md` <!-- TODO create/link -->
- Public instance: `docs/public-instance.md` <!-- TODO create/link -->
- Architecture: `docs/architecture.md` <!-- TODO create/link -->
- How it works: `docs/how-it-works.md` <!-- TODO create/link -->
- Security model: `docs/security.md` <!-- TODO create/link -->
- Comparison and benchmark history: `docs/comparison.md` <!-- TODO create/link -->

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

Full security model: `docs/security.md` <!-- TODO create/link -->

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

## Supporters

TubeHaus is free for everyone, with nothing locked. Supporters keep it going, and get **new versions to try first**, **a monthly note on what's coming** and **their name right here**.

**Supporters:** **Sebastian Horst** · **Slakesnake** · **Shivank** · **IndieSupporter8274** · **ClouddancerCH** · **Clint Olson** · **Buzzd** · **ciccio** · **Chris Borowski** · **Frieder** · **RedScho** · **Jhvn T** · **SkyfaR** · **billi379b** · **füsi** · **Juju-956701** · **Tacco** · and everyone who gave anonymously · [full list](SUPPORTERS.md)

[![Support TubeHaus on Ko-fi](https://ko-fi.com/img/githubbutton_sm.svg)](https://ko-fi.com/tubehaus_official)

## License

TubeHaus is free software under the GNU Affero General Public License v3. See [LICENSE](LICENSE).

TubeHaus is not affiliated with YouTube or Google.

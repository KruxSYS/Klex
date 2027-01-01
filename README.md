<!-- Brand: KruxSYS palette and the K mark; sources in assets/brand/ (export.sh regenerates the bitmaps). -->
<p align="center">
  <img src="assets/brand/klex-icon.svg" width="96" height="96" alt="Klex logo">
</p>

<h1 align="center">Klex</h1>

<p align="center">
  <a href="https://kruxsys.com/"><img src="assets/brand/kruxsys.svg" width="20" height="20" alt="" align="absmiddle"></a>
  &nbsp;by <a href="https://kruxsys.com/"><b>KruxSYS</b></a>
</p>

<p align="center"><b>An Android TV client for Plex, Jellyfin and Emby, with merged libraries and watch parties.</b></p>

<p align="center">
  <img src="https://img.shields.io/badge/status-beta-ffb547?style=flat-square&labelColor=0c1016" alt="Status: beta">
  <a href="https://kruxsys.com/"><img src="https://img.shields.io/badge/by-KruxSYS-22d3ee?style=flat-square&labelColor=0c1016" alt="KruxSYS"></a>
  <img src="https://img.shields.io/badge/version-2.8.1-2a3442?style=flat-square&labelColor=0c1016" alt="Version 2.8.1">
  <img src="https://img.shields.io/badge/Android%20TV-9%2B-2a3442?style=flat-square&labelColor=0c1016" alt="Android TV 9 and later">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-2a3442?style=flat-square&labelColor=0c1016" alt="MIT license"></a>
</p>

<p align="center">
  <a href="#install">Install</a> ·
  <a href="#klex-for-windows-beta">Windows</a> ·
  <a href="#web-player">Web player</a> ·
  <a href="#watch-parties-sync">Watch parties</a> ·
  <a href="#live-channels">Live channels</a> ·
  <a href="#linking-seerr-and-tautulli">Linking Seerr and Tautulli</a> ·
  <a href="#the-klex-service-klexkruxsyscom">Sync server</a> ·
  <a href="#build-from-source">Build</a> ·
  <a href="https://kruxsys.com/">kruxsys.com</a>
</p>

Klex is a Plex, Jellyfin and Emby client for Android TV that you drive with a remote; it also runs on phones and tablets, and there is a [Windows app](#klex-for-windows-beta). It browses your Plex, [Jellyfin](#jellyfin) and [Emby](#emby) libraries — several at once, merged into one tidy library ([several sources](#several-sources-and-merged-libraries)) — plays through Media3/ExoPlayer, direct-playing when the device can, and has **watch parties**: one TV hosts a room and other TVs, or the [web player](https://klex.kruxsys.com/player/) in a browser, follow it in lock-step. Plex server owners can also run **live channels**: always-on, TV-style channels built from their library that everyone with access to the server tunes into at the same moment. You can link your own **Seerr** (Overseerr or Jellyseerr) to discover and request titles, and your own **Tautulli** to see what's playing on your server.

> **Status: beta.** The current version is **2.8.1** (31 December 2026); the [changelog](https://klex.kruxsys.com/changelog) lists every release. Klex is used daily on an NVIDIA SHIELD. The 2.8 versions themselves have been tested on Android 16 TV and phone emulators, not yet on real hardware. Seerr and Tautulli linking was tested against stand-in servers, not against every version of either. [Testing](#testing) has the details, [Known issues](#known-issues) what doesn't work yet.

<p align="center"><img src="docs/screenshots/launcher-tile.png" width="720" alt="The Klex banner focused in an Android TV app row (mock-up)"></p>

| Home | Library |
|---|---|
| ![Home: the billboard for Velvet Static, which you're partway through, above the Continue Watching row](docs/screenshots/home.png) | ![The Movies library: a poster grid with watched ticks and a progress bar, and the A–Z strip down the right](docs/screenshots/library-grid.png) |
| **Library header** | **Movie details** |
| ![The Movies library header: Sort, filter, genre, card size and Random chips above the Continue Watching and Recently Added rows](docs/screenshots/library.png) | ![Ember Crown's Details page: year, runtime, rating, 4K HDR10 and audio badges, ratings by source, tagline, summary, credits, Play, Trailer, Download and Mark watched, and the cast row](docs/screenshots/details-movie.png) |
| **Extras and related** | **Show details** |
| ![Further down a movie's Details page: the Extras row (trailer, behind the scenes) and a "More with" row for the lead actor](docs/screenshots/details-rows.png) | ![The Cartographers: two seasons, Resume S1 E4, From start, Trailer, Download, season chips and the first episode](docs/screenshots/details-show.png) |
| **Episodes** | **Player** |
| ![The episode list with thumbnails, summaries, watched ticks and the progress of the episode in progress](docs/screenshots/details-episodes.png) | ![The player over the film: title, clock and end time, the time bar with its chapters, and the buttons for skipping, subtitles, audio, settings and the room](docs/screenshots/player.png) |
| **Playback settings** | **Hosting a watch party** |
| ![The player's settings panel: quality (Auto · Playing the original file), chapters, audio, subtitles, subtitle look, audio effects, picture and night mode](docs/screenshots/player-settings.png) | ![Hosting a room: the room panel lists the TV and two viewers with their drift, a chat line and the quick reactions](docs/screenshots/sync-room.png) |
| **Watch together** | **Search by actor** |
| ![Watch together: a friend's room on the same Plex server with what it's playing, then live channels under their group headings](docs/screenshots/sync-rooms.png) | ![Search results for an actor: every movie and show they appear in](docs/screenshots/search.png) |
| **Discover (Seerr)** | **A Seerr title** |
| ![Discover: the focused title's backdrop and details above the Trending row, with Pending, Available, Partial and Requested badges](docs/screenshots/discover.png) | ![A requested title: ratings, tagline, credits, Approve or decline, Trailer, who requested it, and the cast](docs/screenshots/seerr-title.png) |
| **Activity (Tautulli)** | **Downloads** |
| ![Activity: three streams now playing with stream totals and bandwidth, each with its user, player and direct play or transcode, then recently watched](docs/screenshots/activity.png) | ![Downloads: space used and free, statistics, Delete watched, Clear all and Download settings, then the downloaded movies](docs/screenshots/downloads.png) |
| **Link Seerr (TV)** | **Link from phone (TV only)** |
| ![Link Seerr on the TV: sign-in method chips, address, API key, Link and Link from phone](docs/screenshots/link-seerr.png) | ![Link from phone: the QR code, address and one-time code (blurred here) beside the form, with a countdown](docs/screenshots/link-phone-qr.png) |
| **Settings › Connected services** | |
| ![Settings: the account rows and Seerr and Tautulli, both linked](docs/screenshots/settings-connected.png) | |

On a phone the same screens adapt to touch. Link Seerr has no Link from phone button there, because you're already holding the phone:

<p align="center">
  <img src="docs/screenshots/phone-home.png" width="250" alt="Home on a phone: the billboard and the Continue Watching row">
  <img src="docs/screenshots/phone-details.png" width="250" alt="A movie's Details page on a phone, with the cast row">
  <img src="docs/screenshots/phone-link-seerr.png" width="250" alt="Link Seerr on a phone: the form and the Link button, with no Link from phone">
</p>

*Captured with D-pad input on an Android TV emulator (1920×1080, the SHIELD's screen size) and on an Android phone emulator, against mock Plex, Seerr and Tautulli servers ([`tools/screenshots`](tools/screenshots/README.md)). Every title, person and picture is a generated placeholder; the QR code, one-time code and the TV's address are blurred.*

## Features

- **Browse:** a Home billboard and hub rows, libraries with sort and filter chips and an A–Z jump strip that marks the letter you're on (BACK, or the up-arrow on touch, returns to the top) and a **Random** button that opens a random title (2.7.2), search (including by actor), and a Details page with seasons, episodes, cast, extras and related rows. It's built for the D-pad: every screen has a defined focus path and BACK order.
- **Play:**
  - direct play when the device can decode the file, otherwise a Plex transcode that copies HEVC/AC3 where it can
  - quality tiers up to 4K, HDR on or off, audio passthrough (see [Dolby Vision, HDR and Atmos](#dolby-vision-hdr-and-atmos))
  - subtitle size, style and sync, audio sync, volume and vocal boost, night mode
  - when Plex converts a title, the audio track and subtitle you use in Klex are saved for it in your Plex account, so your other Plex apps start with them too
  - controls with their own Subtitles and Audio buttons, your skip amounts, the clock and when the title ends; *Show stream info* says in plain words what is playing and why (2.8.0)
  - chapters, preview thumbnails, Skip Intro/Credits, and Up Next
  - at the end of a movie or a last episode, back to where you started it
  - when a title can't play, the reason in plain words with **Try again**; a short loss of the connection is ridden out
- **On phones and tablets:** tap for the controls, double-tap the left or right side to skip, drag sideways to scrub with a preview, and keep watching in a small window when you leave the app. *Mobile data quality* in Settings caps streaming away from Wi-Fi.
- **Downloads:** save a movie or episode (the original file, its text subtitles and poster) and watch it with no network. The Downloads screen shows the space used and free, statistics, and every download with its state, and deletes one, a show, a season, the watched ones or all of them. Details has a Download button (a show downloads an episode, a season or its unwatched episodes). With no network the app still opens, on Downloads.
- **Watch together:** host a room or join one; clients stay within a second of the host (seek and rate nudge), and the host pauses for a viewer who falls far behind. TVs, phones and the [web player](#web-player) can share a room. See [Watch parties](#watch-parties-sync).
- **Live channels:** emulated live TV from a Plex library. A channel plays its shows and movies on a fixed schedule, so every viewer joins mid-programme at the same point, as with broadcast TV. See [Live channels](#live-channels).
- **Plex Home:** "Who's watching?" at start, with PINs for protected users.
- **Connections:** Automatic picks the fastest secure, direct address of your Plex server; *Settings › Server connection* can fix one instead (local, remote or Plex Relay), and *Secure connections only* (on by default) can be turned off for servers without https.
- **Discover (Seerr):** trending and popular rows, and a hero for the focused title (backdrop, year · runtime · ★ rating · certification, genres, overview, status). A title page shows critics', audience and IMDb ratings, credits, cast, the trailer, Request/Cancel and **Play on Plex**.
- **Jellyfin:** sign in to a Jellyfin server (10.10 or later), with Quick Connect or a password, and use the same Home, libraries, search, Details and player. See [Jellyfin](#jellyfin).
- **Emby (2.7.0):** sign in to an Emby server (4.8 or later; 4.9 and 4.10 tested) with your user name and password. See [Emby](#emby).
- **Several sources, merged (2.7.0):** one Plex account plus any number of Jellyfin and Emby servers at once. Home, a merged *Movies* and *TV Shows*, and search show every title once; Details lists where else it is (*Available on*). See [Several sources and merged libraries](#several-sources-and-merged-libraries).
- **In-app updates (2.6.0):** Klex checks klex.kruxsys.com once a day and from *Settings › Updates*, downloads a new version, checks it and hands it to Android's installer; your sign-in and settings stay. See [In-app updates](#in-app-updates).
- **Activity (Tautulli):** who is watching what, with stream totals. You can join someone at their position. It also shows recent plays and the most watched titles of the last 30 days.

## Dolby Vision, HDR and Atmos

- **HDR10, HLG and Dolby Vision 8** play directly when the device decodes the file. With *HDR* off in the player's settings, the server converts the picture to SDR. On a device without a 10-bit decoder Klex asks for a converted picture right away (2.8.0); before, it tried the file first and failed.
- **Dolby Vision 5** (no HDR10 base layer) plays directly only on a device with a Dolby Vision decoder. Plex can't convert it; Klex then shows Plex's reason.
- **Dolby Vision 7** (UHD Blu-ray remuxes, with an enhancement layer) plays directly only when the device has a Dolby Vision decoder that lists profile 7 **and** the screen reports Dolby Vision. Otherwise Klex doesn't try (with *Show stream info* the player says "because this device can't play this kind of Dolby Vision"), and Plex or Jellyfin remuxes it. Both copy the video and leave out the Dolby Vision data, so you see the file's HDR10 base layer and the server doesn't re-encode the picture. The same rule decides whether a P7 download will play offline. Before 2.6.1 Klex tried such a file on the device first, failed, and only then fell back to the server. Klex also contains a way to play the HDR10 base layer straight from the file, but it is switched off until it has been checked on real hardware: no test device here decodes 10-bit HEVC.
- **Dolby Vision in a Plex conversion:** Plex isn't licensed to convert Dolby Vision, so a real video conversion is HDR10 or SDR. When Plex only copies the video (a remux), its HLS stream drops the Dolby Vision data (checked on PMS 1.43.6), so the device shows HDR10. Plex's DASH stream does keep it, but Klex uses DASH only for TrueHD (below), never to keep Dolby Vision. Keeping Dolby Vision through a remux would need a DASH remux for DV titles on a device with a matching decoder, and that hasn't been tested.
- **Atmos labels:** the Details page says "TrueHD Atmos 7.1" or "DD+ Atmos 5.1" when the server's description of the track says Atmos (Plex's or Jellyfin's stream title or profile). Klex never guesses Atmos from the codec. With *Show stream info*, the player adds "Atmos" only while the original Atmos track plays: direct play, or the server copied it. A server that converts the audio loses Atmos.
- **TrueHD with passthrough:** when *Audio passthrough* is on and the TV or receiver accepts TrueHD, Plex streams that title as DASH, so TrueHD (and its Atmos) reaches the receiver even when Plex has to remux or convert the video. Plex's usual HLS stream can carry TrueHD, but Android's player (Media3 1.11.2) can't read TrueHD in it. With passthrough off, nothing changes: Plex converts TrueHD as before. A Dolby Vision 5 or 7 video that the device can't decode as Dolby Vision stays on HLS, because Plex's DASH stream keeps the Dolby Vision data. If the DASH stream fails, Klex retries once with the usual HLS stream (Plex then converts the TrueHD), so the title still plays. Jellyfin already copies TrueHD when the device can pass it through.
- **Tested:** the server answers (PMS 1.43.6, Jellyfin 10.11.11) were checked with generated test clips ([`tools/dv-testclip`](tools/dv-testclip/README.md)). On an Android TV emulator (no Dolby Vision or 10-bit HEVC decoder) Klex rules out direct play of P7 up front, shows the Atmos badge and keeps P8 unchanged. On a phone emulator Klex played Plex's DASH stream from a real Plex Media Server: picture, seeking, resuming partway in, stopping (which ends Plex's session), and the fallback to HLS when the DASH stream fails. A debug-build-only switch stood in for a TrueHD receiver; release builds can't reach it. **Not tested on hardware yet:** a real P7 remux on a SHIELD (does its Dolby Vision decoder take profile 7?), TrueHD sound over DASH into a receiver, and the "Atmos" stream info line.

## Jellyfin

Klex can use a **Jellyfin** server, on its own or beside Plex and Emby (since 2.7.0 several sources are signed in at once; *Settings › Sources › Add a source*).

- **Signing in:** on first start Klex asks *Add a server: Plex, Jellyfin or Emby*. For Jellyfin, enter the server's address (`host:8096` or a full `https://` URL); Klex checks it and shows the server's name and version. Jellyfin **10.10 or later** is needed (10.10, 10.11 and 12.x are tested). On a TV (2.7.1), **Sign in with your phone** comes first: scan the QR code with a phone on the same network and enter the server address, user name and password on the page it opens (served by the TV itself on your LAN for 10 minutes, nothing goes through klex.kruxsys.com); a wrong password shows on the phone and can be retried with the same code. *Type it on the TV* and *Use Quick Connect* are buttons below the code. With Quick Connect, enter the code shown in Jellyfin on your phone or computer (your profile › Quick Connect) or scan the QR code to open that page. If Quick Connect is off on the server, or on a phone, sign in with your user name and password. The password is sent once and never stored; the access token is kept encrypted with a key in the Android Keystore.
- **What works:** Home (Continue Watching, Next Up, the newest titles of each library), movie and TV libraries with sort, filters, genres and the A–Z jump, search (including by person), Details with seasons, episodes, cast, ratings and a *More like this* row, Mark watched, and the player with all its settings. Klex direct-plays when the device can, otherwise Jellyfin converts the stream (HLS) in codecs the device decodes; resume points, watched state and *Now playing* go back to Jellyfin. Skip Intro / Skip Credits appear when the server has intro and credits segments (from a plugin such as Intro Skipper).
- **Watch together:** rooms work between Klex devices on the same Jellyfin server, exactly as on Plex (each viewer streams from their own access; Plex and Jellyfin rooms never see each other). Everyone has to be signed in to that server **at the same address**, or they don't see each other's rooms: the address is how the sync server tells your server from one that only claims to be it. The sync server checks your access by asking your Jellyfin server itself, so it must be able to reach it: the public klex.kruxsys.com can't check a Jellyfin that is only on your home network. Then you need either a Jellyfin reachable from the internet (e.g. behind a reverse proxy with https) or a [self-hosted Klex service](service/README.md) on your network with `JELLYFIN_PRIVATE_HOSTS=on`, set under *Settings › Watch party › Sync server*. Otherwise Klex says "Watch together needs your Jellyfin server to be reachable from the Klex sync server, or a self-hosted sync server on your network." The web player can't join Jellyfin rooms.
- **Not with Jellyfin:** Downloads, Plex Home users, Activity (Tautulli), live channels, the server connection picker and Discover's *Play on Plex* are Plex features: they are there while a Plex account is also signed in, for Plex titles only. Extras, trailers and preview thumbnails aren't shown for Jellyfin titles yet, and the web player is Plex-only.
- **Connections:** Jellyfin is reached at the address you entered, and plain `http://` is allowed (a server on your home network). *Secure connections only* applies to Plex.
- **Tested so far:**
  - Done for 2.5.0 on an Android TV emulator against a generated Jellyfin 10.11.11 library (the server calls were also checked on 10.10.7 and 12.4):
    - both sign-ins and browsing;
    - direct play and conversion, with `.srt` subtitles and subtitle sync in both;
    - resume and watched state sent back to Jellyfin;
    - rooms between Klex devices.
  - Since 2.8.0 also on the phone layout: Home, conversion, and a lost connection with *Try again*.
  - Not yet: Skip Intro / Credits with a server that has intro segments, a second audio track, HDR and Dolby/DTS passthrough on real hardware, and watching together through klex.kruxsys.com with a real home server. That last one needs `JELLYFIN_PRIVATE_HOSTS=on` or a public Jellyfin; see *Watch together* above.

## Emby

Klex 2.7.0 adds **Emby** (4.8 or later; 4.9.5 and 4.10.3 tested), alone or beside Plex and Jellyfin.

- **Signing in:** *Add a server › Emby* (or *Settings › Sources › Add a source › Emby*), the server's address (`host:8096`, a full `https://` URL, with or without `/emby`), then your user name and password (on a TV, 2.7.1: from your phone by scanning the QR code, as for Jellyfin, or *Type it on the TV*). Emby has no Quick Connect, and Emby Connect isn't supported. The password is sent once and never stored; the access token is encrypted with an Android Keystore key, and *Sign out* ends it on the server.
- **What works:** the same as Jellyfin: Home (Continue Watching, Next Up, Recently Added), libraries with sort, filters, genres and A–Z, search, Details, Mark watched, direct play or Emby's HLS conversion in codecs the device decodes, audio and subtitle tracks, resume points and watched state written back, and the conversion stopped when you stop. Skip Intro / Skip Credits use Emby's intro and credits markers when the server has them (Emby 4.8+ marker detection). The token is sent in a header, never in a URL.
- **Watch together:** rooms on an Emby server work like Jellyfin's, with the same reachability rule (`EMBY_PRIVATE_HOSTS` on a self-hosted sync server). The web player stays Plex-only.
- **Tested:** on a phone emulator against a generated Emby 4.10.3 library (every server call also checked on 4.9.5): sign-in, Home, direct play with the resume point written back, a 480p conversion resumed partway and played to the end (Emby marked it watched), a room hosted on Emby and joined by another Emby user. Checked again with the signed 2.8 app: sign-in, direct play, a 480p conversion, pause, skip, subtitles and Up Next. Not yet: Skip Intro with real Emby markers, and playing from Emby on a TV.

## Several sources and merged libraries

Since 2.7.0 Klex can be signed in to **one Plex account and any number of Jellyfin and Emby servers at the same time**. An existing install keeps its sign-in and opens on Home as before; add more under *Settings › Sources › Add a source*.

- **Merged:** with two or more sources (*Settings › Merge libraries*, on by default), Home shows one *Continue Watching* (last watched first, each title once), *Next Up*, *Recently Added Movies* and *Recently Added TV*; the menu has a merged **Movies** and **TV Shows** with the usual sort, filters, genres and A–Z, followed by each source's own libraries with a small tag (PLEX, JF, EMBY). Search covers every source. With merging off, Home shows each source's rows under its name.
- **How titles are matched:** by IMDb, TMDB or TVDB id when the servers know them, otherwise by title and year (an episode by its show, season and number). Two copies on the same server are never merged, and different ids are never merged even with the same name. It is best-effort: with no ids and a different year the copies stay separate.
- **Available on:** a title on several servers has an *Available on* button in Details with a line per copy (server, resolution, HDR, audio). By default Klex plays from *Settings › Preferred source*, or the best quality copy (resolution, then Dolby Vision, HDR10, HLG, then audio channels and Atmos) when that's set to *Best quality*. Picking another copy plays that one. Progress and watched state show the copy watched most recently; *Mark watched* marks every copy. Playing reports only to the server you played from; watched state isn't copied between servers otherwise.
- **When a source is down:** the others load as usual; Home names the one it can't reach, with *Retry*. Plex-only features (Downloads, Activity, Plex Home users, the connection picker, Seerr's *Play on Plex*) stay available for Plex titles.
- **Watch together:** a room belongs to one server. With several sources, *Start hosting* asks which server, and *Watch together* lists rooms on every server you're signed in to. Rooms that mix a Plex viewer with a Jellyfin viewer aren't possible.
- **Tested:** on a phone emulator with a mock Plex server, Jellyfin 10.11.11 and Emby 4.10.3 holding the same titles: merged Home, the merged Movies library, *Available on* listing all three copies and playing the non-default Jellyfin copy, Emby stopped (the others still loaded, *Retry* brought it back), and one sync sign-in for all three. Not yet: the merged screens on a TV, a real Plex server in a merged library, and Skip Intro with real Emby markers.

## Install

**On a TV:** download `klex-latest.apk` from [klex.kruxsys.com/download](https://klex.kruxsys.com/download) on a computer and install it over the network:

```
adb connect <tv-ip>:5555
adb install -r klex-latest.apk
```

**On a phone or tablet:** open [klex.kruxsys.com/download](https://klex.kruxsys.com/download) there, download the same APK and open it. Android asks once whether your browser may install apps.

It needs Android 9 or later. Open **Klex** and choose *Plex*, *Jellyfin* or *Emby*. For Plex on a TV, scan the QR code with your phone or enter the code at plex.tv/link; on a phone, sign in in the browser. [Jellyfin](#jellyfin) and [Emby](#emby) have their own steps.

*Upgrading:* every version since 2.0.0 is the same app (`com.kruxsys.klex`; 2.1.0 and 2.1.1 were briefly called "Krex"), so a new APK installs over it and keeps your sign-in and settings.

*Upgrading from "209 Plex Sync":* that was a different app id, so Klex installs alongside it. Uninstall the old one and sign in again.

### In-app updates

From **2.6.0** Klex updates itself. **2.5.0 and older have no updater**, so install 2.6.0 by hand once (as above); after that, new versions come through the app.

- **When it looks:** once a day, a few seconds after the app opens, and never while something plays or during a watch party (an update found while you watch is offered when you're back to browsing). *Settings › Updates › Check for updates* looks right away; *Check for updates automatically* turns the daily check off.
- **The offer** shows the new version, its download size and what's new, with **Update**, **Later** and **Skip this version**. A skipped version isn't offered again by the daily check; *Check for updates* still offers it.
- **Update** downloads the APK (progress and Cancel on screen) and checks it before anything is installed: its size and SHA-256 must match what klex.kruxsys.com publishes, and it must be Klex (`com.kruxsys.klex`), newer than the installed version and signed with the same key. A file that fails any check is deleted and nothing is installed. So a test or debug build of Klex can't install the release, and the release refuses a debug-signed APK, each with a message saying why.
- **One-time permission:** the first time, Android asks whether Klex may install apps. Klex explains it and opens the setting (*Install unknown apps › Klex*, or *Unknown sources* on older TVs); turn it on and press BACK, and the update carries on. If a TV has no shortcut to that screen, Klex says where to find it: Settings › Apps › Security (or Device Preferences › Security & restrictions) › Unknown sources › Klex.
- **Android always asks you to confirm** ("Do you want to update this app?"). After the install, Android closes Klex; open it again from the app row and it says "Klex updated to …".
- **Privacy:** the check is a plain request for `https://klex.kruxsys.com/downloads/latest.json` with Klex's User-Agent: no account, token or device id. Builds from source can point it elsewhere with `KRUXSYS_UPDATE_URL=<url>` (`none` builds without the updater).

## Klex for Windows (beta)

A native Windows app (Rust: egui + libmpv) with the same sources (Plex, Jellyfin, Emby, several at once, merged libraries), playback (direct play or Plex conversion, quality, HDR on/off, passthrough, subtitles and audio tools, chapters, Skip Intro/Credits, Up Next), watch parties with Android TV and the web player, live channels, downloads for offline viewing, Plex Home users, Seerr Discover and Tautulli Activity. Windows 10 (1809) or 11, 64-bit. Source and build notes: [`windows/README.md`](windows/README.md).

**Install** from [klex.kruxsys.com/download](https://klex.kruxsys.com/download#windows):

- **Installer** (`Klex-<version>-setup.exe`): installs for your user only, in `%LOCALAPPDATA%\Programs\Klex` (no administrator rights), with a Start-menu entry; uninstall it from *Settings › Apps*. `Klex-<version>-setup.exe /S` installs silently.
- **Portable zip** (`Klex-<version>-windows-x64.zip`): unzip anywhere and run `klex.exe` (keep `libmpv-2.dll` beside it). A portable copy doesn't update itself.
- **SmartScreen:** the installer isn't code-signed yet, so Windows may say *"Windows protected your PC"* with an **unknown publisher**. Compare the file's SHA-256 with the one on the download page (`Get-FileHash .\Klex-<version>-setup.exe` in PowerShell), then choose *More info › Run anyway*.

**Updates** (installed copies): once a day, a few seconds after Klex opens — never while something plays or during a watch party — and from *Settings › Updates › Check for updates*. The offer has **Update / Later / Skip this version**. Update downloads the installer to `%LOCALAPPDATA%\Klex\updates` and installs it only if its **size, SHA-256 and KruxSYS signature (ed25519)** all match `https://klex.kruxsys.com/downloads/latest-windows.json`; then it installs silently, restarts Klex and says "Klex updated to …". A file that fails a check is refused with the reason. The check is a plain GET with Klex's User-Agent (no account, token or device id).

**New in 1.2.3:** the screen no longer dims, turns off or locks, and the computer doesn't go to sleep, while something is playing. Paused or stopped, your normal Windows power settings apply again.

**New in 1.2.2:** a title's page uses the whole window: the artwork fades out evenly instead of stopping at a hard edge, and episodes sit in two or more columns when there is room. Shows with many seasons list every season as a numbered button, with a bar for how much you've watched, so none are off screen.

**New in 1.2.1:** pick which Plex server you watch from when your account has several: the server row under your name in the sidebar, or *Settings › Account › Plex server* (Klex remembers it; if that server doesn't answer it falls back to the one you own). The player's keyboard shortcuts overlay (the keyboard button or `?`) stays open until you close it; clicking the button used to close it again at once.

**New in 1.2.0: make your own live channels.** On a Plex server you own (or one shared with you, when the sync server allows it), *Watch party › Live channels* lists the server's channels with what's on, who made it, its items and loop length. **New channel** takes a name, a group, *In order* or *Shuffle*, and what it plays: search the library and add shows (or one of their seasons), movies, collections or playlists, then **Save**. Your own channels (and every channel, for the server's owner) have Pause/Play, Skip, Edit and Delete; anyone who may manage channels can move them up or down. On a movie's or show's page, **Add to channel** adds it to a channel you may edit (a show's page also offers just the season shown), or starts a new channel with it. Changing a channel's content restarts it from the top for everyone watching. Channels are Plex-only, as in the web player.

**New in 1.1.3:** the library's A–Z strip runs the whole height of the window, and the letter you are scrolled to is a solid cyan tile (it follows the first row that is at least half on screen).

**New in 1.1.2:** the Recently Added and Recently Played rows sit under their headings (1.1.1 put the cards beside the heading, off to the right).

**New in 1.1.1:** the picture no longer stretches in fullscreen on ultrawide monitors. The player's Video tab has *Picture fit* (Fit / Zoom / Stretch, also in Settings › Playback) and *Aspect ratio* (Auto, 16:9, 4:3, 1.85:1, 2.35:1, 21:9; this title only). Paste works in every text field (search, the Seerr and Tautulli address and API key fields). Each library page opens with Recently Added and Recently Played rows above the grid. A show's season chips scroll sideways with ‹ › arrows. The search placeholder is centred. The Server connection and Account cards in Settings stay as wide as the other cards. Trailer and download-page links open in the browser again.

**New in 1.1.0:** a redesign in the KruxSYS style. Inter and JetBrains Mono fonts and Lucide icons are bundled. A collapsible sidebar groups libraries by source. Back works from the ← button, the mouse back button, Alt+← and Backspace, and returns you where you were. A full-bleed Home hero cross-fades as you browse. The library has a toolbar (sort, filters, genre, source, grid or list) and loading placeholders. Details pages are cinematic. The player has new controls: a large scrubber with chapter marks, buffered range and preview thumbnails, a played/remaining toggle, previous/next episode, a volume slider, an audio & subtitles quick menu, a tabbed settings sheet (Audio · Subtitles · Video · Sync) and a `?` shortcuts overlay. Settings has categories and search. Settings › Appearance has *Reduce motion* and the sidebar choice. Your 1.0.0 settings carry over unchanged.

**Keyboard shortcuts:**

| Anywhere | |
|---|---|
| Ctrl+K or `/` | Search |
| Alt+←, Backspace, Esc, mouse back button | Back |
| Tab / Shift+Tab | Move the focus (white ring) |

| In the player | |
|---|---|
| Space or K | Play / pause |
| ← / → (or J / L) | Skip back / forward (Settings › Playback › Controls) |
| ↑ / ↓ | Volume |
| M | Mute |
| F or double-click | Fullscreen |
| C / Shift+C | Subtitles on or off / next subtitle track |
| A | Next audio track |
| S | Skip intro / credits |
| N / P | Next / previous episode |
| O / R | Playback settings / watch party |
| 0–9, Home | Jump to 0–90 %, back to the start |
| Esc | Close a menu, leave fullscreen, stop |
| ? | List the shortcuts |

**Checked by hand on real hardware, not by us:** HDR output on an HDR display and the experimental *HDR video output* setting (on the test VM it leaves a white box over the picture); audio bitstreaming to a receiver; real 4K screens and moving between monitors with different scaling; Skip Intro on Windows with your own server's intro markers.

**Where things are:** settings in `%APPDATA%\Klex\settings.json` (no tokens or passwords in it); sign-ins (tokens) in Windows Credential Manager (service `Klex`); cache, downloads and updates in `%LOCALAPPDATA%\Klex`. Passwords are never stored.

## Web player

The web player is **Plex-only**: Jellyfin and Emby rooms (and merged libraries) are in the Android app.

**[klex.kruxsys.com/player](https://klex.kruxsys.com/player/)** is Klex in a browser, with nothing to install. It joins the same rooms and channels as the Android app, so a friend on a laptop can watch with you while you're on the TV.

1. **Sign in with Plex.** This uses Plex's own sign-in page; your token stays in your browser.
2. **Choose a server.** This step is skipped when you have only one, and your choice is remembered.
3. **Host or join:**
   - **Host a room:** browse or search your libraries (sort and filter by genre, unwatched or in progress, Collections, Playlists, or *Surprise me* for a random movie), then press Play. **Copy invite** gives a link that joins your room straight away.
   - **Join a room:** the rooms and live channels on that server, people's rooms first, then channels under their group headings.
   - **Manage live channels** opens the channel manager (see [below](#live-channels)).

The player streams from your own access to the Plex server. It direct-plays when the browser can and otherwise asks Plex for a transcode. It has quality, audio and subtitle choices, playback speed, Skip intro / Skip credits, Up next with autoplay, picture-in-picture, fullscreen, a viewer list and room chat. **Leave room** takes you back to the choice. The player only appears once you're in a room.

| Choosing what to watch | Hosting a room |
|---|---|
| ![The web player's library: a Movies grid of posters with the details of the selected film and Play](docs/screenshots/web-library-detail.png) | ![Hosting a room in the web player: the film playing, and the viewer list with a browser and a TV following within a second](docs/screenshots/web-watch-host.png) |

## Watch parties (sync)

A room has one **host** and any number of **viewers**, on Android TV, phones and tablets, or the web player, in any mix.

- **Hosting:** on the TV, press *Start hosting* on *Watch together*, or *Start hosting this* in the player's room panel; in a browser, use *Host a room*. Whatever the host plays, the viewers play too. That includes the next episode, Up Next and skipping intros.
- **Joining:** *Watch together* ("Rooms on *your server*") or the web player's *Join a room* lists the rooms you can join. You only see rooms on Plex servers your account can reach, and each viewer streams from their own access to that server.
- **Staying in step:** every device measures its offset from the sync server's clock and projects the host's position to *now*. A viewer that drifts gets a gentle speed nudge (up to ±8 %); one that is 1.2 s or more out seeks. The host pauses itself when a viewer falls more than 8 s behind while buffering, and carries on once they're within 3 s.
- **Controls:** viewers can play, pause and seek for everyone. Audio, subtitles and quality are each viewer's own. There is room chat, and with the player's controls up, the time bar shows where everyone else is.
- **Connection drops:** playback keeps going and the app reconnects by itself, from 1 s up to 30 s between tries. A viewer rejoins the same room; a host gets a new room.
- **Server:** builds use `wss://klex.kruxsys.com`; *Settings › Watch party › Sync server* changes it, for example to [your own](#the-klex-service-klexkruxsyscom). To stop floods, an account can hold 3 open rooms and open 10 a minute.

| Rooms and channels on a server | A viewer in the room, with chat |
|---|---|
| ![Join a room: one person's room, then the live channels under their group headings (Kids, Movies, Comedy, Drama), each with what is on now](docs/screenshots/web-join.png) | ![A viewer following the host in the web player, synced, with the room chat open](docs/screenshots/web-watch-chat.png) |

## Live channels

Live channels emulate live TV on top of Plex. Instead of everyone picking their own title, a channel is always "on". It plays a list of movies and episodes back to back on a fixed schedule, and anyone who tunes in joins mid-programme, at exactly the same point as everyone else watching.

- **Making one** (web player › **Live channels**): choose the Plex server, give the channel a name and a group heading (for example *Kids* or *Movies*), add content from your library (whole shows, seasons, movies, collections or playlists) and choose **In order** or **Shuffled**. *Save and go live* starts it at once. By default the server's owner and everyone it is shared with can make channels; a self-hosted service can limit this to owners (`CHANNEL_MANAGERS=owner`).
- **Whose it is:** a channel belongs to the person who made it. Its row says "Created by you" or who made it, and only its **creator** or the **Plex server's owner** can edit, delete, pause, play or skip it. Everyone else sees it read-only (anyone who manages channels on the server can still reorder the list).
- **Watching:** a channel is listed with the rooms of its server, under its group heading, on the app's *Watch together* screen and in the web player's *Join a room*. Pick it and you're watching whatever is on now. In the web player its **Schedule** tab shows what's on now, with its progress, and what comes next with start times.
- **Pause, play and skip:** the creator or the server owner can pause a channel, play it again or skip to the next item, from its row in the manager or from the player while watching (the Skip button sits next to play/pause). Everyone watching follows within a second, on TVs too. Nobody can seek a channel, and other viewers can't pause it for the others.
- **How it stays live:** the sync server runs each channel as a room with no human host. The item and offset are computed, not tracked, from the channel's start time and the running times of its items. Shuffled channels use a seeded order for each pass through the list. Every viewer therefore gets the same item at the same second, and a server restart doesn't move the schedule (a pause or skip only shifts that start time, so it survives a restart too). Renaming or regrouping a channel keeps it running; changing its content starts it again from the top.
- **Upgrading the service:** channels made before they belonged to their creator are deleted, once, when the new sync server first starts (see [`service/README.md`](service/README.md#stored-data-and-backups)).
- **Privacy and limits:** the browser reads your library and sends the sync server only the item metadata (titles, rating keys, running times), never a token. Each viewer plays the item through their own Plex access. A Plex server can have up to 5 channels of up to 500 items each.

| The channel manager | Making a channel |
|---|---|
| ![Live channels: four channels on one server, each with who made it, its group, order, what is on now and how far in, its loop length, and Pause, Skip, Edit and Delete on the channels this viewer may run](docs/screenshots/web-channels.png) | ![The channel editor: name, group heading, shuffled order, a collection and two movies on the channel, and a library search](docs/screenshots/web-channel-editor.png) |
| **Tuned in to a channel** | **On a phone** |
| ![Watching the Saturday cartoons channel 17 minutes into an episode, with the Schedule tab: the episode on now with its progress, then the next ones with their start times](docs/screenshots/web-watch-channel.png) | <img src="docs/screenshots/web-phone-join.png" width="300" alt="The web player's Join a room list on a phone"> |

*The web player screenshots come from the service's mock stack ([`service/test/readme-shots.mjs`](service/test/readme-shots/README.md)). The accounts, the server, the "Living room TV" and the library are stand-ins; the titles are invented and their artwork was generated for them.*

## Downloads

- **What is saved:** the original file of the first part (no conversion), its srt/vtt subtitles, the poster, and Plex's metadata for it, so it plays offline with its tracks, chapters and Skip Intro. Before downloading, Klex checks whether this device can play the file and asks if it may not.
- **Where:** app-specific storage on the device (`Android/data/com.kruxsys.klex/files/downloads`, or the app's internal storage when that is missing or full). Settings › Downloads shows the folder. Clear cache leaves downloads alone; uninstalling Klex deletes them.
- **Limits:** Settings › Downloads sets a storage limit (5–100 GB or none; a download that would go over it is refused), Wi-Fi/Ethernet only (on by default) and 1–3 downloads at a time. Downloads run in the background with a notification, survive restarts, and resume after a dropped connection.
- **Offline:** if plex.tv can't be reached at start and there are downloads, Klex opens on Downloads (your sign-in, user and server are kept). Where you stop is saved on the device and sent to Plex (a resume point, or watched at 90 %) the next time the server answers. Online, a finished download plays instead of streaming, and Plex gets the usual progress reports. Watch-party rooms always stream.
- **Clearing:** on the Downloads screen use Delete watched, OK on a show (the show or one season), Clear all downloads, or OK on one download › Delete. Each asks first and says how much space it frees.
- **Not yet:** downloading at a lower quality (a converted copy) isn't supported; that is a possible follow-up. Only the first part of a multi-part item is downloaded, and image-based external subtitles aren't saved.

## Linking Seerr and Tautulli

Both are linked in **Settings › Connected services**. You can also use the **Link** button that Discover and Activity show when nothing is linked. Each service has a form; on Android TV there is also **Link from phone**.

**Seerr** (Overseerr or Jellyseerr). Enter its address, for example `https://seerr.example.com`; `/api/v1` is added for you. Then choose how to sign in:

| Method | What happens |
|---|---|
| Plex account | Signs in as whoever is watching, with your Plex sign-in. That Plex user must exist in Seerr. |
| Seerr account | A local Seerr email and password. Only the session cookie is kept; the password is not stored. |
| API key | From Seerr › Settings › General. Requests are made as the key's owner, usually the admin. |

Each method is checked against Seerr's `/auth/me` before anything is saved. Settings then shows "Linked as *name* @ *host*".

**Tautulli.** Enter its address and API key (Tautulli › Settings › Web Interface). Klex calls Tautulli's `/api/v2` directly. If you'd rather keep the key off the TV, use the **Proxy script** method with [`server/tautulli-status.php`](server/README.md) on your own web server.

**Link from phone** (Android TV only). Typing a long API key with a remote is slow, so choose **Link from phone**. Phones and tablets don't show it: you type into the form on the device you're holding.

1. The TV starts a small web server on its home-network address, on a random port, and shows a QR code plus the address and a six-character one-time code.
2. Scan it and fill in the same form on your phone.
3. The TV checks the details exactly as it checks its own form.
4. The server only answers requests that carry the code. It stops after a successful link, after 10 minutes, or when you leave the screen.

Relink or Unlink a service from its row in Settings › Connected services. Unlink forgets the address, key and session.

## The Klex service (klex.kruxsys.com)

Watch parties go through the Klex sync server. Builds use `wss://klex.kruxsys.com` unless **Settings › Watch party › Sync server** says otherwise. The same Docker Compose stack also serves the website, the APK downloads and the **web player** at [klex.kruxsys.com/player](https://klex.kruxsys.com/player/). Server owners use the web player to build **live channels** from their library.

Rooms and channels are scoped by Plex server. Every connection proves its Plex access with its token, which the server checks with plex.tv and never stores. You only ever see rooms and channels on servers your account can reach.

In the web player you **sign in with Plex**, **choose a server** (skipped when you have one), then **host a room** (pick something from your library) or **join a room** (the rooms and live channels on that server). The player only appears once you're in a room; **Leave room** takes you back to the choice. Live channels are managed from the same screen: by default the server's owner and everyone it is shared with can make them (`CHANNEL_MANAGERS=owner` limits that to owners).

The service lives in [`service/`](service/README.md): the stack, routing, configuration, stored data, backups (only the `sync-data` volume), publishing a new APK (into the git-tracked `service/web/release/`, which the web image carries) and the wire contract. If the app can't connect, *Watch together* says why; see [Troubleshooting](service/README.md#troubleshooting). To run your own, use `docker compose up -d` in this folder behind a TLS proxy that passes WebSocket upgrades. Then point the app at it. For your own builds you can bake in a default with `KRUXSYS_SYNC_URL=wss://sync.example.com` in `~/.gradle/gradle.properties` (`none` for no default).

## Build from source

Requirements: JDK 17+ (Gradle 9.1, AGP 9.0) and the Android SDK (platform 36).

```
bash ./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
bash ./gradlew testDebugUnitTest    # JVM unit tests
bash ./gradlew lintDebug
bash ./gradlew assembleRelease      # signed only if the properties below exist
```

Release signing is read **only** from `~/.gradle/gradle.properties`, and never from the repository:

```
PLEXSYNC_STORE_FILE=/path/to/release.jks
PLEXSYNC_STORE_PASSWORD=…
PLEXSYNC_KEY_ALIAS=…
PLEXSYNC_KEY_PASSWORD=…
```

Without them, `assembleRelease` produces an unsigned APK. Keystores and property files are git-ignored, and a gitleaks workflow (`.github/workflows/secret-scan.yml`) scans every push and pull request.

## Architecture

- **Kotlin, XML views and fragments, no Compose.** `AuthActivity` handles sign-in. `PlexLibraryActivity` is the shell: nav rail, content screens, player overlay, side panel and room panel.
- **`PlexApi`** is a synchronous OkHttp + XML client. It uses per-server tokens and races each server's connection URLs. Only `https` ones count unless *Secure connections only* is off (`PlexConnections`).
- **`LibraryApi`** is what the screens talk to. `PlexApi` implements it, and so do **`jellyfin/`** and **`emby/`**, which turn their servers' answers into the same models. **`sources/`** holds the sign-ins and the `SourceRouter`, which sends each call to the right server; **`merge/`** matches titles across servers.
- **`ui/`** has the screens (Home, library, Details, search, Discover, Activity, downloads, rooms, settings) and the pieces they share.
- **`playback/`** contains `PlaybackController` (ExoPlayer, the transcode session, the decision check, track choice, timeline reporting), `PlayerControls`, `PlayerCover` and `KlexTimeBar` (what you see of the player), `ErrorRecovery` and `StallWatch` (errors and lost connections), `MarkersController` (skip and Up Next), the audio effects, and the touch gestures in `playback/touch/`.
- **`downloads/`** contains `KlexDownloads` (Media3 `DownloadManager` over a never-evicting `SimpleCache`, the `klex://` URI resolver), `KlexDownloadService` (foreground, dataSync), `DownloadStore` (one JSON record per download), `DownloadController` (checks, extras, actions), `ProgressSync`, and the pure, tested logic (records, URLs, stats, grouping, limits, offline progress).
- **`sync/`** contains `SyncSocket` (one WebSocket, events in arrival order), `HostSyncController` (state broadcast and pacing) and `ClientSyncController` (drift correction against the server clock).
- **`link/`** contains:
  - `SecretStore`: API keys and cookies, AES-GCM with an Android Keystore key
  - `PhoneLinkServer`: the one-shot LAN form server
  - `LinkHttp` / `LinkPage`: pure helpers for URLs, request parsing and HTML
- **`seerr/`** has `SeerrApi`, with the three sign-in modes and LruCaches, and `SeerrFormat`, the pure meta, ratings and credits helpers. **`tautulli/`** has `TautulliClient`, for direct or proxy mode, and `TautulliParser`, which is pure.
- **`update/`** is the in-app updater: the feed, the daily check, and the checks on a downloaded APK.
- **Beside the app:** [`service/`](service/README.md) (site, web player, sync server), [`windows/`](windows/README.md) (the Windows app), `server/` (the Tautulli proxy script) and `tools/` (screenshots and test clips).

[`CLAUDE.md`](CLAUDE.md) has the detailed notes: focus rules, Plex quirks and invariants.

## Testing

JVM unit tests (JUnit 4 with the real `org.json`) cover the pure logic:
- quality tiers, subtitle sizes, the server clock, drift policy and host pacing
- protocol parsing, subtitle shifting, next-episode resolution and paging windows
- the details parser (XML fixtures), decision codes and error texts
- the player: how an item ends, error recovery and stalled streams, stream info and track notes, the time bar's marks and times, the order of focus, touch gestures, and mixing surround sound to stereo
- choosing a connection to a Plex server, and the Random button's pick
- Jellyfin (`app/src/test/resources/jellyfin`): headers, URLs, versions, mapping, PlaybackInfo decisions and reports
- the link helpers (URL clean-up, one-time codes, request and form parsing, escaping, log redaction)
- `TautulliParser` and `SeerrFormat` (sanitised JSON fixtures in `app/src/test/resources/`)
- the sync URL, and the server-scoped protocol (auth, tagged hellos, per-server room lists, error wording)
- the updater: feed parsing (fixtures in `app/src/test/resources/update`), version and Android checks, URL rules, the daily check and Skip this version, and the size, SHA-256, package and signer checks
- Dolby Vision 7 and Atmos: the Plex DOVI record and Atmos labels (fixtures in `app/src/test/resources/playback`), Jellyfin's `VideoRangeType` mapping, the P7 path for each device case, when the stream info says Atmos, the audio badge, and the TrueHD DASH choice and its exact profile strings
- Emby (`app/src/test/resources/emby`, from `service/test/emby`): headers, routes, URL rules, versions, the item/details/stream/chapter-marker mapping, PlaybackInfo decisions with the token stripped, and log redaction
- several sources: the 2.6 → 2.7 migration, the source list, the router that sends each call to its server, the merge rules (ids, title + year, episodes, the newest copy's state), the preferred-source choice, the merged library's sort/filter/A–Z, Home's merged rows and the multi-source sync sign-in
- downloads: record JSON, `klex://` URIs and the storage folder (never in the cache, no token anywhere), statistics, list grouping, bulk-delete selection, the storage limit, the offline progress queue, and the playback metadata parser (fixtures in `app/src/test/resources/downloads`)

The service has its own tests: `cd service/sync && npm ci && node --test test/*.test.js` (scoping, channels on several servers, live-channel schedule, limits, persistence) and `npm run smoke`, plus browser and WebSocket checks against the mocked stack (`service/test/player-flow.mjs`, `ws-probe.mjs`). See [`service/README.md`](service/README.md#tests).

There are no instrumented tests. UI, focus and playback are checked by driving the app on a TV emulator with remote keys and on a phone emulator with touch. What only real hardware can show is checked by hand.

**2.8.1, what was and wasn't tested.**
- *Tested:*
  - 596 JVM tests, two of them new, for two of the three fixes.
  - On the phone emulator, sideways: play, pause, both skip buttons and the time bar with four other devices in the room, and alone.
  - On the TV emulator: the names beside the subtitle and audio buttons after a choice.
  - The note under a subtitle, for files played as they are and while a server converts.
  - Audio sync on the TV emulator (it was measured on the phone only for 2.8.0), subtitles and audio while a real Plex server converts, now on the TV as well, and playing from a real Emby server: original file, conversion, pause, skip, subtitles and Up Next.
  - The signed 2.8.1 over the published 2.8.0 on both emulators: sign-in and settings were kept. A 2.8.0 on the TV emulator also found 2.8.1 on klex.kruxsys.com by itself and installed it.
- *Not tested:* anything on a real TV, phone or tablet, so HDR, Dolby Vision, Atmos and passthrough are still hand checks. The signed app wasn't signed in to Plex: the same code was, as a test build.

**2.8.0, what was and wasn't tested.**
- *Tested:*
  - 594 JVM tests.
  - On an Android 16 TV emulator with remote keys and a phone emulator with touch (also at tablet size), against the mock library: every screen, and in the player start, resume, skip, scrubbing with previews, chapters, track and quality changes, Skip Intro, Up Next, the next episode, the end of a movie, a lost connection with *Try again*, the small window, and turning the phone.
  - Converted streams from a real Jellyfin 10.11.11 on both, and from a real Plex server (1.43.6) on the phone.
  - A room in both directions between the TV, the phone and the web player.
  - Updating the published 2.7.2 on both: sign-in and settings were kept. The in-app update, from the offer to the installed app, against a local feed.
- *Not tested:* HDR, Dolby Vision, Atmos and Dolby/DTS/TrueHD passthrough on real hardware. Nothing in 2.8.0 has run on a real TV, phone or tablet yet.

**2.7.1 and 2.7.2.** These were checked on a phone emulator when they came out. Their TV screens (sign-in, the update prompt, the menu with long library names) were checked with the 2.8 versions.
- *Not tested:* signing in on a TV through a real phone, and the Random button with a remote, against a real server or in a merged library.
- The opt-in `PhoneSignInLiveTest` (`-PphoneSignInUrlFile=<file> [-PphoneSignInDialect=emby]`) runs the TV's phone sign-in page with the real sign-in code against a Jellyfin or Emby server of yours.

## Known issues

- **Phone:** if Android closes Klex in the background while its player is open, Klex comes back with Home held sideways. Closing Klex from the recent apps puts it right.
- The **next-track key** of a remote or keyboard does nothing in the player; use the *Next* button.
- Downloads always save the original file, and only from Plex.
- The web player and live channels are Plex only.

## Privacy

- The Plex token stays in the app's private storage; Jellyfin and Emby access tokens are encrypted with an Android Keystore key, and their passwords are never stored. Downloads never store it: a download's address names the server, and the token is added only to each request as it is made. Seerr and Tautulli keys and the Seerr session are encrypted with a key that never leaves the device's Android Keystore.
- Backup and device-to-device transfer are disabled for all of it.
- Keys, passwords and cookies are never logged; URLs that carry an `apikey` are logged redacted.
- Klex talks only to plex.tv, your Plex servers, the Jellyfin and Emby servers you sign in to, the sync server (klex.kruxsys.com unless you set another), and the Seerr and Tautulli servers *you* configure. It has no analytics. The sync server receives your Plex token only to check with plex.tv which servers you can reach. It never stores or logs the token.
- Self-hosted Seerr and Tautulli are often plain `http://` on a home network, so cleartext connections are allowed for the addresses you enter. Plex is reached over `https` only, unless you turn off *Settings › Secure connections only* (then a plain `http` address, which carries your Plex token unencrypted, is used when no `https` one answers). Prefer `https` for Seerr and Tautulli when they're reachable from outside your home.
- Link from phone listens only on the TV's home-network address and only while the screen is open. It answers only requests that carry the one-time code.

## Other KruxSYS projects

- **[Plexdio](https://kruxsys.com/projects/plexdio/)**: a small, native Windows music player for Plex ([source](https://github.com/KruxSYS/plexdio)).
- **[Screvia](https://kruxsys.com/projects/screvia/)**: screenshots, screen recording and sharing for Windows ([source](https://github.com/KruxSYS/screvia)).
- **[Krunk](https://kruxsys.com/projects/krunk/)**: a lightweight, privacy-minded web browser for Windows and Android.

More at [kruxsys.com](https://kruxsys.com/).

---

<p align="center">
  <a href="https://kruxsys.com/"><img src="assets/brand/kruxsys.svg" width="24" height="24" alt="KruxSYS"></a><br>
  <sub>© 2026 KruxSYS · MIT license</sub>
</p>

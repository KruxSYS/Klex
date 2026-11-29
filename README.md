<!-- Brand: KruxSYS palette and the K mark; sources in assets/brand/ (export.sh regenerates the bitmaps). -->
<p align="center">
  <img src="assets/brand/klex-icon.svg" width="96" height="96" alt="Klex logo">
</p>

<h1 align="center">Klex</h1>

<p align="center">
  <a href="https://kruxsys.com/"><img src="assets/brand/kruxsys.svg" width="20" height="20" alt="" align="absmiddle"></a>
  &nbsp;by <a href="https://kruxsys.com/"><b>KruxSYS</b></a>
</p>

<p align="center"><b>An Android TV client for Plex, with watch parties.</b></p>

<p align="center">
  <img src="https://img.shields.io/badge/status-beta-ffb547?style=flat-square&labelColor=0c1016" alt="Status: beta">
  <a href="https://kruxsys.com/"><img src="https://img.shields.io/badge/by-KruxSYS-22d3ee?style=flat-square&labelColor=0c1016" alt="KruxSYS"></a>
  <img src="https://img.shields.io/badge/version-2.3.1-2a3442?style=flat-square&labelColor=0c1016" alt="Version 2.3.1">
  <img src="https://img.shields.io/badge/Android%20TV-9%2B-2a3442?style=flat-square&labelColor=0c1016" alt="Android TV 9 and later">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-2a3442?style=flat-square&labelColor=0c1016" alt="MIT license"></a>
</p>

<p align="center">
  <a href="#install">Install</a> ·
  <a href="#linking-seerr-and-tautulli">Linking Seerr and Tautulli</a> ·
  <a href="#self-hosting-the-sync-server">Sync server</a> ·
  <a href="#build-from-source">Build</a> ·
  <a href="https://kruxsys.com/">kruxsys.com</a>
</p>

Klex is a Plex client for Android TV that you drive with a remote; it also runs on phones and tablets. It browses your Plex libraries, plays through Media3/ExoPlayer, direct-playing when the device can, and has **watch parties**: one TV hosts a room and other TVs, or a web player, follow it in lock-step. You can link your own **Seerr** (Overseerr or Jellyseerr) to discover and request titles, and your own **Tautulli** to see what's playing on your server.

> **Status: beta.** Browsing, playback and rooms are used daily on an NVIDIA SHIELD. Seerr and Tautulli linking, including the phone/QR flow, have been tested on an Android 16 emulator against stand-in servers. They have not yet been tested against every Seerr or Tautulli version.

<p align="center"><img src="docs/screenshots/launcher-tile.png" width="720" alt="The Klex banner focused in an Android TV app row (mock-up)"></p>

| Discover | A Seerr title |
|---|---|
| ![Discover: the hero follows the focused card, here a pending request with its amber badge](docs/screenshots/discover-hero.png) | ![A Seerr title: ratings, credits, Trailer and the cast row](docs/screenshots/seerr-title.png) |
| **Link Seerr** | **Link from phone** |
| ![Link Seerr on the TV: sign-in method chips, address and API key](docs/screenshots/link-seerr.png) | ![Link from phone: QR code, address and one-time code (blurred here)](docs/screenshots/link-phone-qr.png) |
| **Activity (Tautulli)** | **Settings › Connected services** |
| ![Activity: what's playing, with stream totals, and recently watched](docs/screenshots/activity-linked.png) | ![Settings: Seerr and Tautulli linked, About](docs/screenshots/settings-connected.png) |
| **Sign-in** | **Discover before linking** |
| ![Sign-in with the Klex wordmark (QR and code blurred)](docs/screenshots/signin.png) | ![Discover asking to link Seerr, Link focused](docs/screenshots/discover-unlinked.png) |
| **Activity before linking** | **Watch together without a server** |
| ![Activity asking to link Tautulli](docs/screenshots/activity-unlinked.png) | ![Watch together asking for a sync server, Open Settings focused](docs/screenshots/sync-no-server.png) |

*Captured on an NVIDIA SHIELD (1080p), driven with the remote. The titles and people come from stand-in Seerr and Tautulli servers; the QR codes, codes and the TV's address are blurred.*

## Features

- **Browse:** a Home billboard and hub rows, libraries with sort and filter chips and an A–Z jump strip that marks the letter you're on (BACK, or the up-arrow on touch, returns to the top), search (including by actor), and a Details page with seasons, episodes, cast, extras and related rows. It's built for the D-pad: every screen has a defined focus path and BACK order.
- **Play:**
  - direct play when the device can decode the file, otherwise a Plex transcode that copies HEVC/AC3 where it can
  - quality tiers up to 4K, HDR on or off, audio passthrough
  - subtitle size, style and sync, audio sync, volume and vocal boost, night mode
  - chapters, preview thumbnails, Skip Intro/Credits, and Up Next
- **Downloads:** save a movie or episode (the original file, its text subtitles and poster) and watch it with no network. The Downloads screen shows the space used and free, statistics, and every download with its state, and deletes one, a show, a season, the watched ones or all of them. Details has a Download button (a show downloads an episode, a season or its unwatched episodes). With no network the app still opens, on Downloads.
- **Watch together:** host a room or join one; clients stay within a second of the host (seek and rate nudge), and the host pauses for a viewer who falls far behind. It works with the companion web player.
- **Plex Home:** "Who's watching?" at start, with PINs for protected users.
- **Discover (Seerr):** trending and popular rows, and a hero for the focused title (backdrop, year · runtime · ★ rating · certification, genres, overview, status). A title page shows Rotten Tomatoes and IMDb ratings, credits, cast, the trailer, Request/Cancel and **Play on Plex**.
- **Activity (Tautulli):** who is watching what, with stream totals. You can join someone at their position. It also shows recent plays and the most watched titles of the last 30 days.

## Install

Download `klex-latest.apk` from [klex.kruxsys.com/download](https://klex.kruxsys.com/download) (or the latest release) and install it:

```
adb connect <tv-ip>:5555
adb install -r klex-latest.apk
```

Then open **Klex** from the TV's app row. Sign in by scanning the QR code with your phone, or by entering the code at plex.tv/link.

*Upgrading:* every version since 2.0.0 is the same app (`com.kruxsys.klex`; 2.1.0 and 2.1.1 were briefly called "Krex"), so a new APK installs over it and keeps your sign-in and settings.

*Upgrading from "209 Plex Sync":* that was a different app id, so Klex installs alongside it. Uninstall the old one and sign in again.

## Downloads

- **What is saved:** the original file of the first part (no conversion), its srt/vtt subtitles, the poster, and Plex's metadata for it, so it plays offline with its tracks, chapters and Skip Intro. Before downloading, Klex checks whether this device can play the file and asks if it may not.
- **Where:** app-specific storage on the device (`Android/data/com.kruxsys.klex/files/downloads`, or the app's internal storage when that is missing or full). Settings › Downloads shows the folder. Clear cache leaves downloads alone; uninstalling Klex deletes them.
- **Limits:** Settings › Downloads sets a storage limit (5–100 GB or none; a download that would go over it is refused), Wi-Fi/Ethernet only (on by default) and 1–3 downloads at a time. Downloads run in the background with a notification, survive restarts, and resume after a dropped connection.
- **Offline:** if plex.tv can't be reached at start and there are downloads, Klex opens on Downloads (your sign-in, user and server are kept). Where you stop is saved on the device and sent to Plex (a resume point, or watched at 90 %) the next time the server answers. Online, a finished download plays instead of streaming, and Plex gets the usual progress reports. Watch-party rooms always stream.
- **Clearing:** on the Downloads screen use Delete watched, OK on a show (the show or one season), Clear all downloads, or OK on one download › Delete. Each asks first and says how much space it frees.
- **Not yet:** downloading at a lower quality (a converted copy) isn't supported; that is a possible follow-up. Only the first part of a multi-part item is downloaded, and image-based external subtitles aren't saved.

## Linking Seerr and Tautulli

Both are linked in **Settings › Connected services**. You can also use the **Link** button that Discover and Activity show when nothing is linked. Each service has a TV form, plus **Link from phone**.

**Seerr** (Overseerr or Jellyseerr). Enter its address, for example `https://seerr.example.com`; `/api/v1` is added for you. Then choose how to sign in:

| Method | What happens |
|---|---|
| Plex account | Signs in as whoever is watching, with your Plex sign-in. That Plex user must exist in Seerr. |
| Seerr account | A local Seerr email and password. Only the session cookie is kept; the password is not stored. |
| API key | From Seerr › Settings › General. Requests are made as the key's owner, usually the admin. |

Each method is checked against Seerr's `/auth/me` before anything is saved. Settings then shows "Linked as *name* @ *host*".

**Tautulli.** Enter its address and API key (Tautulli › Settings › Web Interface). Klex calls Tautulli's `/api/v2` directly. If you'd rather keep the key off the TV, use the **Proxy script** method with [`server/tautulli-status.php`](server/README.md) on your own web server.

**Link from phone.** Typing a long API key with a remote is slow, so choose **Link from phone**:

1. The TV starts a small web server on its home-network address, on a random port, and shows a QR code plus the address and a six-character one-time code.
2. Scan it and fill in the same form on your phone.
3. The TV checks the details exactly as it checks its own form.
4. The server only answers requests that carry the code. It stops after a successful link, after 10 minutes, or when you leave the screen.

Relink or Unlink a service from its row in Settings › Connected services. Unlink forgets the address, key and session.

## The Klex service (klex.kruxsys.com)

Watch parties go through the Klex sync server. Builds use `wss://klex.kruxsys.com` unless **Settings › Watch party › Sync server** says otherwise. The same Docker Compose stack also serves the website, the APK downloads and the **web player** at [klex.kruxsys.com/player](https://klex.kruxsys.com/player/). Server owners use the web player to build **live channels** from their library.

Rooms and channels are scoped by Plex server. Every connection proves its Plex access with its token, which the server checks with plex.tv and never stores. You only ever see rooms and channels on servers your account can reach.

In the web player you **sign in with Plex**, **choose a server** (skipped when you have one), then **host a room** (pick something from your library) or **join a room** (the rooms and live channels on that server). The player only appears once you're in a room; **Leave room** takes you back to the choice. Live channels are managed from the same screen: by default the server's owner and everyone it is shared with can make them (`CHANNEL_MANAGERS=owner` limits that to owners).

The service lives in [`service/`](service/README.md): the stack, routing, configuration, stored data, backups (only the `sync-data` volume), publishing a new APK (into the git-tracked `service/web/release/`, which the web image carries) and the wire contract. If the app can't connect, the Sync screen says why; see [Troubleshooting](service/README.md#troubleshooting). To run your own, use `docker compose up -d` in this folder behind a TLS proxy that passes WebSocket upgrades. Then point the app at it. For your own builds you can bake in a default with `KRUXSYS_SYNC_URL=wss://sync.example.com` in `~/.gradle/gradle.properties` (`none` for no default).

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
- **`PlexApi`** is a synchronous OkHttp + XML client. It uses per-server tokens and races each server's connection URLs, and fetches Plex's own `https` connections only.
- **`playback/`** contains `PlaybackController` (ExoPlayer, the transcode session, the decision check, track choice, timeline reporting), `MarkersController` (skip and Up Next) and the audio effects.
- **`downloads/`** contains `KlexDownloads` (Media3 `DownloadManager` over a never-evicting `SimpleCache`, the `klex://` URI resolver), `KlexDownloadService` (foreground, dataSync), `DownloadStore` (one JSON record per download), `DownloadController` (checks, extras, actions), `ProgressSync`, and the pure, tested logic (records, URLs, stats, grouping, limits, offline progress).
- **`sync/`** contains `SyncSocket` (one WebSocket, events in arrival order), `HostSyncController` (state broadcast and pacing) and `ClientSyncController` (drift correction against the server clock).
- **`link/`** contains:
  - `SecretStore`: API keys and cookies, AES-GCM with an Android Keystore key
  - `PhoneLinkServer`: the one-shot LAN form server
  - `LinkHttp` / `LinkPage`: pure helpers for URLs, request parsing and HTML
- **`seerr/`** has `SeerrApi`, with the three sign-in modes and LruCaches, and `SeerrFormat`, the pure meta, ratings and credits helpers. **`tautulli/`** has `TautulliClient`, for direct or proxy mode, and `TautulliParser`, which is pure.

[`CLAUDE.md`](CLAUDE.md) has the detailed notes: focus rules, Plex quirks and invariants.

## Testing

JVM unit tests (JUnit 4 with the real `org.json`) cover the pure logic:
- quality tiers, subtitle sizes, the server clock, drift policy and host pacing
- protocol parsing, subtitle shifting, next-episode resolution and paging windows
- the details parser (XML fixtures), decision codes and error texts
- the link helpers (URL clean-up, one-time codes, request and form parsing, escaping, log redaction)
- `TautulliParser` and `SeerrFormat` (sanitised JSON fixtures in `app/src/test/resources/`)
- the sync URL, and the server-scoped protocol (auth, tagged hellos, per-server room lists, error wording)
- downloads: record JSON, `klex://` URIs and the storage folder (never in the cache, no token anywhere), statistics, list grouping, bulk-delete selection, the storage limit, the offline progress queue, and the playback metadata parser (fixtures in `app/src/test/resources/downloads`)

The service has its own tests: `cd service/sync && npm ci && node --test test/*.test.js` (scoping, channels on several servers, live-channel schedule, limits, persistence) and `npm run smoke`, plus browser and WebSocket checks against the mocked stack (`service/test/player-flow.mjs`, `ws-probe.mjs`). See [`service/README.md`](service/README.md#tests).

There are no instrumented tests. UI, focus and playback are checked by hand on a TV with a remote.

## Privacy

- The Plex token stays in the app's private storage. Downloads never store it: a download's address names the server, and the token is added only to each request as it is made. Seerr and Tautulli keys and the Seerr session are encrypted with a key that never leaves the device's Android Keystore.
- Backup and device-to-device transfer are disabled for all of it.
- Keys, passwords and cookies are never logged; URLs that carry an `apikey` are logged redacted.
- Klex talks only to plex.tv, your Plex servers, the sync server (klex.kruxsys.com unless you set another), and the Seerr and Tautulli servers *you* configure. It has no analytics. The sync server receives your Plex token only to check with plex.tv which servers you can reach. It never stores or logs the token.
- Self-hosted Seerr and Tautulli are often plain `http://` on a home network, so cleartext connections are allowed for the addresses you enter. Plex is always reached over `https`. Prefer `https` for Seerr and Tautulli when they're reachable from outside your home.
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

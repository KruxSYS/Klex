# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

An **Android TV** Plex client ("209 Plex Sync", version 2.0.0; the installed `applicationId` is `com.kruxsys.klex`, while the Kotlin packages / `namespace` stay `com.example.plexsync`). It browses Plex libraries, plays media via ExoPlayer/Media3, and — the distinguishing feature — supports **watch-party sync**: one device hosts a room over a WebSocket and other devices (Android TV or the web player) join as clients that stay position-locked to the host.

## Build / run

Gradle 9.1 needs **JDK 17+**, and the shell's default Java here is JDK 8. Point `JAVA_HOME` at Android Studio's bundled JBR first:

```
export JAVA_HOME="/c/Program Files/Android/Android Studio/jbr"   # Git Bash
./gradlew assembleDebug          # debug APK -> app/build/outputs/apk/debug/
./gradlew installDebug           # build + install to the connected device/emulator
./gradlew assembleRelease        # signed release -> app/build/outputs/apk/release/app-release.apk
./gradlew lintDebug              # keep at 0 errors
```

Launch and watch on a TV device/emulator (launcher activity is `AuthActivity`; `adb` lives in `%LOCALAPPDATA%\Android\Sdk\platform-tools`):

```
adb shell am start -n com.kruxsys.klex/com.example.plexsync.AuthActivity
adb logcat -s PlexLibrary PlexPlayback PlexSyncWS PlexResources PlexTimeline
```

**Release signing** comes from `~/.gradle/gradle.properties` (`PLEXSYNC_STORE_FILE`, `PLEXSYNC_STORE_PASSWORD`, `PLEXSYNC_KEY_ALIAS`, `PLEXSYNC_KEY_PASSWORD`; keystore `~/keys/plexsync-release.jks`), never from the repo — without those properties the release build is left unsigned. Never print or commit those values. A release APK can't update a debug install (different key). The TV is reachable with `adb connect <tv-ip>:5555`.

**JVM unit tests only** (`app/src/test`, JUnit4 + the real `org.json`): `./gradlew testDebugUnitTest`. They cover pure logic: quality tiers, subtitle sizes, `ServerClock`, `DriftPolicy`, `HostPacing`, `SyncProtocol` parsing, `SubtitleShift.shiftText`, `NextEpisodeResolver.nextEpisodeKey`, `PageWindow`, `LetterSearch` and `StableSessionIds`. Keep new logic in such pure functions so it can be tested. There are no instrumented/UI tests, so don't report UI, focus or playback behaviour as verified by tests. Verify those by installing and driving the app with a D-pad/remote.

Toolchain: Gradle 9.1, AGP 9.0.0 (built-in Kotlin, no separate Kotlin plugin), Java 11 source/target, `minSdk 28` / `targetSdk 36`. `gradle/libs.versions.toml` covers only core-ktx/appcompat/lifecycle; everything else (Media3 1.9.2, OkHttp 5, Paging 3, Coil, ZXing, activity-ktx, fragment-ktx) is declared with hardcoded coordinates in `app/build.gradle.kts` — follow that style.

## Companion projects (keep wire-compatible)

The sync server and the web player live in `<home>\AndroidStudioProjects\PlexSyncElements`:

- `plex_sync_websocket/` — Node server. The wire contract is `src/ws/protocol.js` plus the README's "Wire contract". `npm test` (on Node 24 run `node --test test/*.test.js`; the script's directory form fails) and `npm run smoke`.
- `webui/` — browser player (`js/ws.js`, `js/sync.js`, `js/autoplay.js`, `js/plex-api.js`, `js/transcode.js`, `js/player.js`). It is also the reference for Plex behaviour (transcode params, stream selection, markers, next episode).

Any change to what the app sends or expects must be checked against both. Don't change them from here unless asked.

## Architecture

### UI stack: XML views + fragments, no Compose

Two activities; everything after sign-in is fragments inside `PlexLibraryActivity`. Keep new UI in XML + RecyclerView.

- **`AuthActivity`** — Plex PIN/QR sign-in: a strong PIN (`POST plex.tv/api/v2/pins?strong=true`, long code) for the `app.plex.tv/auth#?...` URL rendered as a ZXing QR (browser on touch), plus a non-strong PIN whose 4-character code is the one shown for `plex.tv/link` (that page rejects strong codes); polls `plex.tv/api/v2/pins/{id}` for both for up to 5 minutes (a failed check just retries; the poll stops with the activity). The token lands in `SharedPreferences("plex")` under `plexToken`; on relaunch it's revalidated against `plex.tv/api/v2/user`, and removed only on a 401/403. When plex.tv can't be reached the saved token is kept.
- **`PlexLibraryActivity`** — the shell. Implements `BrowseHost` (what fragments need: `api`, `prefs`, current server/sections, `openDetails`, `openLibrary`, `play`, `showOptions`, sync actions), `SyncSocket.Listener` and `ClientSyncController.Ui`. Owns the nav menu, the content container, the player overlay, the right-hand side panel and the room panel, and wires the playback and sync controllers.
- **Screens (`ui/`)** — `home/HomeFragment` (a billboard/hero above 16:9 hub rows), `library/LibraryFragment` (one `ConcatAdapter` list: header with sort/filter chips + the section's Continue Watching / Recently Added rows + the paged poster grid, with the A–Z strip beside it), `search/SearchFragment`, `details/DetailsFragment` (movie Resume / Play from start; show: season chips + episodes — one column of rows on TV (`layout-television/card_episode.xml`: still, "N. Title", runtime, synopsis), a grid on touch — with the header shrinking to the title while the seasons/episodes have focus), `sync/SyncFragment`, `settings/SettingsFragment`. Shared cards/lists are in `ui/common/`. Top-level screens replace each other in the content container; only Details goes on the back stack.
- Continue Watching cards and episode-grid picks go through `ui/common/playPartlyWatched`, which follows Settings › Partly watched (default: cards resume, a partly watched episode asks); every other card opens Details. The Settings screen is sectioned with `PanelOption(header = true)` rows (not focusable), and tells the activity about changes through `BrowseHost.settingsChanged()`. Fragments that refresh after playback or sync changes implement `PlaybackAwareScreen` / `SyncAwareScreen`.

**Two client identifiers** live in the `plex` prefs: `AuthActivity` signs in with a UUID under `clientId`; everything else (`PlexApi`, playback headers, transcode URLs, timeline) uses `PlexClientId.get()` under `clientIdentifier`. Use `PlexClientId` in new code.

`AppPrefs` (same `plex` prefs) holds the viewer settings: `autoPlayNext`, `autoSkipIntro`, `autoSkipCredits`, `subtitlesOn` (default off), `subtitleLanguage`, `audioLanguage`, `qualityId`, `audioPassthrough` (default off), `skipBackSec` (10), `skipForwardSec` (30), `cardSize` (`ui/common/CardSizes`, a scale on the card dimens; each library may override it with `libraryCardSize(key)` from its Size chip, and grids take their column count from it), `controlsHideSec` (5), `allowScreensaver` (off: the screen stays on in the app), `allowDirectPlay` (on), `resumeMode` (`ResumeMode`), `subtitleSize` (`playback/SubtitleSizes`: Plex burn size + player text scale), `roomName` (hello `name`, else the model), `showRoomChat`, `showStreamInfo`, `nightDimPercent` (0–90), `pictureFit` (`playback/PictureFit`), `subtitleStyle` / `subtitleColor` (`playback/SubtitleStyles`), per-show `showTracks(showKey)` (audio/subtitle picked while watching a show, tried before the global languages), per-title `subtitleDelayMs(ratingKey)`; `resetViewerSettings()` keeps sign-in and server, `volumeBoostDb`, `vocalBoost`, `stereoDownmix`, per-title `audioDelayMs(ratingKey)`, `lastServerId`.

**Plex Home users.** `PlexHome` lists the household (`plex.tv/api/home/users`) and switches (`/api/home/users/{id}/switch?pin=`); `HomeUserSwitch` holds the PIN prompt and the switch. `plexToken` (`AppPrefs.activeToken`) is whoever is watching; the owner's token is kept in `accountToken` after the first switch so switching back always works; `homeUserId` / `homeUserTitle` name the current user. `AuthActivity` shows "Who's watching?" at every start when there's more than one user (a protected user needs the PIN each time); the menu's user row (above the server) and Settings › Plex user open the same picker, and a switch restarts `PlexLibraryActivity`.

**Activity (Tautulli).** `ui/activity/ActivityFragment` (menu item Activity) shows what's playing on the server and recent plays, from `server/tautulli-status.php` — a PHP proxy on our web server so the APK never holds the Tautulli API key. Its URL is hardcoded in `tautulli/TautulliStatus.URL`; the app sends the viewer's Plex token and the script only answers users of the server (`REQUIRE_PLEX_USER`). The script's `server.machine_identifier` picks the matching `PlexServer`; OK on a stream plays that `rating_key` at their position (`view_offset_ms` + time since the reply). The repo copy of the script keeps placeholders — never commit the real Tautulli URL or API key.

### Look and feel (Netflix-style)

- **Theme tokens live in `res/values/colors.xml`, `themes.xml`, `styles.xml`, `dimens.xml`** (TV sizes in `values-television/dimens.xml`): `bg` #141414, `accent` #E50914 (focus, primary buttons, progress, A–Z focus, selected rail item), white/grey text, bold type scale (`TextAppearance.Plex.Hero` / `Display` / `RowTitle` / `Title` / `Meta` / `Body`). Use these, not hex values, in new layouts.
- **Buttons:** `Widget.Plex.Button.Primary` is filled white and turns red on focus (`btn_primary`, text `btn_primary_text`); `Widget.Plex.Button` is translucent grey, red on focus. Chips are outlined pills, white on focus, red outline when activated. Dialogs use `ThemeOverlay.PlexSync.Dialog`.
- **Screens start at `content_padding_start`** (TV: clear of the collapsed rail, which sits over the screens so backdrops bleed under it), not `screen_padding_h` (still the right/edge gutter and the player's padding).
- **Home hero** (`fragment_home.xml`): shows the first Continue Watching (else hub) item, then follows card focus after `HERO_DEBOUNCE_MS` (300 ms) via `HubRowAdapter.onItemFocused`; one fixed-size backdrop per settled focus. Play/Resume uses `playPartlyWatched`, More Info `openDetails`. The Activity screen has its own `fragment_rows.xml`.
- **Cards:** Home and library hub rows are 16:9 (`wide = true`, backdrop art); focused cards grow `CARD_FOCUS_SCALE` (1.1×) with the white `card_focus` ring; the red resume bar sits flush along the bottom (`card_progress`).
- **Who's watching?** is `ui/common/ProfileAdapter` (square avatars: initial on a per-user colour, lock for PIN users).

### Plex access layer

`PlexApi` is a synchronous OkHttp + XML-DOM client over the shared `PlexHttp.client`; **callers are responsible for `withContext(Dispatchers.IO)`**. Rules the code depends on:

1. **Per-server tokens.** `plex.tv/api/resources` returns an `accessToken` per `Device`; shared servers require it, so `PlexServer.accessToken` is passed as `tokenOverride` rather than the account token.
2. **Candidate URL racing.** `fetchServers` probes all servers in parallel (`SERVER_EXEC`), each racing `/identity` across its connections (`selectBestCandidateParallel`, 5s). `fetchSectionsWithFallback` races `/library/sections` (10s, current `baseUrl` first) and returns the server with the winning `baseUrl`. The 6-thread `PROBE_EXEC` backs the probes — keep it small, and never run outer tasks on it.

Browse endpoints: `/hubs` (Home), `/hubs/sections/{key}` (library rows), `/hubs/continueWatching/items`, `/library/search`, section items with a `LibraryQuery` (sort, unwatched, in progress, genre), `fetchPlaybackMeta` (`includeMarkers=1`, streams parsed into `PlexStream`), `setPartStreams` (PUT `/library/parts/{id}`).

Grid paging: `PlexRepository` → `PlexSectionPagingSource` → `MediaPagingAdapter` (Paging 3, `enablePlaceholders = true` so the A–Z strip can scroll to an absolute index, `jumpThreshold` so a jump reloads around the target). Paging keys are absolute container offsets: a page with key K covers `[K, K+items)`, a PREPEND with key K covers the items just before K. Placeholder cells must bind empty and resolve their item at click time (`peek`). `findStartForLetter` binary-searches `titleSort` windows (title sort only). Images go through `PlexThumbs` (`/photo/:/transcode`) and are loaded with `ImageView.loadPlexImage` (`AppCache.kt`), cached by server id + path + size (not the URL, which carries the token and the winning address). `PlexSyncApp` builds the app-wide Coil loader: memory cache, a disk cache in `cacheDir/image_cache` sized by `AppPrefs.imageCacheMb` (read at start), `respectCacheHeaders(false)` (artwork paths change when artwork does). Settings › Clear cache empties it and the rest of `cacheDir`. Card grids use `tuneForCardGrid()` (40-per-type view pool, fixed size) and the release APK ships `src/main/baseline-prof.txt` via `androidx.profileinstaller` — measured on a SHIELD, these cut library scroll jank from 26% to 7% of frames.

### Playback (`playback/`)

- **`PlaybackController`** owns the ExoPlayer (buffering via `playback/PlaybackBufferControl`, which picks Settings › Playback buffer each time a stream is prepared: Standard 5–20s / ~20MB, Large up to 60s ahead + 15s back, byte-capped at a third of the heap; both `setPrioritizeTimeOverSizeThresholds(true)` so the byte cap only applies past the 5s minimum (high-bitrate direct play), `X-Plex-*` headers on the data source, seek −10s/+30s, and an audio sink that refuses compressed audio unless `audioPassthrough` is on — passthrough audio can't be volume-controlled on the device; the SHIELD has no Dolby/DTS decoders, so those are converted by Plex), the `/:/timeline` reporting, the transcode session lifecycle and the audio/subtitle choice.
- **Direct play.** With Original/Auto quality, `playback/DirectPlay.blocker` checks the container (ExoPlayer-readable), the video codec against the device's decoders at the file's size (and Dolby Vision 5), the chosen audio (decoder, or AC3/E-AC3/DTS/TrueHD passthrough only when `AppPrefs.audioPassthrough` is on) and subtitle; if nothing blocks, `chooseBestUri` returns the part file URL. ExoPlayer then gets explicit audio/text overrides (`applyDirectPlayTracks`: Nth Plex stream by `streamIndex` = Nth player track, language as tiebreak), track changes switch in place, and a player error or unsupported track falls back once to the transcoder (`recoverFromError`). Otherwise it's an HLS universal transcode, sent with `X-Plex-Client-Profile-Extra` so Plex can copy HEVC/AC3/E-AC3 instead of re-encoding, and — when the device decodes 4K H.264 and HEVC — `add-limitation(...&replace=true)` overrides of width/height/bitrate: Plex's Android profile otherwise caps every transcode at 1080p/~20 Mbps (ignoring `videoResolution`/`maxVideoBitrate`), re-encoding 4K HDR that could be copied. `streamDescription()` (shown on the Quality row) says which happened, from the decision reply (the XML has no `videoDecision`/`audioDecision` on `<Media>`; each `<Stream>` carries `decision`).
- **Starting a stream** (`PlaybackController.load`, used by local play, next episode, synced load and track changes) stops the player, then on IO: saves the part's stream selection (`setPartStreams`, subtitle `0` = off), requests `/video/:/transcode/universal/decision` with the same params, and only then sets the media item. Both steps are required by Plex:
  - without a decision for the session, `start.m3u8` answers **HTTP 400** (black screen);
  - the transcoder burns whichever subtitle is stored as selected on the part **even with `subtitles=none`**.
- **Tracks.** A new item starts from the remembered `audioLanguage` / `subtitlesOn` + `subtitleLanguage`, never Plex's automatic pick. A subtitle is a `SubtitleChoice`: `Off`, `Sidecar` (text file with a `key`, srt/vtt, attached as a `SubtitleConfiguration`, no new transcode; while transcoding its part selection is saved as `0`, or Plex's Android profile burns it in as well) or `Burn` (everything else, `subtitles=burn`). Changing audio or anything involving `Burn` stops the old transcode and starts a new session at the current position. The TEXT track type is disabled unless the choice is `Sidecar`.
- **Audio effects** (player panel "Audio effects", all on the device, nothing sent to Plex). *Audio sync* (per title, ±500 ms) shifts the position handed to a `MediaCodecVideoRenderer` subclass (`render(positionUs + videoOffsetUs)`), so the player clock, seeks, markers, timeline and room sync are untouched. *Volume boost*, *vocal boost* (stereo: speech-band peak on mid + softer sides; 5.1/7.1: centre gain) and *stereo downmix* are `playback/AudioEffectsProcessor` in the `DefaultAudioSink` — decoded PCM only, fixed filters/gains and a soft limiter, never a compressor (it pumps). Gain/vocal apply live; the downmix changes the channel count, so the audio track is switched off/on to reconfigure. Stereo on disables passthrough (`passthroughOn()`), and with passthrough enabled a stereo change restarts the stream so Plex converts. Plex's Android profile always sends AAC 2.0 when it converts audio.
- **HDR.** The player panel shows an HDR row only for HDR titles (`PlexPlaybackMeta.hdrFormat`: Dolby Vision / HDR10 `smpte2084` / HLG `arib-std-b67`, from the video stream's `colorTrc` / `DOVIProfile`). `AppPrefs.hdrEnabled` off blocks direct play of HDR titles (Android 11 decoders can't tone-map on request) and adds `add-limitation(...video.bitDepth upperBound 8...)` so Plex converts to SDR; a change restarts the stream (`changeHdr`). The transcode decision log and the stream info line show the output transfer (HDR10/HLG/SDR) to confirm it.
- **Picture.** Night mode (`playback/NightMode`) is a black layer inside `exo_content_frame`, above the video surface but under subtitles and controls (window brightness does nothing over HDMI). `PictureFit` sets the resize mode. `SubtitleStyles` styles player-drawn subtitles and `updateSubtitlePosition` lifts them above `controller_panel` while the controls are up.
- **Subtitle size is the same on screen for every video.**
  - Media3's `SubtitleView` sits inside `exo_content_frame`, which takes the video's shape. So player-drawn subtitles use a fixed px size from the *player's* height (`SubtitleSizes.textSizePx`), never a fraction of the picture, and embedded font sizes are off (`setApplyEmbeddedFontSizes(false)`). They are re-applied when the player resizes.
  - The lift above the controls is measured against the SubtitleView, and the black bar below the picture counts towards clearing them.
  - Burned subtitles are sized by Plex against the frame height, so the transcode's `subtitleSize` is scaled up for frames wider than 16:9 (`SubtitleSizes.burnPercent(index, w, h)`, cap 200).
- **Player extras.** Chapters (`includeChapters=1`, `PlexPlaybackMeta.chapters`) are a Playback settings list and, when not in a room, the time bar's extra markers (in a room those show people). Episodes / Other seasons lists switch items through `switchToItem`. `playback/SeekThumbnails` downloads the part's BIF (`/library/parts/{id}/indexes/sd`, when Plex's preview thumbnails exist; last 5 kept in `cacheDir/seek_thumbs`) and shows `seekThumb` over the time bar while scrubbing or skipping. Subtitle sync (`playback/SubtitleShift`) only moves sidecar srt/vtt: a shifted copy in `cacheDir/subtitles` is loaded as `file://` (hence `DefaultDataSource` around the HTTP factory).
- **Transcoded audio level.** `transcodeProfileExtra` lifts the Android profile's AAC 2-channel limit (`add-limitation(scope=audioCodec&scopeName=aac…audio.channels…6&replace=true)`): Plex's own 5.1 → stereo fold-down played far quieter than direct play. The decision log shows the output audio (`aac 6ch`).
- **Quality.** `playback/Qualities` mirrors webui `QUALITY_TIERS` / `QUALITY_PRESETS` (same ids, saved as `AppPrefs.qualityId`, default `auto`), plus an Android-only `t_2160` 4K tier. Original/Auto send no limit (and direct play when possible); the others send `videoResolution` + `maxVideoBitrate` (kbps), always with `autoAdjustQuality=0`. Nothing above the source is offered, judged by `Qualities.sourceTier(width, height)` — a 3840x1600 scope film is 4K. Changing quality restarts the stream in a new session (`PlaybackController.changeQuality`).
- Invariants:
  - The `session` must be **stable per `ratingKey`** while playing, or Plex restarts the transcode and the player rebuffers. It is only dropped when the item is left or the tracks need a new transcode (`stopTranscode`, which also stops the server-side transcoder).
  - Timeline pings are rate-limited to one per 1.2s (in both `PlaybackController` and `PlexPlayback`). A change inside the window is sent once when the window ends, never dropped; the final `stopped` report bypasses the throttle and is sent on a background scope (`sendTimelineInBackground`), with `identifier=com.plexapp.plugins.library`. `HttpURLConnection`s are drained and `disconnect()`ed.
  - While paused, a transcode keepalive ping goes out every 20s.
  - Switching item in place (`switchToItem`: next episode, Up Next, Episodes list) first reports the old item `stopped` (`stopTimeline(sendStop = true)`), as closing the player does.
- A playback error shows a message and brings the controls back focused on Stop — the player must never be left without focus.
- **`MarkersController`** — Skip Intro / Skip Credits prompts, auto-skip and the Up Next card from Plex markers (mirrors webui `autoplay.js`); only the host or a solo viewer auto-skips or advances. Auto-skip counts down 5 s while playing (shortened to fit a short marker) so BACK can cancel it (`cancelAutoSkip`, first in `handlePlayerBack`); rolling into the next episode shows the countdown on the Up Next card. **`NextEpisodeResolver`** prefetches the next episode (never rolls into season 0, skips empty seasons — mirrors webui `findNextEpisode`). **`PlayerOverlays`** shows the message toast. `NowPlaying` holds the playing item.

### Sync rooms (`sync/`)

- **`SyncProtocol`** — every message shape (URL `wss://sync.example.com`). The host media payload mirrors webui `buildHostMediaPayload`: numeric `id`/`ratingKey`/`key`, `type`, `title`, `grandparentTitle`, `parentTitle`, `parentIndex`, `index`, `year`, `guid`, `durationMs` (+ legacy `plex.ratingKey`). Web viewers only take `id` directly when it is numeric; otherwise they title-search.
- **`SyncSocket`** — one OkHttp WebSocket. Events are handled on main **in arrival order**, and events from a closed/replaced socket are dropped. Sends queue until open. Consumes `pong` into `ServerClock`.
- **`SyncSession`** — mode, room key, roster and the last room chat lines (shown in `ui/RoomPanel`).
- **`HostSyncController`** — 1s `state` broadcast (deduped per item/play-state/second), viewers' controls, and **pacing**: the host pauses itself when the worst client is >8s behind *and* buffering/under-buffered, resuming under 3s or when no viewers are left (`HostPacing.decide`). Stopping sends `control stop` **and** `state` with `media:null`.
- **`ClientSyncController`** — follows the host:
  - a different `ratingKey` **loads the new item** (single-flight per key, at the freshest host position);
  - otherwise play/pause is applied by comparing `playWhenReady`, and drift is corrected against `ServerClock.projectHostPos(posMs)` (`posMs + now − hostClock`): seek at ≥1.2s (1.5s cooldown), rate nudge from 0.3s up to ±8%, no correction while not READY or just after a load/seek. Tuning matches `webui/js/config.js`;
  - clients never auto-advance, and never fall back to another server when the host's `source.serverId` isn't accessible. A client's own track change stays local, guarded by `applyingRemoteFor` + `prepareForSyncedItem`.
- **Live channels.** The server's AutoHost channels come in `hosts` with `isAutoHost` and `channel {group, order}` (the deployed server is ahead of the local repo here — check the live payload). The Sync screen lists people's rooms first, then channels under their group headings in server order; a joined channel is shown by name (`SyncSession.channelName`).
- **Room on the timeline** (`AppPrefs.showRoomTimeline`, on by default): with the controls up, `updateRoomTimeline` puts every other device in `session.peers` on the time bar via `PlayerView.setExtraAdGroupMarkers` (played = host, white; clients teal; re-sent only when positions change) and fills `player_room_peers` above it, one device per line, with name, time and drift from you. A host's first line is always its own status (green ● Live · Hosting KEY · You time, or red ○ Reconnecting…), even with nobody watching.
- **Echo suppression** — `applyingRemoteFor(ms)` wraps every player change made because of a network message; local play/pause is sent from `onPlayWhenReadyChanged` (reason `USER_REQUEST`), never from `isPlaying`, which flips on buffering.

Protocol (keyed on `"t"`):

| Direction | `t` | Purpose |
|---|---|---|
| send | `hello` | `role: host` (new room) or `client` + `key`, `name` |
| send | `listHosts` / `ping {ts}` | room list / clock sample (answered with `pong {ts, serverTime}`) |
| send | `state` | host: `{source, media, playing, posMs, rate, durMs}` every 1s |
| send | `clientState` | client: `{posMs, bufferedMs, playing, playbackState: playing\|paused\|buffering\|ended}` |
| send | `control` | `play/pause/seek/stop` (+ `posMs`, `baseV` = last `stateV`) |
| send | `notify` | chat; `ttlMs` must be a **number** |
| recv | `welcome` | first one on connect has `role:null` (peer id only); then `role`, `key`, `id` |
| recv | `sync` | `{serverTime, hostClock, stateV, state}` every server tick; `media:null` = nothing playing |
| recv | `hosts`, `peer`, `clients`, `control`, `notify`, `error` | rooms, join/leave, roster, relayed controls, chat, errors |

Connection rules:

- Room-ending errors (`ROOM_CLOSED`, `HOST_DISCONNECTED`, `ROOM_GONE`, `NO_ROOM`, `ROOM_FULL`, `NOT_JOINED`) and close codes 4001–4003 end the session.
- Any other loss auto-reconnects with 1s→30s backoff while playback continues. A client re-sends `hello` with its key; a **host gets a new room** (the server closes a host's room with its socket).
- Nothing is queued between the loss and the rejoin hello.
- A client leaves with BACK twice from the player (a single stop would be undone by the next sync).

### TV remote / focus conventions

This is a D-pad-only app and focus handling is explicit and fragile.

- **Nothing over content but the rail.** On TV the nav menu (`ui/NavRail`) is always on screen as a collapsed icon strip (`rail_collapsed`); opening it (LEFT at a screen's left edge, or BACK) widens the outer frame to `rail_expanded` over a gradient scrim (`rail_scrim`) — the inner column keeps the expanded width and is clipped — and it collapses as soon as focus leaves it. While collapsed its rows are blocked from focus (`NavRail.acceptsFocus`, also honoured by `applyFocusBlocking`), so those two keys stay the only ways in. On touch it is still a drawer that slides in. Its header switches user and server; items are Search, Home, Discover, one per library, Sync (room badge), Activity, Settings. Player chrome auto-hides. Z-order is by **elevation**, not `bringToFront`: player 16dp above the menu (8dp), side/room panels 24dp, message toast 40dp.
- **Key routing.** `dispatchKeyEvent` in `PlexLibraryActivity` routes keys by mode: side panel (LEFT/RIGHT blocked unless typing) → browsing (menu keys) → player. In the player, media keys act on the first press; with the controls hidden, LEFT / RIGHT skip back / forward by `AppPrefs.skipBackSec` / `skipForwardSec` (repeating every 300 ms while held) and show only the progress bar (`playback/SkipBarOverlay`), while the other D-pad keys reveal the controls (focus on Play/Pause). ⏪ / ⏩ and the media rewind/fast-forward keys use the same amounts through `PlaybackController.viewPlayer`, a `ForwardingPlayer` the `PlayerView` is given; OK with hidden controls acts on a Skip / Up Next prompt; with the controls up, Up from the timeline focuses the prompt (Down returns), and `ensureControllerKeepsFocus` must leave a focused prompt alone.
- **BACK** is handled only in the `OnBackPressedCallback` (predictive back; `KEYCODE_BACK` handlers fail lint), in order: close chat input → side panel (a list opened by picking a row in another list — e.g. Playback settings → Audio effects → Audio sync — steps back up to it, on the picked row; `panelStack` in `PlexLibraryActivity`) → room panel → player (hide controls, else stop; client: twice to leave) → the screen's own `BackAwareScreen.onBackPressed` (Details: episodes → season chips → Play) → pop Details → open the menu → go Home → press twice on Home to exit.
- **Transport bar.** `res/layout-television/player_controller.xml` (TV) and `res/layout/player_controller.xml` (touch, same ids in a thumb-reachable shape): Media3's `exo_rew`, `exo_play_pause`, `exo_ffwd`, `exo_progress`, `exo_position`, `exo_duration`, plus custom `player_next`, `player_tracks`, `player_room`, `player_stop`, `player_title`, `player_subtitle`, `player_time_left`, `player_clock`, wired in `wireControllerButtons()` and chained with explicit `nextFocusLeft/Right` — adding or removing one means fixing that chain. **Never give a custom view an `exo_*` id**: Media3's `PlayerControlView` looks those ids up and casts them (an `exo_subtitle` TextView crashed the app at launch).
- **Side panel.** `BrowseHost.showOptions(title, options, onPick)` is the single-choice list for everything (audio & subtitles, sort/filter, server picker, resume choice). A list opened by a pick steps back to its parent only if it opens during the pick; one that loads first must take the parent with `takePanelParent()` and open with `showOptionsLater` (Episodes, Seasons).
- **Clicks.** Every clickable item needs `clickOnDpadCenter()` (`TvViews.kt`); a plain `OnClickListener` isn't enough on TV. Cards use `clickOrHoldOnDpadCenter` instead: a short OK clicks on release (only if the press started on the card), holding OK opens the card's options (`BrowseHost.showItemActions`: mark watched / unwatched), and the activity (`HoldKeySink`) swallows the rest of that press so it can't pick from the list it opened.
- **Menu rows.** `NavRail.moveVertically` owns UP/DOWN between the user row, the server row and the items — a new row above them must be added there, or focus can't reach it.

## Environment-specific facts

- The sync server URL is hardcoded (`SyncProtocol.URL`), not runtime-configurable.
- Git repository; `app/release/app-release.apk` is a checked-in build output.
- "✅" comments mark deliberate fixes and decisions — read them before "simplifying" the line beneath.

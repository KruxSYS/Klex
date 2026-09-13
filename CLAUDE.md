# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

An **Android TV** Plex client ("209 Plex Sync" is the Gradle project name; the module namespace/applicationId is still `com.example.plexsync`). It browses Plex libraries, plays media via ExoPlayer/Media3, and — the distinguishing feature — supports **watch-party sync**: one device hosts a room over a WebSocket and other devices (Android TV or the web player) join as clients that stay position-locked to the host.

## Build / run

Gradle 9.1 needs **JDK 17+**, and the shell's default Java here is JDK 8. Point `JAVA_HOME` at Android Studio's bundled JBR first:

```
export JAVA_HOME="/c/Program Files/Android/Android Studio/jbr"   # Git Bash
./gradlew assembleDebug          # debug APK -> app/build/outputs/apk/debug/
./gradlew installDebug           # build + install to the connected device/emulator
./gradlew assembleRelease        # release build (isMinifyEnabled = false, no signing config)
./gradlew lint
```

Launch and watch on a TV device/emulator (launcher activity is `AuthActivity`; `adb` lives in `%LOCALAPPDATA%\Android\Sdk\platform-tools`):

```
adb shell am start -n com.example.plexsync/.AuthActivity
adb logcat -s PlexLibrary PlexSyncWS PlexResources PlexTimeline
```

**There are no Android tests.** Don't report a change as verified by tests — verify by installing and driving the app with a D-pad/remote.

Toolchain: Gradle 9.1, AGP 9.0.0 (built-in Kotlin, no separate Kotlin plugin), Java 11 source/target, `minSdk 28` / `targetSdk 36`. `gradle/libs.versions.toml` covers only core-ktx/appcompat/lifecycle; everything else (Media3 1.9.2, OkHttp 5, Paging 3, Coil, ZXing, activity-ktx) is declared with hardcoded coordinates in `app/build.gradle.kts` — follow that style.

## Companion projects (keep wire-compatible)

The sync server and the web player live in `<home>\AndroidStudioProjects\PlexSyncElements`:

- `plex_sync_websocket/` — Node server. The wire contract is `src/ws/protocol.js` plus the README's "Wire contract". `npm test` (on Node 24 run `node --test test/*.test.js`; the script's directory form fails) and `npm run smoke`.
- `webui/` — browser player (`js/ws.js`, `js/sync.js`, `js/autoplay.js`, `js/plex-api.js`, `js/transcode.js`).

Any change to what the app sends or expects must be checked against both. Don't change them from here unless asked.

## Architecture

### UI stack: XML views, no Compose

Every screen is an `AppCompatActivity` inflating an XML layout with RecyclerViews. Keep new UI in XML + RecyclerView.

### Screen graph

`AuthActivity` (LAUNCHER + LEANBACK_LAUNCHER) → `PlexLibraryActivity` → `ShowPickerActivity` (for TV shows).

- **`AuthActivity`** — Plex PIN/QR sign-in: `POST plex.tv/api/v2/pins?strong=true`, renders the `app.plex.tv/auth#?...` URL as a ZXing QR, polls `plex.tv/api/v2/pins/{id}` for up to 2 minutes. The token lands in `SharedPreferences("plex")` under `plexToken`; on relaunch it's revalidated against `plex.tv/api/v2/user`.
- **`PlexLibraryActivity`** — views, focus, remote-key routing and overlays: sidebar (servers, libraries, sync buttons), poster grid + A–Z bar, player overlay, host list, chat keyboard. It wires the controllers below and implements `SyncSocket.Listener` / `ClientSyncController.Ui`.
- **`ShowPickerActivity`** — seasons/episodes picker for `item.type == "show"`; talks only through the `EXTRA_*`/`RESULT_*` constants in its companion object.

**Two client identifiers** live in the `plex` prefs: `AuthActivity` signs in with a UUID under `clientId`; everything else (`PlexApi`, playback headers, transcode URLs, timeline) uses `PlexClientId.get()` under `clientIdentifier`. Use `PlexClientId` in new code.

### Plex access layer

`PlexApi` is a synchronous OkHttp + XML-DOM client over the shared `PlexHttp.client`; **callers are responsible for `withContext(Dispatchers.IO)`**. Rules the code depends on:

1. **Per-server tokens.** `plex.tv/api/resources` returns an `accessToken` per `Device`; shared servers require it, so `PlexServer.accessToken` is passed as `tokenOverride` rather than the account token.
2. **Candidate URL racing.** `fetchServers` probes all servers in parallel (`SERVER_EXEC`), each racing `/identity` across its connections (`selectBestCandidateParallel`, 5s). `fetchSectionsWithFallback` races `/library/sections` (10s, current `baseUrl` first) and returns the server with the winning `baseUrl`. The 6-thread `PROBE_EXEC` backs the probes — keep it small, and never run outer tasks on it.

Grid paging: `PlexRepository` → `PlexSectionPagingSource` → `MediaPagingAdapter` (Paging 3, `enablePlaceholders = true` so the A–Z bar can scroll to an absolute index, `jumpThreshold` so a jump reloads around the target). Paging keys are absolute container offsets: a page with key K covers `[K, K+items)`, a PREPEND with key K covers the items just before K. Placeholder cells must bind empty and resolve their item at click time (`peek`). `findStartForLetter` binary-searches `titleSort` windows. Posters go through `PlexThumbs.buildPosterUrl` (`/photo/:/transcode`).

### Playback (`playback/`)

- **`PlaybackController`** owns the ExoPlayer (tuned for TV: 5s/20s buffer, ~20MB `setTargetBufferBytes`, `setPrioritizeTimeOverSizeThresholds(false)`, `X-Plex-*` headers on the data source), the `/:/timeline` reporting and the transcode session lifecycle.
- `PlexPlayback.chooseBestUri` **always returns an HLS universal-transcode URL** (direct play is deliberately disabled).
- Invariants:
  - The `session` must be **stable per `ratingKey`** while playing, or Plex restarts the transcode and the player rebuffers. The session is only dropped when the item is left (`stopTranscode`), which also stops the server-side transcoder.
  - Timeline pings are rate-limited to one per 1.2s (in both `PlaybackController` and `PlexPlayback`); the final `stopped` report bypasses the throttle and is sent on a background scope (`sendTimelineInBackground`), with `identifier=com.plexapp.plugins.library`. `HttpURLConnection`s are drained and `disconnect()`ed.
  - While paused, a transcode keepalive ping goes out every 20s.
- Local playback asks the resume question **before** loading, then loads once with `setMediaItem(item, startPos)`.
- `NextEpisodeResolver` prefetches the next episode (never rolls into season 0, skips empty seasons — mirrors webui `findNextEpisode`). `NowPlaying` holds the playing item.

### Sync rooms (`sync/`)

- **`SyncProtocol`** — every message shape (URL `wss://sync.example.com`). The host media payload mirrors webui `buildHostMediaPayload`: numeric `id`/`ratingKey`/`key`, `type`, `title`, `grandparentTitle`, `parentTitle`, `parentIndex`, `index`, `year`, `guid`, `durationMs` (+ legacy `plex.ratingKey`). Web viewers only take `id` directly when it is numeric; otherwise they title-search.
- **`SyncSocket`** — one OkHttp WebSocket. Events are handled on main **in arrival order**, and events from a closed/replaced socket are dropped. Sends queue until open. Consumes `pong` into `ServerClock`.
- **`HostSyncController`** — 1s `state` broadcast (deduped per item/play-state/second), viewers' controls, and **pacing**: the host pauses itself when the worst client is >8s behind *and* buffering/under-buffered, resuming under 3s. Stopping sends `control stop` **and** `state` with `media:null`.
- **`ClientSyncController`** — follows the host:
  - a different `ratingKey` **loads the new item** (single-flight per key, at the freshest host position);
  - otherwise play/pause is applied by comparing `playWhenReady`, and drift is corrected against `ServerClock.projectHostPos(posMs)` (`posMs + now − hostClock`): seek at ≥1.2s (1.5s cooldown), rate nudge from 0.3s up to ±8%, no correction while not READY or just after a load/seek. Tuning matches `webui/js/config.js`;
  - clients never auto-advance, and never fall back to another server when the host's `source.serverId` isn't accessible.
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
- A client leaves with BACK twice (a single stop would be undone by the next sync).

### TV remote / focus conventions

This is a D-pad-only app and focus handling is explicit and fragile.

- **Key routing.** `dispatchKeyEvent` in `PlexLibraryActivity` routes keys by mode (overlay / player / grid). Media keys act on the first press; D-pad keys first reveal hidden controls. `swallowDpadFor(ms)` drops the stray repeat that would leak into a newly shown view.
- **Focus restore.** Focus returns to remembered positions (`lastGridFocusedPos`, `lastPlayedGridPos`, the view that opened the host list).
- **Transport bar.** `res/layout/tv_controller.xml`. Its buttons (`exo_nextep`, `exo_sub`, `exo_ping`, `exo_sleep`, `exo_stop`) are wired in `wireControllerButtons()` and chained with explicit `nextFocusLeft/Right`; adding or removing one means fixing that chain.
- **Clicks.** Every clickable item needs `clickOnDpadCenter()` (`TvViews.kt`); a plain `OnClickListener` isn't enough on TV.

## Environment-specific facts

- The sync server URL is hardcoded (`SyncProtocol.URL`), not runtime-configurable.
- Git repository; `app/release/app-release.apk` is a checked-in build output.
- "✅" comments mark deliberate fixes and decisions — read them before "simplifying" the line beneath.

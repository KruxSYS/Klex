# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

An **Android TV** Plex client ("209 Plex Sync" is the Gradle project name; the module namespace/applicationId is still `com.example.plexsync`). It browses Plex libraries, plays media via ExoPlayer/Media3, and — the distinguishing feature — supports **watch-party sync**: one device hosts a room over a WebSocket and other devices join as clients that stay position-locked to the host.

## Build / run

Windows shell: use `gradlew.bat`. Git Bash: `./gradlew`.

```
./gradlew assembleDebug          # debug APK -> app/build/outputs/apk/debug/
./gradlew installDebug           # build + install to the connected device/emulator
./gradlew assembleRelease        # release build (isMinifyEnabled = false, no signing config)
./gradlew lint                   # Android Lint
./gradlew clean
```

Launching and watching it on a TV device/emulator (launcher activity is `AuthActivity`):

```
adb shell am start -n com.example.plexsync/.AuthActivity
adb logcat -s PlexLibrary PlexSyncWS PlexResources PlexTimeline SYNC_PLAYER
```

**There are no tests.** `app/src/test` and `app/src/androidTest` do not exist; the `androidTestImplementation`/`debugImplementation` Compose-test dependencies in `app/build.gradle.kts` are template leftovers. Don't report a change as verified by tests — verify by installing and driving the app with a D-pad/remote.

Toolchain: Gradle 9.1, AGP 9.0.0, Kotlin 2.0.21, Java 11 source/target, `minSdk 28` / `targetSdk 36`. `gradle/libs.versions.toml` covers only the template dependencies; everything that actually matters (Media3 1.9.2, OkHttp 5, Paging 3, Coil, ZXing) is declared with hardcoded coordinates in `app/build.gradle.kts` — follow that existing style rather than migrating to the catalog piecemeal.

## Architecture

### UI stack: XML views, not Compose

Despite the Compose BOM, `buildFeatures { compose = true }`, and `ui/theme/*.kt` being present, **no screen uses Compose**. Every activity is an `AppCompatActivity` inflating an XML layout with RecyclerViews. `ui/theme/` is dead template code. Keep new UI in XML + RecyclerView to match.

### Screen graph

`AuthActivity` (LAUNCHER + LEANBACK_LAUNCHER) → `PlexLibraryActivity` → `ShowPickerActivity` (for TV shows).

- **`AuthActivity`** — Plex PIN/QR sign-in. `POST plex.tv/api/v2/pins?strong=true`, renders the `app.plex.tv/auth#?...` URL as a ZXing QR, then polls `plex.tv/api/v2/pins/{id}` for up to 2 minutes. The token lands in `SharedPreferences("plex")` under `plexToken`. **There are two client identifiers in those prefs:** `AuthActivity` (and legacy `SyncPlayerActivity`) sign in with a UUID under key `clientId`, while everything in `PlexLibraryActivity` — `X-Plex-Client-Identifier` headers, transcode URLs, timeline pings — uses `PlexClientId.get()`, a different UUID under key `clientIdentifier`. Use `PlexClientId` in new code; merging the two would change the identity Plex associates with the stored token. On relaunch the token is revalidated against `plex.tv/api/v2/user`, and a bad token drops back to QR login.
- **`PlexLibraryActivity`** — ~2900 lines and effectively the whole app: sidebar (servers + sections), poster grid, A–Z jump bar, inline player overlay, pick overlay, and the entire sync-room client. When something needs changing, it is almost always here.
- **`ShowPickerActivity`** — seasons/episodes picker launched for `item.type == "show"`; communicates purely through the `EXTRA_*`/`RESULT_*` constants in its companion object and returns the chosen episode via an `ActivityResultLauncher`.
- **`MainActivity`, `ActivityTautulli`, `SyncPlayerActivity`** — **dead/legacy**. `MainActivity` plays a hardcoded demo mp3. `ActivityTautulli` + `SyncPlayerActivity` are an older flow that mirrored a Tautulli session; `ActivityTautulli` never assigns its `lateinit var adapter` (the constructor call is commented out at `ActivityTautulli.kt:49`), so it would crash if launched, and `AuthActivity.goTautulli()` is commented out. Don't extend these; when touching shared code, check whether the legacy file even needs updating.

### Plex access layer

`PlexApi` is a plain synchronous OkHttp + `DocumentBuilderFactory` XML-DOM client — no Retrofit, no coroutines inside it. **Callers are responsible for `withContext(Dispatchers.IO)`**; every call site in the activities does this.

Two Plex-specific rules the code depends on:

1. **Per-server tokens.** `plex.tv/api/resources` returns an `accessToken` per `Device`; shared/remote servers require it, so `PlexServer.accessToken` is threaded through every API call as `tokenOverride` instead of using the account token.
2. **Candidate URL racing.** Each server exposes several `Connection` URIs (local/remote/relay). `selectBestCandidateParallel` races `/identity` probes across them (5s budget) and `fetchSectionsWithFallback` races `/library/sections` (10s budget), rewriting `PlexServer.baseUrl` to whichever wins. A shared 6-thread `PROBE_EXEC` pool backs both — keep it small.

`findStartForLetter` implements the A–Z bar by binary-searching `titleSort` windows over `X-Plex-Container-Start/Size`; it is inherently sequential. Music libraries (`type == "artist"`) are filtered out in `fetchSections`.

Grid paging goes `PlexRepository` → `PlexSectionPagingSource` → `MediaPagingAdapter` (Paging 3, `enablePlaceholders = true` — required so the A–Z bar can scroll to an absolute index before that page has loaded). Posters go through `PlexThumbs.buildPosterUrl`, which uses `/photo/:/transcode` rather than the raw thumb path, loaded by Coil.

### Playback

`PlexPlayback.chooseBestUri` **always returns an HLS universal-transcode URL**; the direct-play branch exists but is deliberately commented out (`canDirectPlay`/`buildDirectPlayUrl` are unused). The transcode URL is built with `directPlay=0&directStream=1` and `autoAdjustQuality=0`.

Two invariants that cause visible bugs when broken:

- The `session` parameter must be **stable per `ratingKey`** (`sessionByRatingKey`), or Plex starts a new transcode and the player rebuffers constantly.
- `/:/timeline` progress pings are rate-limited to one per 1.2s (`TIMELINE_MIN_INTERVAL_MS`, enforced in both `PlexPlayback` and `PlexLibraryActivity`), and the `HttpURLConnection` must be drained and `disconnect()`ed or connections pile up.

ExoPlayer is tuned for constrained TV hardware in `setupPlayer()`: 5s/20s buffer window, ~20MB `setTargetBufferBytes`, `setPrioritizeTimeOverSizeThresholds(false)`. Plex `X-Plex-*` identity headers are set on `DefaultHttpDataSource.Factory` so the server treats the app as a real client.

### Sync rooms (the core feature)

The WebSocket endpoint is hardcoded: `wss://sync.example.com` (`PlexLibraryActivity.kt:240`). `PlexSyncWs.kt` is a *separate, unused* wrapper for the same protocol — the live implementation is inlined in `PlexLibraryActivity` (`ensureWsConnected`, `handleWsMessage`, `sendJson`), with a `Channel`-backed consumer plus a bounded `pendingWsSends` queue so messages survive reconnects.

JSON protocol, keyed on `"t"`:

| Direction | `t` | Purpose |
|---|---|---|
| send | `hello` | `role: "host"` or `"client"`, `name`, plus `key` when joining |
| send | `listHosts` | request the room list |
| send | `state` | host broadcasts `{source, media, playing, posMs, rate, durMs}` every 1s |
| send | `clientState` | client reports `{posMs, bufferedMs, playing, playbackState}` every 1s |
| send | `control` | `action: play / pause / seek / stop` (+ `posMs`, `baseV`) |
| send | `notify` | chat / ping message |
| recv | `welcome` | assigns `role`, room `key`, self `id` |
| recv | `hosts`, `peer`, `clients` | room roster and join/leave events |
| recv | `sync` / `state` | host state to apply (`sync` wraps it under `state` with a `stateV`) |
| recv | `control`, `notify`, `error` | echoed control, messages, errors |

Sync correctness lives in three pieces, all in `PlexLibraryActivity`:

- **`applyRemoteSync`** — drift beyond `DRIFT_SEEK_MS` (1.5s) is a hard `seekTo`; smaller drift is corrected by **playback-rate nudging** (`applyClientSpeedNudge`, clamped to 0.94×–1.12×) so the picture never jumps.
- **`applyHostPacing`** — the host *pauses itself* when the worst-lagging client falls more than `MAX_HOST_LEAD_MS` (8s) behind **and** is buffering or under-buffered, resuming once the lead drops under `RESUME_LEAD_MS` (3s).
- **Echo suppression** — `applyingRemoteFor(ms)` / `isApplyingRemote()` and `suppressClientPlayingFor` create guard windows that stop locally-applied remote commands from being re-broadcast as local user actions. Any new code path that changes the player in response to a network message must set one of these guards first.

### TV remote / focus conventions

This is a D-pad-only app and focus handling is explicit and fragile. `dispatchKeyEvent` in `PlexLibraryActivity` routes keys by mode (overlay visible / player visible / grid), `swallowDpadFor(ms)` drops the stray D-pad repeat that would otherwise leak into a newly shown view, and focus is restored from remembered positions (`lastGridFocusedPos`, `lastPlayedGridPos`). The transport bar is a custom controller layout, `res/layout/tv_controller.xml` (referenced via `controller_layout_id` in `activity_plex_library.xml`; the similarly named `tv_exo_controller.xml` is unreferenced — don't edit it by mistake), whose buttons (`exo_nextep`, `exo_sub`, `exo_ping`, `exo_sleep`, `exo_stop`) are wired by id in `setupPlayer()` and chained with explicit `nextFocusLeft`/`nextFocusRight` — adding or removing a button means fixing that focus chain too. Every clickable item also needs an explicit `DPAD_CENTER`/`ENTER` key listener; a plain `OnClickListener` is not enough on TV.

## Environment-specific facts

- `wss://sync.example.com` (sync server) and the hosts in the legacy activities (`example.com`, `example.com`) are hardcoded, not runtime-configurable.
- Not a git repository; `app/release/app-release.apk` is a checked-in build output.
- "✅" comments throughout mark deliberate fixes and decisions — read them before "simplifying" the line beneath.

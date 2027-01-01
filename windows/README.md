# Klex for Windows (beta)

**Deployed:** 1.2.4 (watch parties on Plex only; 1.2.3 keeps the screen on while video plays; 1.2.2 redid Details in wide windows, every season on screen; 1.2.1 added the Plex server picker, 1.2.0 added making live channels and Add to live channel) is published on [klex.kruxsys.com/download](https://klex.kruxsys.com/download#windows) with its update feed; 1.0.x and 1.1.x installs update to it in-app.

A native Windows desktop Klex, written in Rust, at feature parity with Klex 2.7.1 for Android TV:

- **Sources:** Plex (PIN sign-in, Home users with PIN, connection choice), Jellyfin (Quick Connect or password) and Emby (password), several at once with merged libraries.
- **Playback:** libmpv, direct play or Plex conversion, quality tiers, HDR on/off, passthrough, subtitles/audio tools, chapters, preview thumbnails, Skip Intro/Credits, Up Next.
- **Watch parties:** with Android TV and the web player, plus live channels: watch them, and (1.2.0) make and manage them on Plex servers you may manage (Watch party › Live channels), or add a movie or show to one from its Details page.
- **Downloads** for offline viewing, **Seerr** Discover, **Tautulli** Activity, and a signed in-app updater.

Users: see the root [README](../README.md#klex-for-windows-beta). This file is for building and maintaining it.

## Layout

```
windows/
  klex-core/       logic without UI: API clients (Plex, Jellyfin/Emby, Seerr, Tautulli), models, merging,
                   sync (watch parties), downloads engine, updater, settings, secrets — unit-tested on Linux
  klex-desktop/    the app (eframe/egui + libmpv loaded at run time), binary `klex`
  assets/          klex.ico (+ make-icon.sh, from ../assets/brand/klex-icon.svg)
  installer/       klex.nsi (NSIS, per-user)
  licenses/        Inter-OFL.txt, JetBrainsMono-OFL.txt, Lucide-ISC.txt (bundled fonts/icons; package.sh ships them)
  build-windows.sh fetch-mpv.sh package.sh run-linux.sh check.sh keys.sh mpv.lock
```

Toolchain: Rust **1.100.1** (`rust-toolchain.toml`), targets `x86_64-unknown-linux-gnu` and `x86_64-pc-windows-gnu`
(mingw-w64; the C runtime is linked statically, so `klex.exe` imports only Windows DLLs, which `build-windows.sh` checks).

## UI structure (1.1.0)

```
klex-desktop/src/
  theme.rs         KruxSYS tokens: colours, spacing SP_1..SP_8, radius (2 px), motion (FAST/BASE/SLOW,
                   ease_out), type scale (display/title/section/strong/body/meta/label/button), apply()
  ui/              components: buttons (primary/secondary/ghost/danger/icon), inputs (toggle, segmented,
                   select, slider, text/password field, chip, badge), cards (poster/wide/list row/person,
                   skeleton), layout (section header, settings card/row, scrims, cover/round images, avatar),
                   hrow (row scroller), feedback (state view, spinner, skeleton, progress, toast + action,
                   modal), focus (hover/pressed/keyboard focus/disabled), motion, text, fonts, icons,
                   gallery (TEST ONLY)
  shell/           sidebar (grouped, collapsible), nav (back history, Back/Search keys), transition
                   (fade + 12 pt slide), brand (sign-in frame, option cards)
  screens/         home, library, details, search, discover, downloads, sync, activity, who, add_source,
                   link, settings (two-pane; ROWS registry + NO_UI list, tested against every key)
  player.rs        mpv, state, keys;  player/chrome.rs: everything drawn over the video (shared by the
                   software path and the HDR overlay viewport)
  widgets.rs       text/time/artwork helpers only
```

**Design system.** Colours only from `theme.rs` (navy surfaces, cyan accent, white focus ring, status
green/blue/amber/coral); corners ≤ 2 px (only avatars and cast photos are round); elevation by surface tone
plus 1 pt hairlines. Type: Inter Black 44 display, Bold 28 title / 20 section, SemiBold 15, Regular 15/13,
labels JetBrains Mono Bold 11 uppercase tracked +1.6 (buttons 13, +1.0). Every component has hover,
pressed, keyboard-focus (white ring, keyboard only) and disabled states. A `theme.rs` test keeps every
text pair ≥ 4.5:1.

**Motion.** `ui::motion` wraps egui's animation helpers: FAST 100 ms (hover/press), BASE 200 ms (screens,
sheets, toasts, image fade-in), SLOW 350 ms (hero cross-fade), ease-out. Clock effects (shimmer, spinner,
flash, toast, controls auto-hide) ask for frames only while they run, so idle screens draw 0 frames.
*Reduce motion* (Settings › Appearance, `reduceMotion`) makes slides and scales instant, keeps short
fades, and freezes the skeleton shimmer.

**Fonts and icons.** Inter 4.1 (Regular/SemiBold/Bold/Black) and JetBrains Mono 2.304 (Regular/Bold),
SIL OFL 1.1; Lucide 1.94.0 icons (ISC), subset to the ~80 glyphs used. `klex-desktop/assets/fonts/
fetch-fonts.sh` downloads them, checks the SHA-256 in `fonts.lock`, extracts the TTFs and the licences
into `windows/licenses/`, and runs `gen-icons.py` (fonttools) to subset Lucide and write `src/ui/icons.rs`.
They're embedded with `include_bytes!`; egui's default fonts stay behind them as fallbacks.

**Settings compatibility.** New keys (`reduceMotion`, `sidebarMode`, `showRemainingTime`) have serde
defaults; `klex-core/tests/settings_compat.rs` loads a 1.0.0 file (`tests/fixtures/settings-1.0.0.json`)
and checks every key survives a save. `controlsHideSec` unset now means 3 s.

**Details in any width (1.2.2).** The backdrop is part of the scrolling page and has faded out where the
seasons start; scrims over a whole backdrop use `layout::scrim_curve` (a two-colour `scrim` that ends part-way
with opacity left shows a hard edge in a wide window). Episodes take as many columns as fit (600 pt each).
Season tabs that don't fit on one line become `inputs::cell_grid`: every season as a numbered cell (a bar
shows how much is watched) in even rows, with ‹ › under them. Test show: `KLEX_MOCK_LONG_SHOW=1` in the rig.

**Staying awake (1.2.3).** `awake.rs` holds a Windows power request (display + system; `powercfg /requests`
shows "Klex is playing a video") while something plays, opens or buffers. The player's mpv event thread sets it, so
it also holds while Klex is minimized; paused, finished, failed or stopped lets go and restarts the idle timers, so
the screen gets its full timeout from then. mpv's own `stop-screensaver` only works with mpv's window, which the
default (software) video path doesn't have.

**TEST ONLY switches (debug builds):** `KLEX_UI_GALLERY=1` (component gallery), `KLEX_FRAME_STATS=<file>`
(one line per painted frame with the repaint cause), `KLEX_ZOOM=1.25|1.5|2.0` (lay out as at that scale),
`KLEX_RENDERER=glow`.

## Keyboard shortcuts

| Anywhere | |
|---|---|
| Ctrl+K, `/` (outside a text field) | Search, field focused |
| Alt+←, mouse back button | Back to the previous screen (scroll and data kept) |
| Backspace (outside a text field), Esc | Back (the screen may use it first, e.g. a scrolled library returns to its top) |
| Tab / Shift+Tab | Focus (white ring) |

| Player | |
|---|---|
| Space, K | Play / pause (centre flash) |
| ← / →, J / L | Skip back / forward by Settings › Playback › Controls |
| ↑ / ↓ | Volume ±5 % (up to 200 %) |
| M | Mute |
| F, double-click | Fullscreen |
| C / Shift+C | Subtitles on/off (last track) / next subtitle track |
| A | Next audio track |
| S | Skip intro / credits |
| N / P | Next / previous episode |
| O | Settings sheet |
| R | Watch party (Sync tab) |
| 0–9, Home | Jump to 0–90 %, start |
| Esc | Close shortcuts / quick menu / sheet, leave fullscreen, stop (a room viewer presses twice) |
| ? | Shortcuts overlay |

## Build from Linux

```bash
./fetch-mpv.sh        # once: the pinned libmpv (below), SHA-256 checked, into third_party/mpv/ (git-ignored)
./check.sh            # fmt --check, clippy -D warnings on both targets, klex-core tests
./build-windows.sh    # release klex.exe + libmpv-2.dll in out/windows/
./package.sh          # out/Klex-<v>-windows-x64.zip and out/Klex-<v>-setup.exe
```

`package.sh` checks `libmpv-2.dll` against `mpv.lock` and runs `makensis` locally, or in a Debian image pinned by digest
through Docker. Build-time switches:

- `KRUXSYS_UPDATE_URL=<url>`: another update feed. An overridden feed may be plain http (test feeds); `none` builds without the updater.
- `KRUXSYS_SYNC_URL=<ws url>`: another default sync server; `none` means no default.

Publishing: `service/web/publish-windows.sh` (see [service/README.md](../service/README.md#publishing-klex-for-windows)).

## Run on Linux (testing)

```bash
./run-linux.sh setup              # once: Ubuntu 24.04's libmpv2 + dependencies unpacked under analysis/linux-mpv (no root)
./run-linux.sh --bin klex         # cargo run with that libmpv
```

The Linux build uses mpv's render API into an egui texture (SDR). The screenshot rig (`tools/screenshots`, mitmproxy) mocks
plex.tv, Plex, Seerr and Tautulli. These TEST ONLY variables work in debug builds only:

- `KLEX_TEST_TOKEN`: a mock Plex token, so no browser sign-in is needed.
- `KLEX_TEST_SECRETS=<file>`: tokens kept in a file, because Linux keyutils may refuse writes in a sandbox.
- `KLEX_CONFIG_DIR`, `KLEX_DATA_DIR`: other folders for settings and data.

Watch-party interop is checked headless by `klex-core/examples/sync_peer` and `service/test/desktop-interop.mjs`.

## libmpv

| | |
|---|---|
| Source | [shinchiro/mpv-winbuild-cmake](https://github.com/shinchiro/mpv-winbuild-cmake) release `20261210`, baseline x86-64 (not -v3) |
| Package | `mpv-dev-x86_64-20261210-git-afd386480c.7z`, SHA-256 `9f7cb0c52e4e1297aa5ab2e33fe59273b81646a8d93b9361042d8d4c875d3af5` |
| mpv | `v0.42.0-269-gafd386480`, client API 2.7 |
| `libmpv-2.dll` | SHA-256 `0cdea144d82472c0fa7b74e6184d30cbea123d2bcad9f4f8dec9bded4fccb62a` (~123 MB) |

`mpv.lock` holds these values. The DLL is loaded at run time (`libloading`), so a missing or damaged DLL shows a message
instead of a Windows loader error. Licences ship in `licenses/` (Klex MIT, mpv/FFmpeg notice, Rust crates).

## Where things are (Windows)

| What | Where |
|---|---|
| Program (installer) | `%LOCALAPPDATA%\Programs\Klex` (per user); uninstaller in *Settings › Apps* (HKCU) |
| Settings | `%APPDATA%\Klex\settings.json`. It holds no tokens, passwords or API keys (`settings_json_holds_no_token` test). egui keeps its window state in `%APPDATA%\Klex\data`. |
| Sign-ins (tokens), Seerr/Tautulli secrets | Windows Credential Manager, service `Klex`. Passwords are never stored. |
| Cache | `%LOCALAPPDATA%\Klex\cache` (Settings › Clear cache) |
| Downloads | `%LOCALAPPDATA%\Klex\downloads` by default (Settings › Downloads › Folder; never inside a cache folder). No token at rest: the token goes only in a request header. |
| Updates | `%LOCALAPPDATA%\Klex\updates` (emptied after an update) |

On Linux: `~/.config/klex`, the kernel keyring, `~/.local/share/klex`.

## Live channels (1.2.0)

The web player's Live channels manager, ported (`service/web/player/js/channels.js` is the reference):

- **Wire:** `klex-core/src/sync/channels.rs` builds `channelList` / `channelSave` (no `id` = create) / `channelDelete` / `channelReorder` (every id, in order) / `channelControl`, parses `channels` and `auth.limits`, and keeps them in `Room.channels` (`ChannelState`: verified servers, limits, a list per server, the last refusal, a `rev` bumped on each answer). `NOT_MANAGER`, `NOT_CHANNEL_OWNER`, `LIMIT_REACHED`, `BAD_CHANNEL` and `NO_CHANNEL` are kept there and **never** end a room or the session; the sync server's own message is shown. No frame carries a token.
- **Expansion:** `klex-core/src/plex/channel_lib.rs` (`PlexApi::expand_channel_sources`) keeps the web player's rules: a show is every episode but season 0, in order; a collection's shows expand the same; only movies and episodes over 30 s, each rating key once; pages of 200; stops past `itemsPerChannel`. `check_items` gives "None of these has anything playable…" / "That's more than N items…". Tests: unit tests in the module and `tests/channel_expand.rs` (fixtures in `tests/fixtures/channels`, served by the loopback mock).
- **UI:** `klex-desktop/src/screens/channels.rs`. `ChannelManager` lives in the shell (`Main.channels`), so Details and Watch party share it; `poll` runs every frame (an expansion or a save answer can land on any screen). Watch party shows **Rooms | Live channels** only when a signed-in Plex server has `canManage` and a sync server is set. Pause/Play, Skip, Edit and Delete only with `canAdmin`; ↑/↓ for any manager. Details' **Add to channel** (Plex movie or show, manageable server): a picker of the channels you may edit (the whole show or the season shown) re-expands *all* of that channel's sources plus the new one and saves it by `id` (the server restarts it from the top), or **New channel…** opens a prefilled editor.
- The socket connects on its first send, so Details calls `ChannelManager::wake_sync` (one `listHosts`, at most every 30 s, until an `auth` reply came).
- **Round trip (TEST ONLY):** `cargo run -p klex-core --example channel_check -- ws://dind:8899/ alice-token-0001 carol-token-0003` against the mock stack.

## The updater and its key

- **Feed:** `https://klex.kruxsys.com/downloads/latest-windows.json`. (1.0.0 reads the same file through the `/downloads/windows/latest-windows.json` alias the service keeps.) Its format is documented in `service/README.md`; Android's `latest.json` is untouched.
- **Checks:** a downloaded installer must pass, in order, size → SHA-256 → **ed25519** signature over its bytes, using the public key compiled in from `klex-core/src/update/pubkey.bin`. Then it runs `setup.exe /S /UPDATE`, which installs silently and restarts Klex.
- **The private key** is `~/keys/klex-windows-update.key` (ed25519 PEM, mode 600), made once by `keys.sh`, which writes only the public half into the tree. A second copy is kept, mode 600, in the build workspace's pipeline folder, outside git.
  - **Keep a third copy offline.**
  - Losing every copy means installed apps can't take updates until users install a new build with a new key by hand.
  - A leak means someone could sign installers that Klex accepts.
  - The key is never printed, logged or committed. `publish-windows.sh` refuses a key that doesn't match `pubkey.bin`.
- **Tests:** `klex-core/tests/update.rs` refuses a short file, a changed byte, a forged hash, another key, and a missing or damaged signature. `KLEX_SIG_SAMPLE` checks an openssl-made signature against the real key. A test build can trust a throwaway key with `KLEX_TEST_UPDATE_PUBKEY_HEX` (TEST ONLY, never published).

## What was tested, and what wasn't

**Tested here:**

- **klex-core:** 230 unit and integration tests (1.1.0; plus 13 klex-desktop tests for the settings registry, fonts, motion, sidebar, history and contrast). They include ports of the Android suites with their fixtures: Plex parsing, connections, Jellyfin/Emby, merge, sync, downloads, Seerr, Tautulli and the updater.
- **Static checks:** clippy `-D warnings` and fmt on both targets.
- **Linux GUI runs** against the Plex mock and the Jellyfin 10.11 and Emby 4.10 rigs: every screen, merged libraries, Jellyfin and Emby playback with progress reported back, downloads with resume after a kill and restart, offline start, Seerr, Tautulli, Who's watching? with PIN, server connection pins.
- **Watch parties:** `desktop-interop.mjs` against the sync server in both directions.
  - Drift stays under 1 s.
  - A small gap gets a rate nudge; a large one, a seek.
  - Host pacing pauses for a slow viewer and resumes.
  - The client reconnects after a server restart.
- **Windows 11 VM:**
  - 1.2.4 over 1.2.3, by installer and from the live update offer: the Jellyfin sign-in was kept, Watch party is gone with Jellyfin only, and a film plays. Rooms with Plex were checked as a Linux build against the mock.
  - The `wid` and software video paths play.
  - Silent install, start with the K icon, uninstall.
  - The updater end to end with a throwaway key: an offer, a wrong SHA-256 refused, a foreign signature refused, then 1.0.0 → 1.0.1 installed silently and relaunched.

**Not done or only partly tested:**

- **HDR output (`wid` + overlay window) is experimental and off by default** (Settings › Playback › Video output: Compatibility). The overlay over mpv's D3D11 swapchain wasn't reliable in the VM. The default path renders SDR.
- **Gamepad (`gilrs`)** isn't done.
- **Tautulli proxy mode** is unit-tested only (no proxy script in the mock). Watch parties are for Plex only.
- **Android's "Wi-Fi only downloads"** isn't ported (N/A on a desktop; the engine has a hold for a later "metered connection" setting).

**Operator checks on real hardware (not verified here):**

- HDR output on an HDR display; the experimental *HDR video output* path draws the 1.1.0 controls in its overlay window, but on the test VM a white box still covers the top-left of the picture.
- Audio bitstreaming (AC3/E-AC3/DTS/TrueHD) to a receiver.
- Real 4K screens and mixed-DPI multi-monitor moves (checked with `KLEX_ZOOM` and the VM at 150 % only).
- Skip Intro on Windows with real intro markers (shown on Linux with the mock's markers; same overlay code).

**Earlier operator checks (1.0.0):**

- HDR passthrough on an HDR display.
- Audio bitstreaming (AC3/E-AC3/DTS/TrueHD) over WASAPI exclusive to a receiver.
- DPI scaling at 125–200 % and multi-monitor setups.
- **The first-click focus quirk:** on Windows the first click on an unfocused Klex window only focuses it, and a second click acts.
- SmartScreen with the unsigned installer on Windows 10 and 11.
- Real Plex, Jellyfin and Emby servers over the internet.

# Klex for Windows (beta)

**Deployed:** 1.0.0 is published on [klex.kruxsys.com/download](https://klex.kruxsys.com/download#windows) with its update feed.

A native Windows desktop Klex, written in Rust, at feature parity with Klex 2.7.1 for Android TV:

- **Sources:** Plex (PIN sign-in, Home users with PIN, connection choice), Jellyfin (Quick Connect or password) and Emby (password), several at once with merged libraries.
- **Playback:** libmpv, direct play or Plex conversion, quality tiers, HDR on/off, passthrough, subtitles/audio tools, chapters, preview thumbnails, Skip Intro/Credits, Up Next.
- **Watch parties:** with Android TV and the web player, plus live channels.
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
  build-windows.sh fetch-mpv.sh package.sh run-linux.sh check.sh keys.sh mpv.lock
```

Toolchain: Rust **1.100.1** (`rust-toolchain.toml`), targets `x86_64-unknown-linux-gnu` and `x86_64-pc-windows-gnu`
(mingw-w64; the C runtime is linked statically, so `klex.exe` imports only Windows DLLs, which `build-windows.sh` checks).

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

- **klex-core:** 225 unit and integration tests. They include ports of the Android suites with their fixtures: Plex parsing, connections, Jellyfin/Emby, merge, sync, downloads, Seerr, Tautulli and the updater.
- **Static checks:** clippy `-D warnings` and fmt on both targets.
- **Linux GUI runs** against the Plex mock and the Jellyfin 10.11 and Emby 4.10 rigs: every screen, merged libraries, Jellyfin and Emby playback with progress reported back, downloads with resume after a kill and restart, offline start, Seerr, Tautulli, Who's watching? with PIN, server connection pins.
- **Watch parties:** `desktop-interop.mjs` against the sync server in both directions.
  - Drift stays under 1 s.
  - A small gap gets a rate nudge; a large one, a seek.
  - Host pacing pauses for a slow viewer and resumes.
  - The client reconnects after a server restart.
- **Windows 11 VM:**
  - The `wid` and software video paths play.
  - Silent install, start with the K icon, uninstall.
  - The updater end to end with a throwaway key: an offer, a wrong SHA-256 refused, a foreign signature refused, then 1.0.0 → 1.0.1 installed silently and relaunched.

**Not done or only partly tested:**

- **HDR output (`wid` + overlay window) is experimental and off by default** (Settings › Playback › Video output: Compatibility). The overlay over mpv's D3D11 swapchain wasn't reliable in the VM. The default path renders SDR.
- **Gamepad (`gilrs`)** isn't done.
- **Tautulli proxy mode** is unit-tested only (no proxy script in the mock). **Emby rooms** are unit-tested only (Plex and Jellyfin rooms ran live).
- **Android's "Wi-Fi only downloads"** isn't ported (N/A on a desktop; the engine has a hold for a later "metered connection" setting).

**Operator checks on real hardware:**

- HDR passthrough on an HDR display.
- Audio bitstreaming (AC3/E-AC3/DTS/TrueHD) over WASAPI exclusive to a receiver.
- DPI scaling at 125–200 % and multi-monitor setups.
- **The first-click focus quirk:** on Windows the first click on an unfocused Klex window only focuses it, and a second click acts.
- SmartScreen with the unsigned installer on Windows 10 and 11.
- Real Plex, Jellyfin and Emby servers over the internet.

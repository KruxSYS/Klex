# App screenshots (README and klex.kruxsys.com) — TEST / DOCS ONLY

The screenshots in `docs/screenshots/` (all but the `web-*` ones, which come from `service/test/readme-shots.mjs`) and the
images on the landing page (`service/web/site/img/`) are taken with this rig. The TV runs Klex against mock servers,
so the screenshots never contain a real server, account, title or person.

* **`mockplex.py`** is a mitmproxy addon. It answers plex.tv, the Plex server (`*.plex.direct`), Seerr
  (`seerr.example.com`), Tautulli (`tautulli.example.com`) and TMDB images (`image.tmdb.org`). It also relays the sync
  WebSocket (`sync.example.com`) to the mock sync stack. Every other connection passes through untouched, because the
  TV's proxy setting is device-wide while you take the shots.
* **`catalog.py`** holds the invented library: 22 movies, 3 shows with seasons and episodes, cast, Continue Watching,
  collections, Seerr titles with request statuses, and Tautulli streams and history. The token and server are those of
  the mock sync stack's plex.tv (`service/sync/test/helpers/plexmock.js`, account `alice`, server `…0a01`), so the TV
  can host rooms on it and `carol` can join.
* **Artwork** comes from `art/` (prompt table in `ART.md`, `art-prompts.tsv`) and `service/test/readme-shots/art/`. It
  is all generated, with invented titles and people.
* **The "video"** is `make-media.sh`'s slow pan over a generated backdrop, looped to 2 h. It lives in `media/`, which
  is not committed.
* **`build-shots-apk.sh`** builds a debug APK that installs as **`com.kruxsys.klex.shots`** (`-PklexIdSuffix=.shots`),
  next to the signed release. The release keeps its sign-in and is never uninstalled. The APK trusts the local
  mitmproxy CA through a temporary overlay that is never committed, and starts with `ws://sync.example.com` as its
  sync server.
* **`shield.sh`** wakes the TV, points its proxy at the rig, installs and seeds the APK, sends keys, takes screenshots,
  and finally restores the proxy and uninstalls the `.shots` app.
* **`finish.py`** blurs the QR code, one-time code and address, compresses the PNGs into `docs/screenshots/`, and
  writes the 960×540 webp files for the site.

## Run

```bash
cd src
tools/screenshots/make-media.sh                       # once: media/clip.mp4, media/big.mp4 (~1.5 GB)
tools/screenshots/build-shots-apk.sh                  # out/klex-shots.apk, copies the mitmproxy CA to .ca/
docker compose -f compose.yaml -f service/test/compose.mock.yaml -f tools/screenshots/compose.shots.yaml up -d --build --wait

# The TV must reach the proxy (dind port 8098): a host port forwarded to dind:8098 for a real TV, or a relay on the
# worker for the pipeline's TV emulator (see the shot list).
adb connect <tv-ip>:5555
SHOTS_HOST=<host-ip>:8098 tools/screenshots/shield.sh start
tools/screenshots/shield.sh key DPAD_DOWN 2           # drive with the D-pad, 2.5 s between keys
tools/screenshots/shield.sh shot home                 # -> out/raw/home.png (1920x1080)
...                                                    # the shot list below
tools/screenshots/shield.sh stop                      # proxy restored, com.kruxsys.klex.shots removed

python3 -I tools/screenshots/finish.py                # docs/screenshots/*.png, service/web/site/img/*.webp
docker compose -f compose.yaml -f service/test/compose.mock.yaml -f tools/screenshots/compose.shots.yaml down -v
```

Check the proxy without a TV:
`curl --proxy http://dind:8098 --cacert ~/.mitmproxy/mitmproxy-ca-cert.pem https://plex.tv/api/resources`.

**Linking in the app:** Seerr uses address `http://seerr.example.com`, method API key, key `goodkey`. Tautulli uses
`http://tautulli.example.com`, key `goodkey`. `shield.sh text` types into the focused field.

**Phone shots** come from a phone emulator with the same APK. Its proxy is `<dind address>:8098` (the emulator's NAT
reaches it). The screenshots are taken with `adb emu screenrecord screenshot`.

## Shot list (2.4.1)

Player shots on an emulator: start `shotsproxy` with `KLEX_MOCK_SDR=101`. Velvet Static is a 4K HDR10 title, the emulator
has no 10-bit decoder and the mock can't convert, so Klex 2.8.0 shows "The stream couldn't be read" otherwise.

The 2.4.1 set was taken on the pipeline's Android TV emulator (`android-emulator start tv`: 1920×1080 at 320 dpi, the
SHIELD's layout). The emulator reached the proxy through a relay on the worker (`<worker address on the android
network>:8098` → `dind:8098`) and was driven with `TV_ADB='adb -s emulator-5556' SHOTS_HOST=<that address>:8098
./shield.sh …`. On the emulator `screencap` shows video, so no special capture was needed. Each shot is listed with
how to get it, starting from Home after `shield.sh start`.

| File | What | How |
|---|---|---|
| home | Home billboard + Continue Watching | as it opens |
| library / library-grid | Movies: chips + hub rows / poster grid + A–Z | menu › Movies; DOWN ×4 into the grid |
| details-movie / details-rows | Ember Crown: header and cast / Extras + "More with" | OK on its card; DOWN ×2 |
| details-show / details-episodes | The Cartographers: buttons + chips / episode list | menu › TV Shows › OK; DOWN ×4 |
| player / player-settings | Velvet Static playing / the ⚙ panel | Resume on Home; reveal + RIGHT ×4 + OK in one burst (the controls hide between slow keys) |
| sync-room | hosting, two viewers and a chat line | 👥 › Start hosting this, then `node rooms.mjs join ws://dind:8899/ <KEY>`, open the room panel |
| sync-rooms | rooms + live channels on Alice's Plex | menu › Watch together › Refresh (`rooms.mjs setup` running) |
| search | an actor's titles | OK on a cast card |
| link-seerr / link-phone-qr | the form / Link from phone (blurred by `finish.py`) | Settings › Connected services › Seerr; API key, `http://seerr.example.com`, `goodkey` |
| settings-connected | both services linked | after linking Seerr and Tautulli (`http://tautulli.example.com`, `goodkey`) |
| activity, discover, seerr-title | Tautulli / Seerr screens | menu › Activity, menu › Discover, OK on Saltwater Kings |
| downloads | statistics + the list | Download on a few titles and a season's unwatched episodes, menu › Downloads |
| phone-* | phone: Home, Details, Link Seerr (no Link from phone) | phone emulator, same APK |
| windows-home / windows-player | Klex for Windows: Home with three merged sources / the player's controls | the Linux build of `windows/` at 1280×720 against this rig plus the Jellyfin and Emby rigs, saved straight to `docs/screenshots/` |

`finish.py web-watch-host web-watch-channel windows-home windows-player` makes the site's webp files from
`docs/screenshots/` (`FROM_DOCS`).

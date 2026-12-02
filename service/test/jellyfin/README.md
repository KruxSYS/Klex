# Jellyfin test rig (TEST ONLY)

A Jellyfin server with a generated library, for the app's Jellyfin checks (TV emulator) and the sync
server's Jellyfin tests. It is never part of `compose.yaml` or a deploy.

```
docker compose -p jf-rig -f service/test/jellyfin/compose.jellyfin.yaml up -d --wait   # ~2 min first time
docker logs jf-rig-setup-1                                                             # "scan done: 54 movies, 6 episodes"
node service/test/jellyfin/probe.mjs http://dind:8096                                  # every endpoint Klex uses
docker compose -p jf-rig -f service/test/jellyfin/compose.jellyfin.yaml down -v
```

Pass `-p jf-rig`: the pipeline sets `COMPOSE_PROJECT_NAME`, which would otherwise win over the file's
`name:`. `JELLYFIN_IMAGE=jellyfin/jellyfin:10.10.7` (or `:12.4`) runs the same rig on another version.

| Service | What it does |
|---|---|
| `media` | `make-media.sh` in the Jellyfin image (its jellyfin-ffmpeg): "Test Pattern One" (H.264/AAC mp4 + `.en.srt`), "Test Pattern Two" (HEVC/AC3 5.1 mkv with an embedded subrip track), 52 four-second titles "Alpha Signal 1" … "Zulu Signal 2" (one is "The Mike Signal", sorted under M) so the grid pages and A–Z has letters, and "Test Show" S01–S02 × 3 one-minute episodes with `.en.srt` sidecars. Local `.nfo` metadata (made-up plots, genres, ratings, cast) and generated posters/backdrops/thumbs. Nothing downloaded. |
| `jellyfin` | the server, on `dind:8096`, healthcheck `/health`. |
| `setup` | `setup.mjs`: finishes the startup wizard (admin `klexadmin` / `admin-pass-123`), names the server "Klex Test Jellyfin", turns Quick Connect on, sets `MinResumeDurationSeconds` to 10 (the default 300 never keeps a resume point for clips this short), adds the non-admin `viewer` / `viewer-pass-123`, and the Movies / Shows libraries with every internet metadata fetcher off. Waits for the scan. |

The credentials are fake rig values (override with `JF_ADMIN_USER` / `JF_ADMIN_PASSWORD` etc.).

## Quick Connect from a script

`qc-approve.mjs <url> <code>` approves a code shown on the TV as the admin (what a user does in
Jellyfin's web UI under Quick Connect):

```
node service/test/jellyfin/qc-approve.mjs http://dind:8096 123456
```

## The TV emulator

The pipeline's TV emulator can't resolve `dind`; relay the port on the worker's android-network address
(second `hostname -I`) and type that address into Klex's server field:

```
python3 -I analysis/tools/tcprelay.py <worker-ip> 8096 dind 8096 &
```

## What the probe found (2026-12-02)

Checked on 10.10.7, 10.11.11 and 12.4:
- `Authorization: MediaBrowser Client=…, Device=…, DeviceId=…, Version=…, Token="…"` works on all three; `X-Emby-Token` is refused (401) on 12.4.
- A new sign-in from the same `DeviceId` revokes that device's previous token.
- `TranscodingUrl` carries the token as `api_key` (10.10) or `ApiKey` (10.11+); with it removed, the playlist works with the header alone.
- `NameLessThan=<L>&Limit=0` → `TotalRecordCount` is the index of the first title of letter L under `SortName` ("The Mike Signal" counts under M).
- Embedded text subtitles come back from PlaybackInfo as `External` with a `DeliveryUrl` when transcoding.
- A stock server has no intro/credits detection, so `/MediaSegments` is empty: Skip Intro on Jellyfin is covered by unit tests only.

# Emby test rig (TEST ONLY)

A throwaway Emby server on the Jellyfin rig's generated library (`../jellyfin/make-media.sh`: 54 movies,
"Test Show" S01–S02 × 3 episodes, NFO metadata, `.en.srt` sidecars). Both rigs read the **same files**, so
the same titles exist on both servers and merge in Klex. Never part of `compose.yaml` or a deploy.

```
docker compose -p jf-rig   -f service/test/jellyfin/compose.jellyfin.yaml up -d media   # the media volume
docker compose -p emby-rig -f service/test/emby/compose.emby.yaml up -d --wait          # 4.10.3.0 on dind:8097
docker compose -p emby-rig -f service/test/emby/compose.emby.yaml logs setup
node service/test/emby/probe.mjs http://dind:8097

# the previous stable line, beside it
EMBY_IMAGE=emby/embyserver:4.9.5.0 EMBY_PORT=8095 docker compose -p emby-rig-49 -f service/test/emby/compose.emby.yaml up -d --wait
node service/test/emby/probe.mjs http://dind:8095

node service/test/emby/capture-fixtures.mjs http://dind:8097 app/src/test/resources/emby   # unit-test fixtures
docker compose -p emby-rig -f service/test/emby/compose.emby.yaml down -v
```

`setup.mjs` finishes the startup wizard (admin `klexadmin`), adds the non-admin `viewer`, the Movies and
Shows libraries (internet metadata and marker detection off; resume threshold 10 s, 1 %) and waits for the
scan. Passwords are rig-only fakes (see the script). The TV emulator reaches the rig through
`analysis/tools/tcprelay.py <worker-ip> 8097 dind 8097`.

## Findings (probe, 2026-12-11: 4.10.3.0 and 4.9.5.0, all checks passed on both)

- **Paths:** the API answers under `/emby/…` and at the bare root. Klex uses `/emby`. `TranscodingUrl` /
  `DirectStreamUrl` are relative to `/emby` (`/videos/78/master.m3u8?…`).
- **Auth:** `X-Emby-Authorization: Emby UserId, Client, Device, DeviceId, Version` + `X-Emby-Token`. Emby
  also accepts `Authorization: MediaBrowser … Token=` and `api_key=`; Klex never puts the token in a URL.
  There is no Quick Connect and no `/Users/Me`.
- **Ids:** Emby item, view and genre ids are small integers (`"104"`); the server id, user id, tokens and
  PlaySessionIds are 32-hex.
- **Tokens:** a new sign-in from the same DeviceId does **not** revoke the old token (Jellyfin does).
  `POST /Sessions/Logout` does.
- **User routes prove nothing:** any valid token may read any `/Users/{id}` and any user-scoped list.
  `/Sessions` with a non-admin token lists only that user's sessions; an admin sees all. The sync verifier
  takes the user from the session of the client's DeviceId.
- **Routes:** `/Users/{uid}/Views`, `/Users/{uid}/Items` (`ParentId`, `Recursive`, `IncludeItemTypes`,
  `StartIndex`/`Limit`, `SortBy`/`SortOrder`, `Filters=IsUnplayed|IsResumable`, `GenreIds`, `PersonIds`,
  `SearchTerm`, `NameLessThan` = the exact A–Z start), `/Users/{uid}/Items/{id}`, `/Users/{uid}/Items/Resume`,
  `/Users/{uid}/Items/Latest` (a bare array), `/Shows/{id}/Seasons|Episodes`, `/Items/{id}/Similar`,
  `/Genres`, `POST|DELETE /Users/{uid}/PlayedItems/{id}`.
- **Next Up:** the default `/Shows/NextUp` stays empty for a show watched on this account; `LegacyNextUp=true`
  (not in the OpenAPI document) lists the next episode on both versions. Klex sends it.
- **Images:** `/Items/{id}/Images/{type}?tag&maxWidth&maxHeight&quality` (no `fillWidth`), no auth needed.
- **Playback:** `POST /Items/{id}/PlaybackInfo` (+ `IsPlayback`) with a DeviceProfile; a height limit
  (`CodecProfiles` Height ≤ 480) gives `MaxHeight=480` in an HLS `TranscodingUrl` that carries `api_key`.
  With it removed, the master and variant playlists answer with the header; segments only need the
  PlaySessionId. Direct: `/Videos/{id}/stream?static=true&MediaSourceId&PlaySessionId` (206).
  HDR conditions use `VideoRange` / `VideoBitDepth` (no `VideoRangeType`).
- **Subtitles:** `/Videos/{id}/{msId}/Subtitles/{index}/Stream.{srt|vtt}` (no `/0/` segment).
- **Reports:** `/Sessions/Playing`, `/Progress`, `/Stopped` (204), `DELETE /Videos/ActiveEncodings`
  (204). A Stopped report writes `PlaybackPositionTicks` and `LastPlayedDate`; resume is kept from 10 s here
  (the library's `MinResumeDurationSeconds`).
- **Markers:** no `/MediaSegments`. Intro/credits come as `Chapters[].MarkerType` (`IntroStart`,
  `IntroEnd`, `CreditsStart`); a stock rig has none (marker detection off, and clips have no intros), so
  Skip Intro on Emby is covered by unit tests only.

# Klex service

The live side of Klex, hosted at **klex.kruxsys.com** as one Docker Compose stack (`compose.yaml` in the repository root):

| Part | Where | What it does |
|---|---|---|
| Landing site | `service/web/site/` | The product page (MOD/05), `/download`, `/privacy`, `/changelog` |
| Web player | `service/web/player/` | Watch with Android TVs and other browsers at `/player/`; the **Live channels** manager for Plex server owners |
| Sync server | `service/sync/` | The watch-party WebSocket server (`wss://klex.kruxsys.com`), scoped by Plex server; runs the live channels |
| APK downloads | `service/web/release/` (in git, baked into the `web` image) | `klex-<version>.apk`, `latest.json`, `_meta.html`; the image links `klex-latest.apk` to the current file |

## Services

| Service | Image | Notes |
|---|---|---|
| `web` (entry, port 8080) | `nginxinc/nginx-unprivileged:1.30.6-alpine`, uid 101 | Static site, player and the published release (all inside the image, nothing mounted), proxies WebSocket upgrades and `/healthz` to `sync`. Starts after `sync` is healthy. |
| `sync` | `node:24.22.3-bookworm-slim` (multi-stage, `npm ci --omit=dev`), uid 1000 | Port 8765 on the compose network only. Data in the named volume `sync-data` at `/data`. Health: `GET /health`. |

Both run read-only with `/tmp` as tmpfs, all capabilities dropped and `no-new-privileges`. Neither publishes a host port; ai-pipe publishes `web` (`service.json`).

## Routing (nginx in `web`)

| Path | Goes to |
|---|---|
| `/` with `Upgrade: websocket` | the sync server, so `wss://klex.kruxsys.com` works as written |
| `/ws` | the sync server (explicit alias) |
| `/` | landing page |
| `/player/` (`/player` redirects) | web player |
| `/download` | download page: version, size, SHA-256 and minimum Android, from `/downloads/_meta.html` (from `service/web/release/`) |
| `/downloads/klex-<version>.apk`, `/downloads/klex-latest.apk`, `/downloads/latest.json` | the published APK and its metadata. The short link on the site, `kruxsys.com/klex.apk`, redirects to `klex-latest.apk`; it is set up on kruxsys.com, not here |
| `/privacy`, `/changelog` | pages |
| `/healthz` | `sync`'s `/health`, so the health check covers both services |

WebSocket proxying uses HTTP/1.1 upgrade, a 120 s read timeout (the sync server pings every 15 s) and no buffering. nginx takes the client address from `X-Forwarded-For` (trusted from private ranges) and forwards it to `sync` as a single `X-Forwarded-For` value (never the client's own header, which would let anyone pick an address and dodge the per-address limits), plus `X-Forwarded-Proto` and `-Host`. `sync` reads the last entry.

## Reverse proxy and TLS

The stack speaks plain HTTP and WS on port 8080. TLS is terminated by the reverse proxy in front of it. That proxy must:

- pass WebSocket upgrades on **`/`** and `/ws` (`Upgrade` / `Connection: upgrade`, HTTP/1.1), with a read timeout well above 30 s (an idle room gets a ping every 15 s);
- set `X-Forwarded-For`, `X-Forwarded-Proto: https` and `X-Forwarded-Host: klex.kruxsys.com` (or pass the `Host` header through).

The player derives its server address from the page (`wss://<host>/` on https). The app's default is `wss://klex.kruxsys.com`.

## Configuration (`.env`)

Copy `.env.example` to `.env` (git-ignored). Every variable has a safe default, so an empty `.env` works. **No secrets are needed: Klex holds no Plex token of its own.**

| Variable | Default | Meaning |
|---|---|---|
| `ALLOWED_ORIGINS` | `https://klex.kruxsys.com` | Browser Origins allowed to open the WebSocket, besides the site's own host (always allowed). Native apps send no Origin and are allowed; the Plex check still applies to them. Comma-separated. |
| `LOG_LEVEL` | `info` | `quiet`, `info` or `debug`. Tokens are never logged at any level, and chat text isn't logged either. |
| `MAX_CHANNELS_PER_SERVER` | `5` | Live channels per Plex server |
| `MAX_ITEMS_PER_CHANNEL` | `500` | Movies or episodes per channel |
| `MAX_SERVERS_PER_ACCOUNT` | `10` | Plex servers one account may run channels on |
| `CHANNEL_MANAGERS` | `shared` | `shared` (default since 2.1.1): a server's owner **and** everyone it is shared with manage its channels. `owner`: only the owner; the player then lists shared servers greyed out with "Only the server owner can add channels". |
| `CHANNEL_PREFIX` | `📺` | Put in front of channel names in room lists; blank for none |
| `AUTH_TTL_MS` | `300000` | How long a verified token's server list is cached in memory before it is checked again |
| `AUTH_TIMEOUT_MS` | `15000` | A connection that hasn't sent `auth` by then is closed (4008); one whose sign-in is still being checked gets up to 45 s more |
| `AUTH_RATE_PER_MIN` | `30` | plex.tv checks per client address per minute (each connection may also try 5 per minute) |
| `PLEX_TIMEOUT_MS` | `8000` | Timeout for each plex.tv request |
| `JELLYFIN_AUTH` | `on` | Accept Jellyfin sign-ins (`auth {kind:"jellyfin"}`); `off` answers them `AUTH_FAILED` "Jellyfin sign-in is turned off on this sync server." |
| `JELLYFIN_PRIVATE_HOSTS` | `off` | Let the Jellyfin check reach private (RFC 1918), CGNAT and ULA addresses. Keep it off on a public server; turn it on for a sync server on your home network whose Jellyfin has a private address (the sync server can then reach other machines on that network). Loopback and link-local are always refused. |
| `JELLYFIN_AUTH_RATE_PER_MIN` | `10` | Jellyfin checks per client address per minute (on top of `AUTH_RATE_PER_MIN`) |
| `JELLYFIN_TIMEOUT_MS` | `5000` | Timeout for each request of a Jellyfin check; the whole check may take twice as long |
| `EMBY_AUTH` | `on` | Accept Emby sign-ins (`auth {kind:"emby"}`, Klex 2.7.0); `off` answers them `AUTH_FAILED` "Emby sign-in is turned off on this sync server." |
| `EMBY_PRIVATE_HOSTS` | `off` | As `JELLYFIN_PRIVATE_HOSTS`, for the Emby check. Keep it off on a public server; loopback and link-local are always refused. |
| `EMBY_AUTH_RATE_PER_MIN` | `10` | Emby checks per client address per minute (on top of `AUTH_RATE_PER_MIN`) |
| `EMBY_TIMEOUT_MS` | `5000` | As `JELLYFIN_TIMEOUT_MS`, for the Emby check |
| `MEDIABROWSER_TARGET_PER_MIN` | `120` | Checks sent to one Jellyfin/Emby server per minute, whoever asks, so the sync server can't be used to flood it |
| `MEDIABROWSER_MATCH` | `address` | Who shares rooms on a Jellyfin/Emby server: `address` = people who signed in to it at the same address; `id` = everyone whose server gives the same id (only for a private sync server whose users trust each other, see Security) |
| `MAX_ROOMS` / `MAX_CLIENTS_PER_ROOM` | `200` / `50` | Room limits |
| `MAX_ROOMS_PER_ACCOUNT` / `MAX_ROOMS_PER_IP` | `3` / `5` | Open rooms one Plex account / one client address may host (channels don't count) |
| `HOST_RATE_PER_MIN` | `10` | New rooms per account and per client address per minute |
| `MAX_CONNS` | `2000` | Open connections in all; further ones get HTTP 503 |
| `MAX_CONNS_PER_IP` / `CONN_RATE_PER_MIN` | `20` / `30` | Open connections, and new connections per minute, per client address. For every per-address limit an IPv6 /64 counts as one address, and a /48 may hold five times as much |
| `CHANNEL_RATE_PER_MIN` | `30` | `channel*` messages per account per minute (bursts of 15), since one answer can be over a megabyte |
| `MAX_CHANNELS` / `MAX_CHANNEL_DATA_BYTES` | `500` / `33554432` | All stored live channels together: their number and size |
| `MSG_RATE_PER_SEC` / `MSG_BURST` | `20` / `60` | Message rate per client address (token bucket) |
| `MAX_MSG_BYTES` / `MAX_CHANNEL_MSG_BYTES` | `16384` / `262144` | Size limits: every message / `channelSave` |
| `ROOM_IDLE_MS` | `600000` | A room without a host is closed after this |
| `HEARTBEAT_MS` / `HEARTBEAT_MISSES` | `15000` / `2` | WebSocket pings; a peer missing this many is dropped |
| `TICK_MS` | `1000` | Sync broadcast interval |

`compose.yaml` sets `DATA_DIR=/data`, `PORT=8765` and `TRUST_PROXY=1`, the last because only `web` can reach `sync`. `KLEX_TEST_MODE` and `PLEX_TV_BASE_URL` exist only for the tests and the mock stack (`KLEX_TEST_MODE` also lets the Jellyfin check reach loopback, for the tests' mock). Never set them in production.

## Security

What the public server defends against, and where. The checks are in `sync/test/hardening.test.js`.

- **Floods.** nginx limits each address to 30 requests a second (bursts of 150), 2 WebSocket openings a second (bursts of 30) and 60 connections, with short timeouts and a 16 KB body limit (`web/nginx/nginx.conf`, `default.conf`). `sync` adds `MAX_CONNS`, the per-address and per-account limits above, a cap on messages waiting for a sign-in (64 messages or 512 KB, then 4009), on message fragments, and on data queued for a client that doesn't read: it misses updates over 512 KB and is dropped after 20 s. `compose.yaml` limits each container to 1 CPU, 1 GB and a number of processes.
- **Volumetric attacks** have to be stopped before they reach this machine, by the proxy in front (Cloudflare for klex.kruxsys.com). Only that proxy should be able to reach the service's port. Self-hosting behind a proxy: the Jellyfin/Emby checks leave from this machine, so route the container's outgoing traffic through a VPN if its address should stay private.
- **Downloads** with a query string are redirected to the plain address, or each made-up query would bypass the proxy's cache and fetch the whole APK from here.
- **Other people's rooms.** plex.tv vouches for Plex server ids. A Jellyfin or Emby server only states its own id, which is public, so those rooms are shared by id **and address** (`MEDIABROWSER_MATCH`): everyone in a room must use the same address for the server.
- **What viewers receive.** Only known fields of the host's `media` and `source` are passed on, checked and capped (`sync/src/domain/media.js`). Names and chat lose control and direction-changing characters.
- **Outgoing checks** (`sync/src/mediabrowser/verify.js`) reach only public addresses and no well-known non-web ports, follow no redirects, and are capped in number, size and time. A token goes only to plex.tv or to the server it belongs to.
- **Logs** hold no tokens and no chat at any level; control characters in names can't forge a line. `/healthz` says only that the service is up. `PLEX OWNER MISMATCH` in the log means two accounts name different owners for one Plex server id: worth a look.
- **Nothing from other sites.** The player's hls.js and dash.js are in `web/player/vendor/` (versions, hashes and how to update: its README), and the page's Content-Security-Policy allows scripts from this site only.

## Who sees what (Plex verification)

1. A connection sends `{t:"auth", token}` with the viewer's Plex token: the account token, or a Plex Home user's.
2. The server calls `plex.tv/api/v2/user` and `plex.tv/api/v2/resources` with it. It keeps, **in memory only** and for `AUTH_TTL_MS`, the account id and the set of Plex servers (machineIdentifier, name, owned) the account can reach. The cache key is a salted hash. The token is never written to disk, never logged and never sent anywhere but plex.tv.
3. Every room and channel belongs to exactly one Plex server:
   - a host room to the server in its `hello` (or its first `state`), which must be one of the host's servers;
   - a channel to the server it was built from.
4. `hosts` lists, joins, `peer`, `clients`, `sync` and chat reach only connections whose verified servers include that room's server. Nobody gets the full list. Without auth, the list is empty and comes with `AUTH_REQUIRED`.

## Jellyfin verification (Klex 2.5.0)

The Android app can use a Jellyfin server instead of Plex, and its rooms work the same way:

1. The app sends `{t:"auth", kind:"jellyfin", url, token}`: its Jellyfin server's address and access token. A missing `kind` is Plex, exactly as before, so older apps and the web player are unaffected.
2. The sync server calls that server's `GET /System/Info` and `GET /Users/Me` with `Authorization: MediaBrowser Token="…"`. The result is **one** server, `jf:<ServerId>` (the id comes from the server's reply, never from the client, and the `jf:` prefix keeps it apart from every Plex machineIdentifier), the account `jf:<ServerId>:<UserId>`, and `owned` = the user is a Jellyfin administrator. It is cached and re-checked like Plex's (`AUTH_TTL_MS`). A 401 is `AUTH_FAILED`; anything else (unreachable, refused, redirected, too large, timed out) is `AUTH_UNAVAILABLE` with "Watch together needs your Jellyfin server to be reachable from the Klex sync server, or a self-hosted sync server on your network."
3. The fetch goes to an address a client chose, so it is narrow (`src/mediabrowser/verify.js`, shared with Emby): http/https only, no credentials in the URL, every resolved address checked and the connection made to a checked one (DNS can't switch it), private addresses only with `JELLYFIN_PRIVATE_HOSTS=on`, loopback and link-local never, no redirects followed, `JELLYFIN_TIMEOUT_MS` per request and twice that for the whole check, replies capped at 64 KB, `JELLYFIN_AUTH_RATE_PER_MIN` per client address. The token is never logged or stored; logs name the host only.
4. Rooms on `jf:` servers are visible only to people verified on that Jellyfin server at the same address (`MEDIABROWSER_MATCH`); Plex and Jellyfin peers never see each other's rooms. Live channels are Plex-only: `channel*` messages for a `jf:` server are refused with `NOT_MANAGER` "Live channels are only available for Plex servers."

**Reachability.** The sync server has to reach the Jellyfin server itself. The public klex.kruxsys.com can't check a Jellyfin that is only on someone's home network (or is on a private address, which it refuses by default), so watching together with such a server needs either a Jellyfin reachable from the internet (e.g. behind a reverse proxy with https) or a self-hosted Klex sync server on the same network with `JELLYFIN_PRIVATE_HOSTS=on`, set in the app under *Settings › Watch party › Sync server*.

## Emby verification and several sources (Klex 2.7.0)

- **Emby:** `{t:"auth", kind:"emby", url, token, userId, deviceId}`. The same verifier and the same limits as Jellyfin (`src/mediabrowser/verify.js`, `EMBY_*` settings), with Emby's routes: `GET /emby/System/Info` (server `Id`), `GET /emby/Sessions?DeviceId=<deviceId>` (the user of that device's session: Emby has no `/Users/Me`, any token may read any `/Users/{id}`, and a non-admin token only sees its own sessions), `GET /emby/Users/{UserId}` (name, administrator). The token goes in `X-Emby-Token`. A `userId` the app claims must be the session's. The result is one server `emby:<ServerId>`, account `emby:<ServerId>:<UserId>`. Live channels are Plex-only (`NOT_MANAGER`).
- **Several sources:** `{t:"auth", creds:[{kind, token, url?, userId?, deviceId?}, …]}` (1–6 entries, at most one Plex) is checked in parallel. It succeeds when one is accepted: the peer may use every verified server, its account (room limits, channel ownership) is the first verified entry (the app sends Plex first), and the reply adds `failed:[{i, code, message}]` for the others. On a re-check an entry that can't be reached keeps its last answer; one that is now refused loses only its own servers. A frame without `creds` behaves exactly as before.
- The store is unchanged (rooms aren't stored; channels are never on `jf:` / `emby:` servers). The web player stays Plex-only.

**Reachability** is as for Jellyfin: the public klex.kruxsys.com runs with `JELLYFIN_PRIVATE_HOSTS=off` and `EMBY_PRIVATE_HOSTS=off`, so a server only reachable on a home network needs a self-hosted sync server with the flag on.

## Stored data and backups

Back up **only the `sync-data` volume**: everything else (site, player, the published APK) is in git and in the images, and `service.json` persists nothing else. The only persistent data is `/data/klex.json` in the named volume `sync-data` (`"version": 2`), written atomically, with the previous version kept as `klex.json.bak`. It holds:

- this server's random Plex client identifier;
- the live channels. Each one has: name, group, order, mode, a shuffle seed and start time (`epochMs`), `pausedAt` (set while its creator or the server owner has it paused), its room key, the Plex server's id and name, its **creator's** numeric Plex account id (`creatorAccountId`), and the titles, rating keys, numbers, guids and running times of its items.

It holds **no tokens, no names, no emails and no chat**. Rooms exist only in memory. A creator's display name, shown as "Created by …", is kept in memory only, from that person's own sign-in since the server started.

**Upgrading from version 1 deletes the live channels.** Version 1 channels (before channels belonged to their creator) can't be attributed to anyone, so the first start of this version drops them, once, keeping the server's client identifier, and logs `[store] data v1 -> v2: removed N live channel(s)`. The old file is left as `klex.json.bak` by that first save (until the next change rotates it); copy it out first if you want it. A legacy `krex.json` is treated the same way. Rooms and watch parties are unaffected.

```bash
# back up (project name as ai-pipe runs it, e.g. live-androidplexplayer)
docker run --rm -v live-androidplexplayer_sync-data:/data -v "$PWD":/backup busybox \
  tar czf /backup/klex-data-$(date +%F).tgz -C /data .

# restore (stop sync first)
docker compose stop sync
docker run --rm -v live-androidplexplayer_sync-data:/data -v "$PWD":/backup busybox \
  sh -c 'rm -f /data/* && tar xzf /backup/klex-data-YYYY-MM-DD.tgz -C /data && chown -R 1000:1000 /data'
docker compose start sync
```

## Publishing a new APK

```bash
bash ./gradlew assembleRelease     # signed with the release key from ~/.gradle/gradle.properties
service/web/publish-apk.sh app/build/outputs/apk/release/app-release.apk --notes "What changed, in a sentence or two"
#   or: --notes-file notes.txt   (optional; plain text, cut to 500 characters)
git add service/web/release && git commit -m "Release <version>"
# then deploy (ai-pipe: propose the update; or `docker compose up -d --build web`)
```

The script:

- refuses unsigned and debug-signed APKs;
- writes `service/web/release/klex-<version>.apk` and **removes any other `klex-*.apk` there** (only the current version stays in the tree);
- writes `latest.json` (fields below) and the `_meta.html` fragment that `/download` shows;
- copies the APK to `dist/`.

### The update feed (`/downloads/latest.json`)

`latest.json` is also the feed of the app's in-app updater (Klex 2.6.0 and later, `app/.../update/`): the app reads it once a day and from Settings › Check for updates, with a plain GET (only the Klex User-Agent). nginx serves it with `Cache-Control: no-cache` and CORS `*`. Fields:

| Field | Meaning |
|---|---|
| `name`, `label` | "Klex for Android TV", the APK's label |
| `version`, `versionCode` | the APK's versionName and versionCode; the app offers an update only when `versionCode` is higher than its own |
| `file`, `url`, `latestUrl` | `klex-<version>.apk`, its path `/downloads/klex-<version>.apk` (relative: the app resolves it against the feed's address), and the `klex-latest.apk` link |
| `sizeBytes`, `sha256` | the APK's size and SHA-256 (hex); the app refuses a download that doesn't match either, and an APK signed with another key |
| `minSdk`, `minAndroid` | the APK's minSdkVersion and its Android name; devices below it aren't offered the update |
| `publishedAt` | UTC time of publishing |
| `notes` | optional: the `--notes` / `--notes-file` text (plain, ≤ 500 characters), shown in the app's update offer; absent when none was given |

Keep these names and meanings: installed apps read them. New fields may be added (the app ignores unknown ones).

`service/web/release/` is tracked in git because a deploy is a git export: an APK that isn't committed never reaches the site (that is why 2.1.0 showed "No Android build has been published yet" on the live site). `service/web/Dockerfile` copies the folder to `/srv/downloads` and links `klex-latest.apk` to the file named in `latest.json`. Nothing is mounted and nothing needs to persist between deploys. With an empty folder `/download` says no build has been published yet. Each release adds one APK (~21 MB) to the git history.

### The Windows feed (`/downloads/latest-windows.json`)

Klex for Windows (`windows/`) reads its own feed; **`latest.json` is unchanged** and stays the Android feed. Both are served by the same nginx rule (`Cache-Control: no-cache`, CORS `*`, `application/json`). The files are under `/downloads/windows/` (`.exe` as `application/vnd.microsoft.portable-executable`, `.zip` as `application/zip`, both `attachment` + `no-cache`). Fields (exactly these, plus optional `notes`):

| Field | Meaning |
|---|---|
| `name` | "Klex for Windows" |
| `version` | semver (`1.0.0`); the app offers an update only when it is newer than its own |
| `file`, `url`, `latestUrl` | `Klex-<version>-setup.exe`, its path `/downloads/windows/Klex-<version>-setup.exe` (relative: resolved against the feed; https only), and the `Klex-latest-setup.exe` link |
| `sizeBytes`, `sha256` | the installer's size and SHA-256 (hex) |
| `signature` | base64 **ed25519** signature of the installer's bytes, made with the update key; the app verifies it with the public key built into it (`windows/klex-core/src/update/pubkey.bin`) |
| `minWindows` | lowest Windows version, `10.0.<build>` (`10.0.17763` = Windows 10 1809) |
| `publishedAt` | UTC time of publishing |
| `notes` | optional `--notes` / `--notes-file` text (≤ 500 characters), shown in the offer |

**Klex 1.0.0 reads the feed at `/downloads/windows/latest-windows.json`** (a path mix-up in that build); `release/windows/latest-windows.json` is a symlink to the feed, made by `publish-windows.sh`, so both paths serve the same file. Keep it: installed 1.0.0 copies find their updates there. From 1.0.1 the app reads `/downloads/latest-windows.json`.

The app checks a downloaded installer in this order and refuses it at the first failure: size, SHA-256, signature, then version. Keep these names: installed apps read them.

## Publishing Klex for Windows

```bash
windows/package.sh                  # out/Klex-<v>-setup.exe + out/Klex-<v>-windows-x64.zip (libmpv-2.dll checked against mpv.lock)
service/web/publish-windows.sh --notes "What changed"
git add service/web/release && git commit -m "Klex for Windows <version>"
# then deploy (ai-pipe: propose the update)
```

`publish-windows.sh` refuses a key that isn't the one built into the app, signs the installer with **`~/keys/klex-windows-update.key`** (or `$KLEX_UPDATE_KEY`; `openssl pkeyutl -sign -rawin`, never printed), keeps only the current version in `service/web/release/windows/` (plus `Klex-latest-*` symlinks, which git and the image keep), writes `release/latest-windows.json` and `release/windows/_meta.html` (the `/download` page's Windows card; before a release exists it shows "not published yet"), copies both files to `dist/`, and then **checks its own output**: the field set, size, SHA-256 and the signature against the app's public key; any mismatch fails the script. The files are baked into the image with the rest of `release/` (no Dockerfile change, nothing mounted). Each Windows release adds ~104 MB (installer + zip) to the git history.

**The update key** is an ed25519 key made once by `windows/keys.sh` (which writes only the public half into the source tree). Losing it means installed copies can't verify further updates until users install a build with a new key by hand; a leaked key lets someone sign installers Klex would accept. Keep an offline copy, and never commit or print it.

## Live channels

In the web player, a Plex server owner (and, with `CHANNEL_MANAGERS=shared`, the default, anyone the server is shared with) opens **Live channels**, then:

- picks the server;
- creates a channel: a name, a group heading, in order or shuffled, and content from their own library (whole shows, seasons, movies, collections or playlists);
- reorders channels with ↑/↓;
- on the channels they may run: pauses, plays or skips them, edits and deletes them.

**A channel belongs to whoever made it.** Each row says "Created by you" or "Created by <name>". Only the channel's **creator** or the **Plex server's owner** can edit, delete, pause, play or skip it; everyone else sees it read-only (and may still reorder the list). The server enforces this (`NOT_CHANNEL_OWNER`).

The browser reads the library from the owner's Plex server and sends the sync server only item metadata, never a token.

Each channel runs as an AutoHost room (`isAutoHost`, `channel {group, order}` in `hosts`). The position comes from a deterministic schedule, `service/sync/src/channels/schedule.js`:

- the start time and the running times give the item and the offset;
- the list loops;
- shuffle uses a seeded order per pass.

So every viewer lands on the same item at the same second, after restarts too. Viewers play the item from their own access to that Plex server.

**Live control.** The creator or the server owner can pause, play and skip a channel, from its row in the manager or from the player while watching it (play/pause and a Skip button next to it). Every viewer follows within about a second, in the web player and in the Android TV app. Pause freezes the schedule (`pausedAt`), play shifts its start time by the pause, and skip moves it on to the next item's start; all three are saved, so a restart keeps them. Nobody can seek a channel, and other viewers' play/pause are refused with "This is a live channel…". Renaming or regrouping a channel keeps it running; changing its content starts it again from the top (and un-pauses it).

**Schedule tab.** Watching a channel opens the player's **Schedule** tab (beside Viewers and Chat): the item on now with its progress, then what comes next with local start times (up to 50 items or 24 hours), and a Paused badge while paused. It comes from the `schedule` message (`channelSchedule {key}` asks for it).

## Tests

```bash
cd service/sync && npm ci
node --test test/*.test.js     # 148 tests: scoping, channels and their rights, schedule, store, controls, sync, Jellyfin/Emby checks, hardening
npm run smoke                  # a host and two clients over a real server (plex.tv mocked)
node --test service/test/schedule-format.test.mjs   # (from the repo root) the player's Schedule rows: S01E02 labels, durations

# The whole stack with plex.tv mocked (TEST ONLY), then the scripted two-client check over nginx:
docker compose -f compose.yaml -f service/test/compose.mock.yaml up -d --build
node service/test/two-clients.mjs ws://<docker-host>:8899/
# The web player in Chromium against that stack (plex.tv and the Plex servers answered by Playwright):
NODE_PATH=$(npm root -g)/@playwright/mcp/node_modules node service/test/player-flow.mjs http://<docker-host>:8899 /tmp/shots
# A native-app-style WebSocket check (no Origin, OkHttp's User-Agent): welcome, then an auth reply.
NODE_PATH=service/sync/node_modules node service/test/ws-probe.mjs ws://<host>:<port>/ ws://<host>:<port>/ws
docker compose -f compose.yaml -f service/test/compose.mock.yaml down -v
```

The mock (`service/sync/test/helpers/plexmock.js`) has six fake accounts: alice owns server X, bob owns server Y, carol and frank are shared users of X, dave owns X and has Y shared with him, and erin owns X and Z (Z listed twice by plex.tv, once only by `machineIdentifier`). Their tokens are `alice-token-0001`, `bob-token-000002`, `carol-token-0003`, `dave-token-00004`, `erin-token-00005` and `frank-token-0006`.

`player-flow.mjs` checks that the page has no `<video>` before a room is hosted or joined and after Leave room, plays a generated test pattern as host, follows it from a second account, and creates live channels on both of dave's and both of erin's servers (`EXPECT_MANAGERS=owner` when `sync` runs with `CHANNEL_MANAGERS=owner`: dave's shared server must then be greyed out). Its channel-rights part (`FLOW_ONLY=rights`) has carol (shared) make a channel, frank (shared) see it read-only and watch it on the Schedule tab, and alice (the owner) pause it (frank's player pauses) and skip it (both move on); screenshots go to `<shots>/channels-v2/`. `FLOW_ONLY=upgrade` checks the owner's empty manager after starting `sync` on a version 1 `klex.json` (seed one into the `sync-data` volume while `sync` is stopped).

These browser checks need the mock stack: the staging stack verifies tokens with the real plex.tv, so the test accounts can't sign in there.

## Troubleshooting

**The TV app says "Can't reach the sync server (wss://krex.kruxsys.com): Can't find krex.kruxsys.com (DNS lookup failed)".** That is 2.1.0/2.1.1, which were named "Krex" by mistake and default to a domain that never existed. Install 2.1.2 or later: it uses `wss://klex.kruxsys.com` and resets a stored `krex.kruxsys.com` address once. For any other "DNS lookup failed", check that the name resolves (Cloudflare) and that the proxy in front of the `web` entry passes WebSocket upgrades (Cloudflare does by default). A TV can always use the LAN address in **Settings › Watch party › Sync server** (`ws://<host-ip>:<port>`).

Other reasons the app now shows: `HTTP <status> from <host>` (the handshake was refused: 403 = a browser Origin not allowed, 404 = not a sync server at that address, 502–504 = the proxy can't reach `web`), `TLS error with <host>`, `Connection to <host> refused or unreachable`, `Timed out reaching <host>` and `closed <code>` (4008 = no `auth` in time, 4009 = rate limited). `adb logcat -s PlexSyncWS` shows `WS connecting to <url>`, `WS open`, `auth ok=…` and the same failure text.

## Wire contract

See [`sync/README.md`](sync/README.md#wire-contract). Every outgoing shape is built in `sync/src/ws/protocol.js`. The Android app (`app/.../sync/SyncProtocol.kt`) and the player (`web/player/js/ws.js`, `sync.js`) parse them by hand, so a change there needs all three.

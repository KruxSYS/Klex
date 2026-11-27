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
| `/downloads/klex-<version>.apk`, `/downloads/klex-latest.apk`, `/downloads/latest.json` | the published APK and its metadata |
| `/privacy`, `/changelog` | pages |
| `/healthz` | `sync`'s `/health`, so the health check covers both services |

WebSocket proxying uses HTTP/1.1 upgrade, 1-hour read/send timeouts and no buffering. nginx takes the client address from `X-Forwarded-For` (trusted from private ranges) and forwards it to `sync` as a single `X-Forwarded-For` value (never the client's own header, which would let anyone pick an address and dodge the per-address limits), plus `X-Forwarded-Proto` and `-Host`. `sync` reads the last entry.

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
| `AUTH_TIMEOUT_MS` | `60000` | A connection that hasn't sent `auth` by then is closed (4008) |
| `AUTH_RATE_PER_MIN` | `30` | plex.tv checks per client address per minute (each connection may also try 5 per minute) |
| `PLEX_TIMEOUT_MS` | `8000` | Timeout for each plex.tv request |
| `MAX_ROOMS` / `MAX_CLIENTS_PER_ROOM` | `200` / `50` | Room limits |
| `MAX_ROOMS_PER_ACCOUNT` / `MAX_ROOMS_PER_IP` | `3` / `5` | Open rooms one Plex account / one client address may host (channels don't count) |
| `HOST_RATE_PER_MIN` | `10` | New rooms per account and per client address per minute |
| `MAX_CONNS_PER_IP` / `CONN_RATE_PER_MIN` | `20` / `30` | Open connections, and new connections per minute, per client address |
| `MSG_RATE_PER_SEC` / `MSG_BURST` | `20` / `60` | Message rate per client address (token bucket) |
| `MAX_MSG_BYTES` / `MAX_CHANNEL_MSG_BYTES` | `16384` / `262144` | Size limits: every message / `channelSave` |
| `ROOM_IDLE_MS` | `600000` | A room without a host is closed after this |
| `HEARTBEAT_MS` / `HEARTBEAT_MISSES` | `15000` / `2` | WebSocket pings; a peer missing this many is dropped |
| `TICK_MS` | `1000` | Sync broadcast interval |

`compose.yaml` sets `DATA_DIR=/data`, `PORT=8765` and `TRUST_PROXY=1`, the last because only `web` can reach `sync`. `KLEX_TEST_MODE` and `PLEX_TV_BASE_URL` exist only for the tests and the mock stack. Never set them in production.

## Who sees what (Plex verification)

1. A connection sends `{t:"auth", token}` with the viewer's Plex token: the account token, or a Plex Home user's.
2. The server calls `plex.tv/api/v2/user` and `plex.tv/api/v2/resources` with it. It keeps, **in memory only** and for `AUTH_TTL_MS`, the account id and the set of Plex servers (machineIdentifier, name, owned) the account can reach. The cache key is a salted hash. The token is never written to disk, never logged and never sent anywhere but plex.tv.
3. Every room and channel belongs to exactly one Plex server:
   - a host room to the server in its `hello` (or its first `state`), which must be one of the host's servers;
   - a channel to the server it was built from.
4. `hosts` lists, joins, `peer`, `clients`, `sync` and chat reach only connections whose verified servers include that room's server. Nobody gets the full list. Without auth, the list is empty and comes with `AUTH_REQUIRED`.

## Stored data and backups

Back up **only the `sync-data` volume**: everything else (site, player, the published APK) is in git and in the images, and `service.json` persists nothing else. The only persistent data is `/data/klex.json` in the named volume `sync-data`, written atomically, with the previous version kept as `klex.json.bak`. It holds:

- this server's random Plex client identifier;
- the live channels. Each one has: name, group, order, mode, a shuffle seed and start time, its room key, the Plex server's id and name, the owner's numeric Plex account id, and the titles, rating keys, numbers, guids and running times of its items.

It holds **no tokens, no names, no emails and no chat**. Rooms exist only in memory.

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
service/web/publish-apk.sh app/build/outputs/apk/release/app-release.apk
git add service/web/release && git commit -m "Release <version>"
# then deploy (ai-pipe: propose the update; or `docker compose up -d --build web`)
```

The script:

- refuses unsigned and debug-signed APKs;
- writes `service/web/release/klex-<version>.apk` and **removes any other `klex-*.apk` there** (only the current version stays in the tree);
- writes `latest.json` (`version`, `versionCode`, `file`, `sizeBytes`, `sha256`, `minSdk`, `minAndroid`, `publishedAt`) and the `_meta.html` fragment that `/download` shows;
- copies the APK to `dist/`.

`service/web/release/` is tracked in git because a deploy is a git export: an APK that isn't committed never reaches the site (that is why 2.1.0 showed "No Android build has been published yet" on the live site). `service/web/Dockerfile` copies the folder to `/srv/downloads` and links `klex-latest.apk` to the file named in `latest.json`. Nothing is mounted and nothing needs to persist between deploys. With an empty folder `/download` says no build has been published yet. Each release adds one APK (~21 MB) to the git history.

## Live channels

In the web player, a Plex server owner opens **Live channels**, then:

- picks the server;
- creates a channel: a name, a group heading, in order or shuffled, and content from their own library (whole shows, seasons, movies, collections or playlists);
- reorders channels with ↑/↓, or edits and deletes them.

The browser reads the library from the owner's Plex server and sends the sync server only item metadata, never a token.

Each channel runs as an AutoHost room (`isAutoHost`, `channel {group, order}` in `hosts`). The position comes from a deterministic schedule, `service/sync/src/channels/schedule.js`:

- the start time and the running times give the item and the offset;
- the list loops;
- shuffle uses a seeded order per pass.

So every viewer lands on the same item at the same second, after restarts too. Viewers play the item from their own access to that Plex server, and nobody can pause or seek a channel for the others. Renaming or regrouping a channel keeps it running; changing its content starts it again from the top.

## Tests

```bash
cd service/sync && npm ci
node --test test/*.test.js     # 72 tests: scoping, channels on several servers, schedule, channels, store, controls, sync
npm run smoke                  # a host and two clients over a real server (plex.tv mocked)

# The whole stack with plex.tv mocked (TEST ONLY), then the scripted two-client check over nginx:
docker compose -f compose.yaml -f service/test/compose.mock.yaml up -d --build
node service/test/two-clients.mjs ws://<docker-host>:8899/
# The web player in Chromium against that stack (plex.tv and the Plex servers answered by Playwright):
NODE_PATH=$(npm root -g)/@playwright/mcp/node_modules node service/test/player-flow.mjs http://<docker-host>:8899 /tmp/shots
# A native-app-style WebSocket check (no Origin, OkHttp's User-Agent): welcome, then an auth reply.
NODE_PATH=service/sync/node_modules node service/test/ws-probe.mjs ws://<host>:<port>/ ws://<host>:<port>/ws
docker compose -f compose.yaml -f service/test/compose.mock.yaml down -v
```

The mock (`service/sync/test/helpers/plexmock.js`) has five fake accounts: alice owns server X, bob owns server Y, carol is a shared user of X, dave owns X and has Y shared with him, and erin owns X and Z (Z listed twice by plex.tv, once only by `machineIdentifier`). Their tokens are `alice-token-0001`, `bob-token-000002`, `carol-token-0003`, `dave-token-00004` and `erin-token-00005`.

`player-flow.mjs` checks that the page has no `<video>` before a room is hosted or joined and after Leave room, plays a generated test pattern as host, follows it from a second account, and creates live channels on both of dave's and both of erin's servers (`EXPECT_MANAGERS=owner` when `sync` runs with `CHANNEL_MANAGERS=owner`: dave's shared server must then be greyed out).

## Troubleshooting

**The TV app says "Can't reach the sync server (wss://krex.kruxsys.com): Can't find krex.kruxsys.com (DNS lookup failed)".** That is 2.1.0/2.1.1, which were named "Krex" by mistake and default to a domain that never existed. Install 2.1.2 or later: it uses `wss://klex.kruxsys.com` and resets a stored `krex.kruxsys.com` address once. For any other "DNS lookup failed", check that the name resolves (Cloudflare) and that the proxy in front of the `web` entry passes WebSocket upgrades (Cloudflare does by default). A TV can always use the LAN address in **Settings › Watch party › Sync server** (`ws://<host-ip>:<port>`).

Other reasons the app now shows: `HTTP <status> from <host>` (the handshake was refused: 403 = a browser Origin not allowed, 404 = not a sync server at that address, 502–504 = the proxy can't reach `web`), `TLS error with <host>`, `Connection to <host> refused or unreachable`, `Timed out reaching <host>` and `closed <code>` (4008 = no `auth` in time, 4009 = rate limited). `adb logcat -s PlexSyncWS` shows `WS connecting to <url>`, `WS open`, `auth ok=…` and the same failure text.

## Wire contract

See [`sync/README.md`](sync/README.md#wire-contract). Every outgoing shape is built in `sync/src/ws/protocol.js`. The Android app (`app/.../sync/SyncProtocol.kt`) and the player (`web/player/js/ws.js`, `sync.js`) parse them by hand, so a change there needs all three.

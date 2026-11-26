# PlexSync

Watch-together for Plex. Viewers join a room by key and stay in sync with a host,
or with a server-driven "live TV channel" that rotates through a Plex movie
library.

Two deployables:

| Part | Lives in | Served by |
|---|---|---|
| WebSocket + HTTP server | `src/` (entry `src/index.js`) | this `docker-compose.yml`, port 8765 |
| Web player | `web/` | the `nginx-php` stack, deployed with `web/deploy.sh` |

## Running the server

```bash
cp .env.example .env      # then fill it in
docker compose up -d
docker compose logs -f
curl -s localhost:8765/health
curl -s localhost:8765/autohost
```

Requires Node 18 or newer. The container is pinned to `node:22-alpine`.

## Deploying the player

Edit the files in `web/` — that is the source of truth — then install them into
the nginx-served directory:

```bash
sudo ./web/deploy.sh
```

The destination (`/home/plex/zfs/web/src/plexsync/`) is root-owned, hence the
`sudo`. The script backs up the existing `player.html` first and refuses to
deploy a page that does not reference its CSS and JS.

## Layout

```
src/
  index.js              entrypoint: config -> http -> ws -> autohost, tick loop, signals
  config.js             all env parsing and validation; nothing else reads process.env
  lib/
    clock.js            wallNow() for wire timestamps, monoMs() for elapsed time
    ids.js              peer ids and room keys via node:crypto
    log.js              leveled logging with credential redaction
    util.js             json/clamp/text/byte helpers
  ws/
    protocol.js         EVERY outgoing message shape (see "Wire contract")
    transport.js        send / broadcast, serialising once per message
    connection.js       socket lifecycle and the liveness heartbeat
    handlers.js         inbound message dispatch
  domain/
    rooms.js            peers, rooms, the registry, the single host-loss path
    sync.js             the playhead: host state, dead reckoning, clamps
    controls.js         play/pause/seek/stop arbitration and staleness
    notify.js           room notifications
    snapshots.js        peer list and room list payloads
  plex/
    client.js           plex.tv and PMS HTTP, per-server tokens, retry/backoff
    resources.js        server discovery and connection selection
    library.js          movie library paging
    xml.js              Plex XML attribute reading
  autohost/index.js     the set of live channels (movies, one per show, networks)
  autohost/channel.js   one live channel's state machine
  autohost/connection.js  the Plex connection the channels share
  autohost/progress.js  where in-order channels and networks are up to, saved across restarts
  autohost/networks.js  reads and validates the network lineups file
  http/routes.js        /health, /autohost
  integrations/discord.js  optional webhook announcements
test/                   unit tests (node --test)
scripts/smoke.js        end-to-end session test and wire-compatibility gate
web/                    the player: player.html + style.css + app.js + deploy.sh
```

## Tests

```bash
npm test        # unit tests
npm run smoke   # starts a server, drives a host and two clients, checks every message shape
```

`scripts/smoke.js` is the guard against breaking the deployed player. It asserts
the presence and type of every field the player reads. Run it after any change to
`src/ws/protocol.js`.

## Wire contract

The player parses these messages by hand, so **field names and meanings are a
contract**. All of them are produced in `src/ws/protocol.js`; change that file
only deliberately, and re-run the smoke test afterwards.

### Client to server

| Message | Fields | Notes |
|---|---|---|
| `hello` | `role` (`host`\|`client`), `name`, `key` (clients) | Must come first. A host gets a new room; a client joins `key`. |
| `state` | `source{serverId,serverName}`, `media`, `playing`, `posMs`, `rate`, `durMs` | Host only. The player sends this every 1000 ms. |
| `clientState` | `posMs`, `bufferedMs`, `playing`, `playbackState` | Viewer telemetry, surfaced in the peer list. |
| `control` | `action` (`play`\|`pause`\|`seek`\|`stop`), `posMs`, `baseV` | `baseV` is the last `stateV` the client saw. |
| `notify` | `text`, `level`, `ttlMs`, `to` | Chat and toasts. `to` targets one peer id. |
| `listHosts` | — | Asks for the room list. |
| `ping` | `ts` | Answered with `pong`; use it to measure RTT and clock offset. |

### Server to client

| Message | Fields |
|---|---|
| `welcome` | `role`, `id`, `key` (omitted before joining), `serverTime`, `tickMs` |
| `hosts` | `hosts[]`: `key`, `hostName`, `clientCount`, `hasState`, `source`, `media`, `playing`, `posMs`, `updatedAt`, `stateV`, `isAutoHost` |
| `sync` | `serverTime`, `hostClock`, `stateV`, `state{source,media,playing,posMs,rate,durMs,updatedAt}` |
| `control` | `action`, `posMs`, `ctlSeq`, `baseV`, `by{id,name,role}`, `at` |
| `notify` | `id`, `key`, `level`, `text`, `ttlMs`, `from{id,name,role}`, `at` |
| `peer` | `event` (`join`\|`leave`), `peer{id,name,role}`, `at` |
| `clients` | `key`, `peers[]`, `serverTime` |
| `error` | `code`, `message` (plus `curV` on `STALE_CONTROL`) |
| `pong` | `ts` (echoed), `serverTime` |

Error codes: `BAD_JSON`, `BAD_ROLE`, `BAD_NOTIFY`, `NOT_JOINED`, `NOT_HOST`,
`NO_ROOM`, `ROOM_FULL`, `ROOM_GONE`, `ROOM_CLOSED`, `NO_HOST`,
`HOST_DISCONNECTED`, `STALE_CONTROL`, `MSG_TOO_LARGE`, `UNKNOWN_TYPE`,
`TOO_MANY_ROOMS`, `TOO_MANY_CONNECTIONS`, `SERVER_ERROR`.

### How time sync works

Read this before touching `src/domain/sync.js`.

**Authority.** In a host-led room the host owns the playhead and pushes `state`
every second; the server dead-reckons between those pushes so that every `sync`
and every late join carries a current position. In an AutoHost room the server
owns the playhead outright.

**`posMs` is always correct as of `hostClock`.** Every `sync` — per-tick, on join,
or after a rejected control — advances the playhead first and then stamps
`hostClock`, so in practice `hostClock === serverTime`. Elapsed time is measured
with a **monotonic** clock (`lib/clock.js` `monoMs`), never with `Date.now()`
deltas, so a system clock adjustment cannot drag positions backwards.

**Latency is the client's job.** The server cannot know the one-way delay to a
viewer, so `posMs` is the position at send time and a viewer that plays it
verbatim runs late by roughly half the round trip. Clients should send `ping` and
use `pong.serverTime` with the measured RTT to estimate the clock offset, then
target `posMs + oneWayDelay` while playing.

**`stateV` and `baseV`.** `stateV` increments on every state change, including the
host's 1 Hz position pushes. Clients echo the last value they saw as `baseV` on a
control. The server does *not* require `baseV === stateV`: it tracks
`lastSemanticV`, the version at the last *meaningful* change (different media, a
play/pause transition, or a position discontinuity beyond
`SEEK_EPSILON_MS`), and rejects a control only when `baseV < lastSemanticV`.
Without this distinction every client control is stale on arrival, because the
host's position pushes move `stateV` faster than a round trip.

## Configuration

Every value comes from the environment; see `.env.example` for the full list with
defaults. Required values are validated at boot and the process exits with a
message naming what is wrong rather than failing later in a way that looks like a
Plex problem.

No secret has a default in the code. `AUTOHOST` is strictly opt-in and, when on,
requires `PLEX_TOKEN` and `PLEX_CLIENT_ID`.

Notable knobs:

| Variable | Default | Purpose |
|---|---|---|
| `AUTOHOST` | `0` | Enable the live channel. Only `1`/`true`/`yes`/`on` enable it. |
| `AUTOHOST_RESUME_MS` | `15000` | Resume the channel this long after a viewer pauses it. `0` disables. |
| `AUTOHOST_HISTORY` | `25` | Recently played items to avoid repeating, per channel. |
| `MOVIE_LIBRARIES` / `MOVIE_LIBRARY_KEYS` | empty | Restrict which movie libraries feed the channel. Empty means all of them. |
| `AUTOHOST_MOVIES` | `1` | Run the random-movie channel. Set to `0` to run only show channels. |
| `AUTOHOST_MOVIE_CHANNELS` | `1` | How many random-movie channels (1-20). Above 1 the rooms are numbered, e.g. `Random Movies 1` to `Random Movies 5`. They share one library scan. |
| `AUTOHOST_SHOWS` | empty | One extra channel per show, playing random episodes, in a room named after the show, e.g. `The Simpsons,Futurama`. Titles match Plex exactly (ignoring case and accents), so `The Simpsons` does not pull in `Fortnite x The Simpsons`. Use `\|` as the separator if a title contains a comma. |
| `AUTOHOST_ANIME_MOVIE_CHANNELS` | `0` | A second group of random-movie rooms (`Random Anime Movies 1`, ...) drawn from `ANIME_MOVIE_LIBRARIES` / `ANIME_MOVIE_LIBRARY_KEYS`. Set those, or the group uses every movie library. |
| `AUTOHOST_ORDERED_SHOWS` | empty | Shows played in episode order instead of at random, wrapping after the last episode. Each remembers its place in `AUTOHOST_PROGRESS_FILE` (default `data/autohost-progress.json`), so a restart resumes the same episode at the same point. |
| `AUTOHOST_NETWORKS_FILE` | `networks.json` | Simulated TV networks: rooms like `📺 Cartoon Network` that mix several shows, and optionally movies. See [Networks](#networks). A missing default file means no networks; a path set explicitly must exist; blank turns networks off. |
| `AUTOHOST_GROUP_*` | `Movies`, `Anime Movies`, `TV Shows`, `Series`, `Networks` | Section labels for the player's channel dropdown (`_MOVIES`, `_ANIME_MOVIES`, `_SHOWS`, `_ORDERED`, `_NETWORKS`). |
| `AUTOHOST_ROOM_PREFIX` | `📺` | Put in front of every self-hosted room name (with a space), e.g. `📺 The Simpsons`, so they stand out from rooms a person is hosting. Blank disables. |
| `AUTOHOST_SHOW_SPECIALS` | `0` | Include season 0 in show channels. |
| `TV_LIBRARIES` / `TV_LIBRARY_KEYS` | empty | Restrict which TV libraries are searched for `AUTOHOST_SHOWS`. Empty means all of them. |
| `HIDE_ROOM_KEYS` | `0` | `listHosts` publishes every room key by default, so anyone connected can enumerate and join any room. Set to `1` to withhold keys (which also disables the player's Join button). |
| `HEARTBEAT_MS` | `15000` | WebSocket ping interval; peers that stop answering are dropped. |
| `MAX_ROOMS` / `MAX_CLIENTS_PER_ROOM` / `MAX_CONNS_PER_IP` | `200`/`50`/`20` | Abuse limits; the endpoint is publicly reachable. |

## Networks

`networks.json` defines channels that behave like a real TV network, mixing a
lineup of shows in one room. The shipped file has Cartoon Network, Toonami,
Adult Swim, Comedy Central, FOX, Nickelodeon and Disney, built from what is in
the library.

```json
{
  "networks": [
    {
      "name": "Toonami",
      "shows": [
        "One-Punch Man",
        { "title": "Naruto", "order": "sequential", "weight": 2 }
      ],
      "movies": { "studios": ["Cartoon Network Studios"], "weight": 0.5 }
    }
  ]
}
```

- **Picking.** Each rotation picks a show first, then an episode, so a show
  with 800 episodes airs no more often than one with 12. `weight` (default 1)
  makes a show air more or less often than the others. The show that just aired
  is skipped when there is another to choose.
- **`order`.** `random` (the default) picks any episode. `sequential` continues
  the show's run from the episode after the last one this network aired,
  however many other shows air in between.
- **`movies`.** One more slot in the rotation, drawn from `MOVIE_LIBRARIES` /
  `MOVIE_LIBRARY_KEYS` (or its own `libraries` / `libraryKeys`) and narrowed to
  the listed `studios`, `titles`, Plex `collections` and/or `genres` (a movie
  matching any of them is in). Collections and genres are looked up in the
  same libraries the movies come from; one that is not found is logged. Plex's studio field is what makes a
  Disney or Pixar channel possible without curating a list. `"order": "sequential"`
  plays the movies by release year, which suits a trilogy (see
  `Cornetto Trilogy`).
- **Matching.** Titles match Plex exactly, ignoring case, accents and curly
  versus straight apostrophes, as for
  `AUTOHOST_SHOWS`. A show that is not found is logged and left out; the rest
  of the network carries on.
- **Restarts.** Each network saves the item on air and every in-order show's
  place in `AUTOHOST_PROGRESS_FILE`, under `network:<name>`, and resumes both.
- **Scans.** A show is scanned once per refresh however many channels carry it.
- **Order.** Networks appear after the other channels, in file order.

The file is validated at boot, and a mistake stops the server with a message
naming the network. `GET /autohost` lists each network's lineup with how many
items were found for each show.

## Plex endpoints used

Server: `plex.tv/api/v2/resources` (with the classic `plex.tv/api/resources` as a
fallback), `{pms}/identity`, `{pms}/library/sections`,
`{pms}/library/sections/{key}/all?type=1`.

Player: `plex.tv/api/v2/pins` and `app.plex.tv/auth` for login,
`plex.tv/api/v2/resources`, `{pms}/identity`, `{pms}/library/...`,
`{pms}/video/:/transcode/universal/decision`, `.../start.mpd`, `.../start.m3u8`,
`{pms}/library/parts/{id}` for track selection, and `{pms}/:/timeline` for watch
progress.

Two things to remember when touching the Plex code:

- A resource's `provides` is a comma-separated list (`"server,player"`), so test
  membership, not equality.
- Each resource carries its own `accessToken`, and for a server shared with the
  account rather than owned by it that token is the only one PMS accepts.
- When paging a library, `totalSize` is the library total and `size` is the
  current page's count. Advance the offset by the number of items actually
  returned: a server may return fewer than requested.

## Backups

`.backups/` holds timestamped copies of the original single-file server and the
original `player.html`, taken before this refactor.

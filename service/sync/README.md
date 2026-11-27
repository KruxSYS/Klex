# Klex sync server

The watch-party WebSocket server behind `wss://klex.kruxsys.com`. A host's room keeps viewers
position-locked; live channels run from a schedule. Everything is **scoped by Plex server**: a
connection proves its Plex access with `auth`, and it sees and joins only rooms and channels on
servers its account can reach. Deployment, configuration, stored data and backups are in
[`../README.md`](../README.md).

```bash
npm ci
node --test test/*.test.js    # unit + scoping tests (plex.tv mocked)
npm run smoke                 # end-to-end wire-shape gate (plex.tv mocked)
DATA_DIR=./data node src/index.js
```

## Layout

```
src/
  index.js              start(): store -> plex.tv verifier -> channels -> HTTP -> WebSocket, tick loop
  config.js             all env parsing and validation; nothing else reads process.env
  store.js              /data/klex.json, written atomically (+ .bak)
  lib/                  clock (wall vs monotonic), ids, log (with credential redaction), util, ratelimit
  ws/protocol.js        EVERY outgoing message shape (see "Wire contract")
  ws/transport.js       send / broadcast, serialising once per message
  ws/connection.js      admission (Origin, connection rate), size and message-rate limits, auth timeout, heartbeat
  ws/handlers.js        inbound dispatch: auth, rooms, channel management
  domain/access.js      who may see / join / host on / manage which Plex server
  domain/rooms.js       peers, rooms (each tagged with a Plex serverId), the single host-loss path
  domain/sync.js        the playhead: host state, dead reckoning, clamps; channels use their schedule
  domain/controls.js    play/pause/seek/stop arbitration and staleness
  domain/notify.js      room notifications (chat)
  domain/snapshots.js   peer list, and the per-viewer room list
  plex/verify.js        plex.tv token check and the in-memory server-set cache
  channels/schedule.js  the deterministic live schedule (pure)
  channels/validate.js  what a channelSave may contain (pure)
  channels/manager.js   stored channels <-> AutoHost rooms, limits
  http/routes.js        /health
test/                   node --test; helpers/plexmock.js stands in for plex.tv
scripts/smoke.js        a host and two clients through a real session; asserts every shape clients read
```

## Wire contract

Clients parse these messages by hand, so **field names and meanings are a contract**. All outgoing
shapes are built in `src/ws/protocol.js`. Klex's additions are marked **(Klex)**. Everything else
is unchanged from the original server, so older clients keep working once they send `auth`.

### Client to server

| Message | Fields | Notes |
|---|---|---|
| `auth` **(Klex)** | `token` | The Plex token (an account's or a Plex Home user's). Send it first on every connection, and again after reconnecting. Messages that follow wait for the check, so `listHosts` / `hello` can be sent right after it. Rate-limited to 5 per minute per connection. |
| `hello` | `role` (`host`\|`client`), `name`, `key` (clients), `serverId` (hosts, **Klex**) | Needs `auth`. A host gets a new room tagged with `serverId`, which is required and must be one of its verified servers (else `NO_ACCESS`; a plex.tv account with no server can't host). Hosting is limited per Plex account and per client address (`MAX_ROOMS_PER_ACCOUNT`, `MAX_ROOMS_PER_IP` open rooms; `HOST_RATE_PER_MIN` new rooms a minute): a refusal is `TOO_MANY_ROOMS` with a message saying which limit, and a host should stop trying on it. A client may join only a room on one of its servers (else `NO_ACCESS`). |
| `state` | `source{serverId,serverName}`, `media`, `playing`, `posMs`, `rate`, `durMs` | Host only, every 1000 ms. A `source.serverId` other than the room's is refused with `SERVER_MISMATCH`. |
| `clientState` | `posMs`, `bufferedMs`, `playing`, `playbackState` | Viewer telemetry, shown in the peer list. |
| `control` | `action` (`play`\|`pause`\|`seek`\|`stop`), `posMs`, `baseV` | `baseV` is the last `stateV` seen. On a live channel, viewers' controls are refused with a `notify`. |
| `notify` | `text`, `level`, `ttlMs` (a number), `to` | Chat and toasts; `to` targets one peer id. |
| `listHosts` | none | Needs `auth`; without it the reply is an empty list plus `AUTH_REQUIRED`. |
| `ping` | `ts` | Answered with `pong`, even before `auth`. |
| `channelList` **(Klex)** | `serverId` | The server's channels (managers only). |
| `channelSave` **(Klex)** | `serverId`, `channel{id?, name, group, order?, mode: inOrder\|shuffle, sources[], items[]}` | Create (no `id`) or update. `items[]`: `{ratingKey, type: movie\|episode, title, grandparentTitle, parentTitle, parentIndex, index, year, guid, durationMs}` (30 s to 12 h). `sources[]`: `{kind: show\|season\|movie\|collection\|playlist, ratingKey, title}`, kept for editing. Any other field is dropped; no token is ever accepted. Up to `MAX_CHANNEL_MSG_BYTES`. |
| `channelDelete` **(Klex)** | `serverId`, `id` | Viewers of the channel get `ROOM_CLOSED`. |
| `channelReorder` **(Klex)** | `serverId`, `ids[]` | Every channel of the server, in the new order. |

"Managers" are the owner of `serverId` and, with `CHANNEL_MANAGERS=shared` (the default), anyone it is shared with; others get `NOT_MANAGER` (not `NO_ACCESS`, which the player treats as the end of its room). Every verified server is in the `auth` reply with its `canManage`.

### Server to client

| Message | Fields |
|---|---|
| `welcome` | `role`, `id`, `key` (omitted before joining), `serverTime`, `tickMs`. The first one, on connect, has `role: null`. |
| `auth` **(Klex)** | `ok`, `servers[]`: `serverId`, `serverName`, `owned`, `canManage`; `limits`: `channelsPerServer`, `itemsPerChannel`, `serversPerAccount`; `serverTime`. With `ok: false` an `error` follows. No account details or token are echoed. |
| `hosts` | `hosts[]`: `key`, `hostName`, `clientCount`, `hasState`, `source{serverId,serverName}`, `media`, `playing`, `posMs`, `updatedAt`, `stateV`, `isAutoHost`, `channel{group,order}` (channels), `serverId` **(Klex)**; `servers[]` **(Klex)**: `serverId`, `serverName`, `rooms`, `channels`, owned servers first; `serverTime`. Only rooms on the connection's verified servers. |
| `channels` **(Klex)** | `serverId`, `channels[]`: `id`, `name`, `group`, `order`, `mode`, `roomKey`, `sources`, `items`, `itemCount`, `totalMs`, `epochMs`, `viewers`, `now{ratingKey,title,grandparentTitle,offsetMs}`, `updatedAt` |
| `sync` | `serverTime`, `hostClock`, `stateV`, `state{source,media,playing,posMs,rate,durMs,updatedAt}` |
| `control` | `action`, `posMs`, `ctlSeq`, `baseV`, `by{id,name,role}`, `at` |
| `notify` | `id`, `key`, `level`, `text`, `ttlMs`, `from{id,name,role}`, `at` |
| `peer` | `event` (`join`\|`leave`), `peer{id,name,role}`, `at` |
| `clients` | `key`, `peers[]`, `serverTime` |
| `error` | `code`, `message` (plus `curV` on `STALE_CONTROL`; `limit`, `max` on `LIMIT_REACHED`) |
| `pong` | `ts` (echoed), `serverTime` |

A live channel's `media` is the same payload a web host sends: string `id` / `ratingKey` / `key`, `type`, `title`, `grandparentTitle`, `parentTitle`, `parentIndex`, `index`, `year`, `guid`, `durationMs`, plus `duration` and the legacy `plex.ratingKey`.

**Error codes:** `BAD_JSON`, `BAD_ROLE`, `BAD_NOTIFY`, `NOT_JOINED`, `NOT_HOST`, `NO_ROOM`, `ROOM_FULL`,
`ROOM_GONE`, `ROOM_CLOSED`, `NO_HOST`, `HOST_DISCONNECTED`, `STALE_CONTROL`, `MSG_TOO_LARGE`,
`UNKNOWN_TYPE`, `TOO_MANY_ROOMS`, `TOO_MANY_CONNECTIONS`, `SERVER_ERROR`, and **(Klex)**:

- `AUTH_REQUIRED`: no (valid) `auth` yet;
- `AUTH_FAILED`: plex.tv refused the token;
- `AUTH_UNAVAILABLE`: plex.tv unreachable, try again later;
- `NOT_MANAGER`: a `channel*` message for a server you may not manage (or a channel id from another server). Never ends a room.
- `NO_ACCESS`: not your Plex server. A member whose access is withdrawn is removed with it, plus close 4001;
- `SERVER_MISMATCH`;
- `LIMIT_REACHED`;
- `BAD_CHANNEL`;
- `RATE_LIMITED`.

**Close codes:** 4001 room ended / access withdrawn, 4002 room closed (idle), 4003 too many connections (all unchanged), and **(Klex)** 4008 `AUTH_TIMEOUT` (no `auth` within `AUTH_TIMEOUT_MS`) and 4009 `RATE_LIMITED`.

**Admission (Klex):** a browser's `Origin` must be the site's own host or listed in `ALLOWED_ORIGINS` (else HTTP 403 at the upgrade). Clients without an `Origin` (native apps) are allowed.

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


### Live channel schedule

A channel's position is never dead-reckoned. `channels/schedule.js` computes it from the stored
start epoch, the running times and (shuffle) a seed:

```
cycle  = sum of running times     t = now - epochMs
loop   = floor(t / cycle)         offset = t mod cycle
order  = items as listed, or a Fisher-Yates shuffle seeded by (seed, loop)
item   = binary search of offset in the prefix sums of that order
```

Every `sync` (per tick, on join, on resync) recomputes it for the moment it is sent, so two
viewers asking at the same time get the same item and offset, also after a restart.

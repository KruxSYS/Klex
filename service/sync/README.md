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
  index.js              start(): store -> plex.tv + Jellyfin verifiers -> channels -> HTTP -> WebSocket, tick loop
  config.js             all env parsing and validation; nothing else reads process.env
  store.js              /data/klex.json (version 2), written atomically (+ .bak); drops v1 channels once
  lib/                  clock (wall vs monotonic), ids, log (with credential redaction), util, ratelimit, ip (IPv6 /64 and /48)
  ws/protocol.js        EVERY outgoing message shape (see "Wire contract")
  ws/transport.js       send / broadcast, serialising once per message
  ws/connection.js      admission (Origin, connection limits), size, queue and message-rate limits, auth timeout, heartbeat
  ws/handlers.js        inbound dispatch: auth, rooms, channel management
  domain/access.js      who may see / join / host on / manage which Plex server
  domain/rooms.js       peers, rooms (each tagged with a Plex serverId), the single host-loss path
  domain/sync.js        the playhead: host state, dead reckoning, clamps; channels use their schedule
  domain/media.js       which host fields viewers get, checked and capped; plain text for names and chat
  domain/controls.js    play/pause/seek/stop arbitration and staleness
  domain/notify.js      room notifications (chat)
  domain/snapshots.js   peer list, and the per-viewer room list
  plex/verify.js        plex.tv token check and the in-memory server-set cache
  jellyfin/verify.js    Jellyfin token check (one jf:<ServerId> server): address rules, no redirects, size/time caps
  channels/schedule.js  the deterministic live schedule and upcoming() (pure)
  channels/validate.js  what a channelSave may contain (pure)
  channels/manager.js   stored channels <-> AutoHost rooms, limits, creator rights, pause/play/skip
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
| `auth` **(Klex)** | `token`; optional `kind` (`plex` \| `jellyfin`) and `url` | The Plex token (an account's or a Plex Home user's). Send it first on every connection, and again after reconnecting. Messages that follow wait for the check, so `listHosts` / `hello` can be sent right after it. Rate-limited to 5 per minute per connection. **Jellyfin (2.5.0):** `{kind:"jellyfin", url, token}` = the Jellyfin server's base URL and access token; the server is checked with `/System/Info` + `/Users/Me` and becomes the one verified server `jf:<ServerId>` (`owned` = administrator, `canManage` always false). No `kind` means Plex, as before. Jellyfin checks are also limited per client address (`JELLYFIN_AUTH_RATE_PER_MIN`). **Emby (2.7.0):** `{kind:"emby", url, token, userId, deviceId}`, checked with `/emby/System/Info`, `/emby/Sessions?DeviceId=` and `/emby/Users/{id}` → one server `emby:<ServerId>` (`EMBY_AUTH_RATE_PER_MIN`). **Several sources (2.7.0):** `{creds:[{kind, token, url?, userId?, deviceId?}, …]}` (1–6, at most one Plex), checked in parallel; OK when one is accepted, servers = all verified ones, account = the first verified entry; the reply adds `failed`. |
| `hello` | `role` (`host`\|`client`), `name`, `key` (clients), `serverId` (hosts, **Klex**) | Needs `auth`. A host gets a new room tagged with `serverId`, which is required and must be one of its verified servers (else `NO_ACCESS`; a plex.tv account with no server can't host). Hosting is limited per Plex account and per client address (`MAX_ROOMS_PER_ACCOUNT`, `MAX_ROOMS_PER_IP` open rooms; `HOST_RATE_PER_MIN` new rooms a minute): a refusal is `TOO_MANY_ROOMS` with a message saying which limit, and a host should stop trying on it. A client may join only a room on one of its servers (else `NO_ACCESS`). |
| `state` | `source{serverId,serverName}`, `media`, `playing`, `posMs`, `rate`, `durMs` | Host only, every 1000 ms. A `source.serverId` other than the room's is refused with `SERVER_MISMATCH`. **Only known `media` and `source` fields are passed on** (`domain/media.js`): ids of letters, digits, `-` and `_`, capped text, numbers in range; anything else is left out. A new field must be added there, or viewers never see it. |
| `clientState` | `posMs`, `bufferedMs`, `playing`, `playbackState` | Viewer telemetry, shown in the peer list. |
| `control` | `action` (`play`\|`pause`\|`seek`\|`stop`; `skip` on channels), `posMs`, `baseV` | `baseV` is the last `stateV` seen. On a live channel only its creator or the Plex server's owner may send `play` / `pause` / `skip` (**channels v2**): it moves the channel for everyone, and viewers follow the next `sync` (no `control` frame is relayed). `seek` / `stop`, and anything from other viewers, are refused with a `notify`. `skip` in a people's room is ignored. |
| `notify` | `text`, `level`, `ttlMs` (a number), `to` | Chat and toasts; `to` targets one peer id. |
| `listHosts` | none | Needs `auth`; without it the reply is an empty list plus `AUTH_REQUIRED`. |
| `ping` | `ts` | Answered with `pong`, even before `auth`. |
| `channelList` **(Klex)** | `serverId` | The server's channels (managers only). |
| `channelSave` **(Klex)** | `serverId`, `channel{id?, name, group, order?, mode: inOrder\|shuffle, sources[], items[]}` | Create (no `id`) or update. `items[]`: `{ratingKey, type: movie\|episode, title, grandparentTitle, parentTitle, parentIndex, index, year, guid, durationMs}` (30 s to 12 h). `sources[]`: `{kind: show\|season\|movie\|collection\|playlist, ratingKey, title}`, kept for editing. Any other field is dropped; no token is ever accepted. Up to `MAX_CHANNEL_MSG_BYTES`. |
| `channelDelete` **(Klex)** | `serverId`, `id` | Creator or server owner only (`NOT_CHANNEL_OWNER`). Viewers of the channel get `ROOM_CLOSED`. |
| `channelReorder` **(Klex)** | `serverId`, `ids[]` | Every channel of the server, in the new order. Any manager. |
| `channelControl` **(channels v2)** | `serverId`, `id`, `action` (`pause`\|`play`\|`skip`), `ratingKey?` | Creator or server owner only. The same as the in-room `control`; with `ratingKey`, refused as `STALE_CONTROL` when that item is no longer on. Answered with `channels`. |
| `channelSchedule` **(channels v2)** | `key` (the channel's room key) | Anyone who may see the room. Answered with `schedule`, or `NO_CHANNEL`. |

"Managers" are the owner of `serverId` and, with `CHANNEL_MANAGERS=shared` (the default), anyone it is shared with; others get `NOT_MANAGER` (not `NO_ACCESS`, which the player treats as the end of its room). Every verified server is in the `auth` reply with its `canManage`. Every `channel*` message needs a manager.

**Who owns a channel (channels v2).** A channel stores the numeric Plex account id of the person who made it (`creatorAccountId`). It may be edited (`channelSave` with an `id`), deleted and controlled only by that **creator** or by the **owner of its Plex server** (`access.canAdminChannel`: `servers.get(serverId).owned`, or `accountId === creatorAccountId`); others get `NOT_CHANNEL_OWNER`. Creating channels still follows `CHANNEL_MANAGERS`, and any manager may reorder. With `CHANNEL_MANAGERS=owner` a shared user is not a manager, so the `channel*` messages answer `NOT_MANAGER` first.

### Server to client

| Message | Fields |
|---|---|
| `welcome` | `role`, `id`, `key` (omitted before joining), `serverTime`, `tickMs`. The first one, on connect, has `role: null`. A client joining a live channel's room also gets `channel{id, name, canControl, paused}` (**channels v2**), `canControl` for that peer. |
| `auth` **(Klex)** | `ok`, `servers[]`: `serverId`, `serverName`, `owned`, `canManage`; `limits`: `channelsPerServer`, `itemsPerChannel`, `serversPerAccount`; `serverTime`; for a `creds` sign-in, `failed[]`: `i` (index in `creds`), `code`, `message` (only when some were refused). With `ok: false` an `error` follows. No account details or token are echoed. |
| `hosts` | `hosts[]`: `key`, `hostName`, `clientCount`, `hasState`, `source{serverId,serverName}`, `media`, `playing`, `posMs`, `updatedAt`, `stateV`, `isAutoHost`, `channel{group,order}` (channels), `serverId` **(Klex)**; `servers[]` **(Klex)**: `serverId`, `serverName`, `rooms`, `channels`, owned servers first; `serverTime`. Only rooms on the connection's verified servers. |
| `channels` **(Klex)** | `serverId`, `channels[]`: `id`, `name`, `group`, `order`, `mode`, `roomKey`, `sources`, `items`, `itemCount`, `totalMs`, `epochMs`, `viewers`, `now{ratingKey,title,grandparentTitle,parentIndex,index,type,offsetMs,durationMs}`, `updatedAt`; **channels v2**, computed for the connection asking: `paused`, `mine` (made by this account), `canAdmin` (may edit, delete, control), `creatorName` (only when this process knows it; never stored) |
| `schedule` **(channels v2)** | `key`, `channelId`, `paused`, `serverTime`, `items[]`: `ratingKey`, `type`, `title`, `grandparentTitle`, `parentIndex`, `index`, `year`, `durationMs`, `startMs`, `endMs` (server wall clock). The item on now first, then up to 50 items or 24 hours, across loops. While paused, the times are those it would have if play resumed now. Sent on joining a channel, after every pause / play / skip or edit, when the item changes, and in reply to `channelSchedule`. |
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
- `AUTH_FAILED`: plex.tv (or the Jellyfin / Emby server) refused the token, or that sign-in is off (`JELLYFIN_AUTH=off`, `EMBY_AUTH=off`), or a `creds` frame is malformed;
- `AUTH_UNAVAILABLE`: plex.tv unreachable, try again later; for Jellyfin, the server couldn't be checked from the sync server (unreachable, a private address without `JELLYFIN_PRIVATE_HOSTS=on`, a redirect, too large, too slow), with a message saying it must be reachable from the sync server;
- `NOT_MANAGER`: a `channel*` message for a server you may not manage (or a channel id from another server), including any `jf:` (Jellyfin) server: live channels are Plex-only. Never ends a room.
- `NOT_CHANNEL_OWNER` (channels v2): editing, deleting or controlling a channel you neither made nor own the server of ("Only the channel's creator or the server owner can remove it."). Never ends a room.
- `NO_CHANNEL` (channels v2): `channelSchedule` for a key that isn't a live channel you can see. Never ends a room.
- `NO_ACCESS`: not your Plex server, or a Jellyfin/Emby room opened through another address of that server (rooms there are shared by id and address, `MEDIABROWSER_MATCH`). A member whose access is withdrawn is removed with it, plus close 4001;
- `SERVER_MISMATCH`;
- `LIMIT_REACHED`;
- `BAD_CHANNEL`;
- `RATE_LIMITED`: also for too many `channel*` messages (`CHANNEL_RATE_PER_MIN` per account); the connection stays open.

**Close codes:** 4001 room ended / access withdrawn, 4002 room closed (idle), 4003 too many connections (all unchanged), and **(Klex)** 4008 `AUTH_TIMEOUT` (no `auth` within `AUTH_TIMEOUT_MS`) and 4009 `RATE_LIMITED` (too many messages, or too much waiting for the sign-in). A client that doesn't read what it is sent is dropped without a code.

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

**Pause, play and skip (channels v2)** only change the stored inputs, so the schedule stays
deterministic and survives a restart (`channels/manager.js` `control()`):

```
pause   pausedAt = now                    the schedule is read at pausedAt while it is set
play    epochMs += now - pausedAt         resumes at exactly the paused offset; pausedAt = null
skip    epochMs -= remaining of the item  the next slot starts "now" (from the last slot, the
                                          first of the next pass, with that pass's own shuffle)
```

A skip while paused lands on the next item's start and stays paused. Each control is a semantic
change (so a control made against the old view is `STALE_CONTROL`), is saved, and is pushed at once
as a `sync` plus a `schedule`. New content (a `channelSave` that changes the items or the mode)
restarts the channel from the top and clears a pause. `schedule.js` `upcoming()` lists the
programme from the same maths; its tests check it against `nowPlaying()` at every start time.

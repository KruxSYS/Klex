"use strict";

/**
 * Inbound message dispatch.
 *
 * Accepted types: auth, listHosts, hello, state, clientState, control, notify, ping,
 * channelList, channelSave, channelDelete, channelReorder, channelControl, channelSchedule.
 *
 * Klex scoping: a connection proves its Plex access with `auth` first. Until then it can only
 * ping; `listHosts` answers an empty list plus AUTH_REQUIRED and `hello` answers AUTH_REQUIRED.
 * After it, the connection sees and joins only rooms and channels on Plex servers in its verified
 * set, and may host only on one of them. Messages are handled one at a time per connection
 * (connection.js chains them), so a `listHosts` sent right after `auth` waits for the check.
 */

const { config } = require("../config");
const { wallNow } = require("../lib/clock");
const { normalizeRoomKey } = require("../lib/ids");
const { logI, logD, logW } = require("../lib/log");
const { posInt } = require("../lib/util");
const { send, broadcastRoom, sendClients } = require("./transport");
const proto = require("./protocol");
const rooms = require("../domain/rooms");
const { applyHostState, freshSync } = require("../domain/sync");
const { handleControl, isValidAction } = require("../domain/controls");
const { sendNotification, notifyPeer } = require("../domain/notify");
const { buildHostsList, buildServersSummary } = require("../domain/snapshots");
const access = require("../domain/access");
const { WindowCounter, BucketMap } = require("../lib/ratelimit");
const { plainText } = require("../domain/media");
const { hostOf } = require("../mediabrowser/verify");

/** Set by index.js: { verify(token) } and the live-channel manager. */
const deps = { verifier: null, channels: null };

function configure({ verifier, jellyfinVerifier, embyVerifier, channels }) {
  if (verifier) deps.verifier = verifier;
  if (jellyfinVerifier) deps.jellyfinVerifier = jellyfinVerifier;
  if (embyVerifier) deps.embyVerifier = embyVerifier;
  if (channels) deps.channels = channels;
}

const PRODUCT = { plex: "Plex", jellyfin: "Jellyfin", emby: "Emby" };

/**
 * Check one credential: `{kind:"plex", token}` with plex.tv (exactly as before Jellyfin),
 * `{kind:"jellyfin", url, token}` or `{kind:"emby", url, token, userId, deviceId}` with that server
 * (mediabrowser/verify.js).
 */
function verifyOne(cred) {
  if (cred?.kind === "jellyfin") {
    if (!deps.jellyfinVerifier) return Promise.reject(Object.assign(new Error("Jellyfin is not available."), { code: "AUTH_FAILED" }));
    return deps.jellyfinVerifier.verify(cred.url, cred.token);
  }
  if (cred?.kind === "emby") {
    if (!deps.embyVerifier) return Promise.reject(Object.assign(new Error("Emby is not available."), { code: "AUTH_FAILED" }));
    return deps.embyVerifier.verify(cred.url, cred.token, { deviceId: cred.deviceId, userId: cred.userId });
  }
  return deps.verifier.verify(cred?.token);
}

const codeOf = (e) => (e?.code === "AUTH_UNAVAILABLE" ? "AUTH_UNAVAILABLE" : "AUTH_FAILED");

/** What a refused credential tells the client (Jellyfin/Emby word their own; never why an address was refused). */
function refusalText(kind, code, e) {
  if (kind === "jellyfin" || kind === "emby") return e?.message || `${PRODUCT[kind]} access can't be checked.`;
  return code === "AUTH_FAILED" ? "Plex did not accept this sign-in." : "Plex access can't be checked right now; try again shortly.";
}

/**
 * 2.7.0: several sign-ins at once (Plex and/or Jellyfin and/or Emby), checked in parallel. The peer may
 * use every server any of them verified; its account (room limits, channel ownership) is the first one
 * verified, in the order sent (the app puts Plex first). On a re-check, a source that can't be reached
 * keeps its last answer ([previous]), one that is now refused loses only its own servers.
 * @throws when none is accepted: AUTH_FAILED if any was refused, else AUTH_UNAVAILABLE
 */
async function verifyMulti(creds, previous = null) {
  const results = await Promise.allSettled(creds.map(verifyOne));
  const parts = new Array(creds.length).fill(null);
  const failed = [];
  results.forEach((r, i) => {
    if (r.status === "fulfilled") {
      parts[i] = r.value;
      return;
    }
    const code = codeOf(r.reason);
    if (code === "AUTH_UNAVAILABLE" && previous?.[i]) parts[i] = previous[i];
    failed.push({ i, code, message: refusalText(creds[i].kind, code, r.reason), detail: r.reason?.detail || "" });
  });
  const ok = parts.filter(Boolean);
  if (!ok.length) {
    const code = failed.some((f) => f.code === "AUTH_FAILED") ? "AUTH_FAILED" : "AUTH_UNAVAILABLE";
    throw Object.assign(new Error(failed[0]?.message || "No sign-in was accepted."), { code, failed });
  }
  const servers = new Map();
  for (const p of ok) {
    for (const [id, s] of p.servers) {
      // One Jellyfin/Emby server signed in to at two addresses: rooms opened at either are reachable.
      const prev = servers.get(id);
      if (prev?.scopes && s.scopes) servers.set(id, { ...prev, scopes: [...new Set([...prev.scopes, ...s.scopes])] });
      else servers.set(id, s);
    }
  }
  return {
    kind: "multi",
    accountId: ok[0].accountId,
    name: ok.find((p) => p.name)?.name ?? null,
    servers,
    verifiedAt: wallNow(),
    parts,
    failed,
  };
}

/** Check a peer's credentials (one, or several for a multi-source sign-in); [previous] is its last answer. */
function verifyCred(cred, previous = null) {
  if (cred?.kind === "multi") return verifyMulti(cred.creds, previous?.parts || null);
  return verifyOne(cred);
}

/** Jellyfin (`jf:`) and Emby (`emby:`) servers: live channels are Plex-only. */
const isMediaBrowserServer = (serverId) => access.isMediaBrowserServer(serverId);

/** Most sign-ins one `auth` frame may carry. */
const MAX_CREDS = 6;

/** One credential from the wire (`auth` itself, or an entry of its `creds`); null for an unknown kind. */
function parseCred(m) {
  const kind = m?.kind == null ? "plex" : m.kind;
  const token = typeof m?.token === "string" ? m.token.trim() : "";
  const url = typeof m?.url === "string" ? m.url.trim() : "";
  if (kind === "plex") return { kind, token };
  if (kind === "jellyfin") return { kind, url, token };
  if (kind === "emby") {
    return {
      kind,
      url,
      token,
      userId: typeof m.userId === "string" ? m.userId.trim() : undefined,
      deviceId: typeof m.deviceId === "string" ? m.deviceId.trim() : "",
    };
  }
  return null;
}

const AUTH_PER_CONN_PER_MIN = 5;
const authByIp = new WindowCounter(config.AUTH_RATE_PER_MIN, 60000);
/** Jellyfin / Emby checks fetch from an address the client names: tighter limits of their own, per address. */
const jellyfinAuthByIp = new WindowCounter(config.JELLYFIN_AUTH_RATE_PER_MIN, 60000);
const embyAuthByIp = new WindowCounter(config.EMBY_AUTH_RATE_PER_MIN, 60000);
const limiterFor = { jellyfin: jellyfinAuthByIp, emby: embyAuthByIp };
const hostsByAccount = new WindowCounter(config.HOST_RATE_PER_MIN, 60000);
const hostsByIp = new WindowCounter(config.HOST_RATE_PER_MIN, 60000);
/**
 * ✅ channel* messages, per account: 42 bytes of `channelList` are answered with up to 1.3 MB, so one
 * client at the ordinary message rate pulled 24 MB a second out of the server. A burst is fine (moving a
 * channel up five places), a stream isn't.
 */
const channelOps = new BucketMap(config.CHANNEL_RATE_PER_MIN / 60, Math.max(10, config.CHANNEL_RATE_PER_MIN / 2));

/**
 * The owner plex.tv names for each Plex server, from both sides: an owner's own sign-in and the sign-ins
 * of people it is shared with. They always agree for a real server, so a mismatch in the log means an
 * account lists a server id that belongs to someone else. Memory only; the log has no account ids.
 */
const plexOwners = new Map();
function notePlexOwners(peer, auth) {
  for (const [id, s] of auth.servers) {
    if (!s.ownerId) continue;
    const known = plexOwners.get(id);
    if (known && known !== s.ownerId) logW("PLEX OWNER MISMATCH", rooms.peerLabel(peer), peer.ip, `server=${id.slice(0, 8)}…`, `owned=${s.owned}`);
    if (!known) plexOwners.set(id, s.ownerId);
    if (plexOwners.size > 5000) plexOwners.delete(plexOwners.keys().next().value);
  }
}

function limits() {
  return {
    channelsPerServer: config.MAX_CHANNELS_PER_SERVER,
    itemsPerChannel: config.MAX_ITEMS_PER_CHANNEL,
    serversPerAccount: config.MAX_SERVERS_PER_ACCOUNT,
  };
}

/** Announce the control that was just accepted. */
function announceControl(room, peer, action, posMs) {
  const who = peer.name || "Someone";
  const text =
    action === "seek"
      ? `${who} seeked to ${Math.floor((posMs || 0) / 1000)}s`
      : `${who} pressed ${action}`;
  sendNotification(room, peer, { text, level: "info", ttlMs: 3000 });
}

// --- auth -------------------------------------------------------------------------------------

async function handleAuth(ws, peer, msg) {
  peer.authPending = true;
  try {
    await checkAuth(ws, peer, msg);
  } finally {
    peer.authPending = false;
  }
}

async function checkAuth(ws, peer, msg) {
  const t = wallNow();
  if (t - peer.authWindowStart > 60000) {
    peer.authWindowStart = t;
    peer.authAttempts = 0;
  }
  peer.authAttempts += 1;
  if (peer.authAttempts > AUTH_PER_CONN_PER_MIN || !authByIp.hit(peer.ip || "?")) {
    // Always answer `auth`, so a client waiting for the reply never hangs.
    send(ws, proto.authResult({ ok: false }));
    send(ws, proto.error("RATE_LIMITED", "Too many sign-in checks; wait a minute."));
    logW("AUTH rate limited", rooms.peerLabel(peer), peer.ip);
    return;
  }

  // 2.7.0: several sources in one frame.
  if (Array.isArray(msg.creds)) return handleMultiAuth(ws, peer, msg.creds);

  // No `kind` (every client before Jellyfin, and the web player) is Plex.
  const cred = parseCred(msg);
  if (!cred) {
    send(ws, proto.authResult({ ok: false }));
    send(ws, proto.error("AUTH_FAILED", "Unknown sign-in kind."));
    return;
  }
  const mediaBrowser = cred.kind !== "plex";
  if (mediaBrowser && !limiterFor[cred.kind].hit(peer.ip || "?")) {
    send(ws, proto.authResult({ ok: false }));
    send(ws, proto.error("RATE_LIMITED", "Too many sign-in checks; wait a minute."));
    logW(`AUTH ${cred.kind} rate limited`, rooms.peerLabel(peer), peer.ip);
    return;
  }
  try {
    const auth = await verifyCred(cred);
    peer.cred = cred;
    peer.auth = auth;
    deps.channels?.noteName(auth.accountId, auth.name);
    notePlexOwners(peer, auth);
    send(ws, proto.authResult({ ok: true, servers: access.serverList(peer), limits: limits() }));
    logI("AUTH ok", rooms.peerLabel(peer), cred.kind, `servers=${auth.servers.size}`);
  } catch (e) {
    const code = codeOf(e);
    // A failed check never leaves an older verification in place.
    peer.cred = null;
    peer.auth = null;
    send(ws, proto.authResult({ ok: false }));
    send(ws, proto.error(code, refusalText(cred.kind, code, e)));
    // The log names the host only, never the path or the token.
    if (mediaBrowser) logW("AUTH failed", rooms.peerLabel(peer), cred.kind, hostOf(cred.url), code, e?.detail || "");
    else logW("AUTH failed", rooms.peerLabel(peer), code);
  }
}

/**
 * `auth {creds:[…]}`: every source's sign-in at once ([verifyMulti]). OK when at least one is accepted;
 * the reply's `failed` names the others (by index) with their codes and words.
 */
async function handleMultiAuth(ws, peer, rawCreds) {
  const refuse = (code, text) => {
    peer.cred = null;
    peer.auth = null;
    send(ws, proto.authResult({ ok: false }));
    send(ws, proto.error(code, text));
  };
  if (rawCreds.length < 1 || rawCreds.length > MAX_CREDS) return refuse("AUTH_FAILED", `Send between 1 and ${MAX_CREDS} sign-ins.`);
  const creds = rawCreds.map(parseCred);
  if (creds.some((c) => !c)) return refuse("AUTH_FAILED", "Unknown sign-in kind.");
  if (creds.filter((c) => c.kind === "plex").length > 1) return refuse("AUTH_FAILED", "Only one Plex sign-in at a time.");
  // Each Jellyfin / Emby check counts against its own per-address limit.
  for (const c of creds) {
    if (c.kind !== "plex" && !limiterFor[c.kind].hit(peer.ip || "?")) {
      logW(`AUTH ${c.kind} rate limited (multi)`, rooms.peerLabel(peer), peer.ip);
      return refuse("RATE_LIMITED", "Too many sign-in checks; wait a minute.");
    }
  }
  const cred = { kind: "multi", creds };
  try {
    const auth = await verifyCred(cred);
    peer.cred = cred;
    peer.auth = auth;
    deps.channels?.noteName(auth.accountId, auth.name);
    notePlexOwners(peer, auth);
    const failed = auth.failed.map(({ i, code, message }) => ({ i, code, message }));
    send(ws, proto.authResult({ ok: true, servers: access.serverList(peer), limits: limits(), failed }));
    logI("AUTH ok", rooms.peerLabel(peer), `multi=${creds.map((c) => c.kind).join("+")}`, `servers=${auth.servers.size}`, `failed=${failed.length}`);
    for (const f of auth.failed) logW("AUTH part failed", rooms.peerLabel(peer), creds[f.i].kind, hostOf(creds[f.i].url || ""), f.code, f.detail);
  } catch (e) {
    const code = codeOf(e);
    peer.cred = null;
    peer.auth = null;
    const failed = (e.failed || []).map(({ i, code: c, message }) => ({ i, code: c, message }));
    send(ws, proto.authResult({ ok: false, failed }));
    send(ws, proto.error(code, e?.message || "No sign-in was accepted."));
    logW("AUTH failed", rooms.peerLabel(peer), `multi=${creds.map((c) => c.kind).join("+")}`, code);
  }
}

/**
 * Make sure the peer's verification is fresh (re-checking with plex.tv after AUTH_TTL_MS).
 * @returns {Promise<boolean>} false (with AUTH_REQUIRED sent) when the peer is not verified
 */
async function ensureAuth(ws, peer, { quiet = false } = {}) {
  if (!peer.auth) {
    if (!quiet) send(ws, proto.error("AUTH_REQUIRED", "Send {t:'auth', token} with your Plex token first."));
    return false;
  }
  if (wallNow() - peer.auth.verifiedAt < config.AUTH_TTL_MS || !peer.cred) return true;
  try {
    peer.auth = await verifyCred(peer.cred, peer.auth);
    return true;
  } catch (e) {
    if (e?.code === "AUTH_UNAVAILABLE") return true; // plex.tv (or the Jellyfin/Emby server) is down: keep the last answer
    const kind = peer.cred?.kind;
    peer.auth = null;
    peer.cred = null;
    send(ws, proto.error("AUTH_FAILED", PRODUCT[kind] ? `Your ${PRODUCT[kind]} sign-in is no longer valid.` : "Your sign-ins are no longer valid."));
    return false;
  }
}

// --- rooms ------------------------------------------------------------------------------------

async function handleListHosts(ws, peer) {
  if (!(await ensureAuth(ws, peer, { quiet: true }))) {
    send(ws, proto.hosts([], []));
    send(ws, proto.error("AUTH_REQUIRED", "Sign in to Plex to see rooms."));
    return;
  }
  const list = buildHostsList(rooms.allRooms(), peer);
  send(ws, proto.hosts(list, buildServersSummary(list, peer)));
  logD("LIST_HOSTS", rooms.peerLabel(peer), `count=${list.length}`);
}

async function handleHello(ws, peer, msg) {
  const role = msg.role;
  if (role !== "host" && role !== "client") {
    send(ws, proto.error("BAD_ROLE", "role must be 'host' or 'client'."));
    logW("HELLO bad role", peer.id, String(role).slice(0, 32));
    return;
  }
  if (!(await ensureAuth(ws, peer))) return;

  rooms.removePeerFromRoom(peer, "re-hello");

  peer.role = role;
  peer.name = plainText(msg.name, 48);

  logI("HELLO", rooms.peerLabel(peer));

  if (role === "host") {
    // ✅ A room always belongs to a Plex server the host can reach (the app and the player always
    // send it); a plex.tv account with no server can't host, so free accounts can't fill the server.
    const serverId = msg.serverId != null && msg.serverId !== "" ? String(msg.serverId) : null;
    if (!serverId) {
      send(ws, proto.error("NO_ACCESS", "Choose a Plex server to host a room."));
      logW("HOST rejected: no server", rooms.peerLabel(peer));
      peer.role = null;
      return;
    }
    if (!access.canAccess(peer, serverId)) {
      send(ws, proto.error("NO_ACCESS", "You don't have access to that Plex server."));
      logW("HOST rejected: no access to server", rooms.peerLabel(peer));
      peer.role = null;
      return;
    }
    if (rooms.roomCount() >= config.MAX_ROOMS) {
      send(ws, proto.error("TOO_MANY_ROOMS", "The server is at its room limit; try again later."));
      logW("HOST rejected: room limit", rooms.peerLabel(peer), `rooms=${rooms.roomCount()}`);
      peer.role = null;
      return;
    }
    // Counted after removePeerFromRoom above, so hosting again never counts this peer's old room.
    const accountId = peer.auth.accountId;
    const { byAccount, byIp } = rooms.countHostedRooms({ accountId, ip: peer.ip });
    if (byAccount >= config.MAX_ROOMS_PER_ACCOUNT || byIp >= config.MAX_ROOMS_PER_IP) {
      const max = byAccount >= config.MAX_ROOMS_PER_ACCOUNT ? config.MAX_ROOMS_PER_ACCOUNT : config.MAX_ROOMS_PER_IP;
      send(ws, proto.error("TOO_MANY_ROOMS", `You already have ${max} rooms open; close one first.`));
      logW("HOST rejected: per-host limit", rooms.peerLabel(peer), peer.ip, `account=${byAccount} ip=${byIp}`);
      peer.role = null;
      return;
    }
    // Both counters are hit, so a refused attempt still counts towards the minute.
    const okAccount = hostsByAccount.hit(String(accountId));
    const okIp = hostsByIp.hit(peer.ip || "?");
    if (!okAccount || !okIp) {
      // TOO_MANY_ROOMS, not RATE_LIMITED: both clients end a host attempt on it (they'd wait otherwise).
      send(ws, proto.error("TOO_MANY_ROOMS", "Too many rooms opened in the last minute; wait a minute."));
      logW("HOST rejected: creation rate", rooms.peerLabel(peer), peer.ip);
      peer.role = null;
      return;
    }

    const room = rooms.createRoom(peer, {
      serverId,
      serverName: peer.auth.servers.get(serverId)?.name || null,
      serverScopes: access.scopesOf(peer, serverId),
    });
    peer.roomKey = room.key;
    send(ws, proto.welcome({ role: "host", id: peer.id, key: room.key, tickMs: config.TICK_MS }));
    logI("HOST ready", rooms.roomLabel(room));
    return;
  }

  const key = normalizeRoomKey(msg.key);
  const room = rooms.getRoom(key);
  if (!room) {
    send(ws, proto.error("NO_ROOM", "Room not found. Check the key."));
    logW("CLIENT join failed", rooms.peerLabel(peer), "key", key.slice(0, 16));
    peer.role = null;
    return;
  }

  if (!access.canSeeRoom(peer, room)) {
    const otherAddress = access.isOtherAddress(peer, room);
    send(
      ws,
      proto.error(
        "NO_ACCESS",
        otherAddress
          ? "This room was opened through another address of that server. Sign in to it with the same address as the host."
          : "You don't have access to this room's Plex server."
      )
    );
    logW("CLIENT join rejected: no access", room.key, rooms.peerLabel(peer), otherAddress ? "(same server id, other address)" : "");
    peer.role = null;
    return;
  }

  if (room.clients.size >= config.MAX_CLIENTS_PER_ROOM) {
    send(ws, proto.error("ROOM_FULL", "That room is full."));
    logW("CLIENT join rejected: room full", room.key, rooms.peerLabel(peer));
    peer.role = null;
    return;
  }

  peer.roomKey = room.key;
  room.clients.add(peer);
  room.updatedAt = wallNow();

  const channel = room.host?.isAuto ? deps.channels?.welcomeInfo(room, peer) || null : null;
  send(ws, proto.welcome({ role: "client", id: peer.id, key: room.key, tickMs: config.TICK_MS, channel }));
  logI("CLIENT joined", rooms.roomLabel(room), "peer", rooms.peerLabel(peer), channel ? `channel canControl=${channel.canControl}` : "");

  broadcastRoom(room, proto.peerEvent("join", peer));

  if (room.state) {
    // freshSync, not proto.sync: bring the position up to now first, so a client
    // joining mid-item does not start out a tick behind.
    send(ws, freshSync(room));
    logD("CLIENT got initial sync", room.key, peer.id);
  }
  // A channel's viewers get its programme straight away (the web player's Schedule tab).
  if (channel) {
    const sched = deps.channels.scheduleForRoom(room);
    if (sched) send(ws, sched);
  }
}

function handleState(ws, peer, room, msg) {
  if (peer.role !== "host" || !room.host || room.host.id !== peer.id) {
    send(ws, proto.error("NOT_HOST", "Only the room host can send state."));
    logW("STATE from non-host", room.key, rooms.peerLabel(peer));
    return;
  }

  // Klex: the state's server must be the room's server, and one the host can reach.
  const claimed = msg.source && typeof msg.source === "object" && msg.source.serverId != null ? String(msg.source.serverId) : null;
  if (claimed) {
    if (claimed !== room.serverId) {
      send(ws, proto.error("SERVER_MISMATCH", "This room belongs to another Plex server; host again from this one."));
      logW("STATE rejected: server mismatch", room.key, rooms.peerLabel(peer));
      return;
    }
  }

  applyHostState(room, msg);
  sendClients(room, proto.sync(room));
}

function handleClientState(peer, room, msg) {
  if (peer.role !== "client") return;

  peer.clientState = {
    posMs: posInt(msg.posMs, 0),
    bufferedMs: posInt(msg.bufferedMs, 0),
    playing: !!msg.playing,
    playbackState: typeof msg.playbackState === "string" && /^[a-z]{1,16}$/i.test(msg.playbackState) ? msg.playbackState : "unknown",
    at: wallNow(),
  };

  logD(
    "CLIENT_STATE",
    room.key,
    peer.id,
    `posMs=${peer.clientState.posMs}`,
    `state=${peer.clientState.playbackState}`
  );
}

const CHANNEL_ACTIONS = ["play", "pause", "skip"];

function handleControlMsg(ws, peer, room, msg) {
  const action = msg.action;
  if (!isValidAction(action) && action !== "skip") return;

  // A live channel runs on its schedule, the same for every viewer. Only its creator or the Plex
  // server's owner may pause, play or skip it (for everyone); nobody can seek or stop it.
  if (room.host && room.host.isAuto && peer.id !== room.host.id) {
    const ch = deps.channels?.channelForRoom(room) || null;
    const admin = !!ch && access.canAdminChannel(peer, ch);
    if (admin && CHANNEL_ACTIONS.includes(action)) {
      const baseV = Number.isFinite(msg.baseV) ? msg.baseV | 0 : undefined;
      if (baseV !== undefined && baseV < (room.lastSemanticV | 0)) {
        send(ws, proto.error("STALE_CONTROL", "Your playback view is out of date; resyncing.", { curV: room.stateV }));
        send(ws, freshSync(room));
        return;
      }
      const r = deps.channels.control(ch.id, action, peer);
      if (r.error) send(ws, proto.error(r.error.code, r.error.message));
      return;
    }
    logD("[channel] ignored control", rooms.peerLabel(peer), action, "room", room.key, admin ? "(admin)" : "");
    notifyPeer(
      room,
      peer,
      "warn",
      admin ? "A live channel can't seek: pause, play or skip it instead." : "This is a live channel: it plays on its own schedule.",
      2500
    );
    return;
  }
  // `skip` exists only for channels; a people's room never relays it to its host.
  if (action === "skip") return;

  const posMs = Number.isFinite(msg.posMs) ? msg.posMs : undefined;
  const baseV = Number.isFinite(msg.baseV) ? msg.baseV | 0 : undefined;

  const result = handleControl(room, peer, action, posMs, baseV);

  // Announce only accepted controls, so a throttled, stale or no-op control stays silent.
  if (result.ok) announceControl(room, peer, action, posMs);
}

function handleNotify(ws, peer, room, msg) {
  const t = wallNow();
  if (t - peer.lastNotifyAt < config.NOTIFY_COOLDOWN_MS) {
    logD("NOTIFY throttled", room.key, rooms.peerLabel(peer));
    return;
  }
  peer.lastNotifyAt = t;

  const to = typeof msg.to === "string" ? msg.to : null;
  if (!sendNotification(room, peer, msg, to)) {
    send(ws, proto.error("BAD_NOTIFY", "Notification missing/invalid text."));
    logW("NOTIFY invalid", room.key, rooms.peerLabel(peer));
    return;
  }

  // The text is not logged: chat is nobody else's business.
  logD("NOTIFY", room.key, `from=${rooms.peerLabel(peer)}`, to ? "to=peer" : "to=room");
}

// --- live channels (management) ----------------------------------------------------------------

/** False (and answered RATE_LIMITED) when this account sends channel messages too fast. */
function channelOpAllowed(ws, peer) {
  if (channelOps.take(String(peer.auth.accountId))) return true;
  send(ws, proto.error("RATE_LIMITED", "Too many channel requests; wait a moment."));
  logW("CHANNEL rate limited", rooms.peerLabel(peer), peer.ip);
  return false;
}

async function handleChannelMsg(ws, peer, msg) {
  if (!(await ensureAuth(ws, peer))) return;
  if (!channelOpAllowed(ws, peer)) return;
  const serverId = msg.serverId != null ? String(msg.serverId) : "";
  if (isMediaBrowserServer(serverId)) {
    // ✅ NOT_MANAGER (never NO_ACCESS, which ends the player's room): live channels are Plex-only.
    send(ws, proto.error("NOT_MANAGER", "Live channels are only available for Plex servers."));
    logW("CHANNEL rejected: Jellyfin/Emby server", rooms.peerLabel(peer), msg.t);
    return;
  }
  if (!access.canManage(peer, serverId)) {
    // ✅ NOT_MANAGER, not NO_ACCESS: the player ends the room it is in on NO_ACCESS, and a host
    // trying a server it can't manage must keep its room.
    const name = peer.auth.servers.get(serverId)?.name;
    send(ws, proto.error("NOT_MANAGER", name ? `Only the server owner can add channels on ${name}.` : "You don't have access to that Plex server."));
    logW("CHANNEL rejected: not a manager", rooms.peerLabel(peer), msg.t);
    return;
  }
  if (!deps.channels) {
    send(ws, proto.error("SERVER_ERROR", "Live channels are not available."));
    return;
  }
  const ctx = {
    serverId,
    serverName: peer.auth.servers.get(serverId)?.name || "Plex server",
    accountId: peer.auth.accountId,
    peer,
  };
  const result = deps.channels.handle(msg, ctx);
  if (result.error) {
    send(ws, proto.error(result.error.code, result.error.message, result.error.extra || null));
    if (result.error.code === "NOT_CHANNEL_OWNER") logW("CHANNEL rejected: not creator/owner", rooms.peerLabel(peer), msg.t);
    return;
  }
  const list = deps.channels.listForServer(serverId, peer);
  send(ws, proto.channels(serverId, list));
  if (msg.t !== "channelList") logI("CHANNEL", msg.t, rooms.peerLabel(peer), `channels=${list.length}`);
}

/** `channelSchedule {key}`: a channel room's programme, for anyone who may see that room. */
async function handleChannelSchedule(ws, peer, msg) {
  if (!(await ensureAuth(ws, peer))) return;
  if (!channelOpAllowed(ws, peer)) return;
  const room = rooms.getRoom(normalizeRoomKey(msg.key));
  const sched = room && access.canSeeRoom(peer, room) && deps.channels ? deps.channels.scheduleForRoom(room) : null;
  if (!sched) {
    // ✅ NO_CHANNEL, not NO_ROOM / NO_ACCESS: the player ends the room it is in on those.
    send(ws, proto.error("NO_CHANNEL", "That isn't a live channel you can see."));
    return;
  }
  send(ws, sched);
}

// --- dispatch ---------------------------------------------------------------------------------

/** Dispatch one parsed message. May return a promise; connection.js handles them one at a time. */
function dispatch(ws, peer, msg) {
  switch (msg.t) {
    case "ping":
      // Answered even before auth, so clients can measure clock offset early.
      return void send(ws, proto.pong(Number.isFinite(msg.ts) ? msg.ts : wallNow()));
    case "auth":
      return handleAuth(ws, peer, msg);
    case "listHosts":
      return handleListHosts(ws, peer);
    case "hello":
      return handleHello(ws, peer, msg);
    case "channelList":
    case "channelSave":
    case "channelDelete":
    case "channelReorder":
    case "channelControl":
      return handleChannelMsg(ws, peer, msg);
    case "channelSchedule":
      return handleChannelSchedule(ws, peer, msg);
    default:
      break;
  }

  if (!peer.role || !peer.roomKey) {
    send(ws, proto.error("NOT_JOINED", "Send {t:'hello',...} first."));
    logD("MSG not joined", peer.id, msg.t);
    return;
  }

  const room = rooms.getRoom(peer.roomKey);
  if (!room) {
    send(ws, proto.error("ROOM_GONE", "Room no longer exists."));
    peer.roomKey = null;
    logW("ROOM gone", rooms.peerLabel(peer));
    return;
  }

  switch (msg.t) {
    case "state":
      return handleState(ws, peer, room, msg);
    case "clientState":
      return handleClientState(peer, room, msg);
    case "control":
      return handleControlMsg(ws, peer, room, msg);
    case "notify":
      return handleNotify(ws, peer, room, msg);
    default:
      send(ws, proto.error("UNKNOWN_TYPE", `Unknown message type: ${String(msg.t).slice(0, 32)}`));
      logW("UNKNOWN msg", room.key, rooms.peerLabel(peer), String(msg.t).slice(0, 32));
  }
}

/**
 * Re-check members whose verification is older than AUTH_TTL_MS; a peer that lost access to its
 * room's server is removed with NO_ACCESS (and close 4001, which every client treats as final).
 * Called from the tick loop; checks run in the background.
 */
function revalidateMembers() {
  const t = wallNow();
  for (const room of rooms.allRooms()) {
    const members = [...room.clients];
    if (room.host && !room.host.isAuto) members.push(room.host);
    for (const p of members) {
      if (!p.auth || !p.cred || p.revalidating || t - p.auth.verifiedAt < config.AUTH_TTL_MS) continue;
      p.revalidating = true;
      verifyCred(p.cred, p.auth)
        .then((auth) => {
          p.auth = auth;
        })
        .catch((e) => {
          if (e?.code === "AUTH_UNAVAILABLE") return;
          p.auth = null;
          p.cred = null;
        })
        .finally(() => {
          p.revalidating = false;
          const r = p.roomKey ? rooms.getRoom(p.roomKey) : null;
          if (r && !access.canSeeRoom(p, r)) evictForAccess(p, r);
        });
    }
  }
}

function evictForAccess(peer, room) {
  logW("ACCESS lost, removing", rooms.peerLabel(peer), "room", room.key);
  send(peer.ws, proto.error("NO_ACCESS", "You no longer have access to this room's Plex server."));
  rooms.removePeerFromRoom(peer, "access lost");
  try {
    peer.ws?.close(4001, "NO_ACCESS");
  } catch {
    /* gone */
  }
}

module.exports = { dispatch, configure, revalidateMembers, limits };

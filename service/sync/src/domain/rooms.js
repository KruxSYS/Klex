"use strict";

/**
 * Peers, rooms, and the registry that owns them.
 *
 * There is exactly one way a room loses its host (`handleHostLoss`). The old
 * code had two: one path kicked the clients with a reason, the other silently
 * nulled the host and left viewers waiting out a ten minute idle timer with no
 * idea the stream was over.
 */

const { config } = require("../config");
const { wallNow, monoMs } = require("../lib/clock");
const { makePeerId, makeRoomKey, normalizeRoomKey } = require("../lib/ids");
const { addressKey, siteKey } = require("../lib/ip");
const { logI, logD, logW } = require("../lib/log");
const { send, sendRaw, broadcastRoom } = require("../ws/transport");
const proto = require("../ws/protocol");

/** @type {Map<string, Room>} */
const rooms = new Map();
/** @type {Map<import("ws"), Peer>} */
const peers = new Map();
/** @type {Map<string, number>} connection count per remote address (per /64 for IPv6, and per /48 as "…/48") */
const connsByIp = new Map();
/** A /48 may hold this many times MAX_CONNS_PER_IP: a company or a campus, not a tunnel full of /64s. */
const SITE_FACTOR = 5;

/**
 * @typedef {Object} Peer
 * @property {string} id
 * @property {string|null} name
 * @property {"host"|"client"|null} role
 * @property {import("ws")|null} ws
 * @property {string|null} roomKey
 * @property {number} lastSeen
 * @property {number} lastControlAt
 * @property {number} lastNotifyAt
 * @property {Object|null} clientState
 * @property {boolean} isAuto
 * @property {boolean} alive      heartbeat: did we see a pong since the last ping
 * @property {number} missedPings
 */

/**
 * @typedef {Object} Room
 * @property {string} key
 * @property {Peer|null} host
 * @property {Set<Peer>} clients
 * @property {number} createdAt
 * @property {number} updatedAt
 * @property {Object|null} state
 * @property {number} hostClock     wall-clock stamp of the current posMs (on the wire)
 * @property {number} advanceMono   monotonic stamp of the last playhead advance
 * @property {number} stateV
 * @property {number} controlSeq
 * @property {number} lastSemanticV stateV at the last non-positional change
 * @property {string|null} lastAnnouncedMediaKey
 * @property {number} lastDiscordAnnounceAt
 * @property {Object|null} autoHostMeta
 * @property {string|null} serverId    Plex machineIdentifier the room belongs to (null: not known yet, unlisted)
 * @property {string|null} serverName
 * @property {string[]|null} serverScopes  Jellyfin/Emby: the addresses the host reaches that server at (access.canSeeRoom)
 * @property {string|null} channelId   set for a live channel's room
 */

function newPeer(ws) {
  return {
    id: makePeerId(),
    name: null,
    role: null,
    ws,
    roomKey: null,
    lastSeen: wallNow(),
    lastControlAt: 0,
    lastNotifyAt: 0,
    clientState: null,
    isAuto: false,
    alive: true,
    missedPings: 0,
    // Klex: verified Plex access (plex/verify.js). The token is kept only in memory, only to
    // re-check access when the cached answer expires; it is never logged or sent anywhere but plex.tv.
    cred: null,
    auth: null,
    authPending: false,
    authAttempts: 0,
    authWindowStart: 0,
    ip: ws ? ipOf(ws) : null,
    rateStrikes: 0,
  };
}

function makeAutoHostPeer(name) {
  const p = newPeer(null);
  p.id = "AUTOHOST_" + p.id.slice(0, 6);
  p.name = name;
  p.role = "host";
  p.isAuto = true;
  return p;
}

// --- labels for logging ----------------------------------------------------

function wsLabel(ws) {
  try {
    const sock = ws?._socket;
    return `${ws?._klexIp || sock?.remoteAddress || "?"}:${sock?.remotePort || "?"}`;
  } catch {
    return "?";
  }
}

function peerLabel(peer) {
  if (!peer) return "(none)";
  const n = peer.name ? `"${peer.name}"` : "(no-name)";
  const r = peer.role || "(no-role)";
  return `${peer.id} ${r}${peer.isAuto ? ":AUTO" : ""} ${n}`;
}

function roomLabel(room) {
  return `${room.key} host=${peerLabel(room.host)} clients=${room.clients.size}`;
}

// --- registry --------------------------------------------------------------

function roomCount() {
  return rooms.size;
}

function getRoom(key) {
  return rooms.get(normalizeRoomKey(key)) || null;
}

function allRooms() {
  return rooms.values();
}

/**
 * @param {Peer} hostPeer
 * @param {{serverId?: string|null, serverName?: string|null, serverScopes?: string[]|null, key?: string|null, channelId?: string|null}} [opts]
 * @returns {Room}
 */
function createRoom(hostPeer, opts = {}) {
  const wanted = opts.key ? normalizeRoomKey(opts.key) : null;
  const key = wanted && !rooms.has(wanted) ? wanted : makeRoomKey((k) => rooms.has(k));
  const t = wallNow();
  const room = {
    key,
    host: hostPeer,
    clients: new Set(),
    createdAt: t,
    updatedAt: t,
    state: null,
    hostClock: t,
    advanceMono: monoMs(),
    stateV: 0,
    controlSeq: 0,
    lastSemanticV: 0,
    lastAnnouncedMediaKey: null,
    lastDiscordAnnounceAt: 0,
    autoHostMeta: null,
    serverId: opts.serverId ? String(opts.serverId) : null,
    serverName: opts.serverName || null,
    serverScopes: opts.serverScopes || null,
    channelId: opts.channelId || null,
  };
  rooms.set(key, room);
  logI("ROOM create", key, "by", peerLabel(hostPeer));
  return room;
}

/**
 * Open rooms hosted by people (channels excluded): those of one Plex account and those from one
 * client address, for the per-account / per-address hosting limits.
 * @returns {{byAccount: number, byIp: number}}
 */
function countHostedRooms({ accountId, ip }) {
  let byAccount = 0;
  let byIp = 0;
  for (const room of rooms.values()) {
    const h = room.host;
    if (!h || h.isAuto) continue;
    if (accountId != null && h.auth?.accountId === accountId) byAccount += 1;
    if (ip && h.ip === ip) byIp += 1;
  }
  return { byAccount, byIp };
}

function deleteRoom(room, why) {
  rooms.delete(room.key);
  logI("ROOM delete", room.key, `(${why})`);
}

function maybeDeleteRoom(room) {
  if (!room.host && room.clients.size === 0) {
    deleteRoom(room, "empty");
    return true;
  }
  return false;
}

/**
 * The single host-loss path: tell every client why, close their sockets, and
 * drop the room.
 */
function handleHostLoss(room, code = "HOST_DISCONNECTED", message = "Host disconnected. Room closed.") {
  // The player leaves the room on a host "leave" event, so send it first.
  broadcastRoom(room, proto.peerEvent("leave", { ...(room.host || {}), role: "host" }));

  const errText = JSON.stringify(proto.error(code, message));
  for (const c of room.clients) {
    sendRaw(c.ws, errText);
    try {
      c.ws.close(4001, code);
    } catch {
      /* socket already gone */
    }
    c.roomKey = null;
  }

  room.clients.clear();
  room.host = null;
  room.state = null;
  room.updatedAt = wallNow();
  deleteRoom(room, `host lost: ${code}`);
}

/** Remove a peer from whatever room it is in. */
function removePeerFromRoom(peer, reason = "leave") {
  if (!peer.roomKey) return;

  const room = getRoom(peer.roomKey);
  const oldKey = peer.roomKey;
  peer.roomKey = null;

  if (!room) {
    logD("ROOM missing on removePeerFromRoom", oldKey, peerLabel(peer));
    return;
  }

  if (peer.role === "host" && room.host && room.host.id === peer.id) {
    logI("ROOM host disconnected", room.key, "peer", peerLabel(peer), "reason", reason);
    handleHostLoss(room, "HOST_DISCONNECTED");
    return;
  }

  if (room.clients.delete(peer)) {
    room.updatedAt = wallNow();
    logI("ROOM client left", room.key, "peer", peerLabel(peer), "reason", reason);
    broadcastRoom(room, proto.peerEvent("leave", peer));
  }

  maybeDeleteRoom(room);
}

/** Close rooms whose host has been gone longer than ROOM_IDLE_MS. */
function sweepIdleRooms() {
  const t = wallNow();
  for (const room of [...rooms.values()]) {
    if (room.host) continue;
    if (t - room.updatedAt <= config.ROOM_IDLE_MS) continue;

    logI("ROOM idle close", room.key, `clients=${room.clients.size}`);
    const errText = JSON.stringify(proto.error("ROOM_CLOSED", "Room closed due to no host."));
    for (const c of room.clients) {
      sendRaw(c.ws, errText);
      try {
        c.ws.close(4002, "ROOM_CLOSED");
      } catch {
        /* socket already gone */
      }
      c.roomKey = null;
    }
    room.clients.clear();
    deleteRoom(room, "idle");
  }
}

// --- connection accounting ------------------------------------------------

/** The client address: set from X-Forwarded-For at upgrade when TRUST_PROXY is on (ws._klexIp). */
function ipOf(ws) {
  if (ws && ws._klexIp) return ws._klexIp;
  try {
    return addressKey(ws?._socket?.remoteAddress);
  } catch {
    return "?";
  }
}

/** @returns {boolean} false when this IP is over its connection limit */
function trackConnection(ws) {
  const ip = ipOf(ws);
  const n = count(ip, 1);
  const site = siteKey(ip);
  const inSite = site ? count(site, 1) : 0;
  if (n > config.MAX_CONNS_PER_IP || inSite > config.MAX_CONNS_PER_IP * SITE_FACTOR) {
    logW("CONN limit exceeded", ip, `conns=${n}`);
    return false;
  }
  return true;
}

function count(key, by) {
  const n = (connsByIp.get(key) || 0) + by;
  if (n <= 0) connsByIp.delete(key);
  else connsByIp.set(key, n);
  return n;
}

function untrackConnection(ws) {
  const ip = ipOf(ws);
  const site = siteKey(ip);
  count(ip, -1);
  if (site) count(site, -1);
}

module.exports = {
  rooms,
  peers,
  newPeer,
  makeAutoHostPeer,
  createRoom,
  getRoom,
  allRooms,
  roomCount,
  countHostedRooms,
  deleteRoom,
  maybeDeleteRoom,
  handleHostLoss,
  removePeerFromRoom,
  sweepIdleRooms,
  trackConnection,
  untrackConnection,
  wsLabel,
  ipOf,
  peerLabel,
  roomLabel,
};

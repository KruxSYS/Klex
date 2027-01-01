"use strict";

/**
 * Every outgoing message shape, in one place.
 *
 * The deployed web player parses these by hand, so the field names and meanings
 * here are a contract. Keeping all of them in a single module means wire
 * compatibility can be reviewed by reading one file. If you change anything in
 * here, you are changing the client protocol - see README "Wire contract".
 *
 * Fields the player actually reads (do not drop):
 *   welcome  : id, role, key
 *   hosts    : hosts[] -> key, hostName, clientCount, source.serverName/serverId,
 *              media, playing
 *   sync     : stateV, state{ media, source.serverId, posMs, playing }
 *   control  : action, posMs
 *   notify   : from.name, from.id, level, text, ttlMs, at
 *   error    : code, message
 *   peer     : event, peer.role
 *   clients  : peers[] -> id, name, role, posMs, playing, playbackState, bufferedMs
 *   pong     : ts, serverTime
 *
 * Klex additions (all additive; nothing above changed):
 *   auth     : ok, servers[] {serverId, serverName, owned, canManage}, limits   (reply to `auth`);
 *              failed[] {i, code, message} when several sign-ins were sent and some were refused
 *   hosts    : hosts[] gain `serverId`; the message gains servers[] {serverId, serverName, rooms,
 *              channels}. Only rooms on Plex servers the connection verified access to are listed.
 *   channels : serverId, channels[]   (reply to channelList / channelSave / channelDelete / channelReorder)
 *   error    : new codes AUTH_REQUIRED, AUTH_FAILED, AUTH_UNAVAILABLE, NO_ACCESS, NOT_MANAGER, SERVER_MISMATCH,
 *              LIMIT_REACHED (+ limit, max), BAD_CHANNEL, RATE_LIMITED
 *   close    : 4008 AUTH_TIMEOUT, 4009 RATE_LIMITED (4001-4003 unchanged)
 *
 * Live channels v2 (creator-bound channels; all additive, older clients ignore them):
 *   welcome  : `channel` {id, name, canControl, paused} when a client joins a channel's room
 *   channels : channels[] gain paused, mine, canAdmin, creatorName (only when known), now.durationMs
 *   schedule : key, channelId, paused, serverTime, items[] {ratingKey, type, title, grandparentTitle,
 *              parentIndex, index, year, durationMs, startMs, endMs}   (reply to channelSchedule, and
 *              pushed to a channel room after a control, an edit or a change of item)
 *   error    : new code NOT_CHANNEL_OWNER; STALE_CONTROL also answers a channelControl whose
 *              ratingKey is no longer on
 *   Inbound  : control {action: play|pause|skip} in a channel room (creator / server owner only),
 *              channelControl {serverId, id, action, ratingKey?}, channelSchedule {key}.
 *              A channel control is never relayed as a `control` frame: viewers follow the `sync`.
 */

const { wallNow } = require("../lib/clock");

/** Snapshot of room.state in the exact shape clients expect. */
function statePayload(state) {
  if (!state) {
    return {
      source: null,
      media: null,
      playing: false,
      posMs: 0,
      rate: 1.0,
      durMs: null,
      updatedAt: wallNow(),
    };
  }
  return {
    source: state.source ?? null,
    media: state.media ?? null,
    playing: !!state.playing,
    posMs: state.posMs ?? 0,
    rate: state.rate ?? 1.0,
    durMs: state.durMs ?? null,
    updatedAt: state.updatedAt,
  };
}

function welcome({ role = null, id, key = undefined, tickMs, channel = null }) {
  const msg = { t: "welcome", role, id, serverTime: wallNow(), tickMs };
  // `key` is omitted entirely (not null) for the pre-join welcome, matching the
  // original server: the player tests `msg.role === "host" && msg.key`.
  if (key !== undefined) msg.key = key;
  if (channel) msg.channel = channel;
  return msg;
}

/** A channel's programme: what is on now and next, with start/end times (server wall clock). */
function schedule({ key, channelId, paused, items, serverTime }) {
  return { t: "schedule", key, channelId, paused: !!paused, items, serverTime: serverTime ?? wallNow() };
}

function error(code, message, extra = null) {
  const msg = { t: "error", code, message };
  if (extra && typeof extra === "object") Object.assign(msg, extra);
  return msg;
}

function hosts(list, servers = []) {
  return { t: "hosts", hosts: list, servers, serverTime: wallNow() };
}

/** Reply to `auth`. Never echoes the token or any account detail beyond the server list. */
/**
 * `failed` (2.7.0, only for a multi-source sign-in): the sources that weren't accepted, by their index in
 * the request's `creds`, with the error code and the server's words; absent otherwise.
 */
function authResult({ ok, servers = [], limits = null, failed = null }) {
  const out = { t: "auth", ok: !!ok, servers, limits, serverTime: wallNow() };
  if (failed && failed.length) out.failed = failed;
  return out;
}

function channels(serverId, list) {
  return { t: "channels", serverId, channels: list, serverTime: wallNow() };
}

function sync(room) {
  return {
    t: "sync",
    serverTime: wallNow(),
    hostClock: room.hostClock,
    stateV: room.stateV,
    state: statePayload(room.state),
  };
}

/** A sync that reports "no media" without mutating the room. Used by `stop`. */
function syncCleared(room) {
  return {
    t: "sync",
    serverTime: wallNow(),
    hostClock: room.hostClock,
    stateV: room.stateV,
    state: {
      source: room.state?.source ?? null,
      media: null,
      playing: false,
      posMs: 0,
      rate: room.state?.rate ?? 1.0,
      durMs: null,
      updatedAt: room.state?.updatedAt ?? wallNow(),
    },
  };
}

function control({ action, posMs, ctlSeq, baseV, by }) {
  const msg = { t: "control", action };
  if (Number.isFinite(posMs)) msg.posMs = Math.max(0, Math.floor(posMs));
  msg.ctlSeq = ctlSeq;
  msg.baseV = baseV;
  msg.by = { id: by.id, name: by.name, role: by.role };
  msg.at = wallNow();
  return msg;
}

function notify({ id, key, level, text, ttlMs, from }) {
  return {
    t: "notify",
    id,
    key,
    level,
    text,
    ttlMs,
    from: from ? { id: from.id, name: from.name, role: from.role } : null,
    at: wallNow(),
  };
}

function peerEvent(event, peer) {
  return {
    t: "peer",
    event,
    peer: { id: peer?.id ?? null, name: peer?.name ?? null, role: peer?.role ?? null },
    at: wallNow(),
  };
}

function clients(key, peers) {
  return { t: "clients", key, peers, serverTime: wallNow() };
}

function pong(ts) {
  return { t: "pong", ts, serverTime: wallNow() };
}

module.exports = {
  statePayload,
  welcome,
  error,
  hosts,
  authResult,
  channels,
  schedule,
  sync,
  syncCleared,
  control,
  notify,
  peerEvent,
  clients,
  pong,
};

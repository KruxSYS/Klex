"use strict";

/**
 * Inbound message dispatch.
 *
 * Accepted types: listHosts, hello, state, clientState, control, notify, ping.
 */

const { config } = require("../config");
const { wallNow } = require("../lib/clock");
const { normalizeRoomKey } = require("../lib/ids");
const { logI, logD, logW } = require("../lib/log");
const { posInt } = require("../lib/util");
const { send, broadcastRoom, sendClients } = require("./transport");
const proto = require("./protocol");
const rooms = require("../domain/rooms");
const { applyHostState, mediaKey, freshSync } = require("../domain/sync");
const { handleControl, isValidAction } = require("../domain/controls");
const { sendNotification, notifyPeer } = require("../domain/notify");
const { buildHostsList } = require("../domain/snapshots");

/** Announce the control that was just accepted. */
function announceControl(room, peer, action, posMs) {
  const who = peer.name || "Someone";
  const text =
    action === "seek"
      ? `${who} seeked to ${Math.floor((posMs || 0) / 1000)}s`
      : `${who} pressed ${action}`;
  sendNotification(room, peer, { text, level: "info", ttlMs: 3000 });
}

function handleListHosts(ws, peer) {
  const list = buildHostsList(rooms.allRooms());
  send(ws, proto.hosts(list));
  logI("LIST_HOSTS", rooms.peerLabel(peer), `count=${list.length}`);
}

function handleHello(ws, peer, msg) {
  const role = msg.role;
  if (role !== "host" && role !== "client") {
    send(ws, proto.error("BAD_ROLE", "role must be 'host' or 'client'."));
    logW("HELLO bad role", peer.id, role);
    return;
  }

  rooms.removePeerFromRoom(peer, "re-hello");

  peer.role = role;
  peer.name = typeof msg.name === "string" ? msg.name.slice(0, 48) : null;

  logI("HELLO", rooms.peerLabel(peer));

  if (role === "host") {
    if (rooms.roomCount() >= config.MAX_ROOMS) {
      send(ws, proto.error("TOO_MANY_ROOMS", "The server is at its room limit; try again later."));
      logW("HOST rejected: room limit", rooms.peerLabel(peer), `rooms=${rooms.roomCount()}`);
      peer.role = null;
      return;
    }

    const room = rooms.createRoom(peer);
    peer.roomKey = room.key;
    send(ws, proto.welcome({ role: "host", id: peer.id, key: room.key, tickMs: config.TICK_MS }));
    logI("HOST ready", rooms.roomLabel(room));
    return;
  }

  const key = normalizeRoomKey(msg.key);
  const room = rooms.getRoom(key);
  if (!room) {
    send(ws, proto.error("NO_ROOM", "Room not found. Check the key."));
    logW("CLIENT join failed", rooms.peerLabel(peer), "key", key);
    return;
  }

  if (room.clients.size >= config.MAX_CLIENTS_PER_ROOM) {
    send(ws, proto.error("ROOM_FULL", "That room is full."));
    logW("CLIENT join rejected: room full", room.key, rooms.peerLabel(peer));
    return;
  }

  peer.roomKey = room.key;
  room.clients.add(peer);
  room.updatedAt = wallNow();

  send(ws, proto.welcome({ role: "client", id: peer.id, key: room.key, tickMs: config.TICK_MS }));
  logI("CLIENT joined", rooms.roomLabel(room), "peer", rooms.peerLabel(peer));

  broadcastRoom(room, proto.peerEvent("join", peer));

  if (room.state) {
    // freshSync, not proto.sync: bring the position up to now first, so a client
    // joining mid-item does not start out a tick behind.
    send(ws, freshSync(room));
    logD("CLIENT got initial sync", room.key, peer.id);
  }
}

function handleState(ws, peer, room, msg) {
  if (peer.role !== "host" || !room.host || room.host.id !== peer.id) {
    send(ws, proto.error("NOT_HOST", "Only the room host can send state."));
    logW("STATE from non-host", room.key, rooms.peerLabel(peer));
    return;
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
    playbackState: typeof msg.playbackState === "string" ? msg.playbackState.slice(0, 16) : "unknown",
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

function handleControlMsg(ws, peer, room, msg) {
  const action = msg.action;
  if (!isValidAction(action)) return;

  // The AutoHost channel cannot be stopped by a viewer; it is a continuous
  // broadcast and there would be nothing to restart it. Pause and seek stay
  // allowed, with the channel watchdog guaranteeing it resumes.
  if (action === "stop" && room.host && room.host.isAuto && peer.id !== room.host.id) {
    logI("[autohost] ignored STOP from viewer", rooms.peerLabel(peer), "room", room.key);
    notifyPeer(room, peer, "warn", "Stop is disabled on this live channel.", 2500);
    return;
  }

  const posMs = Number.isFinite(msg.posMs) ? msg.posMs : undefined;
  const baseV = Number.isFinite(msg.baseV) ? msg.baseV | 0 : undefined;

  const result = handleControl(room, peer, action, posMs, baseV);

  // Announce only accepted controls. This used to fire first, so a throttled,
  // stale or no-op control still told the room "X pressed pause".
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

  logI(
    "NOTIFY",
    room.key,
    `from=${rooms.peerLabel(peer)}`,
    to ? `to=${to}` : "to=room",
    `level=${msg.level || "info"}`
  );
}

/** Dispatch one parsed message. */
function dispatch(ws, peer, msg) {
  if (msg.t === "listHosts") return handleListHosts(ws, peer);
  if (msg.t === "hello") return handleHello(ws, peer, msg);

  if (msg.t === "ping") {
    // Answered even before joining, so clients can measure clock offset early.
    return void send(ws, proto.pong(Number.isFinite(msg.ts) ? msg.ts : wallNow()));
  }

  if (!peer.role || !peer.roomKey) {
    send(ws, proto.error("NOT_JOINED", "Send {t:'hello',...} first."));
    logW("MSG not joined", peer.id, msg.t);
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
      send(ws, proto.error("UNKNOWN_TYPE", `Unknown message type: ${msg.t}`));
      logW("UNKNOWN msg", room.key, rooms.peerLabel(peer), msg.t);
  }
}

module.exports = { dispatch };

// WebSocket transport: connect, reconnect, and message routing.
//
// The wire contract is service/sync/src/ws/protocol.js (and its README's "Wire contract").
// Klex scopes rooms by Plex server: every connection first sends `auth` with the Plex token, and
// the server lists and admits only rooms and channels on servers that account can reach.

import { LS_WS_URL, LS_NAME, ROOMS_POLL_MS, RECONNECT_BASE_MS, RECONNECT_MAX_MS, defaultWsUrl } from "./config.js?v=__ASSET_V__";
import { el } from "./dom.js?v=__ASSET_V__";
import { state, wsOpen, isClient, isHost } from "./state.js?v=__ASSET_V__";
import { logLine, showToast } from "./log.js?v=__ASSET_V__";
import { positionMs, durationMs } from "./player.js?v=__ASSET_V__";
import {
  addClockSample,
  applySync,
  applyRemoteControl,
  startClockLoop,
  stopClockLoop,
  resetClockEstimate,
  startTelemetry,
  stopTelemetry,
  resetSyncState,
  setSender,
} from "./sync.js?v=__ASSET_V__";

/** UI callbacks. */
export const wsHooks = {
  onConnectionChanged: () => {},
  onRoleChanged: () => {},
  onRooms: () => {},
  onPeers: () => {},
  onChat: () => {},
  onHostControl: () => {},   // host received a control request
  onRoomEnded: () => {},
  onHostMediaWanted: () => null, // host: build the media payload
  onAuth: () => {},          // { ok, servers[], limits } from the sync server
  onChannels: () => {},      // channel manager replies
  onChannelRoom: () => {},   // joined a room: welcome.channel (null = a people's room)
  onSchedule: () => {},      // a channel room's programme (`schedule`)
  onServerError: () => {},   // every server error, after the default handling
};

/** Plain words for the sync server's error codes (the code is kept for the log). */
export function errorText(code, fallback) {
  switch (code) {
    case "AUTH_REQUIRED": return "Sign in to Plex to see rooms.";
    case "AUTH_FAILED": return "Plex didn't accept your sign-in. Sign out and sign in again.";
    case "AUTH_UNAVAILABLE": return "Can't check your Plex access right now. Retrying shortly.";
    case "NO_ACCESS": return "You don't have access to that room's Plex server.";
    case "NOT_MANAGER": return fallback || "Only the server owner can add channels on that Plex server.";
    case "NOT_CHANNEL_OWNER": return fallback || "Only the channel's creator or the server owner can do that.";
    case "NO_CHANNEL": return "That live channel isn't available.";
    case "SERVER_MISMATCH": return "This room belongs to another Plex server. Stop hosting and host again from this server.";
    case "LIMIT_REACHED": return fallback || "A limit was reached.";
    case "BAD_CHANNEL": return fallback || "That channel isn't valid.";
    case "RATE_LIMITED": return "Slow down: too many messages.";
    // The server says which limit (its own room cap, yours, or the rate of new rooms).
    case "TOO_MANY_ROOMS": return fallback || "The sync server is full right now. Try again later.";
    case "NO_ROOM": return "That room doesn't exist any more.";
    case "ROOM_FULL": return "That room is full.";
    case "HOST_DISCONNECTED": return "The host left. The room is closed.";
    case "ROOM_CLOSED": return "The room was closed.";
    default: return fallback || code;
  }
}

/** The server this socket talks to. */
export function wsUrl() {
  return el.wsUrl.value.trim() || defaultWsUrl();
}

export function send(obj) {
  if (!wsOpen()) return;
  state.ws.send(JSON.stringify(obj));
}
setSender(send);

// ----------------------------------------------------------------
// Reconnection
// ----------------------------------------------------------------

let reconnectTimer = null;
let reconnectAttempts = 0;
let intentionalClose = false;
let rejoinKey = null;
let rejoinRole = null;
let roomsPoll = null;
let hostStateTimer = null;
let didAutoJoin = false;
// Set by restart(): open a fresh connection as soon as the current one has closed.
let reopenAfterClose = false;
/** Why the last connection attempt failed (shown on the choice screen), or null. */
let lastFailure = null;
let closingWithRejoin = false;

function cancelReconnect() {
  if (reconnectTimer) clearTimeout(reconnectTimer);
  reconnectTimer = null;
}

function scheduleReconnect() {
  if (intentionalClose || reconnectTimer) return;
  if (!state.plexToken) return; // nothing useful to do without a Plex sign-in

  const delay = Math.min(RECONNECT_MAX_MS, RECONNECT_BASE_MS * 2 ** Math.min(5, reconnectAttempts));
  reconnectAttempts += 1;

  showToast("warn", "Connection", `Reconnecting in ${Math.round(delay / 1000)}s…`, Math.min(delay, 4000));
  logLine("warn", `reconnecting in ${delay}ms (attempt ${reconnectAttempts})`);

  reconnectTimer = setTimeout(() => {
    reconnectTimer = null;
    connect({ isRetry: true });
  }, delay);
}

function resumeAfterReconnect() {
  if (rejoinRole === "client" && rejoinKey) {
    logLine("info", "rejoining room", rejoinKey);
    joinRoom(rejoinKey);
    return;
  }
  if (rejoinRole === "host") {
    // A host's room dies with its socket; the old key cannot be resurrected.
    showToast("warn", "Hosting", "Reconnected — start hosting again to open a new room.", 8000);
    rejoinRole = null;
    return;
  }
  attemptAutoJoin();
}

// ----------------------------------------------------------------
// Auto-join by URL
// ----------------------------------------------------------------

export function autoJoinKeyFromUrl() {
  try {
    const key = (new URL(window.location.href).searchParams.get("key") || "").trim().toUpperCase();
    return key || null;
  } catch {
    return null;
  }
}

function attemptAutoJoin() {
  if (didAutoJoin) return;
  const key = autoJoinKeyFromUrl();
  if (!key || !wsOpen() || state.wsRole) return;
  didAutoJoin = true;
  joinRoom(key);
}

// ----------------------------------------------------------------
// Connect / disconnect
// ----------------------------------------------------------------

export function connect(opts = {}) {
  const isRetry = !!opts.isRetry;

  if (!state.plexToken) {
    if (!isRetry) showToast("warn", "Plex sign-in required", "Sign in to Plex before connecting.", 7000);
    return;
  }

  const url = wsUrl();

  cancelReconnect();
  intentionalClose = false;

  try {
    const custom = el.wsUrl.value.trim();
    if (custom) localStorage.setItem(LS_WS_URL, custom);
    else localStorage.removeItem(LS_WS_URL);
    localStorage.setItem(LS_NAME, el.clientName.value.trim());
  } catch {}

  let ws;
  try {
    ws = new WebSocket(url);
  } catch (e) {
    logLine("error", "websocket construction failed", e?.message || String(e));
    scheduleReconnect();
    return;
  }
  state.ws = ws;

  ws.onopen = () => {
    const wasRetry = reconnectAttempts > 0;
    reconnectAttempts = 0;
    lastFailure = null;

    // First frame on every connection: prove our Plex access. The server holds later messages
    // until it has checked the token with plex.tv, so listHosts/hello can follow at once.
    sendAuth();
    listRooms();
    startRoomsPoll();

    resetClockEstimate();
    startClockLoop();

    wsHooks.onConnectionChanged(true);

    if (wasRetry) resumeAfterReconnect();
    else attemptAutoJoin();

    showToast("success", "Connection", wasRetry ? "Reconnected" : "Connected", 2500);
  };

  ws.onmessage = (ev) => {
    let msg = null;
    try {
      msg = JSON.parse(ev.data);
    } catch {}
    if (!msg?.t) return;
    route(msg);
  };

  ws.onclose = (ev) => {
    // A browser hides the HTTP status of a refused handshake; the close code is all there is.
    if (!intentionalClose && !reopenAfterClose) {
      lastFailure = ev && ev.code && ev.code !== 1000 ? `closed ${ev.code}${ev.reason ? ` ${ev.reason}` : ""}` : "connection lost";
    }
    // Remember where we were before local teardown clears it.
    if (!intentionalClose) {
      rejoinRole = state.wsRole;
      rejoinKey = state.wsKey;
    } else {
      rejoinRole = null;
      rejoinKey = null;
    }

    stopClockLoop();
    resetClockEstimate();
    stopRoomsPoll();
    stopHostStateLoop();
    stopTelemetry();

    state.ws = null;
    state.wsRole = null;
    state.wsKey = null;
    state.hostState = null;
    state.lastSyncMsg = null;
    state.lastPeers = [];
    state.peerStates = new Map();
    state.authServers = [];
    resetSyncState();

    // The hooks below run before the retry is scheduled: tell them a client will rejoin.
    closingWithRejoin = !intentionalClose && rejoinRole === "client" && !!rejoinKey && !!state.plexToken;
    try {
      wsHooks.onConnectionChanged(false);
      wsHooks.onRoleChanged(null);
      wsHooks.onPeers([]);
      wsHooks.onRooms([]);
    } finally {
      closingWithRejoin = false;
    }

    if (reopenAfterClose) {
      reopenAfterClose = false;
      setTimeout(() => connect(), 0);
    } else if (intentionalClose) showToast("warn", "Connection", "Disconnected", 2500);
    else scheduleReconnect();
  };

  ws.onerror = () => {
    // onclose always follows, and that is where the retry is scheduled.
    logLine("error", "websocket error");
  };
}

export function disconnect() {
  intentionalClose = true;
  cancelReconnect();
  reconnectAttempts = 0;
  rejoinKey = null;
  rejoinRole = null;
  if (!state.ws) return;
  try {
    state.ws.close(1000, "client disconnect");
  } catch {}
}

// ----------------------------------------------------------------
// Routing
// ----------------------------------------------------------------

function route(msg) {
  switch (msg.t) {
    case "welcome":
      state.wsId = msg.id || state.wsId;
      if (msg.role === "host" && msg.key) {
        state.wsRole = "host";
        state.wsKey = String(msg.key).toUpperCase();
        startHostStateLoop();
        wsHooks.onRoleChanged("host");
        showToast("success", "Hosting", `Room ${state.wsKey}`, 6500);
        wsHooks.onChat({ at: Date.now(), fromName: "system", text: `Hosting room ${state.wsKey}`, level: "success" });
        sendHostState();
      } else {
        if (msg.role === "client") {
          // A live channel's room says so, and whether we may pause / play / skip it.
          state.channel = msg.channel && typeof msg.channel === "object" ? { ...msg.channel } : null;
          if (!state.channel) state.schedule = null;
          wsHooks.onChannelRoom(state.channel);
        }
        attemptAutoJoin();
      }
      return;

    case "schedule":
      if (!state.wsKey || String(msg.key || "").toUpperCase() !== state.wsKey) return;
      state.schedule = msg;
      if (state.channel) state.channel.paused = !!msg.paused;
      wsHooks.onSchedule(msg);
      return;

    case "auth":
      state.authServers = Array.isArray(msg.servers) ? msg.servers : [];
      state.authLimits = msg.limits || null;
      wsHooks.onAuth(msg);
      return;

    case "hosts":
      wsHooks.onRooms(msg.hosts || [], Array.isArray(msg.servers) ? msg.servers : []);
      return;

    case "channels":
      wsHooks.onChannels(msg);
      return;

    case "clients":
      ingestPeers(Array.isArray(msg.peers) ? msg.peers : []);
      return;

    case "pong":
      if (Number.isFinite(msg.ts) && Number.isFinite(msg.serverTime)) addClockSample(msg.ts, msg.serverTime);
      return;

    case "sync":
      state.lastSyncAt = Date.now();
      if (Number.isFinite(msg.stateV)) state.lastSyncStateV = msg.stateV;
      state.hostState = msg.state || null;
      state.lastSyncMsg = msg;
      applySync(state.hostState, msg);
      return;

    case "control":
      if (isHost()) {
        wsHooks.onHostControl(msg);
        setTimeout(sendHostState, 50);
      } else {
        applyRemoteControl(msg);
      }
      return;

    case "notify":
      wsHooks.onChat({
        at: msg.at || Date.now(),
        fromName: msg.from?.name || msg.from?.id || "unknown",
        fromId: msg.from?.id || null,
        text: String(msg.text || ""),
        level: msg.level || "info",
      });
      showToast(msg.level || "info", msg.from?.name || "Message", String(msg.text || ""), Number(msg.ttlMs || 6000));
      return;

    case "error": {
      const code = msg.code || "ERROR";
      const text = errorText(code, msg.message || "");
      logLine("warn", `server error ${code}`, msg.message || "");
      wsHooks.onServerError(msg);
      if (code === "STALE_CONTROL") return;
      // Listing without auth is answered with an empty list plus AUTH_REQUIRED: not worth a toast.
      if (code === "AUTH_REQUIRED" && !state.wsRole) return;
      wsHooks.onChat({ at: Date.now(), fromName: "server", text, level: "error" });
      showToast("error", "Sync server", text, 7000);
      if (["HOST_DISCONNECTED", "ROOM_CLOSED", "ROOM_GONE", "NO_ROOM", "NO_ACCESS", "ROOM_FULL"].includes(code) && state.wsRole) {
        wsHooks.onRoomEnded(code);
      }
      if ((code === "NO_ACCESS" || code === "TOO_MANY_ROOMS") && isHost()) {
        state.wsRole = null;
        wsHooks.onRoleChanged(null);
      }
      return;
    }

    case "peer":
      if (msg.event === "leave" && msg.peer?.role === "host" && isClient()) {
        wsHooks.onRoomEnded("HOST_LEFT");
      }
      return;

    default:
      return;
  }
}

function ingestPeers(peers) {
  const seen = new Set();
  state.lastPeers = peers.filter((p) => p && p.id && !seen.has(p.id) && (seen.add(p.id), true));

  const next = new Map();
  for (const p of state.lastPeers) {
    const prev = state.peerStates.get(p.id);
    const st = p.state && typeof p.state === "object" ? p.state : p;
    const touched =
      Number.isFinite(st.posMs) || typeof st.playing === "boolean" || st.playbackState || Number.isFinite(st.bufferedMs);

    next.set(p.id, {
      id: p.id,
      name: p.name || prev?.name || null,
      role: p.role || prev?.role || null,
      posMs: Number.isFinite(st.posMs) ? st.posMs : (prev?.posMs ?? null),
      playing: typeof st.playing === "boolean" ? st.playing : (prev?.playing ?? null),
      playbackState: st.playbackState || prev?.playbackState || null,
      bufferedMs: Number.isFinite(st.bufferedMs) ? st.bufferedMs : (prev?.bufferedMs ?? null),
      updatedAt: touched ? Date.now() : (prev?.updatedAt ?? null),
    });
  }
  state.peerStates = next;
  wsHooks.onPeers(state.lastPeers);
}

// ----------------------------------------------------------------
// Rooms
// ----------------------------------------------------------------

export function sendAuth() {
  if (state.plexToken) send({ t: "auth", token: state.plexToken });
}

export function listRooms() {
  send({ t: "listHosts" });
}

/** The Plex server a hosted room is tied to: what is playing, else the server chosen in the flow. */
export function hostServerId() {
  return String(state.current?.serverId || el.hostServer.value || "") || null;
}

function startRoomsPoll() {
  stopRoomsPoll();
  roomsPoll = setInterval(() => {
    if (wsOpen()) listRooms();
  }, ROOMS_POLL_MS);
}

function stopRoomsPoll() {
  if (roomsPoll) clearInterval(roomsPoll);
  roomsPoll = null;
}

export function joinRoom(key) {
  key = String(key || "").trim().toUpperCase();
  if (!key || !wsOpen()) return;

  resetSyncState();
  state.wsRole = "client";
  state.wsKey = key;
  state.channel = null;
  state.schedule = null;

  send({ t: "hello", role: "client", name: el.clientName.value.trim() || "WebClient", key });

  startTelemetry();
  wsHooks.onRoleChanged("client");
  wsHooks.onChat({ at: Date.now(), fromName: "system", text: `Joined room ${key}`, level: "info" });
}

export function leaveRoom() {
  state.wsRole = null;
  state.wsKey = null;
  state.channel = null;
  state.schedule = null;
  state.hostState = null;
  state.lastSyncMsg = null;
  state.lastSyncStateV = -1;
  state.peerStates = new Map();
  state.lastPeers = [];
  resetSyncState();
  stopTelemetry();
  stopHostStateLoop();
  wsHooks.onRoleChanged(null);
  wsHooks.onPeers([]);
}

export function startHosting() {
  if (!wsOpen()) return;
  if (!state.plexToken) {
    showToast("warn", "Plex", "Sign in to Plex first", 6000);
    return;
  }
  resetSyncState();
  state.wsRole = "host";
  state.wsKey = null;
  const serverId = hostServerId();
  if (!serverId) {
    showToast("warn", "Hosting", "Choose a Plex server first.", 6000);
    state.wsRole = null;
    return;
  }
  send({ t: "hello", role: "host", name: el.clientName.value.trim() || "WebHost", serverId });
  wsHooks.onRoleChanged("host");
}

export function stopHosting() {
  if (!isHost()) return;
  disconnect();
}

/**
 * Close this connection and open a new one at once, quietly: how a host ends its room (the server
 * closes a host's room with its socket), and how a changed name or sync server takes effect.
 */
export function restart() {
  if (!state.ws) return connect();
  reopenAfterClose = true;
  intentionalClose = true;
  cancelReconnect();
  reconnectAttempts = 0;
  rejoinKey = null;
  rejoinRole = null;
  try {
    state.ws.close(1000, "client restart");
  } catch {}
}

/** True while a lost client connection is about to rejoin its room (the player stays up). */
export function isRejoining() {
  return closingWithRejoin;
}

/** Whether a connection is being attempted or retried, and why the last one failed. */
export function connectionInfo() {
  return { connecting: !!state.ws && !wsOpen(), retrying: !!reconnectTimer, lastFailure, url: wsUrl() };
}

// ----------------------------------------------------------------
// Host state broadcast
// ----------------------------------------------------------------

/**
 * What the host tells the room it is playing.
 *
 * Built from the authoritative Plex metadata, so season/episode numbers are
 * always present when Plex knows them. Clients no longer trust this for display,
 * but sending complete data still saves them a lookup.
 */
export function buildHostMediaPayload() {
  const cur = state.current;
  if (!cur?.ratingKey) return null;
  const m = cur.meta || {};
  const rk = String(cur.ratingKey);

  return {
    id: rk,
    ratingKey: rk,
    key: rk,
    type: m.type || null,
    title: m.title || cur.title || null,
    grandparentTitle: m.grandparentTitle || null,
    parentTitle: m.parentTitle || null,
    parentIndex: Number.isFinite(m.parentIndex) ? m.parentIndex : null,
    index: Number.isFinite(m.index) ? m.index : null,
    year: Number.isFinite(m.year) ? m.year : null,
    guid: m.guid || null,
    durationMs: m.durationMs || null,
  };
}

export function sendHostState() {
  if (!wsOpen() || !isHost() || !state.wsKey) return;

  const media = buildHostMediaPayload();
  const playing = !el.video.paused && !el.video.ended;

  send({
    t: "state",
    source: state.current.serverId
      ? {
          serverId: String(state.current.serverId),
          serverName: state.current.serverName || state.serverMap.get(String(state.current.serverId))?.name || null,
        }
      : null,
    media,
    playing: media ? playing : false,
    posMs: media ? positionMs() : 0,
    rate: 1.0,
    durMs: media ? durationMs() || null : null,
  });
}

export function startHostStateLoop() {
  stopHostStateLoop();
  hostStateTimer = setInterval(() => {
    if (isHost()) sendHostState();
  }, 1000);
}

export function stopHostStateLoop() {
  if (hostStateTimer) clearInterval(hostStateTimer);
  hostStateTimer = null;
}

// ----------------------------------------------------------------
// Control
// ----------------------------------------------------------------

/** Client -> host: ask the room to do something. */
export function sendControl(action, posMs) {
  if (!wsOpen() || !isClient() || !state.wsKey) return;
  const msg = { t: "control", action };
  if (Number.isFinite(posMs)) msg.posMs = Math.max(0, Math.floor(posMs));
  if (Number.isFinite(state.lastSyncStateV) && state.lastSyncStateV >= 0) msg.baseV = state.lastSyncStateV;
  send(msg);
}

/** Ask for the programme of the channel room we are in (answered with `schedule`). */
export function requestSchedule() {
  if (!wsOpen() || !state.wsKey || !state.channel) return;
  send({ t: "channelSchedule", key: state.wsKey });
}

export function sendChat({ text, to = "all", level = "info", ttlMs = 6000 }) {
  const body = String(text || "").trim();
  if (!body || !wsOpen() || !state.wsKey || !state.wsRole) return false;
  const msg = { t: "notify", level, text: body, ttlMs };
  if (typeof to === "string" && to.startsWith("peer:")) msg.to = to.slice("peer:".length);
  send(msg);
  return true;
}

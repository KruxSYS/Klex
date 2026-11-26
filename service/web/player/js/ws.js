// WebSocket transport: connect, reconnect, and message routing.
//
// The relay is external to this repo, so the message shape here is fixed.

import { LS_WS_URL, LS_NAME, ROOMS_POLL_MS, RECONNECT_BASE_MS, RECONNECT_MAX_MS } from "./config.js?v=04b6547eb0";
import { el } from "./dom.js?v=04b6547eb0";
import { state, wsOpen, isClient, isHost } from "./state.js?v=04b6547eb0";
import { logLine, showToast } from "./log.js?v=04b6547eb0";
import { positionMs, durationMs } from "./player.js?v=04b6547eb0";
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
} from "./sync.js?v=04b6547eb0";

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
};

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

  const url = el.wsUrl.value.trim();
  if (!url) return;

  cancelReconnect();
  intentionalClose = false;

  try {
    localStorage.setItem(LS_WS_URL, url);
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

  ws.onclose = () => {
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
    resetSyncState();

    wsHooks.onConnectionChanged(false);
    wsHooks.onRoleChanged(null);
    wsHooks.onPeers([]);
    wsHooks.onRooms([]);

    if (intentionalClose) showToast("warn", "Connection", "Disconnected", 2500);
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
        attemptAutoJoin();
      }
      return;

    case "hosts":
      wsHooks.onRooms(msg.hosts || []);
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
      const text = msg.message || "";
      wsHooks.onChat({ at: Date.now(), fromName: "server", text: `${code}: ${text}`, level: "error" });
      showToast("error", "Server", `${code}: ${text}`, 7000);
      if (code === "STALE_CONTROL") return;
      if (["HOST_DISCONNECTED", "ROOM_CLOSED", "ROOM_GONE", "NO_ROOM"].includes(code)) {
        wsHooks.onRoomEnded(code);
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

export function listRooms() {
  send({ t: "listHosts" });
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

  send({ t: "hello", role: "client", name: el.clientName.value.trim() || "WebClient", key });

  startTelemetry();
  wsHooks.onRoleChanged("client");
  wsHooks.onChat({ at: Date.now(), fromName: "system", text: `Joined room ${key}`, level: "info" });
}

export function leaveRoom() {
  state.wsRole = null;
  state.wsKey = null;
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
  send({ t: "hello", role: "host", name: el.clientName.value.trim() || "WebHost" });
  wsHooks.onRoleChanged("host");
}

export function stopHosting() {
  if (!isHost()) return;
  disconnect();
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

export function sendChat({ text, to = "all", level = "info", ttlMs = 6000 }) {
  const body = String(text || "").trim();
  if (!body || !wsOpen() || !state.wsKey || !state.wsRole) return false;
  const msg = { t: "notify", level, text: body, ttlMs };
  if (typeof to === "string" && to.startsWith("peer:")) msg.to = to.slice("peer:".length);
  send(msg);
  return true;
}

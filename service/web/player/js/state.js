// Shared mutable state.
//
// One exported object rather than exported `let`s: ES module bindings are
// read-only for importers, so state that several modules write has to live
// behind an object they all mutate.

import { LS_TOKEN, RATINGKEY_CACHE_MS, METADATA_CACHE_MS, STREAM_META_CACHE_MS } from "./config.js?v=__ASSET_V__";

export const state = {
  // --- connection ---
  ws: null,
  wsRole: null, // "client" | "host" | null
  wsKey: null,
  wsId: null,
  mode: "client", // the UI's selected role, independent of wsRole

  // --- sync server auth: [{serverId, serverName, owned, canManage}] ---
  authServers: [],
  authLimits: null,

  // --- plex ---
  plexToken: localStorage.getItem(LS_TOKEN) || null,
  /** serverId -> { name, token, candidates, bestUri, bestAt } */
  serverMap: new Map(),

  // --- current media ---
  current: emptyCurrent(),

  // --- live channel room (client): welcome.channel {id, name, canControl, paused} and the last
  // `schedule` message; null in a people's room ---
  channel: null,
  schedule: null,

  // --- client sync ---
  hostState: null,
  lastSyncAt: 0,
  lastSyncStateV: -1,
  /** Last whole sync message, kept for its hostClock/serverTime stamps. */
  lastSyncMsg: null,

  // --- peers ---
  lastPeers: [],
  peerStates: new Map(),

  // --- clock ---
  clockSamples: [],
  clockOffsetMs: 0, // serverNow - clientNow
  clockRttMs: 0,

  // --- resolution memo ---
  lastResolveKey: null,
  lastResolved: null,
};

export function emptyCurrent() {
  return {
    serverId: null,
    serverName: null,
    ratingKey: null,
    endpoint: null,
    title: null,
    session: null, // Plex transcode session; changes with quality/audio/subs
    // Plex playback session (X-Plex-Session-Identifier): one per title, kept
    // across those rebuilds, so the server shows a single "Now Playing" entry.
    playbackSession: null,
    dashUrl: null,
    hlsUrl: null,
    meta: null, // authoritative metadata from Plex
    prefs: null,
    streams: null, // { audio: [], subs: [], partId }
    partId: null,
    /** What the transcode decision actually chose, for display. */
    decision: null,
    /** The re-encode budget found for this stream (kbps), when there is one. */
    budgetKbps: null,
    /** Whether the running stream has subtitles burned into the picture. */
    builtBurnedIn: false,
    /** Intro/credit markers, when Plex reports them. */
    markers: [],
  };
}

export function resetCurrent() {
  state.current = emptyCurrent();
}

// ----------------------------------------------------------------
// Time-boxed caches
// ----------------------------------------------------------------

function makeCache(ttlMs) {
  const map = new Map();
  return {
    get(key) {
      const hit = map.get(key);
      if (!hit) return null;
      if (Date.now() - hit.at > ttlMs) {
        map.delete(key);
        return null;
      }
      return hit.value;
    },
    put(key, value) {
      map.set(key, { at: Date.now(), value });
      return value;
    },
    delete(key) {
      map.delete(key);
    },
    clear() {
      map.clear();
    },
  };
}

export const ratingKeyCache = makeCache(RATINGKEY_CACHE_MS);
export const metadataCache = makeCache(METADATA_CACHE_MS);
export const streamMetaCache = makeCache(STREAM_META_CACHE_MS);

export function clearMediaCaches() {
  ratingKeyCache.clear();
  metadataCache.clear();
  streamMetaCache.clear();
  state.lastResolveKey = null;
  state.lastResolved = null;
}

export function isHost() {
  return state.wsRole === "host";
}

export function isClient() {
  return state.wsRole === "client";
}

export function wsOpen() {
  return !!state.ws && state.ws.readyState === WebSocket.OPEN;
}

/** Token for the server the current media lives on, falling back to the account token. */
export function tokenForCurrent() {
  const id = state.current?.serverId;
  if (id && state.serverMap.has(String(id))) {
    return state.serverMap.get(String(id))?.token || state.plexToken;
  }
  return state.plexToken;
}

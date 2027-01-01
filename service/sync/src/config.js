"use strict";

/**
 * All environment parsing and validation lives here. Nothing else reads
 * process.env. Invalid values are collected and reported at boot by
 * validateOrExit(), so a typo stops the server with a clear message.
 *
 * Klex holds no Plex token of its own: viewers prove their access with their
 * own token (see plex/verify.js), and live channels are described by item
 * metadata that the owner's browser sends (see channels/).
 */

const errors = [];
const warnings = [];

function str(name, fallback = null) {
  const v = process.env[name];
  if (v == null) return fallback;
  const s = String(v).trim();
  return s === "" ? fallback : s;
}

function int(name, fallback, { min = -Infinity, max = Infinity } = {}) {
  const raw = str(name);
  if (raw == null) return fallback;
  const n = Number(raw);
  if (!Number.isFinite(n)) {
    errors.push(`${name} must be a number, got ${JSON.stringify(raw)}`);
    return fallback;
  }
  const v = Math.floor(n);
  if (v < min || v > max) {
    errors.push(`${name} must be between ${min} and ${max}, got ${v}`);
    return fallback;
  }
  return v;
}

/** Strict boolean: only "1"/"true"/"yes"/"on" enable. */
function bool(name, fallback = false) {
  const raw = str(name);
  if (raw == null) return fallback;
  return ["1", "true", "yes", "on"].includes(raw.toLowerCase());
}

function list(name, fallback = []) {
  const raw = str(name);
  if (raw == null) return fallback;
  return raw
    .split(",")
    .map((s) => s.trim())
    .filter(Boolean);
}

// --- server ----------------------------------------------------------------

const PORT = int("PORT", 8765, { min: 1, max: 65535 });
const LOG_LEVEL = (str("LOG_LEVEL", "info") || "info").toLowerCase();
if (!["quiet", "info", "debug"].includes(LOG_LEVEL)) {
  errors.push(`LOG_LEVEL must be quiet|info|debug, got ${JSON.stringify(LOG_LEVEL)}`);
}
const DATA_DIR = str("DATA_DIR", "/data");

const TICK_MS = int("TICK_MS", 1000, { min: 100, max: 10000 });
const ROOM_IDLE_MS = int("ROOM_IDLE_MS", 10 * 60 * 1000);
const CONTROL_COOLDOWN_MS = int("CONTROL_COOLDOWN_MS", 350);

// WebSocket liveness: a peer missing this many pings in a row is dropped.
const HEARTBEAT_MS = int("HEARTBEAT_MS", 15000, { min: 1000 });
const HEARTBEAT_MISSES = int("HEARTBEAT_MISSES", 2, { min: 1 });

// --- abuse limits (the endpoint is public) --------------------------------

const MAX_ROOMS = int("MAX_ROOMS", 200, { min: 1 });
const MAX_CLIENTS_PER_ROOM = int("MAX_CLIENTS_PER_ROOM", 50, { min: 1 });
const MAX_CONNS_PER_IP = int("MAX_CONNS_PER_IP", 20, { min: 1 });
const CONN_RATE_PER_MIN = int("CONN_RATE_PER_MIN", 30, { min: 1 });
const MSG_RATE_PER_SEC = int("MSG_RATE_PER_SEC", 20, { min: 1 });
const MSG_BURST = int("MSG_BURST", 60, { min: 1 });
/** Every message except channelSave. */
const MAX_MSG_BYTES = int("MAX_MSG_BYTES", 16 * 1024, { min: 1024 });
/** channelSave carries up to MAX_ITEMS_PER_CHANNEL items. */
const MAX_CHANNEL_MSG_BYTES = int("MAX_CHANNEL_MSG_BYTES", 256 * 1024, { min: 16 * 1024 });
const AUTH_TIMEOUT_MS = int("AUTH_TIMEOUT_MS", 15000, { min: 1000 });
/** Open connections in all. The per-address limits don't stop many addresses at once; this does. */
const MAX_CONNS = int("MAX_CONNS", 2000, { min: 10 });
/** channel* messages per account per minute (each answer can be over a megabyte). */
const CHANNEL_RATE_PER_MIN = int("CHANNEL_RATE_PER_MIN", 30, { min: 1 });
/** plex.tv checks per client address per minute (each connection may also try 5 per minute). */
const AUTH_RATE_PER_MIN = int("AUTH_RATE_PER_MIN", 30, { min: 1 });
/** Open rooms one Plex account may host, and one client address. */
const MAX_ROOMS_PER_ACCOUNT = int("MAX_ROOMS_PER_ACCOUNT", 3, { min: 1 });
const MAX_ROOMS_PER_IP = int("MAX_ROOMS_PER_IP", 5, { min: 1 });
/** Rooms created per account and per address per minute (a re-hello closes one room and opens another). */
const HOST_RATE_PER_MIN = int("HOST_RATE_PER_MIN", 10, { min: 1 });

/** Browser Origins allowed besides the same host. No Origin (native apps) is always allowed. */
const ALLOWED_ORIGINS = list("ALLOWED_ORIGINS", ["https://klex.kruxsys.com"]).map((o) => o.replace(/\/+$/, "").toLowerCase());
/** Trust X-Forwarded-For / X-Forwarded-Host (only nginx can reach this container). */
const TRUST_PROXY = bool("TRUST_PROXY", false);

// --- Plex verification ------------------------------------------------------

const AUTH_TTL_MS = int("AUTH_TTL_MS", 5 * 60 * 1000, { min: 10000 });
const AUTH_CACHE_MAX = int("AUTH_CACHE_MAX", 5000, { min: 10 });
const PLEX_TIMEOUT_MS = int("PLEX_TIMEOUT_MS", 8000, { min: 500 });

/**
 * plex.tv is fixed in production. The override exists only for the automated
 * tests and the mock stack, and only takes effect with KLEX_TEST_MODE=1.
 */
const TEST_MODE = bool("KLEX_TEST_MODE", false);
let PLEX_TV_BASE_URL = "https://plex.tv";
if (TEST_MODE && str("PLEX_TV_BASE_URL")) {
  PLEX_TV_BASE_URL = str("PLEX_TV_BASE_URL").replace(/\/+$/, "");
  warnings.push(`KLEX_TEST_MODE: plex.tv replaced by ${PLEX_TV_BASE_URL} - never use this in production`);
} else if (!TEST_MODE && str("PLEX_TV_BASE_URL")) {
  warnings.push("PLEX_TV_BASE_URL ignored (only honoured with KLEX_TEST_MODE=1)");
}

// --- Jellyfin verification --------------------------------------------------

/** Accept `auth {kind:"jellyfin", url, token}` (on|off). Off answers AUTH_FAILED with a clear message. */
const JELLYFIN_AUTH = bool("JELLYFIN_AUTH", true);
/**
 * Let the Jellyfin check reach private (RFC 1918), CGNAT and ULA addresses. Off by default: a public
 * sync server must not be usable to probe its own network or its host's LAN. Turn it on for a sync
 * server on your home network whose Jellyfin is on a private address. Loopback and link-local stay
 * refused either way.
 */
const JELLYFIN_PRIVATE_HOSTS = bool("JELLYFIN_PRIVATE_HOSTS", false);
/** Jellyfin checks per client address per minute (each one fetches from an address the client names). */
const JELLYFIN_AUTH_RATE_PER_MIN = int("JELLYFIN_AUTH_RATE_PER_MIN", 10, { min: 1 });
const JELLYFIN_TIMEOUT_MS = int("JELLYFIN_TIMEOUT_MS", 5000, { min: 500, max: 15000 });
if (JELLYFIN_PRIVATE_HOSTS) warnings.push("JELLYFIN_PRIVATE_HOSTS=on: Jellyfin checks may reach private addresses on this network");

// --- Emby verification (2.7.0; the same rules as Jellyfin's) ----------------

/** Accept `auth {kind:"emby", url, token, userId, deviceId}` (on|off). Off answers AUTH_FAILED with a clear message. */
const EMBY_AUTH = bool("EMBY_AUTH", true);
/** As JELLYFIN_PRIVATE_HOSTS, for Emby checks. Off by default; loopback and link-local stay refused either way. */
const EMBY_PRIVATE_HOSTS = bool("EMBY_PRIVATE_HOSTS", false);
/** Emby checks per client address per minute. */
const EMBY_AUTH_RATE_PER_MIN = int("EMBY_AUTH_RATE_PER_MIN", 10, { min: 1 });
const EMBY_TIMEOUT_MS = int("EMBY_TIMEOUT_MS", 5000, { min: 500, max: 15000 });
/** Jellyfin / Emby checks per minute sent to one server, whoever asks (so this can't be used to flood it). */
const MEDIABROWSER_TARGET_PER_MIN = int("MEDIABROWSER_TARGET_PER_MIN", 120, { min: 1 });
/**
 * address (default): people share rooms when they use the same Jellyfin / Emby server id AND the same
 * address for it. A server id is public and a made-up server can claim any id, so the id alone proves
 * nothing. id: the id is enough; only for a private sync server whose users all trust each other.
 */
const MEDIABROWSER_MATCH = (str("MEDIABROWSER_MATCH", "address") || "address").toLowerCase();
if (!["address", "id"].includes(MEDIABROWSER_MATCH)) {
  errors.push(`MEDIABROWSER_MATCH must be address|id, got ${JSON.stringify(MEDIABROWSER_MATCH)}`);
}
if (MEDIABROWSER_MATCH === "id") warnings.push("MEDIABROWSER_MATCH=id: anyone who can sign in can claim any Jellyfin/Emby server id");
if (EMBY_PRIVATE_HOSTS) warnings.push("EMBY_PRIVATE_HOSTS=on: Emby checks may reach private addresses on this network");

// --- live channels ----------------------------------------------------------

const MAX_CHANNELS_PER_SERVER = int("MAX_CHANNELS_PER_SERVER", 5, { min: 0, max: 100 });
const MAX_ITEMS_PER_CHANNEL = int("MAX_ITEMS_PER_CHANNEL", 500, { min: 1, max: 5000 });
const MAX_SERVERS_PER_ACCOUNT = int("MAX_SERVERS_PER_ACCOUNT", 10, { min: 1, max: 100 });
/** All live channels together: their number, and the size of their data (it is kept in memory and in one file). */
const MAX_CHANNELS = int("MAX_CHANNELS", 500, { min: 0, max: 10000 });
const MAX_CHANNEL_DATA_BYTES = int("MAX_CHANNEL_DATA_BYTES", 32 * 1024 * 1024, { min: 1024 * 1024 });
/** owner: only server owners manage channels; shared: users the server is shared with too. */
const CHANNEL_MANAGERS = (str("CHANNEL_MANAGERS", "shared") || "shared").toLowerCase();
if (!["owner", "shared"].includes(CHANNEL_MANAGERS)) {
  errors.push(`CHANNEL_MANAGERS must be owner|shared, got ${JSON.stringify(CHANNEL_MANAGERS)}`);
}
/** Put in front of channel names in room lists, so they stand out from people's rooms. Blank disables. */
const CHANNEL_PREFIX = process.env.CHANNEL_PREFIX == null ? "📺" : String(process.env.CHANNEL_PREFIX).trim();

// --- notifications ----------------------------------------------------------

const NOTIFY_COOLDOWN_MS = int("NOTIFY_COOLDOWN_MS", 250);
const NOTIFY_TEXT_MAX = int("NOTIFY_TEXT_MAX", 240);
const NOTIFY_TTL_MIN = int("NOTIFY_TTL_MIN", 1500);
const NOTIFY_TTL_MAX = int("NOTIFY_TTL_MAX", 20000);

const config = Object.freeze({
  PORT,
  LOG_LEVEL,
  DATA_DIR,
  TICK_MS,
  ROOM_IDLE_MS,
  CONTROL_COOLDOWN_MS,
  HEARTBEAT_MS,
  HEARTBEAT_MISSES,
  MAX_ROOMS,
  MAX_CLIENTS_PER_ROOM,
  MAX_CONNS,
  MAX_CONNS_PER_IP,
  CHANNEL_RATE_PER_MIN,
  CONN_RATE_PER_MIN,
  MSG_RATE_PER_SEC,
  MSG_BURST,
  MAX_MSG_BYTES,
  MAX_CHANNEL_MSG_BYTES,
  AUTH_TIMEOUT_MS,
  AUTH_RATE_PER_MIN,
  MAX_ROOMS_PER_ACCOUNT,
  MAX_ROOMS_PER_IP,
  HOST_RATE_PER_MIN,
  ALLOWED_ORIGINS,
  TRUST_PROXY,
  AUTH_TTL_MS,
  AUTH_CACHE_MAX,
  PLEX_TIMEOUT_MS,
  TEST_MODE,
  PLEX_TV_BASE_URL,
  JELLYFIN_AUTH,
  JELLYFIN_PRIVATE_HOSTS,
  JELLYFIN_AUTH_RATE_PER_MIN,
  JELLYFIN_TIMEOUT_MS,
  EMBY_AUTH,
  EMBY_PRIVATE_HOSTS,
  EMBY_AUTH_RATE_PER_MIN,
  EMBY_TIMEOUT_MS,
  MEDIABROWSER_TARGET_PER_MIN,
  MEDIABROWSER_MATCH,
  MAX_CHANNELS_PER_SERVER,
  MAX_ITEMS_PER_CHANNEL,
  MAX_SERVERS_PER_ACCOUNT,
  MAX_CHANNELS,
  MAX_CHANNEL_DATA_BYTES,
  CHANNEL_MANAGERS,
  CHANNEL_PREFIX,
  NOTIFY_COOLDOWN_MS,
  NOTIFY_TEXT_MAX,
  NOTIFY_TTL_MIN,
  NOTIFY_TTL_MAX,
  // Kept for the snapshot code; Klex always publishes keys, but only to members of the server.
  HIDE_ROOM_KEYS: false,
});

function validateOrExit({ warn = console.warn, error = console.error } = {}) {
  for (const w of warnings) warn(`[config] ${w}`);
  if (errors.length) {
    for (const e of errors) error(`[config] ${e}`);
    error("[config] fix the environment and restart");
    process.exit(1);
  }
}

module.exports = { config, validateOrExit, errors, warnings };

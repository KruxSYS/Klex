"use strict";

/**
 * What a host may tell its room about the item it plays. Pure.
 *
 * ✅ The host's `state` used to be passed on as it came. Viewers' apps put the item id into requests to
 * their own Plex server, with their own token, so an id like "../sections/all/refresh?x=" made the
 * viewers' apps call something else there; and any other field, up to 16 KB of it, was sent to everyone
 * once a second. Only the fields the clients read pass now, checked and capped; the rest is dropped.
 * New media fields must be added here, or viewers never see them.
 */

const ID_RE = /^[A-Za-z0-9_-]{1,64}$/;
/** Older Android hosts send media.id as "plex:<ratingKey>". */
const MEDIA_ID_RE = /^(?:plex:)?[A-Za-z0-9_-]{1,64}$/;
const GUID_RE = /^[a-z][a-z0-9.+-]{0,60}:\/\/[^\s"'<>\\]{1,200}$/i;
const TYPE_RE = /^[a-z]{1,20}$/i;
const MAX_MS = 7 * 24 * 3600 * 1000;

/** Control characters, and the marks that reverse the direction of the text around them. */
// eslint-disable-next-line no-control-regex
const UNPRINTABLE = /[\u0000-\u001f\u007f-\u009f\u2028\u2029\u202a-\u202e\u2066-\u2069]/g;

/** Text to show someone else: printable, one line, trimmed and capped; null when nothing is left. */
function plainText(v, max) {
  if (typeof v !== "string") return null;
  // Cut first: a 16 KB string needn't be cleaned to keep 48 characters of it.
  const s = v.slice(0, max * 4).replace(UNPRINTABLE, " ").replace(/\s+/g, " ").trim();
  return s ? Array.from(s).slice(0, max).join("") : null;
}

const idOf = (re) => (v) => {
  if (typeof v === "number") return Number.isSafeInteger(v) && v >= 0 ? v : null;
  return typeof v === "string" && re.test(v) ? v : null;
};
const textOf = (max) => (v) => plainText(v, max);
const intOf = (min, max) => (v) => {
  if (v == null || v === "" || (typeof v !== "number" && typeof v !== "string")) return null;
  const n = Math.floor(Number(v));
  return Number.isFinite(n) && n >= min && n <= max ? n : null;
};
const match = (re) => (v) => (typeof v === "string" && re.test(v) ? v : null);

const FIELDS = {
  id: idOf(MEDIA_ID_RE),
  ratingKey: idOf(ID_RE),
  key: idOf(ID_RE),
  type: match(TYPE_RE),
  title: textOf(200),
  grandparentTitle: textOf(200),
  parentTitle: textOf(200),
  parentIndex: intOf(0, 100000),
  index: intOf(0, 1000000),
  year: intOf(0, 9999),
  guid: match(GUID_RE),
  durationMs: intOf(0, MAX_MS),
  duration: intOf(0, MAX_MS),
  backend: match(/^(?:plex|jellyfin|emby)$/),
};

/** The media payload to relay, or null when there is none. Fields keep their place on the wire (null if unusable). */
function cleanMedia(raw) {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return null;
  const out = {};
  for (const [name, clean] of Object.entries(FIELDS)) {
    if (Object.hasOwn(raw, name)) out[name] = clean(raw[name]);
  }
  // Read first by older Android clients.
  if (raw.plex && typeof raw.plex === "object") {
    const rk = idOf(ID_RE)(raw.plex.ratingKey);
    if (rk != null) out.plex = { ratingKey: rk };
  }
  return Object.values(out).some((v) => v != null) ? out : null;
}

/** `source` of a host's state: the server's id and name, nothing else (never an address). */
function cleanSource(raw) {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return null;
  const id = raw.serverId;
  return {
    serverId: typeof id === "string" && id.length <= 128 ? id : null,
    serverName: plainText(raw.serverName, 80),
  };
}

module.exports = { cleanMedia, cleanSource, plainText };

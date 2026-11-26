"use strict";

/**
 * Validation of a channel sent by the owner's browser (`channelSave`). Pure.
 *
 * The browser fetched the metadata from the owner's own Plex server; the server only accepts the
 * fields below, trimmed and capped, and never anything token-like. Anything else is dropped.
 */

const MIN_ITEM_MS = 30 * 1000;
const MAX_ITEM_MS = 12 * 60 * 60 * 1000;
const TYPES = new Set(["movie", "episode", "clip", "video"]);
const SOURCE_KINDS = new Set(["show", "season", "movie", "collection", "playlist"]);

function text(v, max) {
  if (typeof v !== "string") return null;
  const s = v.replace(/[\u0000-\u001f\u007f]/g, " ").replace(/\s+/g, " ").trim();
  return s ? s.slice(0, max) : null;
}

function intOrNull(v, min, max) {
  const n = Number(v);
  if (!Number.isFinite(n)) return null;
  const i = Math.floor(n);
  return i >= min && i <= max ? i : null;
}

function ratingKey(v) {
  const s = String(v ?? "").trim();
  return /^\d{1,12}$/.test(s) ? s : null;
}

/** One item, or null when unusable. */
function cleanItem(it) {
  if (!it || typeof it !== "object") return null;
  const rk = ratingKey(it.ratingKey);
  const durationMs = intOrNull(it.durationMs, MIN_ITEM_MS, MAX_ITEM_MS);
  const type = TYPES.has(it.type) ? it.type : null;
  if (!rk || !durationMs || !type) return null;
  const guid = typeof it.guid === "string" && /^[a-z]+:\/\/[\w./:-]{1,200}$/i.test(it.guid) ? it.guid : null;
  return {
    ratingKey: rk,
    type,
    title: text(it.title, 200) || "Untitled",
    grandparentTitle: text(it.grandparentTitle, 200),
    parentTitle: text(it.parentTitle, 200),
    parentIndex: intOrNull(it.parentIndex, 0, 10000),
    index: intOrNull(it.index, 0, 100000),
    year: intOrNull(it.year, 1800, 3000),
    guid,
    durationMs,
  };
}

function cleanSource(s) {
  if (!s || typeof s !== "object" || !SOURCE_KINDS.has(s.kind)) return null;
  const rk = ratingKey(s.ratingKey);
  if (!rk) return null;
  return { kind: s.kind, ratingKey: rk, title: text(s.title, 200) || "" };
}

/**
 * @param {object} raw          msg.channel
 * @param {{maxItems: number}} limits
 * @returns {{ok: true, channel: object} | {ok: false, code: string, message: string, extra?: object}}
 */
function validateChannel(raw, { maxItems }) {
  if (!raw || typeof raw !== "object") return { ok: false, code: "BAD_CHANNEL", message: "Missing channel." };
  const name = text(raw.name, 60);
  if (!name) return { ok: false, code: "BAD_CHANNEL", message: "Give the channel a name." };
  const group = text(raw.group, 40) || "Channels";
  const mode = raw.mode === "shuffle" ? "shuffle" : "inOrder";
  const id = raw.id == null || raw.id === "" ? null : String(raw.id);
  if (id && !/^[0-9a-f-]{36}$/i.test(id)) return { ok: false, code: "BAD_CHANNEL", message: "Bad channel id." };

  const rawItems = Array.isArray(raw.items) ? raw.items : [];
  if (rawItems.length > maxItems) {
    return {
      ok: false,
      code: "LIMIT_REACHED",
      message: `A channel can hold up to ${maxItems} items.`,
      extra: { limit: "itemsPerChannel", max: maxItems },
    };
  }
  const items = rawItems.map(cleanItem).filter(Boolean);
  if (!items.length) return { ok: false, code: "BAD_CHANNEL", message: "Add at least one movie or episode with a running time." };

  const sources = (Array.isArray(raw.sources) ? raw.sources : []).slice(0, 100).map(cleanSource).filter(Boolean);
  const order = intOrNull(raw.order, 0, 100000);
  return { ok: true, channel: { id, name, group, mode, order, sources, items, droppedItems: rawItems.length - items.length } };
}

module.exports = { validateChannel, cleanItem, cleanSource, MIN_ITEM_MS, MAX_ITEM_MS };

"use strict";

/**
 * The playhead: applying host state, and advancing time between host updates.
 *
 * Authority model (unchanged):
 *   - host-led rooms: the host is authoritative and pushes `state` every second;
 *     the server dead-reckons between those updates so late-joining clients and
 *     per-second syncs carry a current position.
 *   - AutoHost rooms: the server is authoritative and is the only thing moving
 *     the playhead.
 *
 * Two things changed:
 *   1. Elapsed time comes from a monotonic clock. It used to come from
 *      Date.now() deltas, so an NTP step backwards dragged every room's
 *      position backwards with it.
 *   2. `stateV` still increments on every update (the player sends it back as
 *      `baseV`), but a separate `lastSemanticV` records the version at the last
 *      *meaningful* change. Control staleness is judged against that, so a
 *      client pressing pause is no longer rejected merely because the host's
 *      1 Hz position push moved the version number. See controls.js.
 */

const { wallNow, monoMs } = require("../lib/clock");
const { clamp, posInt } = require("../lib/util");
const { logD } = require("../lib/log");
const { sendClients } = require("../ws/transport");
const proto = require("../ws/protocol");

/** Playback rates outside this range are nonsense and would run the clock away. */
const RATE_MIN = 0.1;
const RATE_MAX = 4.0;

/**
 * How far the reported position may differ from the dead-reckoned prediction
 * before we treat it as a seek rather than normal progress.
 */
const SEEK_EPSILON_MS = 3000;

/** Stable identity for a media item, used for change detection and announcements. */
function mediaKey(media) {
  if (!media) return null;
  const id = media.ratingKey ?? media.id ?? media.key ?? media.guid ?? null;
  const type = media.type ?? "unknown";
  if (!id) {
    const title = media.grandparentTitle || media.parentTitle || media.title || "unknown";
    const parent = media.parentTitle || "";
    return `${type}:${title}:${parent}`.slice(0, 200);
  }
  return `${type}:${String(id)}`;
}

/** Mark this version as a semantic change, so older controls are stale. */
function bumpSemantic(room) {
  room.lastSemanticV = room.stateV;
}

/**
 * Apply a `state` message from the authoritative host.
 * @returns {{mediaChanged: boolean}}
 */
function applyHostState(room, incoming) {
  const t = wallNow();

  const prev = room.state;
  const rate = clamp(Number.isFinite(incoming.rate) ? incoming.rate : 1.0, RATE_MIN, RATE_MAX);
  const media = incoming.media ?? null;
  const playing = media ? !!incoming.playing : false;

  let durMs = Number.isFinite(incoming.durMs) ? Math.floor(incoming.durMs) : null;
  if (durMs != null && durMs <= 0) durMs = null;

  let posMs = media ? posInt(incoming.posMs, 0) : 0;
  if (durMs != null) posMs = Math.min(posMs, durMs);

  const src =
    incoming.source && typeof incoming.source === "object"
      ? {
          serverId: incoming.source.serverId ?? null,
          serverName: incoming.source.serverName ?? null,
          baseUrl: incoming.source.baseUrl ?? null,
        }
      : null;

  // Did anything change that invalidates a client's view, as opposed to the
  // position simply having moved on?
  const prevKey = mediaKey(prev?.media);
  const nextKey = mediaKey(media);
  const mediaChanged = prevKey !== nextKey;
  const playingChanged = !!prev?.playing !== playing;

  let seeked = false;
  if (prev && !mediaChanged) {
    const elapsed = Math.max(0, monoMs() - room.advanceMono);
    const predicted = (prev.posMs ?? 0) + (prev.playing ? elapsed * (prev.rate ?? 1) : 0);
    seeked = Math.abs(posMs - predicted) > SEEK_EPSILON_MS;
  }

  room.state = { source: src, media, playing, posMs, rate, durMs, updatedAt: t };
  room.hostClock = t;
  room.advanceMono = monoMs();
  room.updatedAt = t;
  room.stateV = (room.stateV | 0) + 1;

  if (mediaChanged || playingChanged || seeked) bumpSemantic(room);

  logD(
    "STATE",
    room.key,
    `server=${src?.serverName || src?.serverId || "(none)"}`,
    `media=${media?.title || media?.grandparentTitle || media?.id || "(none)"}`,
    `playing=${playing}`,
    `posMs=${posMs}`,
    `stateV=${room.stateV}`,
    mediaChanged ? "mediaChanged" : "",
    seeked ? "seeked" : ""
  );

  return { mediaChanged };
}

/**
 * Bring `posMs` up to the present and stamp `hostClock` to match.
 *
 * Call this before serialising any sync, not just the per-tick one. Otherwise a
 * one-off sync (a client joining, or a resync after a rejected control) reports
 * the position as of the previous tick - up to a full second stale - and a client
 * that does not extrapolate starts out behind.
 *
 * @returns {boolean} false when there is nothing to advance
 */
function advancePlayhead(room) {
  // A live channel's position comes from its schedule, never from dead reckoning: every caller
  // (tick, join, resync) recomputes it for "now" (channels/manager.js sets room.liveState).
  if (room.host && typeof room.liveState === "function") {
    room.liveState();
    return !!room.state?.media;
  }
  if (!room.host || !room.state || !room.state.media) return false;

  const nowMono = monoMs();
  const elapsed = Math.max(0, nowMono - room.advanceMono);
  room.advanceMono = nowMono;

  if (!Number.isFinite(room.state.posMs)) room.state.posMs = 0;

  if (room.state.playing) {
    const rate = clamp(room.state.rate, RATE_MIN, RATE_MAX);
    let next = Math.floor(room.state.posMs + elapsed * rate);
    // Never run past the end of the item; AutoHost rotation keys off pos >= dur.
    if (Number.isFinite(room.state.durMs) && room.state.durMs > 0) {
      next = Math.min(next, room.state.durMs);
    }
    room.state.posMs = Math.max(0, next);
  }

  // posMs is accurate as of now, so hostClock must say "now".
  room.hostClock = wallNow();
  return true;
}

/**
 * Advance the playhead and push a sync to every client.
 * Called once per tick for each room that has a host and media.
 */
function roomTick(room) {
  if (!advancePlayhead(room)) return;

  sendClients(room, proto.sync(room));

  logD("TICK", room.key, `clients=${room.clients.size}`, `posMs=${room.state.posMs}`, `stateV=${room.stateV}`);
}

/** A sync whose position is correct at the moment it is sent. */
function freshSync(room) {
  advancePlayhead(room);
  return proto.sync(room);
}

/** Create an empty state object, used when a control arrives before any state. */
function emptyState() {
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

module.exports = {
  applyHostState,
  roomTick,
  advancePlayhead,
  freshSync,
  mediaKey,
  bumpSemantic,
  emptyState,
  RATE_MIN,
  RATE_MAX,
  SEEK_EPSILON_MS,
};

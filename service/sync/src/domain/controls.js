"use strict";

/**
 * Playback control arbitration.
 *
 * The staleness rule is the important part. Clients send `baseV` (the last
 * `stateV` they saw) so the server can reject a control issued against an
 * out-of-date view. The original check was `baseV !== stateV`, which was
 * unusable in practice: the host pushes state every second and every push
 * increments `stateV`, so a client's `baseV` was stale almost immediately and
 * pressing pause produced a STALE_CONTROL error instead of a pause.
 *
 * Now a control is only stale if a *semantic* change (different media, a
 * play/pause transition, a seek) has happened since the client's version -
 * which is what `baseV` was meant to protect against. Position-only progress no
 * longer invalidates anything.
 */

const { config } = require("../config");
const { wallNow, monoMs } = require("../lib/clock");
const { logI, logD, logW } = require("../lib/log");
const { send, sendClients } = require("../ws/transport");
const proto = require("../ws/protocol");
const { bumpSemantic, emptyState, freshSync } = require("./sync");
const { peerLabel } = require("./rooms");

const ACTIONS = ["play", "pause", "seek", "stop"];

function isValidAction(action) {
  return ACTIONS.includes(action);
}

/**
 * @returns {{ok: boolean, reason?: string}} ok:true means the control was
 * accepted and broadcast; callers use this to decide whether to announce it, so
 * that throttled, stale and no-op controls stay silent.
 */
function handleControl(room, fromPeer, action, posMs, baseV) {
  const t = wallNow();

  if (t - fromPeer.lastControlAt < config.CONTROL_COOLDOWN_MS) {
    logD("CONTROL throttled", room.key, peerLabel(fromPeer), action);
    return { ok: false, reason: "throttled" };
  }
  fromPeer.lastControlAt = t;

  if (!room.host) {
    send(fromPeer.ws, proto.error("NO_HOST", "No host connected."));
    logW("CONTROL no host", room.key, peerLabel(fromPeer), action);
    return { ok: false, reason: "no-host" };
  }

  if (!room.state) {
    room.state = emptyState();
    room.stateV = (room.stateV | 0) + 1;
    bumpSemantic(room);
  }

  // Stale only if something semantic happened after the client's version.
  if (Number.isFinite(baseV) && (baseV | 0) < (room.lastSemanticV | 0)) {
    logW(
      "CONTROL stale rejected",
      room.key,
      `from=${peerLabel(fromPeer)}`,
      `action=${action}`,
      `baseV=${baseV}`,
      `semanticV=${room.lastSemanticV}`,
      `curV=${room.stateV}`
    );
    send(fromPeer.ws, proto.error("STALE_CONTROL", "Your playback view is out of date; resyncing.", { curV: room.stateV }));
    send(fromPeer.ws, freshSync(room));
    return { ok: false, reason: "stale" };
  }

  // Idempotent: asking for a state we are already in does nothing.
  if (action === "pause" && room.state.playing === false) return { ok: false, reason: "noop" };
  if (action === "play" && room.state.playing === true) return { ok: false, reason: "noop" };

  const hasPos = Number.isFinite(posMs);
  const ctlSeq = ++room.controlSeq;

  const ctl = proto.control({
    action,
    posMs: hasPos ? posMs : undefined,
    ctlSeq,
    baseV: room.stateV,
    by: fromPeer,
  });

  logI(
    "CONTROL",
    room.key,
    `from=${peerLabel(fromPeer)}`,
    `action=${action}`,
    hasPos ? `posMs=${ctl.posMs}` : "",
    `ctlSeq=${ctlSeq}`,
    `stateV=${room.stateV}`
  );

  // Deliver. The AutoHost host has no socket, so clients still need the echo.
  if (fromPeer.role === "client") {
    if (room.host.ws) send(room.host.ws, ctl);
    sendClients(room, ctl, fromPeer.id);
  } else {
    sendClients(room, ctl);
  }

  // Apply to the authoritative state.
  if (action === "pause") {
    room.state.playing = false;
  } else if (action === "play") {
    if (room.state.media) room.state.playing = true;
  } else if (action === "seek") {
    if (hasPos) {
      let p = Math.max(0, Math.floor(posMs));
      if (Number.isFinite(room.state.durMs) && room.state.durMs > 0) p = Math.min(p, room.state.durMs);
      room.state.posMs = p;
    }
  } else if (action === "stop") {
    room.state.playing = false;
    room.state.posMs = 0;
    room.state.media = null;
    room.state.durMs = null;
  }

  room.state.updatedAt = t;
  // Keep the wall-clock stamp and the monotonic anchor in lockstep: posMs is
  // correct as of `t`, so the next tick must measure elapsed from here.
  room.hostClock = t;
  room.advanceMono = monoMs();
  room.updatedAt = t;
  room.stateV = (room.stateV | 0) + 1;
  // Every control is a semantic change by definition.
  bumpSemantic(room);

  if (action === "stop") sendClients(room, proto.syncCleared(room));

  return { ok: true };
}

module.exports = { handleControl, isValidAction, ACTIONS };

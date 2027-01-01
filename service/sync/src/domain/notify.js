"use strict";

/** Room notifications (the player renders these as toasts and chat lines). */

const { config } = require("../config");
const { clamp } = require("../lib/util");
const { plainText } = require("./media");
const { makeNotifyId } = require("../lib/ids");
const { send, sendRaw } = require("../ws/transport");
const proto = require("../ws/protocol");

const LEVELS = ["info", "warn", "error", "success"];

/**
 * @param {string|null} targetPeerId deliver to just this peer when set
 * @returns {boolean} false when the text was unusable or the target was not found
 */
function sendNotification(room, fromPeer, payload, targetPeerId = null) {
  const text = plainText(payload?.text, config.NOTIFY_TEXT_MAX);
  if (!text) return false;

  const levelRaw = typeof payload?.level === "string" ? payload.level.toLowerCase() : "info";
  const level = LEVELS.includes(levelRaw) ? levelRaw : "info";
  const ttlMs = clamp(payload?.ttlMs, config.NOTIFY_TTL_MIN, config.NOTIFY_TTL_MAX);

  const out = proto.notify({
    id: makeNotifyId(),
    key: room.key,
    level,
    text,
    ttlMs,
    from: fromPeer,
  });

  if (targetPeerId) {
    if (room.host && room.host.id === targetPeerId) {
      return room.host.ws ? send(room.host.ws, out) : false;
    }
    for (const c of room.clients) {
      if (c.id === targetPeerId) return send(c.ws, out);
    }
    return false;
  }

  const text_ = JSON.stringify(out);
  for (const c of room.clients) sendRaw(c.ws, text_);
  if (room.host?.ws) sendRaw(room.host.ws, text_);
  return true;
}

/** Notify a single peer, used for server-side refusals. */
function notifyPeer(room, peer, level, text, ttlMs = 2500) {
  return sendNotification(room, null, { level, text, ttlMs }, peer.id);
}

module.exports = { sendNotification, notifyPeer, LEVELS };

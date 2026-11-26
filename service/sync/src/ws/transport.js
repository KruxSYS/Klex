"use strict";

/**
 * Socket writing.
 *
 * The per-second broadcast used to call JSON.stringify once per recipient. For
 * anything beyond a couple of viewers that is pure waste, so broadcasts
 * serialise once and reuse the string.
 */

const WebSocket = require("ws");

function isOpen(ws) {
  return !!ws && ws.readyState === WebSocket.OPEN;
}

/** Send an object to one socket. No-op if the socket is not open. */
function send(ws, obj) {
  if (!isOpen(ws)) return false;
  try {
    ws.send(JSON.stringify(obj));
    return true;
  } catch {
    return false;
  }
}

/** Send an already-serialised payload. */
function sendRaw(ws, text) {
  if (!isOpen(ws)) return false;
  try {
    ws.send(text);
    return true;
  } catch {
    return false;
  }
}

/** Send to every client in the room (not the host). Serialises once. */
function sendClients(room, obj, exceptPeerId = null) {
  if (room.clients.size === 0) return;
  const text = JSON.stringify(obj);
  for (const c of room.clients) {
    if (exceptPeerId && c.id === exceptPeerId) continue;
    sendRaw(c.ws, text);
  }
}

/**
 * Send to the host and every client. Serialises once.
 * The AutoHost "host" has no socket, which sendRaw handles.
 */
function broadcastRoom(room, obj, exceptWs = null) {
  const text = JSON.stringify(obj);
  if (room.host && room.host.ws && room.host.ws !== exceptWs) sendRaw(room.host.ws, text);
  for (const c of room.clients) {
    if (c.ws !== exceptWs) sendRaw(c.ws, text);
  }
}

module.exports = { isOpen, send, sendRaw, sendClients, broadcastRoom };

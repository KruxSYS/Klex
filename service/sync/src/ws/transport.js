"use strict";

/**
 * Socket writing.
 *
 * The per-second broadcast used to call JSON.stringify once per recipient. For
 * anything beyond a couple of viewers that is pure waste, so broadcasts
 * serialise once and reuse the string.
 *
 * ✅ Slow readers: what a socket doesn't read waits in this process's memory. One client that asked for
 * channel lists and never read them took the server from 76 MB to 458 MB in 15 s. Past MAX_BUFFERED
 * a message is skipped (the next `sync` is at most a tick away, so a slow viewer recovers by itself);
 * a socket that stays there for STALL_MS is dropped (isStalled, checked on send and by the heartbeat).
 */

const WebSocket = require("ws");
const { monoMs } = require("../lib/clock");

const MAX_BUFFERED = 512 * 1024;
const STALL_MS = 20000;

/** Is this socket behind on reading? Terminates it once it has been for STALL_MS. */
function isCongested(ws) {
  if (!(ws.bufferedAmount > MAX_BUFFERED)) {
    ws._klexStalledAt = null;
    return false;
  }
  const t = monoMs();
  if (ws._klexStalledAt == null) ws._klexStalledAt = t;
  else if (t - ws._klexStalledAt > STALL_MS) {
    try {
      ws.terminate();
    } catch {
      /* already gone */
    }
  }
  return true;
}

function isOpen(ws) {
  return !!ws && ws.readyState === WebSocket.OPEN;
}

/** Send an object to one socket. No-op if the socket is not open. */
function send(ws, obj) {
  if (!isOpen(ws) || isCongested(ws)) return false;
  try {
    ws.send(JSON.stringify(obj));
    return true;
  } catch {
    return false;
  }
}

/** Send an already-serialised payload. */
function sendRaw(ws, text) {
  if (!isOpen(ws) || isCongested(ws)) return false;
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

module.exports = { isOpen, isCongested, send, sendRaw, sendClients, broadcastRoom, MAX_BUFFERED, STALL_MS };

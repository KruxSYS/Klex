"use strict";

/**
 * WebSocket server lifecycle: admission, message framing, rate limits and liveness.
 *
 * Admission (at the HTTP upgrade):
 *   - Origin: a browser must come from this site's own host or from ALLOWED_ORIGINS. Native clients
 *     (the Android app) send no Origin and are allowed; the Plex token check still applies to them.
 *   - Connection attempts per IP per minute (CONN_RATE_PER_MIN) and open connections per IP
 *     (MAX_CONNS_PER_IP).
 * Per message:
 *   - Size: MAX_MSG_BYTES for everything except channelSave (MAX_CHANNEL_MSG_BYTES).
 *   - Rate: a token bucket per IP (MSG_RATE_PER_SEC, MSG_BURST); RATE_LIMITED, and close 4009 after
 *     repeated abuse.
 * Liveness:
 *   - Heartbeat pings drop half-open sockets; a connection that hasn't authenticated within
 *     AUTH_TIMEOUT_MS is closed with 4008.
 *
 * Messages of one connection are handled strictly in order, one at a time: a handler may await
 * plex.tv (auth), and what follows must see its result.
 */

const WebSocket = require("ws");
const { config } = require("../config");
const { wallNow } = require("../lib/clock");
const { logI, logD, logW, logE } = require("../lib/log");
const { safeJsonParse, byteLength } = require("../lib/util");
const { WindowCounter, BucketMap } = require("../lib/ratelimit");
const { send } = require("./transport");
const proto = require("./protocol");
const rooms = require("../domain/rooms");
const { dispatch } = require("./handlers");

const connAttempts = new WindowCounter(config.CONN_RATE_PER_MIN, 60000);
const msgBuckets = new BucketMap(config.MSG_RATE_PER_SEC, config.MSG_BURST);

/** The client's address: the left-most X-Forwarded-For entry when the proxy is trusted. */
function clientIp(req) {
  if (config.TRUST_PROXY) {
    const xff = String(req.headers["x-forwarded-for"] || "")
      .split(",")
      .map((s) => s.trim())
      .filter(Boolean);
    // ✅ The rightmost entry is the one our own proxy added; anything left of it came from the
    // client and would let it pick a new address per connection to dodge every per-IP limit.
    if (xff.length) return xff[xff.length - 1].slice(0, 64);
  }
  return req.socket?.remoteAddress || "?";
}

/** Is this browser Origin allowed? No Origin (native apps) and the site's own host are. */
function originAllowed(req) {
  const origin = req.headers.origin;
  if (!origin) return true;
  let o;
  try {
    o = new URL(origin);
  } catch {
    return false;
  }
  const norm = `${o.protocol}//${o.host}`.toLowerCase();
  if (config.ALLOWED_ORIGINS.includes(norm)) return true;
  const host = String((config.TRUST_PROXY && req.headers["x-forwarded-host"]) || req.headers.host || "")
    .split(",")[0]
    .trim()
    .toLowerCase();
  return !!host && o.host.toLowerCase() === host;
}

function verifyClient(info, cb) {
  const ip = clientIp(info.req);
  if (!originAllowed(info.req)) {
    logW("WS refused: origin", ip, String(info.req.headers.origin).slice(0, 100));
    return cb(false, 403, "Origin not allowed");
  }
  if (!connAttempts.hit(ip)) {
    logW("WS refused: connection rate", ip);
    return cb(false, 429, "Too many connections");
  }
  cb(true);
}

function attach(server) {
  const wss = new WebSocket.Server({
    server,
    maxPayload: Math.max(config.MAX_MSG_BYTES, config.MAX_CHANNEL_MSG_BYTES),
    verifyClient,
    perMessageDeflate: false,
  });

  wss.on("connection", (ws, req) => {
    ws._klexIp = clientIp(req);

    if (!rooms.trackConnection(ws)) {
      send(ws, proto.error("TOO_MANY_CONNECTIONS", "Too many connections from your address."));
      try {
        ws.close(4003, "TOO_MANY_CONNECTIONS");
      } catch {
        /* already gone */
      }
      rooms.untrackConnection(ws);
      return;
    }

    const peer = rooms.newPeer(ws);
    rooms.peers.set(ws, peer);
    let chain = Promise.resolve();

    logI("WS connect", rooms.wsLabel(ws), "peerId", peer.id);
    send(ws, proto.welcome({ role: null, id: peer.id, tickMs: config.TICK_MS }));

    const authTimer = setTimeout(() => {
      if (!peer.auth && ws.readyState === WebSocket.OPEN) {
        logI("WS auth timeout", rooms.peerLabel(peer));
        send(ws, proto.error("AUTH_REQUIRED", "No Plex sign-in received; closing."));
        try {
          ws.close(4008, "AUTH_TIMEOUT");
        } catch {
          /* gone */
        }
      }
    }, config.AUTH_TIMEOUT_MS);
    authTimer.unref?.();

    ws.on("pong", () => {
      peer.alive = true;
      peer.missedPings = 0;
      peer.lastSeen = wallNow();
    });

    ws.on("message", (data) => {
      peer.lastSeen = wallNow();

      if (!msgBuckets.take(peer.ip || "?")) {
        peer.rateStrikes += 1;
        if (peer.rateStrikes === 1 || peer.rateStrikes % 20 === 0) {
          send(ws, proto.error("RATE_LIMITED", "Too many messages; slow down."));
          logW("WS rate limited", rooms.peerLabel(peer), peer.ip, `strikes=${peer.rateStrikes}`);
        }
        if (peer.rateStrikes >= 200) {
          try {
            ws.close(4009, "RATE_LIMITED");
          } catch {
            /* gone */
          }
        }
        return;
      }

      const s = typeof data === "string" ? data : data.toString("utf8");
      const bytes = byteLength(s);
      if (bytes > config.MAX_CHANNEL_MSG_BYTES) {
        send(ws, proto.error("MSG_TOO_LARGE", "Message too large."));
        return;
      }

      const msg = safeJsonParse(s);
      if (!msg || typeof msg !== "object" || typeof msg.t !== "string") {
        send(ws, proto.error("BAD_JSON", "Invalid JSON or missing 't'."));
        logW("WS bad json", peer.id);
        return;
      }
      if (bytes > config.MAX_MSG_BYTES && msg.t !== "channelSave") {
        send(ws, proto.error("MSG_TOO_LARGE", "Message too large."));
        logW("WS msg too large", peer.id, msg.t.slice(0, 32), bytes);
        return;
      }

      // Never log message bodies that carry a token or a whole channel.
      if (msg.t !== "auth" && msg.t !== "channelSave") logD("WS recv", peer.id, `${bytes}B`, s.slice(0, 300));
      else logD("WS recv", peer.id, msg.t, `${bytes}B`);

      chain = chain
        .then(() => (ws.readyState === WebSocket.OPEN ? dispatch(ws, peer, msg) : undefined))
        .catch((err) => {
          // One peer's bad message must never take the server down.
          logE("WS handler error", peer.id, msg.t.slice(0, 32), err?.stack || err);
          send(ws, proto.error("SERVER_ERROR", "The server failed to handle that message."));
        });
    });

    ws.on("close", (code, reasonBuf) => {
      clearTimeout(authTimer);
      const p = rooms.peers.get(ws);
      const reason = reasonBuf ? reasonBuf.toString().slice(0, 64) : "";
      if (p) {
        logI("WS close", rooms.wsLabel(ws), rooms.peerLabel(p), `code=${code}`, `reason=${reason}`);
        rooms.removePeerFromRoom(p, `ws-close:${code}`);
        rooms.peers.delete(ws);
        p.token = null;
        p.auth = null;
      } else {
        logI("WS close", rooms.wsLabel(ws), `code=${code}`, `reason=${reason}`);
      }
      rooms.untrackConnection(ws);
    });

    ws.on("error", (err) => {
      const p = rooms.peers.get(ws);
      logE("WS error", rooms.wsLabel(ws), p ? rooms.peerLabel(p) : "", err?.message || err);
    });
  });

  // Liveness sweep.
  const heartbeat = setInterval(() => {
    for (const [ws, peer] of rooms.peers) {
      if (peer.alive === false) {
        peer.missedPings += 1;
        if (peer.missedPings >= config.HEARTBEAT_MISSES) {
          logW("WS heartbeat timeout, terminating", rooms.peerLabel(peer));
          try {
            ws.terminate();
          } catch {
            /* already gone */
          }
          continue;
        }
      }
      peer.alive = false;
      try {
        ws.ping();
      } catch {
        /* socket closing */
      }
    }
  }, config.HEARTBEAT_MS);
  heartbeat.unref?.();

  return { wss, heartbeat };
}

module.exports = { attach, originAllowed, clientIp };

"use strict";

/**
 * WebSocket server lifecycle: admission, message framing, rate limits and liveness.
 *
 * Admission (at the HTTP upgrade):
 *   - Origin: a browser must come from this site's own host or from ALLOWED_ORIGINS. Native clients
 *     (the Android app) send no Origin and are allowed; the Plex token check still applies to them.
 *   - Connection attempts per IP per minute (CONN_RATE_PER_MIN), open connections per IP
 *     (MAX_CONNS_PER_IP) and in all (MAX_CONNS). "Per IP" is per /64 for IPv6 (lib/ip.js).
 * Per message:
 *   - Size: MAX_MSG_BYTES for everything except channelSave (MAX_CHANNEL_MSG_BYTES), which needs a
 *     finished sign-in; before that nothing larger is even parsed.
 *   - Waiting: at most MAX_QUEUED messages / MAX_QUEUED_BYTES behind one that is still being handled.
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
const { logI, logD, logW, logE, raw } = require("../lib/log");
const { addressKey } = require("../lib/ip");
const { safeJsonParse, byteLength } = require("../lib/util");
const { WindowCounter, BucketMap } = require("../lib/ratelimit");
const { send, isCongested } = require("./transport");
const proto = require("./protocol");
const rooms = require("../domain/rooms");
const { dispatch } = require("./handlers");

const connAttempts = new WindowCounter(config.CONN_RATE_PER_MIN, 60000);
const msgBuckets = new BucketMap(config.MSG_RATE_PER_SEC, config.MSG_BURST);

/**
 * ✅ Messages wait while a sign-in is checked (up to half a minute when plex.tv is slow). Without a cap
 * one connection parked 290 MB behind its own sign-in in 15 s.
 */
const MAX_QUEUED = 64;
const MAX_QUEUED_BYTES = 512 * 1024;
/** A browser may split a large message, never into this many pieces; each piece costs memory until the last. */
const MAX_FRAGMENTS = 128;
const MAX_BUFFERED_CHUNKS = 2048;
/** How long a sign-in that is still being checked may run past AUTH_TIMEOUT_MS. */
const AUTH_GRACE_MS = 45000;

/** The client's address as the limits count it: the last X-Forwarded-For entry when the proxy is trusted. */
function clientIp(req) {
  if (config.TRUST_PROXY) {
    const xff = String(req.headers["x-forwarded-for"] || "")
      .split(",")
      .map((s) => s.trim())
      .filter(Boolean);
    // ✅ The rightmost entry is the one our own proxy added; anything left of it came from the
    // client and would let it pick a new address per connection to dodge every per-IP limit.
    if (xff.length) return addressKey(xff[xff.length - 1]);
  }
  return addressKey(req.socket?.remoteAddress);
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
  if (rooms.peers.size >= config.MAX_CONNS) {
    logW("WS refused: server full", ip, `conns=${rooms.peers.size}`);
    return cb(false, 503, "The server is full, try again later");
  }
  cb(true);
}

function attach(server) {
  const wss = new WebSocket.Server({
    server,
    maxPayload: Math.max(config.MAX_MSG_BYTES, config.MAX_CHANNEL_MSG_BYTES),
    verifyClient,
    perMessageDeflate: false,
    maxFragments: MAX_FRAGMENTS,
    maxBufferedChunks: MAX_BUFFERED_CHUNKS,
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
    let queued = 0;
    let queuedBytes = 0;

    logI("WS connect", rooms.wsLabel(ws), "peerId", peer.id);
    send(ws, proto.welcome({ role: null, id: peer.id, tickMs: config.TICK_MS }));

    const connectedAt = Date.now();
    let authTimer = null;
    const checkAuth = () => {
      if (peer.auth || ws.readyState !== WebSocket.OPEN) return;
      // A check that is still running (plex.tv can be slow) gets a little longer, never for ever.
      if (peer.authPending && Date.now() - connectedAt < config.AUTH_TIMEOUT_MS + AUTH_GRACE_MS) {
        authTimer = setTimeout(checkAuth, 1000);
        authTimer.unref?.();
        return;
      }
      logI("WS auth timeout", rooms.peerLabel(peer));
      send(ws, proto.error("AUTH_REQUIRED", "No Plex sign-in received; closing."));
      try {
        ws.close(4008, "AUTH_TIMEOUT");
      } catch {
        /* gone */
      }
    };
    authTimer = setTimeout(checkAuth, config.AUTH_TIMEOUT_MS);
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

      const bytes = typeof data === "string" ? byteLength(data) : data.length;
      // Only a signed-in channel manager has anything this large to send.
      if (bytes > config.MAX_CHANNEL_MSG_BYTES || (bytes > config.MAX_MSG_BYTES && !peer.auth)) {
        send(ws, proto.error("MSG_TOO_LARGE", "Message too large."));
        return;
      }
      if (queued >= MAX_QUEUED || queuedBytes + bytes > MAX_QUEUED_BYTES) {
        if (ws.readyState !== WebSocket.OPEN) return;
        logW("WS queue full", rooms.peerLabel(peer), peer.ip, `messages=${queued}`);
        try {
          ws.close(4009, "RATE_LIMITED");
        } catch {
          /* gone */
        }
        return;
      }

      const s = typeof data === "string" ? data : data.toString("utf8");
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

      // ✅ The kind and size only, at every log level: bodies carry tokens and chat.
      logD("WS recv", peer.id, msg.t.slice(0, 32), `${bytes}B`);

      queued += 1;
      queuedBytes += bytes;
      chain = chain
        .then(() => (ws.readyState === WebSocket.OPEN ? dispatch(ws, peer, msg) : undefined))
        .catch((err) => {
          // One peer's bad message must never take the server down.
          logE("WS handler error", peer.id, msg.t.slice(0, 32), raw(err?.stack || err));
          send(ws, proto.error("SERVER_ERROR", "The server failed to handle that message."));
        })
        .finally(() => {
          queued -= 1;
          queuedBytes -= bytes;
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
        p.cred = null;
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
      // Drops a socket that has stopped reading, also when nothing is being sent to it.
      isCongested(ws);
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

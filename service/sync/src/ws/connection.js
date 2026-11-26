"use strict";

/**
 * WebSocket server lifecycle: connections, message framing, and liveness.
 *
 * The heartbeat is new. Without it a half-open TCP connection stays in
 * `readyState === OPEN` indefinitely, so viewers who lost their network kept
 * appearing in the room's peer list as ghosts. Now every peer is pinged and one
 * that fails to answer is terminated.
 */

const WebSocket = require("ws");
const { config } = require("../config");
const { wallNow } = require("../lib/clock");
const { logI, logD, logW, logE } = require("../lib/log");
const { safeJsonParse, byteLength } = require("../lib/util");
const { send } = require("./transport");
const proto = require("./protocol");
const rooms = require("../domain/rooms");
const { dispatch } = require("./handlers");

function attach(server) {
  const wss = new WebSocket.Server({ server, maxPayload: config.MAX_MSG_BYTES });

  wss.on("connection", (ws) => {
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

    logI("WS connect", rooms.wsLabel(ws), "peerId", peer.id);
    send(ws, proto.welcome({ role: null, id: peer.id, tickMs: config.TICK_MS }));

    // Protocol-level pong: proof the socket is alive.
    ws.on("pong", () => {
      peer.alive = true;
      peer.missedPings = 0;
      peer.lastSeen = wallNow();
    });

    ws.on("message", (data) => {
      peer.lastSeen = wallNow();

      const s = typeof data === "string" ? data : data.toString("utf8");

      // `ws` already rejects frames over maxPayload, so this is belt-and-braces
      // for a body that inflates on decode. Measured in bytes, not UTF-16 units.
      if (byteLength(s) > config.MAX_MSG_BYTES) {
        send(ws, proto.error("MSG_TOO_LARGE", "Message too large."));
        logW("WS msg too large", peer.id, s.length);
        return;
      }

      logD("WS recv", peer.id, `${s.length} chars`, s.slice(0, 300));

      const msg = safeJsonParse(s);
      if (!msg || typeof msg.t !== "string") {
        send(ws, proto.error("BAD_JSON", "Invalid JSON or missing 't'."));
        logW("WS bad json", peer.id);
        return;
      }

      try {
        dispatch(ws, peer, msg);
      } catch (err) {
        // One peer's bad message must never take the server down.
        logE("WS handler error", peer.id, msg.t, err?.stack || err);
        send(ws, proto.error("SERVER_ERROR", "The server failed to handle that message."));
      }
    });

    ws.on("close", (code, reasonBuf) => {
      const p = rooms.peers.get(ws);
      const reason = reasonBuf ? reasonBuf.toString() : "";
      if (p) {
        logI("WS close", rooms.wsLabel(ws), rooms.peerLabel(p), `code=${code}`, `reason=${reason}`);
        rooms.removePeerFromRoom(p, `ws-close:${code}`);
        rooms.peers.delete(ws);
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

module.exports = { attach };

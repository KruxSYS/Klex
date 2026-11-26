"use strict";

/**
 * Krex sync server entrypoint.
 *
 * Wires config -> HTTP -> WebSocket -> AutoHost, runs the tick loop, and shuts
 * down cleanly on a signal.
 */

const http = require("node:http");
const WebSocket = require("ws");

const { config, validateOrExit } = require("./config");
const { logI, logW, logE } = require("./lib/log");
const { handleRequest } = require("./http/routes");
const rooms = require("./domain/rooms");
const { roomTick } = require("./domain/sync");
const { broadcastPeersSnapshot } = require("./domain/snapshots");
const wsConnection = require("./ws/connection");

validateOrExit({ warn: logW, error: logE });

// A rejected promise or a thrown error in a callback should be logged, not
// silently swallowed or fatal.
process.on("unhandledRejection", (reason) => {
  logE("unhandledRejection:", reason?.stack || reason);
});
process.on("uncaughtException", (err) => {
  logE("uncaughtException:", err?.stack || err);
});

const server = http.createServer(handleRequest);
const { wss } = wsConnection.attach(server);

/**
 * The tick loop: advance each room's playhead, publish peer snapshots, and
 * retire rooms whose host is gone.
 */
const ticker = setInterval(() => {
  rooms.sweepIdleRooms();

  for (const room of [...rooms.allRooms()]) {
    if (!room.host) continue;

    // The AutoHost host has no socket, so it is exempt from the socket check.
    if (!room.host.isAuto) {
      if (!room.host.ws || room.host.ws.readyState !== WebSocket.OPEN) {
        logW("HOST socket not open", room.key, rooms.peerLabel(room.host));
        // One host-loss path: viewers are told and the room is closed, rather
        // than being left to wait out the idle timer in silence.
        rooms.handleHostLoss(room, "HOST_DISCONNECTED", "Host connection lost. Room closed.");
        continue;
      }
    }

    roomTick(room);
    broadcastPeersSnapshot(room);
  }
}, config.TICK_MS);

server.listen(config.PORT, () => {
  logI(`[krex-sync] listening on :${config.PORT}`);
  logI(`[krex-sync] health:   http://localhost:${config.PORT}/health`);
  logI(`[krex-sync] LOG_LEVEL=${config.LOG_LEVEL} TICK_MS=${config.TICK_MS}`);
});

// --- graceful shutdown -----------------------------------------------------

let shuttingDown = false;

function shutdown(signal) {
  if (shuttingDown) return;
  shuttingDown = true;
  logI(`[krex-sync] ${signal} received, shutting down`);

  clearInterval(ticker);

  // Close client sockets properly so players see a clean close rather than a
  // dropped connection.
  for (const ws of rooms.peers.keys()) {
    try {
      ws.close(1001, "SERVER_SHUTDOWN");
    } catch {
      /* already gone */
    }
  }

  wss.close(() => logI("[krex-sync] websocket server closed"));
  server.close(() => {
    logI("[krex-sync] http server closed");
    process.exit(0);
  });

  // Don't hang forever on a socket that refuses to close.
  const t = setTimeout(() => {
    logW("[krex-sync] forced exit after shutdown timeout");
    process.exit(0);
  }, 8000);
  t.unref();
}

process.on("SIGTERM", () => shutdown("SIGTERM"));
process.on("SIGINT", () => shutdown("SIGINT"));

module.exports = { server, wss };

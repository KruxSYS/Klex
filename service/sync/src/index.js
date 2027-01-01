"use strict";

/**
 * Klex sync server entrypoint.
 *
 * Wires config -> store -> plex.tv verifier -> live channels -> HTTP -> WebSocket, runs the tick
 * loop, and shuts down cleanly on a signal. `start()` is exported so the tests can run a real
 * server in-process.
 */

const http = require("node:http");
const WebSocket = require("ws");

const { config, validateOrExit } = require("./config");
const { logI, logW, logE, raw } = require("./lib/log");
const { handleRequest } = require("./http/routes");
const rooms = require("./domain/rooms");
const { roomTick } = require("./domain/sync");
const { broadcastPeersSnapshot } = require("./domain/snapshots");
const wsConnection = require("./ws/connection");
const handlers = require("./ws/handlers");
const { openStore } = require("./store");
const { createVerifier } = require("./plex/verify");
const { createJellyfinVerifier, createEmbyVerifier } = require("./mediabrowser/verify");
const { createChannelManager } = require("./channels/manager");

/**
 * @param {{port?: number, dataDir?: string}} [opts]
 * @returns {Promise<{server: http.Server, wss: WebSocket.Server, port: number, channels: object, close: () => Promise<void>}>}
 */
async function start(opts = {}) {
  const store = openStore(opts.dataDir || config.DATA_DIR, { warn: logW });
  const verifier = createVerifier({
    baseUrl: config.PLEX_TV_BASE_URL,
    clientId: store.serverClientId,
    ttlMs: config.AUTH_TTL_MS,
    max: config.AUTH_CACHE_MAX,
    timeoutMs: config.PLEX_TIMEOUT_MS,
  });
  const jellyfinVerifier = createJellyfinVerifier({
    enabled: config.JELLYFIN_AUTH,
    privateHosts: config.JELLYFIN_PRIVATE_HOSTS,
    testMode: config.TEST_MODE,
    ttlMs: config.AUTH_TTL_MS,
    max: config.AUTH_CACHE_MAX,
    timeoutMs: config.JELLYFIN_TIMEOUT_MS,
    targetPerMin: config.MEDIABROWSER_TARGET_PER_MIN,
    matchAddress: config.MEDIABROWSER_MATCH === "address",
  });
  const embyVerifier = createEmbyVerifier({
    enabled: config.EMBY_AUTH,
    privateHosts: config.EMBY_PRIVATE_HOSTS,
    testMode: config.TEST_MODE,
    ttlMs: config.AUTH_TTL_MS,
    max: config.AUTH_CACHE_MAX,
    timeoutMs: config.EMBY_TIMEOUT_MS,
    targetPerMin: config.MEDIABROWSER_TARGET_PER_MIN,
    matchAddress: config.MEDIABROWSER_MATCH === "address",
  });
  const channels = createChannelManager({
    store,
    limits: {
      channelsPerServer: config.MAX_CHANNELS_PER_SERVER,
      itemsPerChannel: config.MAX_ITEMS_PER_CHANNEL,
      serversPerAccount: config.MAX_SERVERS_PER_ACCOUNT,
      channels: config.MAX_CHANNELS,
      dataBytes: config.MAX_CHANNEL_DATA_BYTES,
    },
    prefix: config.CHANNEL_PREFIX,
  });
  handlers.configure({ verifier, jellyfinVerifier, embyVerifier, channels });

  // Only nginx talks to this server; the limits are for the day something else does.
  const server = http.createServer({ headersTimeout: 10000, requestTimeout: 15000, maxHeaderSize: 16 * 1024 }, handleRequest);
  server.maxConnections = config.MAX_CONNS + 100;
  const { wss, heartbeat } = wsConnection.attach(server);

  let lastRevalidate = 0;
  /** Advance each room's playhead, publish peer snapshots, retire rooms whose host is gone. */
  const ticker = setInterval(() => {
    rooms.sweepIdleRooms();

    for (const room of [...rooms.allRooms()]) {
      if (!room.host) continue;

      // A channel's host has no socket, so it is exempt from the socket check.
      if (!room.host.isAuto) {
        if (!room.host.ws || room.host.ws.readyState !== WebSocket.OPEN) {
          logW("HOST socket not open", room.key, rooms.peerLabel(room.host));
          rooms.handleHostLoss(room, "HOST_DISCONNECTED", "Host connection lost. Room closed.");
          continue;
        }
      }

      roomTick(room);
      // An empty channel room has nobody to tell.
      if (room.clients.size || !room.host.isAuto) broadcastPeersSnapshot(room);
    }

    const t = Date.now();
    if (t - lastRevalidate > 30000) {
      lastRevalidate = t;
      handlers.revalidateMembers();
    }
  }, config.TICK_MS);

  channels.start();

  await new Promise((resolve) => server.listen(opts.port ?? config.PORT, resolve));
  const port = server.address().port;
  logI(`[klex-sync] listening on :${port} (health: /health)`);
  logI(`[klex-sync] LOG_LEVEL=${config.LOG_LEVEL} TICK_MS=${config.TICK_MS} channels: ${config.MAX_CHANNELS_PER_SERVER}/server, ${config.MAX_ITEMS_PER_CHANNEL} items, managers=${config.CHANNEL_MANAGERS}`);

  async function close() {
    clearInterval(ticker);
    clearInterval(heartbeat);
    channels.stop();
    for (const ws of rooms.peers.keys()) {
      try {
        ws.close(1001, "SERVER_SHUTDOWN");
      } catch {
        /* already gone */
      }
    }
    await new Promise((resolve) => wss.close(() => resolve()));
    await new Promise((resolve) => server.close(() => resolve()));
    server.closeAllConnections?.();
  }

  return { server, wss, port, channels, store, close };
}

function main() {
  validateOrExit({ warn: logW, error: logE });

  process.on("unhandledRejection", (reason) => logE("unhandledRejection:", raw(reason?.stack || reason)));
  process.on("uncaughtException", (err) => logE("uncaughtException:", raw(err?.stack || err)));

  start()
    .then((app) => {
      let shuttingDown = false;
      const shutdown = (signal) => {
        if (shuttingDown) return;
        shuttingDown = true;
        logI(`[klex-sync] ${signal} received, shutting down`);
        const t = setTimeout(() => {
          logW("[klex-sync] forced exit after shutdown timeout");
          process.exit(0);
        }, 8000);
        t.unref();
        app.close().then(() => process.exit(0));
      };
      process.on("SIGTERM", () => shutdown("SIGTERM"));
      process.on("SIGINT", () => shutdown("SIGINT"));
    })
    .catch((e) => {
      logE("[klex-sync] failed to start:", raw(e?.stack || e));
      process.exit(1);
    });
}

if (require.main === module) main();

module.exports = { start };

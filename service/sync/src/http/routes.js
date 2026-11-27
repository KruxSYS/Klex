"use strict";

/**
 * The small HTTP surface next to the WebSocket server.
 *
 * Previously every path returned 200 with a plain-text banner, `/health` was
 * matched with `req.url === "/health"` (so `/health?x=1` missed), and there were
 * no CORS headers, which meant the player's origin could not read /autohost.
 */

const { wallNow } = require("../lib/clock");
const rooms = require("../domain/rooms");

function json(res, status, body) {
  const text = JSON.stringify(body, null, 2);
  res.writeHead(status, {
    "content-type": "application/json; charset=utf-8",
    "content-length": Buffer.byteLength(text),
    "cache-control": "no-store",
    // Read-only diagnostics, safe to expose to the player's origin.
    "access-control-allow-origin": "*",
    "access-control-allow-methods": "GET, OPTIONS",
  });
  res.end(text);
}

function text(res, status, body) {
  res.writeHead(status, {
    "content-type": "text/plain; charset=utf-8",
    "cache-control": "no-store",
    "access-control-allow-origin": "*",
  });
  res.end(body);
}

function handleRequest(req, res) {
  // Parse so a query string or trailing slash does not change the route.
  let pathname = "/";
  try {
    pathname = new URL(req.url, "http://localhost").pathname.replace(/\/+$/, "") || "/";
  } catch {
    return text(res, 400, "Bad request\n");
  }

  if (req.method === "OPTIONS") {
    res.writeHead(204, {
      "access-control-allow-origin": "*",
      "access-control-allow-methods": "GET, OPTIONS",
      "access-control-max-age": "600",
    });
    return res.end();
  }

  if (req.method !== "GET" && req.method !== "HEAD") {
    return text(res, 405, "Method not allowed\n");
  }

  switch (pathname) {
    case "/health":
      return json(res, 200, {
        ok: true,
        rooms: rooms.rooms.size,
        peers: rooms.peers.size,
        time: wallNow(),
        uptimeSec: Math.floor(process.uptime()),
      });

    case "/":
      return text(res, 200, "Klex sync server. Connect via WebSocket.\n");

    default:
      return json(res, 404, { ok: false, error: "not_found", path: pathname });
  }
}

module.exports = { handleRequest };

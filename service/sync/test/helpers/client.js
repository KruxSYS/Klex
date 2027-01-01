"use strict";

/** A tiny WebSocket test client that records every message and can wait for one. */

const WebSocket = require("ws");

/** `ip` is the client address as our proxy would forward it (needs TRUST_PROXY=1). */
function connect(url, { origin, ip } = {}) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url, { headers: { ...(origin ? { Origin: origin } : {}), ...(ip ? { "X-Forwarded-For": ip } : {}) } });
    const msgs = [];
    const waiters = [];
    ws.on("message", (d) => {
      const m = JSON.parse(d.toString());
      msgs.push(m);
      for (const w of [...waiters]) {
        if (w.pred(m)) {
          waiters.splice(waiters.indexOf(w), 1);
          clearTimeout(w.timer);
          w.resolve(m);
        }
      }
    });
    const client = {
      ws,
      msgs,
      send: (o) => ws.send(JSON.stringify(o)),
      /** Resolve with the first message (already received or future) matching `pred`. */
      waitFor(pred, ms = 3000, { fresh = false } = {}) {
        if (!fresh) {
          const hit = msgs.find(pred);
          if (hit) return Promise.resolve(hit);
        }
        return new Promise((res, rej) => {
          const w = { pred, resolve: res, timer: setTimeout(() => rej(new Error("timeout waiting for message")), ms) };
          waiters.push(w);
        });
      },
      /** Wait for the next message matching pred (ignores ones already received). */
      next(pred, ms = 3000) {
        return client.waitFor(pred, ms, { fresh: true });
      },
      closed: new Promise((res) => ws.on("close", (code, reason) => res({ code, reason: reason.toString() }))),
      close: () => ws.close(),
    };
    ws.once("open", () => resolve(client));
    ws.once("error", reject);
    ws.once("unexpected-response", (_req, res) => reject(Object.assign(new Error(`HTTP ${res.statusCode}`), { status: res.statusCode })));
  });
}

/** Connect, wait for the first welcome, auth with `token` and wait for the auth reply. */
async function connectAuthed(url, token) {
  const c = await connect(url);
  await c.waitFor((m) => m.t === "welcome");
  if (token) {
    c.send({ t: "auth", token });
    await c.waitFor((m) => m.t === "auth");
  }
  return c;
}

module.exports = { connect, connectAuthed };

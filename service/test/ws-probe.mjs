// TEST ONLY: a native-app-style WebSocket check (no Origin header, OkHttp's User-Agent), as the TV
// app connects. For each URL: open, expect `welcome`, send `auth` with a made-up token, expect an
// `auth` reply (ok=false once plex.tv has refused it). With --origin=<url> it sends that Origin
// instead, and reports the HTTP status of a refused handshake (a foreign Origin must get 403).
//
//   NODE_PATH=service/sync/node_modules node service/test/ws-probe.mjs ws://dind:10014/ ws://dind:10014/ws
import { createRequire } from "node:module";
const require = createRequire(import.meta.url);
const WebSocket = require("ws");

const args = process.argv.slice(2);
const origin = args.find((a) => a.startsWith("--origin="))?.slice(9);
const urls = args.filter((a) => !a.startsWith("--"));
let bad = 0;

function probe(url) {
  return new Promise((resolve) => {
    const headers = { "User-Agent": "okhttp/5.3.2" };
    if (origin) headers.Origin = origin;
    const t0 = Date.now();
    const seen = [];
    const ws = new WebSocket(url, { headers, handshakeTimeout: 10000 });
    const done = (result) => { clearTimeout(timer); try { ws.terminate(); } catch {} resolve(result); };
    const timer = setTimeout(() => done({ url, result: `timeout after ${seen.join(",") || "nothing"}` }), 20000);
    ws.on("unexpected-response", (_req, res) => done({ url, result: `HTTP ${res.statusCode}` }));
    ws.on("error", (e) => done({ url, result: `error ${e.code || ""} ${e.message}` }));
    ws.on("message", (d) => {
      const m = JSON.parse(String(d));
      seen.push(m.t);
      if (m.t === "welcome" && seen.length === 1) ws.send(JSON.stringify({ t: "auth", token: "not-a-real-plex-token-0000" }));
      if (m.t === "auth") done({ url, result: `${seen.join(" → ")} ok=${m.ok} (${Date.now() - t0} ms)` });
    });
  });
}

for (const u of urls) {
  const r = await probe(u);
  console.log(`${r.url.padEnd(34)} ${origin ? `[Origin ${origin}] ` : ""}${r.result}`);
}
process.exit(bad);

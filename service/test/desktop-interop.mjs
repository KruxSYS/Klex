#!/usr/bin/env node
// TEST ONLY. Watch-party interop between Klex for Windows and the web/Android clients, both ways,
// against a running Klex stack whose sync server uses the mock plex.tv (compose.mock.yaml).
//
// The desktop side is `windows/klex-core/examples/sync_peer` (the desktop's real Room + socket
// over a simulated player); this script plays the other side with the web player's frames.
//   A. desktop hosts, the script follows as a web client (carol): the host position the script
//      projects from the server's `sync` stays within 1 s of the desktop's own position; the
//      script's pause / seek / play reach the desktop; chat arrives.
//   B. the script hosts as a web host (alice), the desktop follows as a client: the desktop's
//      position stays within 1 s of the host after settling (from its own log and from the
//      `clients` roster the server relays to the host); host pause / seek / resume are followed;
//      the desktop's own pause reaches the host as a `control`.
//
//   docker compose -p klex-interop -f compose.yaml -f service/test/compose.mock.yaml up -d --build --wait
//   (cd windows && cargo build -p klex-core --example sync_peer)
//   node service/test/desktop-interop.mjs ws://dind:8899/ [path/to/sync_peer]
import { spawn } from "node:child_process";
import { createInterface } from "node:readline";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";
const require = createRequire(new URL("../sync/package.json", import.meta.url));
const WebSocket = require("ws");

const URL_WS = process.argv[2] || "ws://dind:8899/";
const PEER = process.argv[3] || fileURLToPath(new URL("../../windows/target/debug/examples/sync_peer", import.meta.url));
const SERVER_X = "0000000000000000000000000000000000000a01";
const TOK = { alice: "alice-token-0001", carol: "carol-token-0003" };
const RK = "951";
const DRIFT_LIMIT = 1000;

let fails = 0;
const stats = (xs) => {
  const s = [...xs].sort((a, b) => a - b);
  const q = (f) => Math.round(s[Math.min(s.length - 1, Math.floor(f * s.length))] ?? NaN);
  return `p50 ${q(0.5)} ms, p95 ${q(0.95)} ms, max ${q(1)} ms`;
};
const ok = (c, label, extra = "") => {
  console.log(`${c ? "  ok  " : "  FAIL"} ${label}${extra ? " :: " + extra : ""}`);
  if (!c) fails++;
};
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/** The desktop peer: its latest tick and every event line. */
function startPeer(args) {
  const proc = spawn(PEER, args, { stdio: ["pipe", "pipe", "inherit"] });
  const peer = { proc, tick: null, lines: [], send: (l) => proc.stdin.write(l + "\n") };
  createInterface({ input: proc.stdout }).on("line", (l) => {
    try {
      const m = JSON.parse(l);
      if (m.t === "tick") peer.tick = m;
      else peer.lines.push(m);
    } catch {}
  });
  peer.posAt = (wall) => {
    const t = peer.tick;
    if (!t) return null;
    return t.pos + (t.playing && t.phase === "Ready" ? (wall - t.wall) * (t.speed || 1) : 0);
  };
  peer.until = async (pred, ms = 8000) => {
    const t0 = Date.now();
    while (Date.now() - t0 < ms) {
      if (peer.tick && pred(peer.tick)) return peer.tick;
      await sleep(50);
    }
    return null;
  };
  peer.stop = () => {
    try { peer.send("quit"); } catch {}
    setTimeout(() => peer.proc.kill(), 500);
  };
  return peer;
}

/** A web-player style connection with ping/pong clock offset. */
function webClient(token) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(URL_WS);
    const c = { msgs: [], offset: 0, rtts: [], send: (o) => ws.send(JSON.stringify(o)), close: () => ws.close() };
    c.wait = (pred, ms = 8000, from = 0) =>
      new Promise((res) => {
        const t0 = Date.now();
        const tick = () => {
          const m = c.msgs.slice(from).find(pred);
          if (m) return res(m);
          if (Date.now() - t0 > ms) return res(null);
          setTimeout(tick, 25);
        };
        tick();
      });
    ws.on("message", (d) => {
      const m = JSON.parse(String(d));
      if (m.t === "pong") {
        const now = Date.now();
        const rtt = now - m.ts;
        c.rtts.push([m.serverTime - (m.ts + rtt / 2), rtt]);
        const best = [...c.rtts].sort((a, b) => a[1] - b[1]).slice(0, Math.max(1, Math.ceil(c.rtts.length / 2)));
        c.offset = best.map((x) => x[0]).sort((a, b) => a - b)[Math.floor(best.length / 2)];
        return;
      }
      m._at = Date.now();
      c.msgs.push(m);
    });
    ws.on("open", () => {
      c.send({ t: "auth", token });
      for (let i = 0; i < 5; i++) setTimeout(() => c.send({ t: "ping", ts: Date.now() }), i * 200);
      c.pinger = setInterval(() => c.send({ t: "ping", ts: Date.now() }), 3000);
      resolve(c);
    });
    ws.on("close", () => clearInterval(c.pinger));
    ws.on("error", reject);
  });
}

async function partA() {
  console.log("A. desktop hosts, web client follows");
  const peer = startPeer(["host", URL_WS, TOK.alice, SERVER_X, RK]);
  const t = await peer.until((t) => t.mode === "host" && t.key);
  ok(!!t, "desktop is hosting a room", t?.key);
  if (!t) return peer.stop();
  const key = t.key;

  const web = await webClient(TOK.carol);
  web.send({ t: "hello", role: "client", key, name: "Web (carol)" });
  ok(!!(await web.wait((m) => m.t === "welcome" && m.role === "client")), "web client joined the desktop's room");
  const first = await web.wait((m) => m.t === "sync" && m.state?.media);
  ok(first?.state?.media?.ratingKey === RK && first.state.source?.serverId === SERVER_X, "host state names the item and server", JSON.stringify(first?.state?.media?.plex));
  ok(first?.state?.media?.id === RK && first?.state?.rate === 1, "media.id is the bare key (web viewers resolve it directly), rate 1");

  // Drift: the host position a web viewer projects vs the desktop's own clock, 20 s.
  const project = (m, wall) => m.state.posMs + (m.state.playing ? Math.min(5000, Math.max(0, wall - (m.hostClock - web.offset))) : 0);
  await sleep(2000);
  let max = 0, n = 0;
  const da = [];
  const t0 = Date.now();
  while (Date.now() - t0 < 20000) {
    const m = [...web.msgs].reverse().find((x) => x.t === "sync" && x.state?.media);
    const wall = Date.now();
    const d = Math.abs(project(m, wall) - peer.posAt(wall));
    max = Math.max(max, d);
    da.push(d);
    n++;
    await sleep(250);
  }
  ok(max < DRIFT_LIMIT, `web viewer's projected host position vs desktop over 20 s (${n} samples)`, stats(da));

  const v = () => [...web.msgs].reverse().find((x) => x.t === "sync")?.stateV ?? -1;
  web.send({ t: "control", action: "pause", baseV: v() });
  ok(!!(await peer.until((t) => !t.playing, 3000)), "web pause pauses the desktop host");
  const paused = await web.wait((m) => m.t === "sync" && m.state && m.state.playing === false, 3000, web.msgs.length);
  ok(!!paused, "host state goes out as paused");
  web.send({ t: "control", action: "seek", posMs: 600000, baseV: v() });
  ok(!!(await peer.until((t) => Math.abs(t.pos - 600000) < 1500, 3000)), "web seek moves the desktop host", `pos ${peer.tick?.pos}`);
  // A control must carry the newest stateV (the server drops stale ones): wait for the seek's.
  const sv = v();
  await web.wait((m) => m.t === "sync" && m.stateV > sv, 3000, web.msgs.length);
  web.send({ t: "control", action: "play", baseV: v() });
  ok(!!(await peer.until((t) => t.playing, 3000)), "web play resumes the desktop host");
  await sleep(2500);
  const m = [...web.msgs].reverse().find((x) => x.t === "sync" && x.state?.media);
  const wall = Date.now();
  const after = Math.abs(project(m, wall) - peer.posAt(wall));
  ok(after < DRIFT_LIMIT, "in step again after pause / seek / play", `${Math.round(after)} ms`);

  web.send({ t: "notify", level: "info", ttlMs: 6000, text: "hello from the web" });
  ok(!!(await peer.until((t) => (t.chat || "").includes("hello from the web"), 3000)), "web chat reaches the desktop", peer.tick?.chat);
  peer.send("chat hi from the desktop");
  ok(!!(await web.wait((m) => m.t === "notify" && m.text === "hi from the desktop", 3000)), "desktop chat reaches the web");

  const roster = await web.wait((m) => m.t === "clients" && m.peers?.length >= 2, 4000);
  ok(!!roster, "roster lists host and viewer", roster?.peers?.map((p) => `${p.name}/${p.role}`).join(", "));
  peer.stop();
  ok(!!(await web.wait((m) => (m.t === "error" && /HOST|ROOM/.test(m.code)) || (m.t === "peer" && m.event === "leave"), 5000)), "desktop leaving ends the room for the viewer");
  web.close();
}

async function partB() {
  console.log("B. web host, desktop follows");
  const host = await webClient(TOK.alice);
  host.send({ t: "hello", role: "host", name: "Web host (alice)", serverId: SERVER_X });
  const w = await host.wait((m) => m.t === "welcome" && m.role === "host");
  ok(!!w?.key, "web host has a room", w?.key);
  if (!w) return host.close();

  // The web host's clock: position = base + (now - since) while playing.
  const h = { playing: true, base: 30000, since: Date.now() };
  const hostPos = (wall = Date.now()) => h.base + (h.playing ? wall - h.since : 0);
  const sendState = () =>
    host.send({
      t: "state",
      source: { serverId: SERVER_X, serverName: "Alice's Plex" },
      media: { id: Number(RK), ratingKey: RK, key: RK, type: "movie", title: "Test Pattern One", durationMs: 3600000 },
      playing: h.playing,
      posMs: Math.round(hostPos()),
      rate: 1,
      durMs: 3600000,
    });
  sendState();
  const loop = setInterval(sendState, 1000);

  const peer = startPeer(["client", URL_WS, TOK.carol, w.key]);
  const joined = await peer.until((t) => t.mode === "client", 8000);
  ok(!!joined, "desktop joined the web host's room");
  await sleep(1500);
  const load = peer.lines.find((l) => l.t === "load");
  ok(load?.ratingKey === RK && load?.serverId === SERVER_X, "desktop loads the host's item on the host's server", JSON.stringify(load));

  // Settle, then 30 s of drift from the desktop's own position and from the relayed roster.
  await sleep(4000);
  let max = 0, n = 0, maxWire = 0, nWire = 0, seen = host.msgs.length;
  const db = [];
  const t0 = Date.now();
  while (Date.now() - t0 < 30000) {
    const wall = Date.now();
    const pos = peer.posAt(wall);
    if (pos != null) {
      max = Math.max(max, Math.abs(pos - hostPos(wall)));
      db.push(Math.abs(pos - hostPos(wall)));
      n++;
    }
    // The server relays the desktop's clientState to the host as `clients` snapshots.
    for (const m of host.msgs.slice(seen)) {
      if (m.t !== "clients") continue;
      const c = m.peers?.find((p) => p.role === "client");
      if (c && c.playbackState === "playing" && m.serverTime) {
        // posMs was reported up to a second before the snapshot; compare against the host then.
        // The report is up to ~1 s old: anything inside [-1 s, 0] is in step.
        const d = c.posMs - hostPos(m._at);
        maxWire = Math.max(maxWire, d > 0 ? d : Math.max(0, -d - 1000));
        nWire++;
      }
    }
    seen = host.msgs.length;
    await sleep(250);
  }
  ok(max < DRIFT_LIMIT, `desktop position vs web host over 30 s (${n} samples)`, `${stats(db)}, speed now ${peer.tick?.speed}`);
  ok(nWire > 0 && maxWire < DRIFT_LIMIT, `desktop clientState relayed to the host (${nWire} roster snapshots)`, `max lag beyond the 1 s report interval ${Math.round(maxWire)} ms`);

  // Host pause / seek / resume.
  h.base = hostPos(); h.since = Date.now(); h.playing = false; sendState();
  ok(!!(await peer.until((t) => !t.playing, 3000)), "host pause pauses the desktop");
  h.base = 900000; h.since = Date.now(); sendState();
  ok(!!(await peer.until((t) => Math.abs(t.pos - 900000) < 1500, 4000)), "host seek moves the desktop", `pos ${peer.tick?.pos}`);
  h.since = Date.now(); h.playing = true; sendState();
  ok(!!(await peer.until((t) => t.playing, 3000)), "host resume resumes the desktop");
  await sleep(5000);
  const wall = Date.now();
  const d = Math.abs(peer.posAt(wall) - hostPos(wall));
  ok(d < DRIFT_LIMIT, "in step again after pause / seek / resume", `${Math.round(d)} ms`);

  // The desktop viewer's own pause reaches the host as a control.
  const from = host.msgs.length;
  peer.send("pause");
  const ctl = await host.wait((m) => m.t === "control" && m.action === "pause", 3000, from);
  ok(!!ctl, "desktop pause reaches the host as control pause");
  if (ctl) { h.base = hostPos(); h.since = Date.now(); h.playing = false; sendState(); }
  // Android and the desktop ignore a second press within 500 ms; press like a person.
  await sleep(1500);
  peer.send("play");
  const ctl2 = await host.wait((m) => m.t === "control" && m.action === "play", 3000, from);
  ok(!!ctl2, "desktop play reaches the host as control play");
  if (ctl2) { h.since = Date.now(); h.playing = true; sendState(); }

  // Host stops: the desktop closes its player.
  clearInterval(loop);
  host.send({ t: "control", action: "stop" });
  host.send({ t: "state", source: { serverId: SERVER_X, serverName: "Alice's Plex" }, media: null, playing: false, posMs: 0, rate: 1, durMs: null });
  ok(!!(await peer.until((t) => !t.loaded, 4000)), "host stop closes the desktop's player");
  peer.stop();
  host.close();
}

/** A web host whose position the script controls. */
async function webHost() {
  const host = await webClient(TOK.alice);
  host.send({ t: "hello", role: "host", name: "Web host (alice)", serverId: SERVER_X });
  const w = await host.wait((m) => m.t === "welcome" && m.role === "host");
  const h = { playing: true, base: 30000, since: Date.now() };
  h.pos = (wall = Date.now()) => h.base + (h.playing ? wall - h.since : 0);
  h.jump = (ms) => { h.base = h.pos() + ms; h.since = Date.now(); h.send(); };
  h.send = () =>
    host.send({
      t: "state", source: { serverId: SERVER_X, serverName: "Alice's Plex" },
      media: { id: Number(RK), ratingKey: RK, key: RK, type: "movie", title: "Test Pattern One", durationMs: 3600000 },
      playing: h.playing, posMs: Math.round(h.pos()), rate: 1, durMs: 3600000,
    });
  h.send();
  h.loop = setInterval(h.send, 1000);
  return { host, h, key: w?.key };
}

async function partC() {
  console.log("C. viewer drift correction (desktop client): rate nudge, then a seek at >= 1.2 s");
  const { host, h, key } = await webHost();
  const peer = startPeer(["client", URL_WS, TOK.carol, key]);
  await peer.until((t) => t.mode === "client" && t.phase === "Ready", 8000);
  await sleep(5000);
  // 0.7 s: between the 0.3 s nudge and the 1.2 s seek threshold -> the desktop speeds up.
  h.jump(700);
  const nudged = await peer.until((t) => t.speed > 1.0001, 3000);
  ok(!!nudged, "a 0.7 s gap is closed by a rate nudge, not a seek", `speed ${nudged?.speed?.toFixed(3)} (max 1.08)`);
  ok(nudged && nudged.speed <= 1.08 + 1e-6, "the nudge stays within +8 %");
  await sleep(4000);
  // 3 s: past the seek threshold -> the desktop seeks to the host.
  const before = peer.tick.pos;
  h.jump(3000);
  const seeked = await peer.until((t) => t.pos - before > 2500 && Math.abs(peer.posAt(Date.now()) - h.pos()) < 1000, 4000);
  ok(!!seeked, "a 3 s gap is closed by a seek", `pos ${before} -> ${seeked?.pos}, host ${Math.round(h.pos())}`);
  await sleep(3000);
  const d = Math.abs(peer.posAt(Date.now()) - h.pos());
  ok(d < DRIFT_LIMIT && Math.abs((peer.tick.speed || 1) - 1) < 0.05, "in step afterwards", `${Math.round(d)} ms, speed ${peer.tick.speed}`);
  clearInterval(h.loop);
  peer.stop();
  host.close();
}

async function partD() {
  console.log("D. host pacing (desktop host): pause for a viewer > 8 s behind and buffering, resume under 3 s");
  const peer = startPeer(["host", URL_WS, TOK.alice, SERVER_X, RK]);
  const t = await peer.until((t) => t.mode === "host" && t.key && t.phase === "Ready");
  const web = await webClient(TOK.carol);
  web.send({ t: "hello", role: "client", key: t.key, name: "Slow viewer" });
  await web.wait((m) => m.t === "welcome" && m.role === "client");
  const hostNow = () => peer.posAt(Date.now());
  // A healthy viewer first: the host keeps playing until it is far enough in.
  const healthy = setInterval(() => web.send({ t: "clientState", posMs: Math.max(0, Math.round(hostNow() - 300)), bufferedMs: Math.round(hostNow() + 20000), playing: true, playbackState: "playing" }), 500);
  const along = await peer.until((t) => t.pos > 15000 && t.playing, 25000);
  ok(!!along, "with a healthy viewer the host plays on", `pos ${peer.tick?.pos}`);
  clearInterval(healthy);
  // Fall 10 s behind while buffering.
  const behind = setInterval(() => web.send({ t: "clientState", posMs: Math.max(0, Math.round(hostNow() - 10000)), bufferedMs: Math.round(hostNow() - 9500), playing: false, playbackState: "buffering" }), 500);
  const paused = await peer.until((t) => !t.playing, 5000);
  ok(!!paused, "the desktop host pauses for the struggling viewer", `host at ${paused?.pos ?? peer.tick?.pos}, roster ${JSON.stringify(peer.tick?.roster)}`);
  clearInterval(behind);
  // Catch up to within 2 s, playing.
  const frozen = peer.tick.pos;
  const caught = setInterval(() => web.send({ t: "clientState", posMs: frozen - 2000, bufferedMs: frozen + 20000, playing: true, playbackState: "playing" }), 500);
  const resumed = await peer.until((t) => t.playing, 5000);
  ok(!!resumed, "the desktop host resumes once the viewer is within 3 s");
  clearInterval(caught);
  peer.stop();
  web.close();
}

async function partE() {
  const kill = process.env.SYNC_KILL, start = process.env.SYNC_START;
  if (!kill || !start) return console.log("E. reconnect: skipped (set SYNC_KILL and SYNC_START)");
  console.log("E. reconnect: the sync server is killed and restarted; the desktop host gets a new room");
  const peer = startPeer(["host", URL_WS, TOK.alice, SERVER_X, RK]);
  const t = await peer.until((t) => t.mode === "host" && t.key);
  const oldKey = t?.key;
  spawn("sh", ["-c", kill], { stdio: "ignore" });
  const lost = await peer.until((t) => !t.open, 5000);
  ok(!!lost, "the desktop sees the connection drop; playback carries on", `pos ${lost?.pos}, playing ${lost?.playing}`);
  await sleep(4000);
  const t0 = Date.now();
  spawn("sh", ["-c", start], { stdio: "ignore", detached: true }).unref();
  const back = await peer.until((t) => t.open && t.mode === "host" && t.key && t.key !== oldKey, 35000);
  ok(!!back, "it reconnects by itself and hosts a new room (backoff 1, 2, 4 … 30 s)", `${oldKey} -> ${back?.key} after ${Date.now() - t0} ms`);
  ok(back?.playing, "playback never stopped");
  peer.stop();
}

const PARTS = (process.env.PARTS || "ABCDE").toUpperCase();
for (const [k, f] of Object.entries({ A: partA, B: partB, C: partC, D: partD, E: partE })) {
  if (PARTS.includes(k)) await f();
}
console.log(fails ? `\n${fails} check(s) failed` : "\nall checks passed");
process.exit(fails ? 1 : 0);

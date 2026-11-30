#!/usr/bin/env node
"use strict";

/**
 * End-to-end smoke test and wire-compatibility gate.
 *
 * Starts the server on a spare port, then drives a host and two clients through
 * a realistic session, asserting the *shape* of every message the deployed web
 * player parses. If this passes, the refactored server is a drop-in replacement
 * for the old single-file one as far as the player is concerned.
 *
 * The most important assertion is the one marked S7: a client control carrying a
 * `baseV` from a slightly older `stateV` must be accepted. The old server
 * rejected it with STALE_CONTROL, which is why pressing pause showed a red
 * error and did nothing.
 *
 * Klex: plex.tv is replaced by test/helpers/plexmock.js (KLEX_TEST_MODE=1), every peer sends
 * `auth` first, and the host's hello names its Plex server.
 *
 *     node scripts/smoke.js
 */

const { spawn } = require("node:child_process");
const path = require("node:path");
const WebSocket = require("ws");
const fs = require("node:fs");
const os = require("node:os");
const { startPlexMock, SERVER_X } = require("../test/helpers/plexmock");

const PORT = Number(process.env.SMOKE_PORT || 8791);
const URL_WS = `ws://127.0.0.1:${PORT}`;
const ROOT = path.resolve(__dirname, "..");

let failures = 0;
let checks = 0;

function ok(cond, label, detail = "") {
  checks += 1;
  if (cond) {
    console.log(`  ok   ${label}`);
  } else {
    failures += 1;
    console.log(`  FAIL ${label}${detail ? ` :: ${detail}` : ""}`);
  }
}

function section(name) {
  console.log(`\n${name}`);
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/** A websocket that records everything it receives. */
class Peer {
  constructor(label) {
    this.label = label;
    this.messages = [];
    this.ws = new WebSocket(URL_WS);
    this.ws.on("message", (d) => {
      try {
        this.messages.push(JSON.parse(d.toString("utf8")));
      } catch {
        /* ignore non-JSON */
      }
    });
  }

  open() {
    return new Promise((resolve, reject) => {
      this.ws.once("open", resolve);
      this.ws.once("error", reject);
    });
  }

  sendMsg(obj) {
    this.ws.send(JSON.stringify(obj));
  }

  /** Wait for a message matching `pred`. */
  async waitFor(pred, timeoutMs = 4000, what = "message") {
    const deadline = Date.now() + timeoutMs;
    for (;;) {
      const found = this.messages.find(pred);
      if (found) return found;
      if (Date.now() > deadline) throw new Error(`${this.label}: timed out waiting for ${what}`);
      await sleep(25);
    }
  }

  ofType(t) {
    return this.messages.filter((m) => m.t === t);
  }

  last(t) {
    const all = this.ofType(t);
    return all[all.length - 1] || null;
  }

  clear() {
    this.messages.length = 0;
  }

  close() {
    try {
      this.ws.close();
    } catch {
      /* ignore */
    }
  }
}

function isNum(v) {
  return typeof v === "number" && Number.isFinite(v);
}

const channelPeers = [];

/**
 * Live channels v2: carol (shared on X) makes a channel; alice (owns X) pauses, plays and skips it
 * while frank (another shared user) watches; frank can't remove it; the schedule's shape.
 */
async function liveChannels() {
  section("live channels: creator-bound, owner controls, schedule");
  const mk = async (label, token) => {
    const p = new Peer(label);
    channelPeers.push(p);
    await p.open();
    await p.waitFor((m) => m.t === "welcome", 4000, `${label} welcome`);
    p.sendMsg({ t: "auth", token });
    await p.waitFor((m) => m.t === "auth", 4000, `${label} auth`);
    return p;
  };
  const carol = await mk("carol", "carol-token-0003");
  const alice = await mk("alice", "alice-token-0001");
  const frank = await mk("frank", "frank-token-0006");
  const ep = (rk) => ({ ratingKey: String(rk), type: "episode", title: `Episode ${rk}`, grandparentTitle: "Smoke Show", parentIndex: 1, index: rk, durationMs: 1200000 });

  carol.sendMsg({ t: "channelSave", serverId: SERVER_X, channel: { name: "Smoke TV", items: [ep(1), ep(2), ep(3)] } });
  const made = await carol.waitFor((m) => m.t === "channels" || m.t === "error", 4000, "channelSave reply");
  ok(made.t === "channels", "a shared user creates a channel (CHANNEL_MANAGERS=shared)", made.code);
  const ch = (made.channels || []).find((c) => c.name === "Smoke TV") || {};
  ok(ch.mine === true && ch.canAdmin === true && ch.paused === false, "channels row: mine, canAdmin, paused", JSON.stringify(ch).slice(0, 200));
  ok(ch.creatorName === "Carol", "channels row: creatorName from memory", ch.creatorName);

  frank.sendMsg({ t: "channelDelete", serverId: SERVER_X, id: ch.id });
  const denied = await frank.waitFor((m) => m.t === "error", 4000, "frank's delete refused");
  ok(denied.code === "NOT_CHANNEL_OWNER", "another shared user can't remove it: NOT_CHANNEL_OWNER", denied.code);
  frank.sendMsg({ t: "channelList", serverId: SERVER_X });
  const fl = await frank.waitFor((m) => m.t === "channels", 4000, "frank's list");
  const frow = fl.channels.find((c) => c.id === ch.id) || {};
  ok(frow.mine === false && frow.canAdmin === false, "frank's row: not mine, no admin");

  frank.sendMsg({ t: "hello", role: "client", key: ch.roomKey, name: "Frank" });
  const fw = await frank.waitFor((m) => m.t === "welcome" && m.role === "client", 4000, "frank joins the channel");
  ok(fw.channel && fw.channel.id === ch.id && fw.channel.canControl === false && fw.channel.paused === false, "welcome.channel for a viewer", JSON.stringify(fw.channel));
  const sch = await frank.waitFor((m) => m.t === "schedule", 4000, "schedule on join");
  const row = sch.items?.[0] || {};
  ok(sch.key === ch.roomKey && sch.paused === false && Array.isArray(sch.items) && sch.items.length >= 3, "schedule: key, paused, items[]");
  ok(
    ["ratingKey", "type", "title", "grandparentTitle", "parentIndex", "index", "durationMs", "startMs", "endMs"].every((k) => k in row) && row.endMs - row.startMs === row.durationMs,
    "schedule rows: display fields and start/end"
  );
  ok(sch.items[1].startMs === row.endMs, "schedule rows run back to back");

  alice.sendMsg({ t: "hello", role: "client", key: ch.roomKey, name: "Alice" });
  const aw = await alice.waitFor((m) => m.t === "welcome" && m.role === "client", 4000, "alice joins");
  ok(aw.channel?.canControl === true, "welcome.channel.canControl for the server owner");

  frank.clear();
  frank.sendMsg({ t: "control", action: "pause" });
  const no = await frank.waitFor((m) => m.t === "notify", 4000, "viewer refusal");
  ok(/live channel/.test(no.text), "a viewer's pause is refused with the live-channel notify");

  frank.clear();
  alice.sendMsg({ t: "control", action: "pause" });
  const paused = await frank.waitFor((m) => m.t === "sync" && m.state?.playing === false, 3000, "paused sync");
  ok(paused.state.media?.ratingKey === "1", "the owner's pause reaches the viewer as a paused sync");
  await sleep(1300);
  const later = frank.last("sync");
  ok(later.state.playing === false && later.state.posMs === paused.state.posMs, "the position stays frozen while paused");
  ok(frank.ofType("schedule").some((m) => m.paused === true), "a schedule push says paused");
  ok(!frank.ofType("control").length, "no control frame reaches viewers");

  frank.clear();
  alice.sendMsg({ t: "control", action: "skip" });
  const skipped = await frank.waitFor((m) => m.t === "sync" && m.state?.media?.ratingKey === "2", 3000, "skip sync");
  ok(skipped.state.posMs === 0 && skipped.state.playing === false, "skip: the next item from 0, still paused");

  await sleep(400);
  frank.clear();
  alice.sendMsg({ t: "control", action: "play" });
  const playing = await frank.waitFor((m) => m.t === "sync" && m.state?.playing === true, 3000, "play sync");
  ok(playing.state.media?.ratingKey === "2" && playing.state.posMs < 1500, "play resumes where it was paused");

  frank.clear();
  frank.sendMsg({ t: "channelSchedule", key: ch.roomKey });
  const asked = await frank.waitFor((m) => m.t === "schedule", 3000, "channelSchedule reply");
  ok(asked.items[0].ratingKey === "2" && asked.paused === false, "channelSchedule answers with the current programme");

  carol.sendMsg({ t: "channelDelete", serverId: SERVER_X, id: ch.id });
  const gone = await frank.waitFor((m) => m.t === "error" && m.code === "ROOM_CLOSED", 4000, "room closed on delete");
  ok(!!gone, "the creator removes it; viewers get ROOM_CLOSED");
}

async function main() {
  section("starting server");
  const mock = await startPlexMock();
  const child = spawn(process.execPath, [path.join(ROOT, "src", "index.js")], {
    cwd: ROOT,
    env: {
      ...process.env,
      PORT: String(PORT),
      LOG_LEVEL: "quiet",
      NODE_ENV: "test",
      KLEX_TEST_MODE: "1",
      PLEX_TV_BASE_URL: mock.url,
      DATA_DIR: fs.mkdtempSync(path.join(os.tmpdir(), "klex-smoke-")),
    },
    stdio: ["ignore", "pipe", "pipe"],
  });

  let serverErr = "";
  child.stderr.on("data", (d) => {
    serverErr += d.toString();
  });

  // Wait for the HTTP port to answer.
  const http = require("node:http");
  const healthy = async () => {
    for (let i = 0; i < 60; i++) {
      const got = await new Promise((resolve) => {
        const req = http.get(`http://127.0.0.1:${PORT}/health`, (res) => {
          res.resume();
          resolve(res.statusCode === 200);
        });
        req.on("error", () => resolve(false));
      });
      if (got) return true;
      await sleep(100);
    }
    return false;
  };

  if (!(await healthy())) {
    console.error("server did not become healthy\n" + serverErr);
    child.kill("SIGKILL");
    process.exit(1);
  }
  ok(true, "server is healthy");

  const host = new Peer("host");
  const c1 = new Peer("client1");
  const c2 = new Peer("client2");

  try {
    // ---------------------------------------------------------------- welcome
    section("handshake");
    await Promise.all([host.open(), c1.open(), c2.open()]);

    const hello0 = await host.waitFor((m) => m.t === "welcome", 4000, "initial welcome");
    ok(hello0.role === null, "pre-join welcome has role null");
    ok(typeof hello0.id === "string" && hello0.id.length > 0, "pre-join welcome carries an id");
    ok(isNum(hello0.serverTime), "welcome.serverTime is a number");
    ok(isNum(hello0.tickMs), "welcome.tickMs is a number");
    ok(!("key" in hello0), "pre-join welcome omits key (player tests msg.key truthiness)");

    // ------------------------------------------------------------------- auth
    section("auth (Klex)");
    host.sendMsg({ t: "auth", token: "alice-token-0001" });
    c1.sendMsg({ t: "auth", token: "carol-token-0003" });
    c2.sendMsg({ t: "auth", token: "alice-token-0001" });
    const ha = await host.waitFor((m) => m.t === "auth", 4000, "host auth reply");
    ok(ha.ok === true && Array.isArray(ha.servers), "auth reply: ok and servers[]");
    ok(ha.servers[0]?.serverId === SERVER_X && ha.servers[0]?.owned === true, "auth reply names the owned server");
    ok(typeof ha.limits?.channelsPerServer === "number", "auth reply carries limits");
    await c1.waitFor((m) => m.t === "auth", 4000, "client1 auth reply");
    await c2.waitFor((m) => m.t === "auth", 4000, "client2 auth reply");

    // ------------------------------------------------------------------- host
    host.clear();
    host.sendMsg({ t: "hello", role: "host", name: "SmokeHost", serverId: SERVER_X });
    const hw = await host.waitFor((m) => m.t === "welcome" && m.role === "host", 4000, "host welcome");
    ok(hw.role === "host", "host welcome role");
    ok(typeof hw.key === "string" && /^[A-Z0-9]{4}-[A-Z0-9]{4}$/.test(hw.key), "room key is XXXX-XXXX", hw.key);
    ok(!/[01OIL]/.test(hw.key.replace("-", "")), "room key avoids confusable characters", hw.key);

    const KEY = hw.key;

    // --------------------------------------------------------------- listHosts
    section("room discovery");
    c1.clear();
    c1.sendMsg({ t: "listHosts" });
    const hosts = await c1.waitFor((m) => m.t === "hosts", 4000, "hosts list");
    ok(Array.isArray(hosts.hosts), "hosts.hosts is an array");
    const entry = hosts.hosts.find((h) => h.key === KEY);
    ok(!!entry, "our room appears in the hosts list");
    ok(entry.hostName === "SmokeHost", "hosts[].hostName");
    ok(typeof entry.clientCount === "number", "hosts[].clientCount");
    ok("source" in entry && "media" in entry && "playing" in entry, "hosts[] has source/media/playing");
    ok(entry.serverId === SERVER_X && entry.source?.serverId === SERVER_X, "hosts[].serverId is the room's Plex server");
    ok(Array.isArray(hosts.servers) && hosts.servers[0]?.serverId === SERVER_X, "hosts.servers[] groups by server");

    // ------------------------------------------------------------------ joins
    section("clients join");
    c1.clear();
    c1.sendMsg({ t: "hello", role: "client", name: "Alice", key: KEY });
    const cw = await c1.waitFor((m) => m.t === "welcome" && m.role === "client", 4000, "client welcome");
    ok(cw.key === KEY, "client welcome carries the room key");

    c2.sendMsg({ t: "hello", role: "client", name: "Bob", key: KEY });
    await c2.waitFor((m) => m.t === "welcome" && m.role === "client", 4000, "client2 welcome");

    const joinEvt = await host.waitFor(
      (m) => m.t === "peer" && m.event === "join" && m.peer?.name === "Alice",
      4000,
      "peer join event"
    );
    ok(joinEvt.peer.role === "client", "peer join event shape");

    // ------------------------------------------------------------ host state
    section("host state and sync");
    host.sendMsg({
      t: "state",
      source: { serverId: SERVER_X, serverName: "TestPMS" },
      media: {
        id: "1234",
        ratingKey: "1234",
        key: "1234",
        type: "movie",
        title: "Smoke & Mirrors",
        grandparentTitle: null,
        parentTitle: null,
        parentIndex: null,
        index: null,
        guid: "plex://movie/abc",
      },
      playing: true,
      posMs: 60000,
      rate: 1.0,
      durMs: 600000,
    });

    const sync = await c1.waitFor((m) => m.t === "sync" && m.state?.media, 4000, "sync with media");
    ok(isNum(sync.serverTime), "sync.serverTime");
    ok(isNum(sync.hostClock), "sync.hostClock");
    ok(isNum(sync.stateV), "sync.stateV");
    ok(sync.state.media.id === "1234", "sync.state.media.id passes through");
    ok(sync.state.media.title === "Smoke & Mirrors", "sync.state.media.title passes through verbatim");
    ok(sync.state.source.serverId === SERVER_X, "sync.state.source.serverId passes through");
    ok(sync.state.playing === true, "sync.state.playing");
    ok(isNum(sync.state.posMs), "sync.state.posMs");
    ok("rate" in sync.state && "durMs" in sync.state && "updatedAt" in sync.state, "sync.state has rate/durMs/updatedAt");

    // The playhead must advance between ticks.
    section("playhead advances");
    const before = c1.last("sync").state.posMs;
    await sleep(2200);
    const after = c1.last("sync").state.posMs;
    ok(after > before, `posMs advances while playing (${before} -> ${after})`);
    ok(after - before >= 1500 && after - before <= 3200, `advance is roughly real time (${after - before}ms over ~2200ms)`);

    // -------------------------------------------------------------- S7: pause
    section("S7: client control with a stale-but-semantically-current baseV");
    // Let the host push several position-only updates so stateV moves on, then
    // send a control carrying the OLD baseV. The old server rejected this.
    const staleBaseV = c1.last("sync").stateV;
    for (let i = 0; i < 3; i++) {
      host.sendMsg({
        t: "state",
        source: { serverId: SERVER_X, serverName: "TestPMS" },
        media: { id: "1234", ratingKey: "1234", type: "movie", title: "Smoke & Mirrors" },
        playing: true,
        posMs: 61000 + i * 1000,
        rate: 1.0,
        durMs: 600000,
      });
      await sleep(60);
    }
    const movedV = c1.last("sync").stateV;
    ok(movedV > staleBaseV, `stateV moved on from position updates (${staleBaseV} -> ${movedV})`);

    c1.clear();
    c1.sendMsg({ t: "control", action: "pause", baseV: staleBaseV });

    const pauseCtl = await host.waitFor((m) => m.t === "control" && m.action === "pause", 4000, "pause control at host");
    ok(true, "pause reached the host");
    ok(isNum(pauseCtl.ctlSeq), "control.ctlSeq");
    ok(isNum(pauseCtl.baseV), "control.baseV");
    ok(pauseCtl.by?.name === "Alice", "control.by identifies the sender");

    const staleErr = c1.ofType("error").find((m) => m.code === "STALE_CONTROL");
    ok(!staleErr, "no STALE_CONTROL error for a position-only version gap", staleErr ? JSON.stringify(staleErr) : "");

    const paused = await c2.waitFor((m) => m.t === "sync" && m.state?.playing === false, 4000, "paused sync");
    ok(paused.state.playing === false, "room state is paused after the client's control");

    // The accepted control should be announced exactly once.
    const notifies = c2.ofType("notify").filter((n) => /pressed pause/.test(n.text || ""));
    ok(notifies.length === 1, `accepted control announced once (got ${notifies.length})`);
    ok(notifies[0].from?.name === "Alice", "notify.from.name");
    ok(["info", "warn", "error", "success"].includes(notifies[0].level), "notify.level is valid");
    ok(isNum(notifies[0].ttlMs), "notify.ttlMs");

    // ------------------------------------------------------------- idempotency
    section("idempotent and stale controls stay quiet");
    c2.clear();
    await sleep(400);
    c2.sendMsg({ t: "control", action: "pause", baseV: c2.last("sync")?.stateV });
    await sleep(600);
    const dupNotify = c2.ofType("notify").filter((n) => /pressed pause/.test(n.text || ""));
    ok(dupNotify.length === 0, `pausing an already-paused room announces nothing (got ${dupNotify.length})`);

    // A genuinely stale control (before the pause) must still be rejected.
    c1.clear();
    c1.sendMsg({ t: "control", action: "play", baseV: staleBaseV });
    const rejected = await c1.waitFor((m) => m.t === "error" && m.code === "STALE_CONTROL", 4000, "stale rejection");
    ok(isNum(rejected.curV), "STALE_CONTROL carries curV");
    const resync = c1.ofType("sync").length > 0;
    ok(resync, "a resync follows the rejection");

    // ------------------------------------------------------------------- seek
    section("seek");
    await sleep(400);
    c1.clear();
    c1.sendMsg({ t: "control", action: "seek", posMs: 120000, baseV: c1.last("sync")?.stateV ?? undefined });
    const seekCtl = await c2.waitFor((m) => m.t === "control" && m.action === "seek", 4000, "seek control");
    ok(seekCtl.posMs === 120000, "seek posMs relayed");

    // --------------------------------------------------------------- telemetry
    section("client telemetry and peer snapshots");
    c1.sendMsg({ t: "clientState", posMs: 119000, bufferedMs: 5000, playing: false, playbackState: "paused" });
    await sleep(1400);
    const clients = await host.waitFor(
      (m) => m.t === "clients" && m.peers?.some((p) => p.name === "Alice" && p.posMs === 119000),
      4000,
      "clients snapshot with telemetry"
    );
    const alice = clients.peers.find((p) => p.name === "Alice");
    ok(alice.role === "client", "peers[].role");
    ok(alice.bufferedMs === 5000, "peers[].bufferedMs");
    ok(alice.playbackState === "paused", "peers[].playbackState");
    const hostPeer = clients.peers.find((p) => p.role === "host");
    ok(!!hostPeer, "host appears in the peer snapshot");
    ok(hostPeer === clients.peers[0], "host sorts first");

    // ------------------------------------------------------------------- ping
    section("ping/pong (clock offset measurement)");
    c1.clear();
    const sentTs = Date.now();
    c1.sendMsg({ t: "ping", ts: sentTs });
    const pong = await c1.waitFor((m) => m.t === "pong", 4000, "pong");
    ok(pong.ts === sentTs, "pong echoes the client ts");
    ok(isNum(pong.serverTime), "pong carries serverTime");

    // ------------------------------------------------------------------ notify
    section("chat notifications");
    c2.clear();
    c1.sendMsg({ t: "notify", text: "hello room", level: "success", ttlMs: 3000 });
    const chat = await c2.waitFor((m) => m.t === "notify" && m.text === "hello room", 4000, "chat notify");
    ok(chat.level === "success", "notify level passes through");
    ok(chat.from?.id && chat.from?.name === "Alice", "notify identifies the sender");
    ok(typeof chat.id === "string" && chat.id.startsWith("n_"), "notify has an id");
    ok(chat.key === KEY, "notify carries the room key");

    // -------------------------------------------------------------- bad input
    section("error handling");
    c1.clear();
    c1.ws.send("this is not json");
    const badJson = await c1.waitFor((m) => m.t === "error" && m.code === "BAD_JSON", 4000, "BAD_JSON");
    ok(!!badJson.message, "BAD_JSON has a message");

    c1.clear();
    c1.sendMsg({ t: "wat" });
    const unknown = await c1.waitFor((m) => m.t === "error" && m.code === "UNKNOWN_TYPE", 4000, "UNKNOWN_TYPE");
    ok(!!unknown.message, "UNKNOWN_TYPE has a message");

    c1.clear();
    c1.sendMsg({ t: "state", playing: true, posMs: 0 });
    const notHost = await c1.waitFor((m) => m.t === "error" && m.code === "NOT_HOST", 4000, "NOT_HOST");
    ok(!!notHost.message, "a client cannot push host state");

    // --------------------------------------------------------------- host exit
    section("host disconnect closes the room");
    c2.clear();
    host.close();
    const leave = await c2.waitFor(
      (m) => m.t === "peer" && m.event === "leave" && m.peer?.role === "host",
      5000,
      "host leave event"
    );
    ok(!!leave, "clients are told the host left");
    const closedErr = c2.ofType("error").find((m) => m.code === "HOST_DISCONNECTED");
    ok(!!closedErr, "clients get HOST_DISCONNECTED rather than silence");

    await liveChannels();
  } finally {
    host.close();
    c1.close();
    c2.close();
    for (const p of channelPeers) p.close();
    await sleep(150);
    child.kill("SIGTERM");
    await sleep(400);
    child.kill("SIGKILL");
    // ✅ The plex.tv stand-in kept the event loop alive: the script passed but never exited.
    await mock.close();
  }

  console.log(`\n${checks - failures}/${checks} checks passed`);
  if (serverErr.trim()) {
    console.log("\nserver stderr:\n" + serverErr.trim());
  }
  if (failures) {
    console.error(`\n${failures} check(s) FAILED`);
    process.exit(1);
  }
  console.log("smoke test passed");
}

main().catch((e) => {
  console.error("smoke test error:", e?.stack || e);
  process.exit(1);
});

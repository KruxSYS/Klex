"use strict";

/**
 * Attacks on the sync server, each of which worked before the January 2027 audit: a made-up Jellyfin or
 * Emby server claiming someone else's id, item ids that are request paths, memory filled by messages that
 * never end, wait or aren't read, tiny requests with huge answers, IPv6 addresses by the thousand, and
 * forged log lines. Production limits; only plex.tv and the media servers are mocked.
 */

const test = require("node:test");
const assert = require("node:assert");
const crypto = require("node:crypto");
const fs = require("node:fs");
const http = require("node:http");
const net = require("node:net");
const os = require("node:os");
const path = require("node:path");
const { startPlexMock, SERVER_X } = require("./helpers/plexmock");
const { startJellyfinMock, ID_A } = require("./helpers/jellyfinmock");
const { connect } = require("./helpers/client");
const { addressKey, siteKey } = require("../src/lib/ip");
const { WindowCounter, BucketMap, MAX_KEYS } = require("../src/lib/ratelimit");

const ALICE = "alice-token-0001"; // owns X
const CAROL = "carol-token-0003"; // X is shared with her
const ADA = "jf-admin-token-0001";
const BEN = "jf-user-token-00002";
const JF = `jf:${ID_A}`;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

let plex;
let jf;
let fake;
let app;
let url;
let rooms;
/** While set, the mocked plex.tv holds its answers. */
let plexGate = null;
let nextIp = 1;
/** Each client has an address of its own unless a test says otherwise. */
const freshIp = () => `198.51.100.${nextIp++}`;

test.before(async () => {
  const mock = await startPlexMock();
  const front = http.createServer(async (req, res) => {
    if (plexGate) await plexGate;
    http.get(mock.url + req.url, { headers: req.headers }, (r) => {
      res.writeHead(r.statusCode, r.headers);
      r.pipe(res);
    });
  });
  await new Promise((r) => front.listen(0, "127.0.0.1", r));
  plex = { url: `http://127.0.0.1:${front.address().port}`, close: async () => (front.closeAllConnections(), front.close(), mock.close()) };
  jf = await startJellyfinMock();
  // Mallory's "Jellyfin": accepts any token and claims to be server A.
  fake = http.createServer((req, res) => {
    res.setHeader("content-type", "application/json");
    res.end(JSON.stringify(req.url === "/System/Info" ? { Id: ID_A, ServerName: "Ada's Jellyfin" } : { Id: "f".repeat(32), Name: "Mallory", Policy: { IsAdministrator: true } }));
  });
  await new Promise((r) => fake.listen(0, "127.0.0.1", r));
  Object.assign(process.env, {
    KLEX_TEST_MODE: "1",
    PLEX_TV_BASE_URL: plex.url,
    LOG_LEVEL: "quiet",
    DATA_DIR: fs.mkdtempSync(path.join(os.tmpdir(), "klex-hard-")),
    TRUST_PROXY: "1",
  });
  app = await require("../src/index").start({ port: 0 });
  rooms = require("../src/domain/rooms");
  url = `ws://127.0.0.1:${app.port}`;
});

test.after(async () => {
  await app?.close();
  await plex?.close();
  await jf?.close();
  fake?.close();
});

async function authed(frame, ip = freshIp()) {
  const c = await connect(url, { ip });
  c.send({ t: "auth", ...frame });
  const a = await c.waitFor((m) => m.t === "auth");
  assert.equal(a.ok, true);
  return c;
}

async function hostRoom(c, serverId, media = { id: "42", ratingKey: "42", type: "movie", title: "Private film" }) {
  c.send({ t: "hello", role: "host", name: "Host", serverId });
  const w = await c.waitFor((m) => m.t === "welcome" && m.role === "host");
  c.send({ t: "state", source: { serverId, serverName: "S" }, media, playing: true, posMs: 1000 });
  return w.key;
}

/** A WebSocket opened by hand, for frames no library would send. */
function rawSocket(ip) {
  return new Promise((resolve, reject) => {
    const s = net.connect(app.port, "127.0.0.1", () => {
      s.write(
        `GET / HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n` +
          `Sec-WebSocket-Key: ${crypto.randomBytes(16).toString("base64")}\r\nX-Forwarded-For: ${ip}\r\n\r\n`
      );
      s.once("data", () => resolve(s));
    });
    s.on("error", reject);
  });
}

// --- who sees what ------------------------------------------------------------------------------

test("a made-up Jellyfin server claiming another one's id neither sees nor joins its rooms", async () => {
  const ada = await authed({ kind: "jellyfin", url: jf.url, token: ADA });
  const key = await hostRoom(ada, JF);

  const mallory = await authed({ kind: "jellyfin", url: `http://127.0.0.1:${fake.address().port}`, token: "anything-at-all" });
  mallory.send({ t: "listHosts" });
  assert.deepEqual((await mallory.waitFor((m) => m.t === "hosts")).hosts, []);
  mallory.send({ t: "hello", role: "client", name: "m", key });
  const e = await mallory.waitFor((m) => m.t === "error");
  assert.equal(e.code, "NO_ACCESS");
  assert.match(e.message, /another address/);

  // The same claim next to a sign-in of their own doesn't help either.
  const both = await authed({ creds: [{ kind: "plex", token: CAROL }, { kind: "jellyfin", url: `http://127.0.0.1:${fake.address().port}`, token: "anything-at-all" }] });
  both.send({ t: "listHosts" });
  assert.deepEqual((await both.waitFor((m) => m.t === "hosts")).hosts, []);

  // Someone who really is on that server, at the same address, still gets in.
  const ben = await authed({ kind: "jellyfin", url: jf.url + "/", token: BEN });
  ben.send({ t: "listHosts" });
  assert.equal((await ben.waitFor((m) => m.t === "hosts")).hosts[0].key, key);
  ben.send({ t: "hello", role: "client", name: "Ben", key });
  assert.equal((await ben.waitFor((m) => m.t === "welcome" && m.role === "client")).key, key);
  for (const c of [ada, mallory, both, ben]) c.close();
});

test("rooms match by host, port and path, not by http or https", () => {
  const { scopeOf } = require("../src/mediabrowser/verify");
  assert.equal(scopeOf("https://Jelly.Example.com"), "jelly.example.com:443");
  assert.equal(scopeOf("http://jelly.example.com:8096/"), scopeOf("https://jelly.example.com:8096"));
  assert.notEqual(scopeOf("https://shared.example.com/ada"), scopeOf("https://shared.example.com/mallory"));
  assert.notEqual(scopeOf("http://shared.example.com:8096"), scopeOf("http://shared.example.com:8097"));
});

test("a host's state passes on known fields only: no request paths, no addresses, no ballast", async () => {
  const host = await authed({ token: CAROL });
  const path = "../sections/all/refresh?force=1&x=";
  const key = await hostRoom(host, SERVER_X, { id: path, ratingKey: path, key: path, title: "Film\u202e\n2", year: "1999", guid: "plex://movie/5d77", junk: "J".repeat(9000), plex: { ratingKey: path, token: "x" } });
  host.send({ t: "state", source: { serverId: SERVER_X, serverName: "S", baseUrl: "http://192.168.1.5:32400" }, media: { id: path, ratingKey: path, title: "Film\u202e\n2", year: "1999", guid: "plex://movie/5d77", junk: "J".repeat(9000), plex: { ratingKey: path, token: "x" } }, playing: true, posMs: 1 });
  const viewer = await authed({ token: ALICE });
  viewer.send({ t: "hello", role: "client", name: "v", key });
  const s = (await viewer.waitFor((m) => m.t === "sync" && m.state.media)).state;
  assert.deepEqual(s.media, { id: null, ratingKey: null, title: "Film 2", year: 1999, guid: "plex://movie/5d77" });
  assert.deepEqual(s.source, { serverId: SERVER_X, serverName: "S" });
  host.close();
  viewer.close();
});

test("the media payloads the apps and the web player send pass unchanged", () => {
  const { cleanMedia } = require("../src/domain/media");
  const web = { id: "951", ratingKey: "951", key: "951", type: "episode", title: "Pilot", grandparentTitle: "Show", parentTitle: "Season 1", parentIndex: 1, index: 2, year: null, guid: "com.plexapp.agents.thetvdb://1234/1/2?lang=en", durationMs: 1200000 };
  assert.deepEqual(cleanMedia(web), web);
  const android = { ...web, guid: null, plex: { ratingKey: "951" } };
  assert.deepEqual(cleanMedia(android), android);
  const jellyfin = { ...web, id: "0f".repeat(16), ratingKey: "0f".repeat(16), key: "0f".repeat(16), guid: null, backend: "jellyfin" };
  assert.deepEqual(cleanMedia(jellyfin), jellyfin);
  assert.equal(cleanMedia({ id: "plex:951" }).id, "plex:951", "older Android hosts");
  assert.equal(cleanMedia({ id: 951 }).id, 951);
  for (const bad of [null, [], "x", 5, {}, { junk: 1 }]) assert.equal(cleanMedia(bad), null);
});

// --- memory -------------------------------------------------------------------------------------

test("a message in endless pieces closes its connection", async () => {
  const s = await rawSocket(freshIp());
  const closed = new Promise((r) => s.once("close", r));
  s.resume();
  const piece = (op, fin) => Buffer.from([(fin ? 0x80 : 0) | op, 0x81, 0, 0, 0, 0, 0x61]);
  s.write(piece(1, false));
  for (let i = 0; i < 400; i++) s.write(piece(0, false));
  await Promise.race([closed, sleep(3000).then(() => assert.fail("still open after 400 pieces"))]);
});

test("messages can't pile up behind a slow sign-in, and nothing large is taken before one", async () => {
  let open;
  plexGate = new Promise((r) => (open = r));
  try {
    const c = await connect(url, { ip: freshIp() });
    c.send({ t: "auth", token: "bob-token-000002" }); // not signed in by any test before: its answer isn't cached
    c.send({ t: "channelSave", serverId: SERVER_X, channel: { name: "x".repeat(20000) } });
    assert.equal((await c.waitFor((m) => m.t === "error")).code, "MSG_TOO_LARGE");
    // 55 at once, then at the allowed rate, until the queue of 64 is full.
    for (let i = 0; i < 55; i++) c.send({ t: "ping", ts: i });
    const more = setInterval(() => c.ws.readyState === 1 && c.send({ t: "ping", ts: 1 }), 60);
    const end = await Promise.race([c.closed, sleep(5000)]);
    clearInterval(more);
    assert.equal(end?.code, 4009);
  } finally {
    plexGate = null;
    open();
  }
});

test("a socket that doesn't read is skipped, then dropped", () => {
  const { send, isCongested, MAX_BUFFERED } = require("../src/ws/transport");
  const sent = [];
  let dropped = false;
  const ws = { readyState: 1, bufferedAmount: 0, send: (t) => sent.push(t), terminate: () => (dropped = true) };
  assert.equal(send(ws, { t: "a" }), true);
  ws.bufferedAmount = MAX_BUFFERED + 1;
  assert.equal(send(ws, { t: "b" }), false);
  assert.equal(sent.length, 1);
  assert.equal(dropped, false, "a moment behind is forgiven");
  ws._klexStalledAt -= 21000;
  isCongested(ws);
  assert.equal(dropped, true);
  ws.bufferedAmount = 0;
  assert.equal(send(ws, { t: "c" }), true, "caught up: everything as before");
});

// --- requests -----------------------------------------------------------------------------------

test("channel requests are limited per account, across its connections", async () => {
  const a = await authed({ token: ALICE });
  const b = await authed({ token: ALICE });
  for (let i = 0; i < 12; i++) for (const c of [a, b]) c.send({ t: "channelList", serverId: SERVER_X });
  await Promise.any([a, b].map((c) => c.waitFor((m) => m.t === "error" && m.code === "RATE_LIMITED")));
  await sleep(300);
  const answers = [...a.msgs, ...b.msgs].filter((m) => m.t === "channels").length;
  assert.ok(answers >= 10 && answers <= 16, `answered ${answers} of 24`);
  a.close();
  b.close();
});

test("one IPv6 network counts as one address", async () => {
  const list = [];
  for (let i = 1; i <= 25; i++) list.push(await connect(url, { ip: `2001:db8:1:2:${i.toString(16)}::1` }));
  const full = await Promise.all(list.slice(20).map((c) => c.closed));
  assert.deepEqual(full.map((c) => c.code), [4003, 4003, 4003, 4003, 4003]);
  assert.equal(list.slice(0, 20).every((c) => c.ws.readyState === 1), true);
  for (const c of list) c.close();
  await Promise.all(list.map((c) => c.closed));
});

test("address keys", () => {
  assert.equal(addressKey("203.0.113.9"), "203.0.113.9");
  assert.equal(addressKey("::ffff:203.0.113.9"), "203.0.113.9");
  assert.equal(addressKey("2001:DB8:1:2:3:4:5:6"), "2001:db8:1:2::/64");
  assert.equal(addressKey("2001:db8::7"), "2001:db8:0:0::/64");
  assert.equal(addressKey("not an address\nx"), "?");
  assert.equal(addressKey(undefined), "?");
  assert.equal(siteKey("2001:db8:1:2::/64"), "2001:db8:1::/48");
  assert.equal(siteKey("203.0.113.9"), null);
});

test("the limiters' memory is bounded however many addresses come", () => {
  const w = new WindowCounter(5, 60000);
  const b = new BucketMap(1, 5);
  for (let i = 0; i < MAX_KEYS + 5000; i++) {
    w.hit(`k${i}`);
    b.take(`k${i}`);
  }
  assert.ok(w.map.size <= MAX_KEYS && b.map.size <= MAX_KEYS);
});

test("a Jellyfin check goes to web ports only, and only so often to one server", async () => {
  const { createJellyfinVerifier, parseBaseUrl } = require("../src/mediabrowser/verify");
  for (const port of [22, 25, 587, 5432, 6379]) assert.equal(parseBaseUrl(`http://mail.example.com:${port}`), null, port);
  for (const ok of ["http://h.example.com:8096", "https://h.example.com:8920", "https://h.example.com"]) assert.equal(parseBaseUrl(ok), ok);
  const v = createJellyfinVerifier({ testMode: true, ttlMs: 60000, max: 10, targetPerMin: 2 });
  await assert.rejects(v.verify(jf.url, "wrong-token-1"), { code: "AUTH_FAILED" });
  await assert.rejects(v.verify(jf.url, "wrong-token-2"), { code: "AUTH_FAILED" });
  await assert.rejects(v.verify(jf.url, ADA), (e) => e.code === "AUTH_UNAVAILABLE" && /too many checks/.test(e.detail));
});

// --- storage, logs, health ------------------------------------------------------------------------

test("all live channels together have a limit, in number and in size", () => {
  const { createChannelManager } = require("../src/channels/manager");
  const channels = [];
  const store = { channels: () => channels, setChannels: () => {}, save: () => {}, flushSync: () => {} };
  const make = (limits) => createChannelManager({ store, limits: { channelsPerServer: 50, itemsPerChannel: 500, serversPerAccount: 10, ...limits } });
  const peer = { auth: { accountId: "1", servers: new Map([[SERVER_X, { name: "X", owned: true }]]) } };
  const save = (m, n = 1) =>
    m.handle({ t: "channelSave", channel: { name: "c", items: Array.from({ length: n }, () => ({ ratingKey: "1", type: "movie", title: "t", durationMs: 60000 })) } }, { serverId: SERVER_X, serverName: "X", accountId: "1", peer });
  const byCount = make({ channels: 2 });
  assert.ok(save(byCount).channel && save(byCount).channel);
  assert.equal(save(byCount).error.code, "LIMIT_REACHED");
  assert.equal(save(make({ channels: 100, dataBytes: 5000 }), 400).error.code, "LIMIT_REACHED");
  assert.ok(save(make({ channels: 100, dataBytes: 5000 })).channel);
  for (const r of [...rooms.allRooms()]) if (r.channelId) rooms.deleteRoom(r, "test");
});

test("what a client sends can't add lines to the log", () => {
  const { redact, raw } = require("../src/lib/log");
  assert.equal(redact('"x\n2027-01-01 [INFO] AUTH ok\u001b[2J"'), '"x?2027-01-01 [INFO] AUTH ok?[2J"');
  assert.ok(redact("y".repeat(16000)).length < 2100);
  assert.equal(redact({ token: "secret-token-1" }), '{"token":"[redacted]"}');
  assert.equal(redact(raw("Error: a\n  at b")), "Error: a\n  at b", "our own stack traces stay readable");
});

test("the public health check says nothing about use", async () => {
  const body = await (await fetch(url.replace("ws:", "http:") + "/health")).json();
  assert.deepEqual(Object.keys(body).sort(), ["ok", "time"]);
});

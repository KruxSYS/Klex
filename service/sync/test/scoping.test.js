"use strict";

/**
 * Rooms and channels are scoped by Plex server: a real server in-process, plex.tv mocked.
 *
 *   alice owns X, bob owns Y, carol is a shared user of X, anything else fails verification.
 */

const test = require("node:test");
const assert = require("node:assert");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const { startPlexMock, SERVER_X, SERVER_Y } = require("./helpers/plexmock");
const { connect, connectAuthed } = require("./helpers/client");

const ALICE = "alice-token-0001";
const BOB = "bob-token-000002";
const CAROL = "carol-token-0003";

let mock;
let app;
let url;

const ITEM = (rk, min = 22) => ({ ratingKey: String(rk), type: "episode", title: `Episode ${rk}`, grandparentTitle: "A Show", parentIndex: 1, index: rk, durationMs: min * 60000 });

test.before(async () => {
  mock = await startPlexMock();
  Object.assign(process.env, {
    KREX_TEST_MODE: "1",
    // Carol's owner-only check below; the shipped default (shared) is covered in channels-multi-shared.
    CHANNEL_MANAGERS: "owner",
    PLEX_TV_BASE_URL: mock.url,
    LOG_LEVEL: "quiet",
    DATA_DIR: fs.mkdtempSync(path.join(os.tmpdir(), "krex-scope-")),
    ALLOWED_ORIGINS: "https://krex.example.com",
    AUTH_TIMEOUT_MS: "1500",
    // Every test client connects from 127.0.0.1; the per-address auth limit has its own test below.
    AUTH_RATE_PER_MIN: "1000",
    MSG_RATE_PER_SEC: "50",
    MSG_BURST: "50",
    CONN_RATE_PER_MIN: "1000",
    MAX_CONNS_PER_IP: "100",
  });
  app = await require("../src/index").start({ port: 0 });
  url = `ws://127.0.0.1:${app.port}`;
});

test.after(async () => {
  await app?.close();
  await mock?.close();
});

async function hostOn(token, serverId, name = "Host") {
  const c = await connectAuthed(url, token);
  c.send({ t: "hello", role: "host", name, serverId });
  const w = await c.waitFor((m) => m.t === "welcome" && m.role === "host");
  c.send({
    t: "state",
    source: { serverId, serverName: "x" },
    media: { id: "5", ratingKey: "5", type: "movie", title: "A film" },
    playing: true,
    posMs: 1000,
    rate: 1,
    durMs: 600000,
  });
  return { c, key: w.key };
}

async function listOf(c) {
  c.send({ t: "listHosts" });
  return c.next((m) => m.t === "hosts");
}

test("the first welcome needs no auth; auth answers with the account's servers", async () => {
  const c = await connect(url);
  const w = await c.waitFor((m) => m.t === "welcome");
  assert.equal(w.role, null);
  c.send({ t: "auth", token: ALICE });
  const a = await c.waitFor((m) => m.t === "auth");
  assert.equal(a.ok, true);
  assert.deepEqual(a.servers, [{ serverId: SERVER_X, serverName: "Alice's Plex", owned: true, canManage: true }]);
  assert.equal(a.limits.channelsPerServer, 5);
  assert.ok(!JSON.stringify(a).includes(ALICE), "the token is never echoed");
  c.close();
});

test("user A (server X) can't see or join user B's room on server Y", async () => {
  const bob = await hostOn(BOB, SERVER_Y, "Bob");
  const alice = await connectAuthed(url, ALICE);

  const list = await listOf(alice);
  assert.ok(!list.hosts.some((h) => h.key === bob.key), "Bob's room is not listed to Alice");
  assert.ok(list.hosts.every((h) => h.serverId === SERVER_X));

  alice.send({ t: "hello", role: "client", name: "Alice", key: bob.key });
  const e = await alice.waitFor((m) => m.t === "error");
  assert.equal(e.code, "NO_ACCESS");
  assert.ok(!alice.msgs.some((m) => m.t === "welcome" && m.role === "client"));

  // And Bob sees his own room, grouped under his server.
  const bobList = await listOf(bob.c);
  const mine = bobList.hosts.find((h) => h.key === bob.key);
  assert.ok(mine);
  assert.equal(mine.serverId, SERVER_Y);
  assert.deepEqual(bobList.servers, [{ serverId: SERVER_Y, serverName: "Bob's Plex", rooms: 1, channels: 0 }]);
  bob.c.close();
  alice.close();
});

test("a shared user of X sees X's rooms and channels and can join them", async () => {
  const alice = await hostOn(ALICE, SERVER_X, "Alice");
  alice.c.send({ t: "channelSave", serverId: SERVER_X, channel: { name: "Cartoons", group: "Kids", items: [ITEM(11), ITEM(12)] } });
  const saved = await alice.c.waitFor((m) => m.t === "channels" && m.channels.length === 1);
  const chKey = saved.channels[0].roomKey;

  const carol = await connectAuthed(url, CAROL);
  const list = await listOf(carol);
  const room = list.hosts.find((h) => h.key === alice.key);
  const channel = list.hosts.find((h) => h.key === chKey);
  assert.ok(room, "Alice's room is listed to Carol");
  assert.ok(channel, "Alice's channel is listed to Carol");
  assert.equal(channel.isAutoHost, true);
  assert.deepEqual(channel.channel, { group: "Kids", order: 0 });
  assert.deepEqual(list.servers, [{ serverId: SERVER_X, serverName: "Alice's Plex", rooms: 1, channels: 1 }]);

  carol.send({ t: "hello", role: "client", name: "Carol", key: alice.key });
  const w = await carol.waitFor((m) => m.t === "welcome" && m.role === "client");
  assert.equal(w.key, alice.key);
  const s = await carol.waitFor((m) => m.t === "sync");
  assert.equal(s.state.source.serverId, SERVER_X);

  // Bob still sees nothing of X.
  const bob = await connectAuthed(url, BOB);
  const bl = await listOf(bob);
  assert.ok(!bl.hosts.some((h) => h.serverId === SERVER_X));

  // Carol is not the owner: she can't manage X's channels.
  carol.send({ t: "channelList", serverId: SERVER_X });
  const e = await carol.next((m) => m.t === "error");
  assert.equal(e.code, "NOT_MANAGER");

  alice.c.send({ t: "channelDelete", serverId: SERVER_X, id: saved.channels[0].id });
  await alice.c.next((m) => m.t === "channels" && m.channels.length === 0);
  for (const c of [alice.c, carol, bob]) c.close();
});

test("a token that fails verification sees nothing", async () => {
  await hostOn(ALICE, SERVER_X, "Alice2");
  const c = await connect(url);
  await c.waitFor((m) => m.t === "welcome");
  c.send({ t: "auth", token: "not-a-real-token-zz" });
  const a = await c.waitFor((m) => m.t === "auth");
  assert.equal(a.ok, false);
  const e = await c.waitFor((m) => m.t === "error");
  assert.equal(e.code, "AUTH_FAILED");

  c.send({ t: "listHosts" });
  const list = await c.waitFor((m) => m.t === "hosts");
  assert.deepEqual(list.hosts, []);
  assert.deepEqual(list.servers, []);
  await c.waitFor((m) => m.t === "error" && m.code === "AUTH_REQUIRED");

  c.send({ t: "hello", role: "host", name: "Mallory", serverId: SERVER_X });
  await c.next((m) => m.t === "error" && m.code === "AUTH_REQUIRED");
  c.close();
});

test("an unauthenticated connection gets an empty list and AUTH_REQUIRED", async () => {
  const c = await connect(url);
  await c.waitFor((m) => m.t === "welcome");
  c.send({ t: "listHosts" });
  const list = await c.waitFor((m) => m.t === "hosts");
  assert.deepEqual(list.hosts, []);
  await c.waitFor((m) => m.t === "error" && m.code === "AUTH_REQUIRED");
  c.close();
});

test("a host claiming a server it can't access is rejected", async () => {
  const alice = await connectAuthed(url, ALICE);
  alice.send({ t: "hello", role: "host", name: "Alice", serverId: SERVER_Y });
  const e = await alice.waitFor((m) => m.t === "error");
  assert.equal(e.code, "NO_ACCESS");
  assert.ok(!alice.msgs.some((m) => m.t === "welcome" && m.role === "host"));
  alice.close();
});

test("an older host without serverId stays unlisted until its state names a server it can reach", async () => {
  const alice = await connectAuthed(url, ALICE);
  alice.send({ t: "hello", role: "host", name: "Old host" });
  const w = await alice.waitFor((m) => m.t === "welcome" && m.role === "host");

  const carol = await connectAuthed(url, CAROL);
  let list = await listOf(carol);
  assert.ok(!list.hosts.some((h) => h.key === w.key), "untagged room is listed to nobody");

  // Claiming Bob's server in state is refused and does not tag the room.
  alice.send({ t: "state", source: { serverId: SERVER_Y }, media: { ratingKey: "9", type: "movie" }, playing: true, posMs: 0, durMs: 1000000 });
  await alice.waitFor((m) => m.t === "error" && m.code === "NO_ACCESS");
  list = await listOf(carol);
  assert.ok(!list.hosts.some((h) => h.key === w.key));

  alice.send({ t: "state", source: { serverId: SERVER_X }, media: { ratingKey: "9", type: "movie" }, playing: true, posMs: 0, durMs: 1000000 });
  await new Promise((r) => setTimeout(r, 100));
  list = await listOf(carol);
  assert.ok(list.hosts.some((h) => h.key === w.key), "tagged by its first verified state");

  // Switching server mid-room is refused.
  alice.send({ t: "state", source: { serverId: SERVER_Y }, media: { ratingKey: "9", type: "movie" }, playing: true, posMs: 0, durMs: 1000000 });
  await alice.next((m) => m.t === "error");
  assert.ok(alice.msgs.some((m) => m.t === "error" && (m.code === "SERVER_MISMATCH" || m.code === "NO_ACCESS")));
  alice.close();
  carol.close();
});

test("controls from a channel viewer are refused; the schedule keeps playing", async () => {
  const alice = await connectAuthed(url, ALICE);
  alice.send({ t: "channelSave", serverId: SERVER_X, channel: { name: "Movies", group: "Films", items: [ITEM(21, 90)] } });
  const saved = await alice.waitFor((m) => m.t === "channels" && m.channels.some((c) => c.name === "Movies"));
  const ch = saved.channels.find((c) => c.name === "Movies");

  const carol = await connectAuthed(url, CAROL);
  carol.send({ t: "hello", role: "client", name: "Carol", key: ch.roomKey });
  await carol.waitFor((m) => m.t === "welcome" && m.role === "client");
  carol.send({ t: "control", action: "pause" });
  const n = await carol.waitFor((m) => m.t === "notify");
  assert.match(n.text, /live channel/);
  const s = await carol.next((m) => m.t === "sync");
  assert.equal(s.state.playing, true);

  alice.send({ t: "channelDelete", serverId: SERVER_X, id: ch.id });
  const e = await carol.waitFor((m) => m.t === "error" && m.code === "ROOM_CLOSED");
  assert.ok(e);
  alice.close();
});

test("a browser from another site is refused at the upgrade; the site itself and native apps are not", async () => {
  await assert.rejects(connect(url, { origin: "https://evil.example.net" }), (e) => e.status === 403);
  const own = await connect(url, { origin: `http://127.0.0.1:${app.port}` });
  await own.waitFor((m) => m.t === "welcome");
  own.close();
  const listed = await connect(url, { origin: "https://krex.example.com" });
  await listed.waitFor((m) => m.t === "welcome");
  listed.close();
});

test("a connection that never authenticates is closed with 4008", async () => {
  const c = await connect(url);
  await c.waitFor((m) => m.t === "welcome");
  const closed = await c.closed;
  assert.equal(closed.code, 4008);
});

test("message size and rate are limited", async () => {
  const c = await connectAuthed(url, ALICE);
  c.send({ t: "notify", text: "x".repeat(20000) });
  await c.waitFor((m) => m.t === "error" && m.code === "MSG_TOO_LARGE");
  for (let i = 0; i < 80; i++) c.send({ t: "ping", ts: i });
  await c.waitFor((m) => m.t === "error" && m.code === "RATE_LIMITED");
  c.close();
});

test("auth checks are rate-limited per connection, and always answered", async () => {
  // The previous test emptied this address's message bucket; let it refill.
  await new Promise((r) => setTimeout(r, 1500));
  const c = await connect(url);
  await c.waitFor((m) => m.t === "welcome");
  for (let i = 0; i < 6; i++) c.send({ t: "auth", token: ALICE });
  await c.waitFor((m) => m.t === "error" && m.code === "RATE_LIMITED");
  await new Promise((r) => setTimeout(r, 200));
  assert.equal(c.msgs.filter((m) => m.t === "auth").length, 6, "every auth gets a reply");
  c.close();
});

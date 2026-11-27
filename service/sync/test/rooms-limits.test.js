"use strict";

/**
 * Hosting limits (anti-flood): a host must name a Plex server it can reach, one account and one
 * client address may hold only so many open rooms, and rooms can only be opened so fast. The client
 * address comes from the last X-Forwarded-For entry (the one our own proxy added), never the first.
 *
 * Every test client connects from 127.0.0.1, so the per-address counts add up across the tests below:
 * they run in order and leave no rooms open.
 */

const test = require("node:test");
const assert = require("node:assert");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const { startPlexMock, SERVER_X, SERVER_Y } = require("./helpers/plexmock");
const { connectAuthed } = require("./helpers/client");

const ALICE = "alice-token-0001";
const BOB = "bob-token-000002";
const CAROL = "carol-token-0003";

let mock;
let app;
let url;
const open = [];

test.before(async () => {
  mock = await startPlexMock();
  Object.assign(process.env, {
    KLEX_TEST_MODE: "1",
    PLEX_TV_BASE_URL: mock.url,
    LOG_LEVEL: "quiet",
    DATA_DIR: fs.mkdtempSync(path.join(os.tmpdir(), "klex-limits-")),
    TRUST_PROXY: "1",
    AUTH_RATE_PER_MIN: "1000",
    MSG_RATE_PER_SEC: "50",
    MSG_BURST: "50",
    CONN_RATE_PER_MIN: "1000",
    MAX_CONNS_PER_IP: "100",
    MAX_ROOMS_PER_ACCOUNT: "3",
    MAX_ROOMS_PER_IP: "4",
    HOST_RATE_PER_MIN: "12",
  });
  app = await require("../src/index").start({ port: 0 });
  url = `ws://127.0.0.1:${app.port}`;
});

test.after(async () => {
  for (const c of open) c.close();
  await app?.close();
  await mock?.close();
});

/** Send a host hello; resolves with the welcome or the error that answered it. */
async function tryHost(token, serverId, c = null) {
  if (!c) {
    c = await connectAuthed(url, token);
    open.push(c);
  }
  const hello = { t: "hello", role: "host", name: "Host" };
  if (serverId !== undefined) hello.serverId = serverId;
  const reply = c.next((m) => (m.t === "welcome" && m.role === "host") || m.t === "error");
  c.send(hello);
  return { c, reply: await reply };
}

/** Close every open test connection and wait until the server has dropped their rooms. */
async function closeAll() {
  const watcher = await connectAuthed(url, ALICE);
  for (const c of open.splice(0)) {
    c.close();
    await c.closed;
  }
  for (let i = 0; i < 50; i++) {
    watcher.send({ t: "listHosts" });
    const h = await watcher.next((m) => m.t === "hosts");
    if (h.hosts.length === 0) break;
    await new Promise((r) => setTimeout(r, 20));
  }
  watcher.close();
}

test("a host must name a Plex server", async () => {
  const { c, reply } = await tryHost(ALICE, undefined);
  assert.equal(reply.t, "error");
  assert.equal(reply.code, "NO_ACCESS");
  const empty = await tryHost(ALICE, "", c);
  assert.equal(empty.reply.code, "NO_ACCESS");
  // ...and one the account can reach.
  const other = await tryHost(ALICE, SERVER_Y, c);
  assert.equal(other.reply.code, "NO_ACCESS");

  c.send({ t: "listHosts" });
  const h = await c.next((m) => m.t === "hosts");
  assert.equal(h.hosts.length, 0);
  await closeAll();
});

test("one account holds at most MAX_ROOMS_PER_ACCOUNT open rooms", async () => {
  const hosts = [];
  for (let i = 0; i < 3; i++) {
    const r = await tryHost(ALICE, SERVER_X);
    assert.equal(r.reply.t, "welcome", `room ${i + 1} opens`);
    hosts.push(r.c);
  }
  const fourth = await tryHost(ALICE, SERVER_X);
  assert.equal(fourth.reply.code, "TOO_MANY_ROOMS");
  assert.match(fourth.reply.message, /3 rooms/);

  // Hosting again on a connection that already hosts replaces its room, so it isn't refused.
  const again = await tryHost(ALICE, SERVER_X, hosts[0]);
  assert.equal(again.reply.t, "welcome");

  // Closing one frees a place.
  hosts[1].close();
  await hosts[1].closed;
  let next;
  for (let i = 0; i < 50; i++) {
    next = await tryHost(ALICE, SERVER_X, fourth.c);
    if (next.reply.t === "welcome") break;
    await new Promise((r) => setTimeout(r, 20));
  }
  assert.equal(next.reply.t, "welcome");
  await closeAll();
});

test("one client address holds at most MAX_ROOMS_PER_IP open rooms, across accounts", async () => {
  for (let i = 0; i < 3; i++) assert.equal((await tryHost(ALICE, SERVER_X)).reply.t, "welcome");
  assert.equal((await tryHost(BOB, SERVER_Y)).reply.t, "welcome");
  const fifth = await tryHost(BOB, SERVER_Y);
  assert.equal(fifth.reply.code, "TOO_MANY_ROOMS");
  assert.match(fifth.reply.message, /4 rooms/);
  await closeAll();
});

test("rooms can only be opened HOST_RATE_PER_MIN times a minute", async () => {
  // Earlier tests opened rooms from this address too; one connection re-hosting soon runs out.
  const c = await connectAuthed(url, CAROL);
  open.push(c);
  let refused = null;
  for (let i = 0; i < 13 && !refused; i++) {
    const { reply } = await tryHost(CAROL, SERVER_X, c);
    if (reply.t === "error") refused = reply;
  }
  assert.ok(refused, "the rate limit refused a room");
  assert.equal(refused.code, "TOO_MANY_ROOMS");
  assert.match(refused.message, /minute/);
  await closeAll();
});

test("the client address is the last X-Forwarded-For entry", () => {
  const { clientIp } = require("../src/ws/connection");
  const req = (xff) => ({ headers: { "x-forwarded-for": xff }, socket: { remoteAddress: "10.0.0.5" } });
  assert.equal(clientIp(req("1.2.3.4, 9.9.9.9")), "9.9.9.9");
  assert.equal(clientIp(req("9.9.9.9")), "9.9.9.9");
  assert.equal(clientIp({ headers: {}, socket: { remoteAddress: "10.0.0.5" } }), "10.0.0.5");
});

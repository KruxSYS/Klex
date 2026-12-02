"use strict";

/**
 * Jellyfin sign-in on the sync server: `auth {kind:"jellyfin", url, token}` checked against the given
 * server (mocked on 127.0.0.1, allowed only with KLEX_TEST_MODE=1), rooms scoped by `jf:<ServerId>`,
 * Plex peers and Jellyfin peers never seeing each other's rooms, and the old Plex `auth` unchanged.
 */

const test = require("node:test");
const assert = require("node:assert");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const net = require("node:net");
const { startPlexMock, SERVER_X } = require("./helpers/plexmock");
const { startJellyfinMock, ID_A, ID_B } = require("./helpers/jellyfinmock");
const { connect, connectAuthed } = require("./helpers/client");
const { UNREACHABLE_MESSAGE } = require("../src/jellyfin/verify");

const ALICE = "alice-token-0001"; // Plex, owns X
const ADMIN = "jf-admin-token-0001"; // Jellyfin administrator
const USER = "jf-user-token-00002"; // Jellyfin user
const JF_A = `jf:${ID_A}`;
const JF_B = `jf:${ID_B}`;

let plex;
let jf;
let app;
let url;
let closedPort;

test.before(async () => {
  plex = await startPlexMock();
  jf = await startJellyfinMock();
  // A port nothing listens on: the "unreachable server" case.
  closedPort = await new Promise((r) => {
    const s = net.createServer().listen(0, "127.0.0.1", () => {
      const { port } = s.address();
      s.close(() => r(port));
    });
  });
  Object.assign(process.env, {
    KLEX_TEST_MODE: "1",
    PLEX_TV_BASE_URL: plex.url,
    LOG_LEVEL: "quiet",
    DATA_DIR: fs.mkdtempSync(path.join(os.tmpdir(), "klex-jf-")),
    AUTH_TIMEOUT_MS: "3000",
    AUTH_RATE_PER_MIN: "1000",
    JELLYFIN_AUTH_RATE_PER_MIN: "40",
    JELLYFIN_TIMEOUT_MS: "1000",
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
  await plex?.close();
  await jf?.close();
});

/** Connect and send a Jellyfin auth; resolves with the client, the auth reply and any error that came with it. */
async function jfAuth(token, base = jf.url) {
  const c = await connect(url);
  await c.waitFor((m) => m.t === "welcome");
  c.send({ t: "auth", kind: "jellyfin", url: base, token });
  const auth = await c.waitFor((m) => m.t === "auth", 4000);
  const error = auth.ok ? null : await c.waitFor((m) => m.t === "error", 2000);
  return { c, auth, error };
}

async function hostOn(c, serverId, name = "Host") {
  c.send({ t: "hello", role: "host", name, serverId });
  const w = await c.waitFor((m) => m.t === "welcome" && m.role === "host");
  c.send({
    t: "state",
    source: { serverId, serverName: "x" },
    media: { id: "0000000000000000000000000000c0de", ratingKey: "0000000000000000000000000000c0de", type: "movie", title: "A film" },
    playing: true,
    posMs: 1000,
    rate: 1,
    durMs: 600000,
  });
  return w.key;
}

async function listOf(c) {
  c.send({ t: "listHosts" });
  return c.next((m) => m.t === "hosts");
}

test("a Jellyfin administrator gets one jf: server they own, with no channel rights", async () => {
  const { c, auth } = await jfAuth(ADMIN);
  assert.equal(auth.ok, true);
  assert.deepEqual(auth.servers, [{ serverId: JF_A, serverName: "Ada's Jellyfin", owned: true, canManage: false }]);
  assert.ok(!JSON.stringify(auth).includes(ADMIN), "the token is never echoed");
  // What reached Jellyfin: only the MediaBrowser header, never a legacy one or a token in the URL.
  const calls = jf.seen.filter((s) => s.authorization?.includes(ADMIN));
  assert.ok(calls.some((s) => s.path === "/System/Info") && calls.some((s) => s.path === "/Users/Me"));
  assert.ok(jf.seen.every((s) => !s.emby && !/token|api_?key/i.test(s.path)));
  c.close();
});

test("a Jellyfin user is not the owner", async () => {
  const { c, auth } = await jfAuth(USER);
  assert.equal(auth.ok, true);
  assert.deepEqual(auth.servers, [{ serverId: JF_A, serverName: "Ada's Jellyfin", owned: false, canManage: false }]);
  c.close();
});

test("a token Jellyfin refuses (401) is AUTH_FAILED", async () => {
  const { c, auth, error } = await jfAuth("not-a-valid-token-xyz");
  assert.equal(auth.ok, false);
  assert.equal(error.code, "AUTH_FAILED");
  assert.equal(error.message, "Jellyfin did not accept this sign-in.");
  c.close();
});

test("an unreachable server is AUTH_UNAVAILABLE with the reachability message", async () => {
  const { c, auth, error } = await jfAuth(ADMIN, `http://127.0.0.1:${closedPort}`);
  assert.equal(auth.ok, false);
  assert.equal(error.code, "AUTH_UNAVAILABLE");
  assert.equal(error.message, UNREACHABLE_MESSAGE);
  c.close();
});

test("a redirect is not followed", async () => {
  const before = jf.seen.length;
  const { c, error } = await jfAuth(ADMIN, `${jf.url}/redirect`);
  assert.equal(error.code, "AUTH_UNAVAILABLE");
  const after = jf.seen.slice(before);
  assert.equal(after.length, 1, "only the redirecting request was made");
  c.close();
});

test("an oversized reply is refused", async () => {
  const { c, error } = await jfAuth(ADMIN, `${jf.url}/huge`);
  assert.equal(error.code, "AUTH_UNAVAILABLE");
  c.close();
});

test("a server that never answers times out", async () => {
  const t0 = Date.now();
  const { c, error } = await jfAuth(ADMIN, `${jf.url}/slow`);
  assert.equal(error.code, "AUTH_UNAVAILABLE");
  assert.ok(Date.now() - t0 < 3000);
  c.close();
});

test("a reply without a Jellyfin server Id is refused", async () => {
  const { c, error } = await jfAuth(ADMIN, `${jf.url}/notjf`);
  assert.equal(error.code, "AUTH_UNAVAILABLE");
  c.close();
});

test("bad URLs and unknown kinds are refused without a fetch", async () => {
  for (const bad of ["ftp://127.0.0.1/", "http://user:pw@127.0.0.1/", "not a url", "x".repeat(600)]) {
    const before = jf.seen.length;
    const { c, error } = await jfAuth(ADMIN, bad);
    assert.equal(error.code, "AUTH_UNAVAILABLE", bad.slice(0, 30));
    assert.equal(jf.seen.length, before);
    c.close();
  }
  const c = await connect(url);
  await c.waitFor((m) => m.t === "welcome");
  c.send({ t: "auth", kind: "emby", url: jf.url, token: ADMIN });
  const e = await c.waitFor((m) => m.t === "error");
  assert.equal(e.code, "AUTH_FAILED");
  c.close();
});

test("an old-style Plex auth works exactly as before", async () => {
  const c = await connect(url);
  await c.waitFor((m) => m.t === "welcome");
  c.send({ t: "auth", token: ALICE });
  const a = await c.waitFor((m) => m.t === "auth");
  assert.equal(a.ok, true);
  assert.deepEqual(a.servers, [{ serverId: SERVER_X, serverName: "Alice's Plex", owned: true, canManage: true }]);
  c.close();
});

test("two Jellyfin users on one server share a room; it follows the host", async () => {
  const host = (await jfAuth(ADMIN)).c;
  const key = await hostOn(host, JF_A, "Ada's TV");
  const viewer = (await jfAuth(USER)).c;
  const list = await listOf(viewer);
  const row = list.hosts.find((h) => h.key === key);
  assert.ok(row, "the user sees the administrator's room");
  assert.equal(row.serverId, JF_A);
  viewer.send({ t: "hello", role: "client", name: "Ben's phone", key });
  await viewer.waitFor((m) => m.t === "welcome" && m.role === "client");
  const s = await viewer.waitFor((m) => m.t === "sync" && m.state?.media);
  assert.equal(s.state.source.serverId, JF_A);
  assert.equal(s.state.media.ratingKey, "0000000000000000000000000000c0de");
  host.close();
  viewer.close();
});

test("Plex and Jellyfin peers never see or join each other's rooms", async () => {
  const jfHost = (await jfAuth(ADMIN)).c;
  const jfKey = await hostOn(jfHost, JF_A, "JF room");
  const plexHost = await connectAuthed(url, ALICE);
  const plexKey = await hostOn(plexHost, SERVER_X, "Plex room");

  const plexList = await listOf(plexHost);
  assert.ok(!plexList.hosts.some((h) => h.key === jfKey), "a Plex peer doesn't see the Jellyfin room");
  assert.ok(plexList.hosts.every((h) => !String(h.serverId).startsWith("jf:")));
  const jfList = await listOf(jfHost);
  assert.ok(!jfList.hosts.some((h) => h.key === plexKey), "a Jellyfin peer doesn't see the Plex room");
  assert.ok(jfList.hosts.every((h) => h.serverId === JF_A));

  const plexViewer = await connectAuthed(url, ALICE);
  plexViewer.send({ t: "hello", role: "client", name: "Alice", key: jfKey });
  assert.equal((await plexViewer.waitFor((m) => m.t === "error")).code, "NO_ACCESS");
  const jfViewer = (await jfAuth(USER)).c;
  jfViewer.send({ t: "hello", role: "client", name: "Ben", key: plexKey });
  assert.equal((await jfViewer.waitFor((m) => m.t === "error")).code, "NO_ACCESS");

  // Nobody hosts on a server they weren't verified for, whatever id they claim.
  jfViewer.send({ t: "hello", role: "host", name: "Ben", serverId: SERVER_X });
  assert.equal((await jfViewer.next((m) => m.t === "error")).code, "NO_ACCESS");
  plexViewer.send({ t: "hello", role: "host", name: "Alice", serverId: JF_A });
  assert.equal((await plexViewer.next((m) => m.t === "error")).code, "NO_ACCESS");
  for (const c of [jfHost, plexHost, plexViewer, jfViewer]) c.close();
});

test("two Jellyfin servers are kept apart too", async () => {
  const a = (await jfAuth(ADMIN)).c;
  const keyA = await hostOn(a, JF_A, "On A");
  const { c: b, auth } = await jfAuth(ADMIN, `${jf.url}/b`);
  assert.deepEqual(auth.servers.map((s) => s.serverId), [JF_B]);
  const list = await listOf(b);
  assert.ok(!list.hosts.some((h) => h.key === keyA));
  b.send({ t: "hello", role: "host", name: "Claims A", serverId: JF_A });
  assert.equal((await b.waitFor((m) => m.t === "error")).code, "NO_ACCESS");
  a.close();
  b.close();
});

test("live channel messages for a Jellyfin server are refused with NOT_MANAGER", async () => {
  const { c } = await jfAuth(ADMIN);
  for (const t of ["channelList", "channelSave", "channelControl"]) {
    c.send({ t, serverId: JF_A, channel: { name: "x", items: [] }, id: "x", action: "pause" });
    const e = await c.next((m) => m.t === "error");
    assert.equal(e.code, "NOT_MANAGER", t);
    assert.equal(e.message, "Live channels are only available for Plex servers.");
  }
  c.close();
});

test("Jellyfin checks are rate limited per address", async () => {
  let limited = false;
  for (let i = 0; i < 45 && !limited; i++) {
    const c = await connect(url);
    await c.waitFor((m) => m.t === "welcome");
    c.send({ t: "auth", kind: "jellyfin", url: jf.url, token: ADMIN });
    await c.waitFor((m) => m.t === "auth", 4000);
    limited = c.msgs.some((m) => m.t === "error" && m.code === "RATE_LIMITED") ||
      !!(await c.waitFor((m) => m.t === "error" && m.code === "RATE_LIMITED", 200).catch(() => null));
    c.close();
  }
  assert.ok(limited, "the 41st check in a minute is refused");
  // Plex sign-ins from the same address are not affected.
  const p = await connectAuthed(url, ALICE);
  assert.ok(p.msgs.some((m) => m.t === "auth" && m.ok));
  p.close();
});

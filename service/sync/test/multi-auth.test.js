"use strict";

/**
 * Klex 2.7.0 on the sync server: Emby sign-in (`auth {kind:"emby"}`) and several sources in one
 * `auth {creds:[…]}` (Plex + Jellyfin + Emby). Plex, Jellyfin and Emby are mocked on 127.0.0.1
 * (KLEX_TEST_MODE=1). Old single frames are covered unchanged by the Plex and Jellyfin tests.
 */

const test = require("node:test");
const assert = require("node:assert");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const { startPlexMock, SERVER_X } = require("./helpers/plexmock");
const { startJellyfinMock, ID_A } = require("./helpers/jellyfinmock");
const { startEmbyMock, EMBY_ID, USERS } = require("./helpers/embymock");
const { connect, connectAuthed } = require("./helpers/client");

const ALICE = "alice-token-0001"; // Plex, owns X
const JF_ADMIN = "jf-admin-token-0001";
const EVE = "emby-admin-token-01";
const FINN = "emby-user-token-002";
const JF_A = `jf:${ID_A}`;
const EMBY_E = `emby:${EMBY_ID}`;

let plex;
let jf;
let emby;
let app;
let url;

test.before(async () => {
  plex = await startPlexMock();
  jf = await startJellyfinMock();
  emby = await startEmbyMock();
  Object.assign(process.env, {
    KLEX_TEST_MODE: "1",
    PLEX_TV_BASE_URL: plex.url,
    LOG_LEVEL: "quiet",
    DATA_DIR: fs.mkdtempSync(path.join(os.tmpdir(), "klex-multi-")),
    AUTH_TIMEOUT_MS: "3000",
    AUTH_TTL_MS: "10000",
    AUTH_RATE_PER_MIN: "1000",
    JELLYFIN_AUTH_RATE_PER_MIN: "100",
    EMBY_AUTH_RATE_PER_MIN: "40",
    EMBY_TIMEOUT_MS: "1000",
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
  await emby?.close();
});

const embyCred = (token = EVE, device = "dev-eve", base = emby.url) => ({ kind: "emby", url: base, token, deviceId: device });

async function authWith(frame) {
  const c = await connect(url);
  await c.waitFor((m) => m.t === "welcome");
  c.send({ t: "auth", ...frame });
  const auth = await c.waitFor((m) => m.t === "auth", 5000);
  const error = auth.ok ? null : await c.waitFor((m) => m.t === "error", 2000);
  return { c, auth, error };
}

async function hostOn(c, serverId, name = "Host") {
  c.send({ t: "hello", role: "host", name, serverId });
  const w = await c.waitFor((m) => m.t === "welcome" && m.role === "host");
  c.send({ t: "state", source: { serverId, serverName: "x" }, media: { id: "104", ratingKey: "104", type: "movie", title: "A film", backend: "emby" }, playing: true, posMs: 1000, rate: 1, durMs: 600000 });
  return w.key;
}

async function listOf(c) {
  c.send({ t: "listHosts" });
  return c.next((m) => m.t === "hosts");
}

test("Emby alone: one emby: server, no channel rights, the token never echoed", async () => {
  const { c, auth } = await authWith(embyCred());
  assert.equal(auth.ok, true);
  assert.deepEqual(auth.servers, [{ serverId: EMBY_E, serverName: "Eve's Emby", owned: true, canManage: false }]);
  assert.ok(!JSON.stringify(auth).includes(EVE));
  assert.equal(auth.failed, undefined);
  c.close();
});

test("Emby rooms: Emby viewers join, Plex peers neither see nor join, channels refused", async () => {
  const host = (await authWith(embyCred())).c;
  const key = await hostOn(host, EMBY_E, "Emby room");
  const viewer = (await authWith(embyCred(FINN, "dev-finn"))).c;
  assert.ok((await listOf(viewer)).hosts.some((h) => h.key === key));
  viewer.send({ t: "hello", role: "client", name: "Finn", key });
  await viewer.waitFor((m) => m.t === "welcome" && m.role === "client");
  const plexPeer = await connectAuthed(url, ALICE);
  assert.ok(!(await listOf(plexPeer)).hosts.some((h) => h.key === key));
  plexPeer.send({ t: "hello", role: "client", name: "Alice", key });
  assert.equal((await plexPeer.waitFor((m) => m.t === "error")).code, "NO_ACCESS");
  host.send({ t: "channelList", serverId: EMBY_E });
  const e = await host.next((m) => m.t === "error");
  assert.equal(e.code, "NOT_MANAGER");
  for (const c of [host, viewer, plexPeer]) c.close();
});

test("Emby refusals: bad token AUTH_FAILED, unreachable AUTH_UNAVAILABLE, both in Emby's words", async () => {
  const bad = await authWith(embyCred("nope-nope-nope"));
  assert.equal(bad.error.code, "AUTH_FAILED");
  assert.equal(bad.error.message, "Emby did not accept this sign-in.");
  const gone = await authWith(embyCred(EVE, "dev-eve", "http://127.0.0.1:1"));
  assert.equal(gone.error.code, "AUTH_UNAVAILABLE");
  assert.match(gone.error.message, /Emby server to be reachable/);
  bad.c.close();
  gone.c.close();
});

test("several sources in one frame: every verified server, the Plex account first", async () => {
  const { c, auth } = await authWith({ creds: [embyCred(), { kind: "plex", token: ALICE }, { kind: "jellyfin", url: jf.url, token: JF_ADMIN }] });
  assert.equal(auth.ok, true);
  assert.deepEqual(new Set(auth.servers.map((s) => s.serverId)), new Set([SERVER_X, JF_A, EMBY_E]));
  assert.equal(auth.failed, undefined);
  // Rooms on each: the peer hosts on any of them and sees them all.
  const k1 = await hostOn(c, EMBY_E, "On Emby");
  const other = (await authWith({ creds: [{ kind: "plex", token: ALICE }, { kind: "jellyfin", url: jf.url, token: JF_ADMIN }] })).c;
  const k2 = await hostOn(other, JF_A, "On Jellyfin");
  const watcher = (await authWith({ creds: [{ kind: "plex", token: ALICE }, { kind: "jellyfin", url: jf.url, token: JF_ADMIN }, embyCred(FINN, "dev-finn")] })).c;
  const keys = (await listOf(watcher)).hosts.map((h) => h.key);
  assert.ok(keys.includes(k1) && keys.includes(k2));
  // A Plex-only peer sees neither.
  const plexOnly = await connectAuthed(url, ALICE);
  const plexKeys = (await listOf(plexOnly)).hosts.map((h) => h.key);
  assert.ok(!plexKeys.includes(k1) && !plexKeys.includes(k2));
  for (const x of [c, other, watcher, plexOnly]) x.close();
});

test("one source refused: the others still sign in, and the reply names the one that failed", async () => {
  const { c, auth } = await authWith({ creds: [{ kind: "plex", token: ALICE }, embyCred("nope-nope-nope"), { kind: "jellyfin", url: "http://127.0.0.1:1", token: JF_ADMIN }] });
  assert.equal(auth.ok, true);
  assert.deepEqual(auth.servers.map((s) => s.serverId), [SERVER_X]);
  assert.deepEqual(auth.failed.map((f) => [f.i, f.code]), [[1, "AUTH_FAILED"], [2, "AUTH_UNAVAILABLE"]]);
  assert.equal(auth.failed[0].message, "Emby did not accept this sign-in.");
  assert.ok(!JSON.stringify(auth).includes("nope-nope-nope"));
  c.close();
});

test("nothing accepted: AUTH_FAILED; malformed frames are refused without a fetch", async () => {
  const none = await authWith({ creds: [{ kind: "plex", token: "nobody-token-xx" }, embyCred("nope-nope-nope")] });
  assert.equal(none.auth.ok, false);
  assert.equal(none.error.code, "AUTH_FAILED");
  assert.equal(none.auth.failed.length, 2);
  const before = emby.seen.length;
  for (const frame of [
    { creds: [] },
    { creds: Array.from({ length: 7 }, () => embyCred()) },
    { creds: [{ kind: "martian", token: "x" }] },
    { creds: [{ kind: "plex", token: ALICE }, { kind: "plex", token: ALICE }] },
  ]) {
    const r = await authWith(frame);
    assert.equal(r.auth.ok, false, JSON.stringify(frame).slice(0, 60));
    assert.equal(r.error.code, "AUTH_FAILED");
    r.c.close();
  }
  assert.equal(emby.seen.length, before);
  none.c.close();
});

test("on re-check, a revoked source loses only its own servers", { timeout: 30000 }, async () => {
  const { c, auth } = await authWith({ creds: [{ kind: "plex", token: ALICE }, embyCred(FINN, "dev-finn")] });
  assert.equal(auth.servers.length, 2);
  const host = (await authWith(embyCred())).c;
  const key = await hostOn(host, EMBY_E, "Eve's room");
  assert.ok((await listOf(c)).hosts.some((h) => h.key === key));
  emby.revoke(FINN);
  await new Promise((r) => setTimeout(r, 10500)); // past AUTH_TTL_MS
  const after = await listOf(c);
  assert.ok(!after.hosts.some((h) => h.key === key), "the Emby room is gone with the Emby sign-in");
  c.send({ t: "hello", role: "host", name: "Still Plex", serverId: SERVER_X });
  const w = await c.waitFor((m) => (m.t === "welcome" && m.role === "host") || m.t === "error");
  assert.equal(w.t, "welcome", "the Plex part still works");
  c.close();
  host.close();
});

test("Emby checks are rate limited per address", async () => {
  let limited = false;
  for (let i = 0; i < 45 && !limited; i++) {
    const r = await authWith(embyCred());
    if (!r.auth.ok && r.error.code === "RATE_LIMITED") limited = true;
    r.c.close();
  }
  assert.ok(limited);
});

"use strict";

/**
 * Rooms are for Plex servers only. Checking a Jellyfin or Emby sign-in meant connecting to an address the
 * client named, which showed this server's own address; that is gone. Installed apps still send such
 * sign-ins: they get an answer they can show, their Plex sign-in still counts, and nothing is connected to.
 */

const test = require("node:test");
const assert = require("node:assert");
const fs = require("node:fs");
const http = require("node:http");
const net = require("node:net");
const os = require("node:os");
const path = require("node:path");
const { startPlexMock, SERVER_X } = require("./helpers/plexmock");
const { connect } = require("./helpers/client");

const ALICE = "alice-token-0001"; // owns X
const SECRET = "someones-access-token";

let plex;
let app;
let url;
/** Stands in for the server of whoever wants our address: nothing may ever connect to it. */
let trap;
let trapped = 0;
let logged = "";

test.before(async () => {
  plex = await startPlexMock();
  trap = net.createServer((s) => (trapped++, s.destroy()));
  await new Promise((r) => trap.listen(0, "127.0.0.1", r));
  Object.assign(process.env, {
    KLEX_TEST_MODE: "1",
    PLEX_TV_BASE_URL: plex.url,
    LOG_LEVEL: "debug",
    DATA_DIR: fs.mkdtempSync(path.join(os.tmpdir(), "klex-plexonly-")),
    TRUST_PROXY: "1",
    // A leftover setting from before must not bring the checks back.
    JELLYFIN_AUTH: "on",
    EMBY_AUTH: "on",
    JELLYFIN_PRIVATE_HOSTS: "on",
  });
  for (const k of ["log", "warn", "error"]) console[k] = (...a) => (logged += a.join(" ") + "\n");
  app = await require("../src/index").start({ port: 0 });
  url = `ws://127.0.0.1:${app.port}`;
});

test.after(async () => {
  await app?.close();
  await plex?.close();
  trap?.close();
});

let n = 1;
const trapUrl = () => `http://127.0.0.1:${trap.address().port}`;
const jellyfin = () => ({ kind: "jellyfin", url: trapUrl(), token: SECRET });
const emby = () => ({ kind: "emby", url: trapUrl(), token: SECRET, userId: "1", deviceId: "d1" });

async function authWith(frame) {
  const c = await connect(url, { ip: `198.51.100.${n++}` });
  c.send({ t: "auth", ...frame });
  const auth = await c.waitFor((m) => m.t === "auth");
  return { c, auth, error: auth.ok ? null : await c.waitFor((m) => m.t === "error") };
}

test("a Jellyfin or Emby sign-in is refused in words installed apps show, and its server is never contacted", async () => {
  for (const frame of [jellyfin(), emby(), { creds: [jellyfin()] }, { creds: [jellyfin(), emby()] }]) {
    const { c, auth, error } = await authWith(frame);
    assert.equal(auth.ok, false);
    assert.deepEqual(auth.servers, []);
    assert.equal(error.code, "AUTH_FAILED");
    // Klex 2.5.0 to 2.8.1 and Klex for Windows show the server's words only when these two are in them.
    assert.match(error.message, /turned off/);
    assert.match(error.message, /Plex/);
    // Then the room list, as the apps ask for it.
    c.send({ t: "listHosts" });
    assert.deepEqual((await c.waitFor((m) => m.t === "hosts")).hosts, []);
    assert.ok(await c.waitFor((m) => m.t === "error" && m.code === "AUTH_REQUIRED"));
    c.close();
  }
  assert.equal(trapped, 0);
});

test("Plex next to Jellyfin and Emby: Plex works as ever, the others are named as refused", async () => {
  const { c, auth } = await authWith({ creds: [jellyfin(), { kind: "plex", token: ALICE }, emby()] });
  assert.equal(auth.ok, true);
  assert.deepEqual(auth.servers.map((s) => s.serverId), [SERVER_X]);
  assert.deepEqual(auth.failed.map((f) => [f.i, f.code]), [[0, "AUTH_FAILED"], [2, "AUTH_FAILED"]]);

  // An app that still offers to host on the Jellyfin server.
  for (const serverId of ["jf:" + "0".repeat(32), "emby:" + "0".repeat(32)]) {
    c.send({ t: "hello", role: "host", name: "Alice", serverId });
    const e = await c.next((m) => m.t === "error");
    assert.equal(e.code, "AUTH_FAILED");
    assert.match(e.message, /turned off/);
  }
  c.send({ t: "channelList", serverId: "jf:" + "0".repeat(32) });
  assert.equal((await c.next((m) => m.t === "error")).code, "NOT_MANAGER");

  c.send({ t: "hello", role: "host", name: "Alice", serverId: SERVER_X });
  const key = (await c.waitFor((m) => m.t === "welcome" && m.role === "host")).key;
  const web = await authWith({ token: ALICE });
  assert.equal(web.auth.failed, undefined, "one sign-in: the reply is as it always was");
  web.c.send({ t: "listHosts" });
  assert.ok((await web.c.waitFor((m) => m.t === "hosts")).hosts.some((h) => h.key === key));
  c.close();
  web.c.close();
  assert.equal(trapped, 0);
});

test("Plex refused next to Jellyfin: Plex's own reason", async () => {
  const { c, auth, error } = await authWith({ creds: [{ kind: "plex", token: "nobody-token-xx" }, jellyfin()] });
  assert.equal(auth.ok, false);
  assert.equal(error.code, "AUTH_FAILED");
  assert.match(error.message, /Plex did not accept/);
  assert.deepEqual(auth.failed.map((f) => f.i).sort(), [0, 1]);
  c.close();
});

test("malformed sign-ins are refused", async () => {
  const p = { kind: "plex", token: ALICE };
  for (const frame of [{ creds: [] }, { creds: [p, ...Array.from({ length: 6 }, jellyfin)] }, { creds: [{ kind: "martian", token: "x" }, p] }, { creds: [p, p] }, { creds: [null, 5, "x"] }, { kind: "martian" }, {}]) {
    const { c, auth, error } = await authWith(frame);
    assert.equal(auth.ok, false, JSON.stringify(frame).slice(0, 60));
    assert.equal(error.code, "AUTH_FAILED");
    c.close();
  }
  assert.equal(trapped, 0);
});

test("neither the address nor the token of a refused sign-in is logged", () => {
  assert.ok(logged.includes("AUTH refused"));
  assert.ok(!logged.includes(SECRET));
  assert.ok(!logged.includes(String(trap.address().port)));
});

test("the server's code connects to plex.tv only, and follows no redirect away from it", async () => {
  const src = path.join(__dirname, "..", "src");
  const opensConnections = /\bfetch(?:Impl)?\b|https?\.(?:get|request)\(|\bnet\.(?:connect|createConnection)|\bSocket\(|node:(?:dns|https|tls|dgram|http2|child_process)/;
  const users = fs.readdirSync(src, { recursive: true }).filter((f) => f.endsWith(".js") && opensConnections.test(fs.readFileSync(path.join(src, f), "utf8")));
  assert.deepEqual(users, [path.join("plex", "verify.js")]);

  const away = http.createServer((_req, res) => res.writeHead(302, { Location: trapUrl() }).end());
  await new Promise((r) => away.listen(0, "127.0.0.1", r));
  const v = require("../src/plex/verify").createVerifier({ baseUrl: `http://127.0.0.1:${away.address().port}`, clientId: "c", ttlMs: 60000, max: 10, timeoutMs: 2000 });
  await assert.rejects(v.verify(ALICE), { code: "AUTH_UNAVAILABLE" });
  away.close();
  assert.equal(trapped, 0);
});

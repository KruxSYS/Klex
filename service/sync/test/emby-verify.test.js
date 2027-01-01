"use strict";

/** The Emby check (mediabrowser/verify.js, dialect "emby"): identity, address rules and limits. */

const test = require("node:test");
const assert = require("node:assert");
const { startEmbyMock, EMBY_ID, USERS } = require("./helpers/embymock");
const { createEmbyVerifier, createJellyfinVerifier, messagesFor } = require("../src/mediabrowser/verify");

const EVE = "emby-admin-token-01";
const FINN = "emby-user-token-002";
const MSG = messagesFor("Emby");

const fakeDns = (table) => (host, opts, cb) => {
  const list = table[host];
  if (!list) return cb(Object.assign(new Error("ENOTFOUND"), { code: "ENOTFOUND" }));
  cb(null, list.map((address) => ({ address, family: address.includes(":") ? 6 : 4 })));
};

let emby;
test.before(async () => {
  emby = await startEmbyMock();
});
test.after(async () => {
  await emby?.close();
});

const make = (o = {}) => createEmbyVerifier({ testMode: true, ttlMs: 60000, max: 100, timeoutMs: 800, ...o });

async function rejects(p, code, detailRe) {
  const e = await p.then(() => null, (x) => x);
  assert.ok(e, "should fail");
  assert.equal(e.code, code);
  if (detailRe) assert.match(String(e.detail), detailRe);
  return e;
}

test("an Emby administrator: one emby: server they own, the user from their device's session", async () => {
  const v = make();
  const a = await v.verify(emby.url, EVE, { deviceId: "dev-eve", userId: USERS[EVE].Id });
  assert.equal(a.kind, "emby");
  assert.equal(a.accountId, `emby:${EMBY_ID}:${USERS[EVE].Id}`);
  assert.equal(a.name, "Eve");
  assert.deepEqual([...a.servers], [[`emby:${EMBY_ID}`, { name: "Eve's Emby", owned: true, scopes: [new URL(emby.url).host] }]]);
  // Only /emby routes, the token only in X-Emby-Token, never in a URL.
  const calls = emby.seen.filter((s) => s.token === EVE);
  assert.ok(calls.some((s) => s.path === "/emby/System/Info"));
  assert.ok(calls.some((s) => s.path === "/emby/Sessions?DeviceId=dev-eve"));
  assert.ok(calls.some((s) => s.path === `/emby/Users/${USERS[EVE].Id}`));
  assert.ok(emby.seen.every((s) => !/token|api_?key/i.test(s.path) && !s.authorization));
});

test("a user is not the owner; an address entered with /emby works the same", async () => {
  const a = await make().verify(`${emby.url}/emby`, FINN, { deviceId: "dev-finn" });
  assert.deepEqual([...a.servers.values()], [{ name: "Eve's Emby", owned: false, scopes: [new URL(emby.url).host] }]);
});

test("the claimed user must be the device session's", async () => {
  const v = make();
  await rejects(v.verify(emby.url, FINN, { deviceId: "dev-finn", userId: USERS[EVE].Id }), "AUTH_FAILED", /does not match/);
  // A user can't borrow another device's session: non-admins only see their own.
  await rejects(v.verify(emby.url, FINN, { deviceId: "dev-eve" }), "AUTH_FAILED", /no session/);
  await rejects(v.verify(emby.url, FINN, {}), "AUTH_FAILED", /deviceId/);
  await rejects(v.verify(emby.url, FINN, { deviceId: "bad device id\n" }), "AUTH_FAILED", /deviceId/);
});

test("a refused or revoked token is AUTH_FAILED with Emby's words", async () => {
  const e = await rejects(make().verify(emby.url, "not-a-valid-token", { deviceId: "dev-eve" }), "AUTH_FAILED");
  assert.equal(e.message, MSG.rejected);
});

test("unreachable, redirects, oversized replies and silence are AUTH_UNAVAILABLE", async () => {
  const v = make();
  const e = await rejects(v.verify("http://127.0.0.1:1", EVE, { deviceId: "dev-eve" }), "AUTH_UNAVAILABLE");
  assert.equal(e.message, MSG.unreachable);
  await rejects(v.verify(`${emby.url}/redirect`, EVE, { deviceId: "dev-eve" }), "AUTH_UNAVAILABLE", /redirect/);
  await rejects(v.verify(`${emby.url}/huge`, EVE, { deviceId: "dev-eve" }), "AUTH_UNAVAILABLE", /too large/);
  await rejects(v.verify(`${emby.url}/slow`, EVE, { deviceId: "dev-eve" }), "AUTH_UNAVAILABLE", /timed out/);
  await rejects(v.verify("ftp://emby.example.com", EVE, { deviceId: "dev-eve" }), "AUTH_UNAVAILABLE", /bad url/);
});

test("private addresses: refused by default, allowed with EMBY_PRIVATE_HOSTS; loopback and link-local never", async () => {
  const dns = fakeDns({ "emby.lan": ["192.168.1.20"], "meta.example": ["169.254.169.254"], "sneaky.example": ["8.8.8.8", "10.0.0.9"] });
  const off = make({ testMode: false, dnsLookup: dns });
  await rejects(off.verify("http://emby.lan:8096", EVE, { deviceId: "dev-eve" }), "AUTH_UNAVAILABLE", /private address refused/);
  await rejects(off.verify("http://10.1.2.3:8096", EVE, { deviceId: "dev-eve" }), "AUTH_UNAVAILABLE", /private address refused/);
  await rejects(off.verify("http://sneaky.example", EVE, { deviceId: "dev-eve" }), "AUTH_UNAVAILABLE", /private address refused/);
  await rejects(off.verify(emby.url, EVE, { deviceId: "dev-eve" }), "AUTH_UNAVAILABLE", /private address refused/); // loopback outside test mode
  const on = make({ testMode: false, privateHosts: true, dnsLookup: dns });
  await rejects(on.verify("http://meta.example", EVE, { deviceId: "dev-eve" }), "AUTH_UNAVAILABLE", /private address refused/);
  await rejects(on.verify("http://169.254.169.254", EVE, { deviceId: "dev-eve" }), "AUTH_UNAVAILABLE", /private address refused/);
  await rejects(on.verify(emby.url, EVE, { deviceId: "dev-eve" }), "AUTH_UNAVAILABLE", /private address refused/);
  // With the flag on, a private host is fetched (nothing listens there: unreachable, not refused).
  const e = await rejects(on.verify("http://10.255.255.1:9", EVE, { deviceId: "dev-eve" }), "AUTH_UNAVAILABLE");
  assert.doesNotMatch(String(e.detail), /private address refused/);
});

test("EMBY_AUTH=off refuses with a clear message and no fetch", async () => {
  const before = emby.seen.length;
  const e = await rejects(make({ enabled: false }).verify(emby.url, EVE, { deviceId: "dev-eve" }), "AUTH_FAILED", /EMBY_AUTH=off/);
  assert.equal(e.message, MSG.disabled);
  assert.equal(emby.seen.length, before);
});

test("answers are cached per address, token and device", async () => {
  const v = make();
  await v.verify(emby.url, EVE, { deviceId: "dev-eve" });
  const n = emby.seen.length;
  await v.verify(emby.url, EVE, { deviceId: "dev-eve" });
  assert.equal(emby.seen.length, n);
  assert.equal(v.cacheSize(), 1);
});

test("Jellyfin's check is unchanged by the shared code (MediaBrowser header, no /emby)", async () => {
  // The Emby mock answers nothing outside /emby and only to X-Emby-Token: Jellyfin's verifier gets 404/401 here.
  const e = await createJellyfinVerifier({ testMode: true, ttlMs: 1, max: 1, timeoutMs: 800 }).verify(emby.url, EVE).then(() => null, (x) => x);
  assert.ok(e);
  const last = emby.seen[emby.seen.length - 1];
  assert.equal(last.path, "/System/Info");
  assert.match(last.authorization, /^MediaBrowser Token="/);
});

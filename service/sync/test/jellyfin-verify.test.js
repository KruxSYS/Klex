"use strict";

/** The Jellyfin check's address rules and limits, without a WebSocket. */

const test = require("node:test");
const assert = require("node:assert");
const { startJellyfinMock, ID_A } = require("./helpers/jellyfinmock");
const {
  classify,
  addressAllowed,
  makeLookup,
  createJellyfinVerifier,
  parseBaseUrl,
  hostOf,
  UNREACHABLE_MESSAGE,
  DISABLED_MESSAGE,
} = require("../src/jellyfin/verify");

const ADMIN = "jf-admin-token-0001";

/** A fake dns.lookup answering from a table. */
const fakeDns = (table) => (host, opts, cb) => {
  const list = table[host];
  if (!list) return cb(Object.assign(new Error("ENOTFOUND"), { code: "ENOTFOUND" }));
  cb(null, list.map((address) => ({ address, family: address.includes(":") ? 6 : 4 })));
};

const lookupOnce = (lookup, host, all = false) =>
  new Promise((resolve) => lookup(host, { all }, (err, address, family) => resolve({ err, address, family })));

test("address classes", () => {
  const table = {
    "203.0.114.9": "public",
    "8.8.8.8": "public",
    "10.0.0.5": "private",
    "172.31.255.1": "private",
    "192.168.0.10": "private",
    "100.100.1.1": "cgnat",
    "127.0.0.1": "loopback",
    "127.8.8.8": "loopback",
    "169.254.169.254": "linklocal",
    "0.0.0.0": "unspecified",
    "224.0.0.251": "multicast",
    "255.255.255.255": "reserved",
    "192.0.2.10": "reserved",
    "::1": "loopback",
    "::": "unspecified",
    "fd12:3456::1": "ula",
    "fe80::abcd": "linklocal",
    "ff02::fb": "multicast",
    "::ffff:10.0.0.5": "private",
    "::ffff:127.0.0.1": "loopback",
    "::ffff:169.254.169.254": "linklocal",
    "::ffff:8.8.8.8": "public",
    "2a00:1450:4001::200e": "public",
    "64:ff9b::a00:5": "reserved",
    "64:ff9b:1::a00:5": "reserved",
    "2002:a00:5::1": "reserved", // 6to4 around 10.0.0.5
    "2001:0:a00:5::1": "reserved", // Teredo
    "fec0::1": "reserved",
    "::a00:5": "reserved",
    "2001:db8::1": "reserved",
  };
  for (const [ip, kind] of Object.entries(table)) assert.equal(classify(ip), kind, ip);
});

test("private, CGNAT and ULA only with JELLYFIN_PRIVATE_HOSTS; loopback only in test mode; link-local never", () => {
  for (const ip of ["10.0.0.5", "100.64.0.1", "fd00::1", "::ffff:192.168.1.2"]) {
    assert.equal(addressAllowed(ip, { privateHosts: false }), false, ip);
    assert.equal(addressAllowed(ip, { privateHosts: true }), true, ip);
  }
  assert.equal(addressAllowed("8.8.8.8", {}), true);
  assert.equal(addressAllowed("127.0.0.1", { privateHosts: true }), false, "loopback stays refused with the flag on");
  assert.equal(addressAllowed("::1", { privateHosts: true }), false);
  assert.equal(addressAllowed("127.0.0.1", { testMode: true }), true);
  for (const ip of ["169.254.169.254", "fe80::1", "0.0.0.0", "224.0.0.1", "::"]) {
    assert.equal(addressAllowed(ip, { privateHosts: true, testMode: true }), false, ip);
  }
});

test("a host name resolving to a private address is refused unless private hosts are on", async () => {
  const dns = fakeDns({ "jf.example.test": ["10.0.0.5"], "mixed.example.test": ["8.8.8.8", "192.168.1.9"], "pub.example.test": ["8.8.4.4"] });
  const off = makeLookup({ privateHosts: false }, dns);
  const on = makeLookup({ privateHosts: true }, dns);
  assert.equal((await lookupOnce(off, "jf.example.test")).err?.code, "EADDRREFUSED_KLEX");
  const ok = await lookupOnce(on, "jf.example.test");
  assert.equal(ok.err, null);
  assert.equal(ok.address, "10.0.0.5");
  // Any private answer refuses the host (a resolver mixing addresses can't sneak one through).
  assert.equal((await lookupOnce(off, "mixed.example.test")).err?.code, "EADDRREFUSED_KLEX");
  assert.equal((await lookupOnce(off, "pub.example.test")).address, "8.8.4.4");
  const all = await lookupOnce(off, "pub.example.test", true);
  assert.deepEqual(all.address, [{ address: "8.8.4.4", family: 4 }]);
});

test("the check refuses loopback outside test mode and private IP literals without the flag", async () => {
  const jf = await startJellyfinMock();
  try {
    const strict = createJellyfinVerifier({ testMode: false, ttlMs: 1000, max: 10 });
    await assert.rejects(strict.verify(jf.url, ADMIN), (e) => e.code === "AUTH_UNAVAILABLE" && e.message === UNREACHABLE_MESSAGE && e.detail === "private address refused");
    await assert.rejects(strict.verify("http://10.0.0.5:8096", ADMIN), (e) => e.detail === "private address refused");
    await assert.rejects(strict.verify("http://[::ffff:127.0.0.1]:8096", ADMIN), (e) => e.detail === "private address refused");
    assert.equal(jf.seen.length, 0, "nothing reached the mock");

    const testing = createJellyfinVerifier({ testMode: true, ttlMs: 60000, max: 10 });
    const auth = await testing.verify(jf.url, ADMIN);
    assert.equal(auth.kind, "jellyfin");
    assert.equal(auth.accountId, `jf:${ID_A}:000000000000000000000000000000a1`);
    assert.deepEqual([...auth.servers.entries()], [[`jf:${ID_A}`, { name: "Ada's Jellyfin", owned: true, scopes: [`127.0.0.1:${jf.port}`] }]]);
    // Cached: a second check makes no request.
    const n = jf.seen.length;
    await testing.verify(jf.url + "/", ADMIN);
    assert.equal(jf.seen.length, n);
  } finally {
    await jf.close();
  }
});

test("JELLYFIN_AUTH=off refuses every Jellyfin sign-in with a clear message", async () => {
  const off = createJellyfinVerifier({ enabled: false, testMode: true, ttlMs: 1000, max: 10 });
  await assert.rejects(off.verify("http://127.0.0.1:1", ADMIN), (e) => e.code === "AUTH_FAILED" && e.message === DISABLED_MESSAGE);
});

test("URLs are normalised and logged by host only", () => {
  assert.equal(parseBaseUrl("https://media.example.com/jellyfin/?x=1"), "https://media.example.com/jellyfin");
  assert.equal(parseBaseUrl("http://media.example.com#frag"), null);
  assert.equal(parseBaseUrl("javascript:alert(1)"), null);
  assert.equal(hostOf("https://media.example.com:8920/path?ApiKey=secret"), "media.example.com:8920");
});

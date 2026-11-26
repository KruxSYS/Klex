"use strict";

const test = require("node:test");
const assert = require("node:assert");

const { makeRoomKey, makePeerId, makeNotifyId, normalizeRoomKey, randomString, KEY_ALPHABET } = require("../src/lib/ids");

test("room keys have the documented XXXX-XXXX shape", () => {
  for (let i = 0; i < 500; i++) {
    const k = makeRoomKey();
    assert.match(k, /^[2-9A-HJKMNP-Z]{4}-[2-9A-HJKMNP-Z]{4}$/, `unexpected key: ${k}`);
  }
});

test("room keys contain exactly one hyphen, so the halves are unambiguous", () => {
  // The old implementation uppercased a nanoid alphabet containing "-" and "_",
  // which could put extra separators inside each half.
  for (let i = 0; i < 500; i++) {
    const k = makeRoomKey();
    assert.equal(k.split("-").length - 1, 1, `key has the wrong number of hyphens: ${k}`);
    assert.ok(!k.includes("_"), `key contains an underscore: ${k}`);
  }
});

test("room key alphabet excludes confusable characters", () => {
  for (const ch of "01OIL") {
    assert.ok(!KEY_ALPHABET.includes(ch), `alphabet should not contain ${ch}`);
  }
  assert.equal(KEY_ALPHABET.length, 31);
});

test("makeRoomKey retries past collisions", () => {
  const taken = new Set();
  let calls = 0;
  // Reject the first three candidates, then accept.
  const isTaken = (k) => {
    calls += 1;
    if (calls <= 3) {
      taken.add(k);
      return true;
    }
    return false;
  };
  const key = makeRoomKey(isTaken);
  assert.equal(calls, 4);
  assert.ok(!taken.has(key));
});

test("makeRoomKey gives up rather than looping forever", () => {
  assert.throws(() => makeRoomKey(() => true), /could not find a free room key/);
});

test("room keys do not repeat in a large sample", () => {
  const seen = new Set();
  for (let i = 0; i < 20000; i++) seen.add(makeRoomKey());
  assert.equal(seen.size, 20000, "generated a duplicate room key");
});

test("peer and notify ids are distinct and well formed", () => {
  const ids = new Set();
  for (let i = 0; i < 5000; i++) {
    const id = makePeerId();
    assert.equal(id.length, 10);
    assert.match(id, /^[A-Za-z0-9]{10}$/);
    ids.add(id);
  }
  assert.equal(ids.size, 5000);
  assert.match(makeNotifyId(), /^n_[A-Za-z0-9]{12}$/);
});

test("normalizeRoomKey upper-cases and trims", () => {
  assert.equal(normalizeRoomKey("  ab2c-de3f  "), "AB2C-DE3F");
  assert.equal(normalizeRoomKey(null), "");
  assert.equal(normalizeRoomKey(undefined), "");
});

test("randomString covers its alphabet roughly evenly", () => {
  // Guards against a modulo-bias regression in the rejection sampling.
  const counts = new Map();
  const n = 64000;
  const s = randomString(n, KEY_ALPHABET);
  assert.equal(s.length, n);
  for (const ch of s) counts.set(ch, (counts.get(ch) || 0) + 1);
  assert.equal(counts.size, KEY_ALPHABET.length, "some symbols never appeared");
  const expected = n / KEY_ALPHABET.length;
  for (const [ch, c] of counts) {
    assert.ok(c > expected * 0.7 && c < expected * 1.3, `symbol ${ch} appeared ${c} times, expected ~${expected}`);
  }
});

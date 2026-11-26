"use strict";

const test = require("node:test");
const assert = require("node:assert");

process.env.LOG_LEVEL = "quiet";
const { nowPlaying, passOrder } = require("../src/channels/schedule");

const MIN = 60000;
const items = [
  { ratingKey: "1", durationMs: 10 * MIN },
  { ratingKey: "2", durationMs: 20 * MIN },
  { ratingKey: "3", durationMs: 30 * MIN },
];
const ch = (mode = "inOrder", seed = 42) => ({ items, epochMs: 1_000_000, mode, seed });

test("in order: the item and offset follow from the epoch and the running times", () => {
  assert.deepEqual(pick(nowPlaying(ch(), 1_000_000)), ["1", 0]);
  assert.deepEqual(pick(nowPlaying(ch(), 1_000_000 + 5 * MIN)), ["1", 5 * MIN]);
  assert.deepEqual(pick(nowPlaying(ch(), 1_000_000 + 10 * MIN)), ["2", 0]);
  assert.deepEqual(pick(nowPlaying(ch(), 1_000_000 + 35 * MIN)), ["3", 5 * MIN]);
  // It loops after the 60-minute cycle.
  const np = nowPlaying(ch(), 1_000_000 + 61 * MIN);
  assert.deepEqual(pick(np), ["1", 1 * MIN]);
  assert.equal(np.loop, 1);
  assert.equal(np.remainingMs, 9 * MIN);
});

test("before the epoch it starts at the first item", () => {
  assert.deepEqual(pick(nowPlaying(ch(), 0)), ["1", 0]);
});

test("two viewers asking at the same instant get the same item and offset", () => {
  for (const mode of ["inOrder", "shuffle"]) {
    for (const t of [1_000_000, 1_000_000 + 7 * MIN + 123, 1_000_000 + 1234 * MIN + 999]) {
      assert.deepEqual(nowPlaying(ch(mode), t), nowPlaying(ch(mode), t));
    }
  }
});

test("shuffle: each pass is a permutation, stable for a pass, different across passes and seeds", () => {
  const n = 12;
  const p0 = passOrder(n, "shuffle", 7, 0);
  assert.deepEqual([...p0].sort((a, b) => a - b), Array.from({ length: n }, (_, i) => i));
  assert.deepEqual(passOrder(n, "shuffle", 7, 0), p0);
  const p1 = passOrder(n, "shuffle", 7, 1);
  const p2 = passOrder(n, "shuffle", 8, 0);
  assert.notDeepEqual(p1, p0);
  assert.notDeepEqual(p2, p0);
  assert.deepEqual(passOrder(n, "inOrder", 7, 3), Array.from({ length: n }, (_, i) => i));
});

test("shuffle: a whole pass plays every item once, back to back", () => {
  const c = ch("shuffle", 99);
  const seen = [];
  let t = c.epochMs;
  for (let k = 0; k < items.length; k++) {
    const np = nowPlaying(c, t);
    assert.equal(np.offsetMs, 0);
    seen.push(np.item.ratingKey);
    t += np.remainingMs;
  }
  assert.deepEqual([...seen].sort(), ["1", "2", "3"]);
});

test("an empty channel has nothing on", () => {
  assert.equal(nowPlaying({ items: [], epochMs: 0 }, 5), null);
});

function pick(np) {
  return [np.item.ratingKey, np.offsetMs];
}

"use strict";

const test = require("node:test");
const assert = require("node:assert");

process.env.LOG_LEVEL = "quiet";
const { nowPlaying, passOrder, upcoming } = require("../src/channels/schedule");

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

// --- upcoming() ---------------------------------------------------------------------------------

test("upcoming: each item's startMs is where nowPlaying puts it at offset 0, across loops (both modes)", () => {
  for (const mode of ["inOrder", "shuffle"]) {
    for (const seed of [1, 42, 99999]) {
      const c = ch(mode, seed);
      const now = c.epochMs + 2 * 60 * MIN + 7 * MIN + 123; // two full passes and a bit in
      const { paused, items: list } = upcoming(c, now, { count: 12 });
      assert.equal(paused, false);
      assert.equal(list.length, 12, "spans four passes of three items");
      const np = nowPlaying(c, now);
      assert.equal(list[0].ratingKey, np.item.ratingKey);
      assert.equal(list[0].startMs, now - np.offsetMs);
      for (let i = 0; i < list.length; i++) {
        const at = nowPlaying(c, list[i].startMs);
        assert.equal(at.item.ratingKey, list[i].ratingKey, `${mode}/${seed} #${i}`);
        assert.equal(at.offsetMs, 0, `${mode}/${seed} #${i} starts at 0`);
        assert.equal(list[i].endMs, list[i].startMs + list[i].durationMs);
        if (i) assert.equal(list[i].startMs, list[i - 1].endMs, "back to back");
        // Just before the end it is still the same item.
        assert.equal(nowPlaying(c, list[i].endMs - 1).item.ratingKey, list[i].ratingKey);
      }
    }
  }
});

test("upcoming: capped at 50 items or 24 hours, whichever comes first", () => {
  const many = Array.from({ length: 80 }, (_, i) => ({ ratingKey: String(i + 1), durationMs: 5 * MIN, title: `T${i}` }));
  const short = { items: many, epochMs: 0, mode: "inOrder", seed: 1 };
  assert.equal(upcoming(short, 1000).items.length, 50, "count cap");
  const long = { items: [{ ratingKey: "1", durationMs: 3 * 60 * MIN }, { ratingKey: "2", durationMs: 2 * 60 * MIN }], epochMs: 0, mode: "shuffle", seed: 3 };
  const list = upcoming(long, 1000).items;
  assert.ok(list.every((r) => r.startMs < 1000 + 24 * 60 * MIN), "nothing starts beyond 24 h");
  assert.ok(list[list.length - 1].endMs >= 1000 + 24 * 60 * MIN, "the list reaches the horizon");
  assert.equal(upcoming(long, 1000, { count: 3 }).items.length, 3);
  assert.deepEqual(upcoming({ items: [], epochMs: 0 }, 5), { paused: false, items: [] });
});

test("upcoming: a paused channel lists from where it stopped, timed as if it resumed now", () => {
  const c = { ...ch(), pausedAt: 1_000_000 + 15 * MIN }; // 5 min into item 2
  const now = c.pausedAt + 3 * 60 * MIN;
  const { paused, items: list } = upcoming(c, now, { count: 4 });
  assert.equal(paused, true);
  assert.deepEqual(list.map((r) => r.ratingKey), ["2", "3", "1", "2"]);
  assert.equal(list[0].startMs, now - 5 * MIN);
  assert.equal(list[1].startMs, now + 15 * MIN);
});

test("upcoming rows carry the display fields", () => {
  const ep = { ratingKey: "9", type: "episode", title: "Pilot", grandparentTitle: "Show", parentIndex: 1, index: 2, durationMs: MIN, year: 2020, guid: "x" };
  const [row] = upcoming({ items: [ep], epochMs: 0 }, 0).items;
  assert.deepEqual(row, { ratingKey: "9", type: "episode", title: "Pilot", grandparentTitle: "Show", parentIndex: 1, index: 2, year: 2020, durationMs: MIN, startMs: 0, endMs: MIN });
});

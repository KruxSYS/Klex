"use strict";

/**
 * The live-channel schedule: pure functions, no clock or I/O of their own.
 *
 * A channel is a list of items with running times and a start epoch. Its schedule loops forever:
 *
 *   cycle  = sum of durations
 *   t      = now - epochMs          (before the epoch, t = 0)
 *   loop   = floor(t / cycle)       which pass through the list
 *   offset = t mod cycle            position within that pass
 *
 * In "inOrder" mode every pass plays the list as given. In "shuffle" mode each pass is a
 * Fisher-Yates shuffle seeded by (seed, loop), so it is random-looking but the same for every
 * caller at the same instant. The item at `offset` is found by binary search over prefix sums.
 * Everyone who asks at the same `now` gets the same item and position: that is what keeps all
 * viewers of a channel together, across restarts too (only epochMs, seed and the items are stored).
 */

/** mulberry32: a small, well-mixed 32-bit PRNG. */
function mulberry32(a) {
  return function next() {
    a |= 0;
    a = (a + 0x6d2b79f5) | 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

/** Combine the channel seed and the pass number into one 32-bit seed. */
function passSeed(seed, loop) {
  let h = (seed ^ 0x9e3779b9) >>> 0;
  h = Math.imul(h ^ (loop >>> 0), 0x85ebca6b) >>> 0;
  h = Math.imul(h ^ (h >>> 13), 0xc2b2ae35) >>> 0;
  return (h ^ (h >>> 16)) >>> 0;
}

/** The order of item indexes for one pass. */
function passOrder(n, mode, seed, loop) {
  const order = Array.from({ length: n }, (_, i) => i);
  if (mode !== "shuffle" || n < 2) return order;
  const rand = mulberry32(passSeed(seed, loop));
  for (let i = n - 1; i > 0; i--) {
    const j = Math.floor(rand() * (i + 1));
    const tmp = order[i];
    order[i] = order[j];
    order[j] = tmp;
  }
  return order;
}

/** Prefix sums of durations in pass order: starts[k] is where the k-th item of the pass begins. */
function prefixStarts(items, order) {
  const starts = new Array(order.length);
  let acc = 0;
  for (let k = 0; k < order.length; k++) {
    starts[k] = acc;
    acc += items[order[k]].durationMs;
  }
  return { starts, cycle: acc };
}

/** Largest k with starts[k] <= offset. */
function findSlot(starts, offset) {
  let lo = 0;
  let hi = starts.length - 1;
  while (lo < hi) {
    const mid = (lo + hi + 1) >> 1;
    if (starts[mid] <= offset) lo = mid;
    else hi = mid - 1;
  }
  return lo;
}

/**
 * What is on a channel at `nowMs`.
 *
 * @param {{items: Array<{durationMs: number}>, epochMs: number, mode?: string, seed?: number}} channel
 * @param {number} nowMs
 * @returns {null | {index: number, item: object, offsetMs: number, remainingMs: number, loop: number,
 *                   slot: number, endsAtMs: number}}
 */
function nowPlaying(channel, nowMs) {
  const items = channel.items || [];
  if (!items.length) return null;
  const mode = channel.mode === "shuffle" ? "shuffle" : "inOrder";
  const seed = Number.isFinite(channel.seed) ? channel.seed >>> 0 : 0;

  // The cycle length is the same for every pass (same items, different order).
  const cycle = items.reduce((sum, it) => sum + it.durationMs, 0);
  if (!(cycle > 0)) return null;

  const t = Math.max(0, Math.floor(nowMs - channel.epochMs));
  const loop = Math.floor(t / cycle);
  const offset = t - loop * cycle;

  const order = passOrder(items.length, mode, seed, loop);
  const { starts } = prefixStarts(items, order);
  const slot = findSlot(starts, offset);
  const index = order[slot];
  const item = items[index];
  const offsetMs = offset - starts[slot];
  const remainingMs = item.durationMs - offsetMs;
  return { index, item, offsetMs, remainingMs, loop, slot, endsAtMs: nowMs + remainingMs };
}

module.exports = { nowPlaying, passOrder, mulberry32, passSeed, findSlot, prefixStarts };

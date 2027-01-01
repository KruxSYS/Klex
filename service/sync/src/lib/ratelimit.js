"use strict";

/**
 * Small rate limiters, all in memory.
 *
 * TokenBucket: `rate` tokens per second up to `burst`; take() is false when empty.
 * WindowCounter: at most `max` events per `windowMs` per key (fixed window).
 *
 * ✅ Both keyed maps are bounded: old entries are swept at most every SWEEP_MS (sweeping on every call
 * past 10000 keys made each message of a wide attack cost a walk over the whole map), and past MAX_KEYS
 * the oldest keys go first.
 */

const SWEEP_AT = 10000;
const SWEEP_MS = 5000;
const MAX_KEYS = 50000;

/** Drop the oldest entries (insertion order) until the map fits. */
function trim(map) {
  while (map.size > MAX_KEYS) map.delete(map.keys().next().value);
}

class TokenBucket {
  constructor(ratePerSec, burst, now = Date.now) {
    this.rate = ratePerSec;
    this.burst = burst;
    this.tokens = burst;
    this.now = now;
    this.at = now();
  }

  take(n = 1) {
    const t = this.now();
    this.tokens = Math.min(this.burst, this.tokens + ((t - this.at) / 1000) * this.rate);
    this.at = t;
    if (this.tokens < n) return false;
    this.tokens -= n;
    return true;
  }
}

class WindowCounter {
  constructor(max, windowMs, now = Date.now) {
    this.max = max;
    this.windowMs = windowMs;
    this.now = now;
    /** @type {Map<string, {start: number, n: number}>} */
    this.map = new Map();
    this.sweptAt = 0;
  }

  /** Count one event for `key`; false when over the limit. */
  hit(key) {
    const t = this.now();
    let e = this.map.get(key);
    if (!e || t - e.start >= this.windowMs) {
      e = { start: t, n: 0 };
      this.map.set(key, e);
    }
    e.n += 1;
    if (this.map.size > SWEEP_AT && t - this.sweptAt >= SWEEP_MS) {
      this.sweptAt = t;
      this.prune(t);
    }
    trim(this.map);
    return e.n <= this.max;
  }

  prune(t = this.now()) {
    for (const [k, e] of this.map) if (t - e.start >= this.windowMs) this.map.delete(k);
  }
}

/** Per-key token buckets, pruned when idle. */
class BucketMap {
  constructor(ratePerSec, burst, now = Date.now) {
    this.rate = ratePerSec;
    this.burst = burst;
    this.now = now;
    this.map = new Map();
    this.sweptAt = 0;
  }

  take(key, n = 1) {
    let b = this.map.get(key);
    if (!b) {
      b = new TokenBucket(this.rate, this.burst, this.now);
      this.map.set(key, b);
    }
    const t = this.now();
    if (this.map.size > SWEEP_AT && t - this.sweptAt >= SWEEP_MS) {
      this.sweptAt = t;
      for (const [k, v] of this.map) if (t - v.at > 60000) this.map.delete(k);
    }
    trim(this.map);
    return b.take(n);
  }
}

module.exports = { TokenBucket, WindowCounter, BucketMap, MAX_KEYS };

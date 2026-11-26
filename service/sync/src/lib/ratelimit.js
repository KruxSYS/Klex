"use strict";

/**
 * Small rate limiters, all in memory.
 *
 * TokenBucket: `rate` tokens per second up to `burst`; take() is false when empty.
 * WindowCounter: at most `max` events per `windowMs` per key (fixed window).
 */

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
    if (this.map.size > 10000) this.prune(t);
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
  }

  take(key, n = 1) {
    let b = this.map.get(key);
    if (!b) {
      b = new TokenBucket(this.rate, this.burst, this.now);
      this.map.set(key, b);
    }
    if (this.map.size > 10000) {
      const t = this.now();
      for (const [k, v] of this.map) if (t - v.at > 60000) this.map.delete(k);
    }
    return b.take(n);
  }
}

module.exports = { TokenBucket, WindowCounter, BucketMap };

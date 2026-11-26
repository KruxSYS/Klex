"use strict";

/**
 * Two clocks, deliberately kept separate.
 *
 * `wallNow()` is wall-clock time and is the ONLY thing that may appear on the
 * wire (serverTime, hostClock, at, updatedAt) because clients compare it with
 * their own Date.now().
 *
 * `monoMs()` is monotonic and is the ONLY thing that may be used to measure an
 * elapsed interval. The playhead used to advance using Date.now() deltas, so an
 * NTP step backwards moved every room's position backwards.
 */

const MONO_ORIGIN = process.hrtime.bigint();

/** Wall-clock milliseconds. Use for timestamps that go on the wire. */
function wallNow() {
  return Date.now();
}

/**
 * Monotonic milliseconds since process start. Never goes backwards and is
 * unaffected by system clock adjustments. Use for all elapsed-time maths.
 */
function monoMs() {
  return Number((process.hrtime.bigint() - MONO_ORIGIN) / 1000000n);
}

module.exports = { wallNow, monoMs };

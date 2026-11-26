"use strict";

/**
 * Identifier generation, backed by node:crypto.
 *
 * This replaces nanoid, which was an ESM-only package being loaded with
 * require() - that throws ERR_REQUIRE_ESM on Node 18 and 20, so the server
 * could only start on Node >= 22.12.
 *
 * Room keys previously came from nanoid(4).toUpperCase(), which:
 *   - collapsed a 64-symbol alphabet to 38 distinct symbols,
 *   - could emit "-" and "_" inside each half, making XXXX-XXXX ambiguous,
 *   - included confusable characters (0/O, 1/I/L),
 *   - and was never checked for collisions before overwriting the room map.
 */

const crypto = require("node:crypto");

/**
 * Crockford-style, minus every confusable pair: no 0/O, no 1/I/L. 31 symbols,
 * so a key can be read aloud or typed from a screenshot without ambiguity.
 * The count need not be a power of two - randomString rejection-samples.
 */
const KEY_ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";

/** Wider alphabet for opaque internal ids that humans never type. */
const ID_ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";

/**
 * Random string over `alphabet`. 256 % 32 === 0, so for the 32-symbol key
 * alphabet a plain byte modulo is unbiased; for other lengths we reject the
 * tail of the byte range rather than introduce modulo bias.
 */
function randomString(length, alphabet) {
  const n = alphabet.length;
  const limit = Math.floor(256 / n) * n; // largest unbiased multiple
  let out = "";
  while (out.length < length) {
    const bytes = crypto.randomBytes(length - out.length + 8);
    for (const b of bytes) {
      if (out.length >= length) break;
      if (b >= limit) continue; // reject to keep the distribution flat
      out += alphabet[b % n];
    }
  }
  return out;
}

/** Opaque peer id. */
function makePeerId() {
  return randomString(10, ID_ALPHABET);
}

/** Opaque notification id. */
function makeNotifyId() {
  return "n_" + randomString(12, ID_ALPHABET);
}

/**
 * Human-typable room key in the form XXXX-XXXX. The hyphen is the only one in
 * the string, so the two halves are never ambiguous.
 *
 * @param {(key: string) => boolean} [isTaken] collision predicate
 */
function makeRoomKey(isTaken) {
  for (let attempt = 0; attempt < 50; attempt++) {
    const key = `${randomString(4, KEY_ALPHABET)}-${randomString(4, KEY_ALPHABET)}`;
    if (typeof isTaken !== "function" || !isTaken(key)) return key;
  }
  // ~1e12 keyspace: 50 consecutive collisions means something is very wrong.
  throw new Error("makeRoomKey: could not find a free room key");
}

/** Normalise user-supplied room keys (case, whitespace) for lookup. */
function normalizeRoomKey(key) {
  return String(key || "").trim().toUpperCase();
}

module.exports = {
  makePeerId,
  makeNotifyId,
  makeRoomKey,
  normalizeRoomKey,
  randomString,
  KEY_ALPHABET,
};

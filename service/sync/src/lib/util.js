"use strict";

/** Small shared helpers with no dependencies on app state. */

function safeJsonParse(s) {
  try {
    return JSON.parse(s);
  } catch {
    return null;
  }
}

/** Clamp to [a, b]; non-numeric input yields `a`. */
function clamp(n, a, b) {
  n = Number(n);
  if (!Number.isFinite(n)) return a;
  return Math.max(a, Math.min(b, n));
}

/** Collapse whitespace, trim, and cap length. Returns null when empty. */
function cleanText(x, maxLen) {
  if (typeof x !== "string") return null;
  const s = x.replace(/\s+/g, " ").trim();
  if (!s) return null;
  return s.length > maxLen ? s.slice(0, maxLen) : s;
}

/**
 * Real UTF-8 byte length. The old size guard used String#length, which counts
 * UTF-16 code units and therefore under-counts multi-byte characters.
 */
function byteLength(s) {
  return Buffer.byteLength(String(s), "utf8");
}

/** Non-negative integer, or `fallback` when the input is not finite. */
function posInt(v, fallback = 0) {
  if (!Number.isFinite(v)) return fallback;
  return Math.max(0, Math.floor(v));
}

module.exports = { safeJsonParse, clamp, cleanText, byteLength, posInt };

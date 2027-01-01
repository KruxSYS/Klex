"use strict";

/**
 * Leveled logging. LOG_LEVEL is quiet | info | debug.
 *
 * redact() exists because debug logging used to dump 300 characters of every
 * inbound message, which includes X-Plex-Token values when a peer echoes a URL.
 */

const { config } = require("../config");

const LEVEL = config.LOG_LEVEL;

function ts() {
  return new Date().toISOString();
}

/** Longest piece of text one log argument may add (stack traces fit). */
const MAX_ARG = 2000;

/**
 * Strip anything that looks like a credential out of free-form text, and make it safe to print.
 *
 * ✅ Names, keys and ids in log lines come from clients: a line break in a room name wrote a second,
 * made-up log line, and escape codes reach the terminal of whoever reads the log. Control characters
 * become "?" and long values are cut. Only our own stack traces keep their line breaks (see [raw]).
 */
function redact(s) {
  if (s instanceof Raw) return hide(s.text);
  if (s != null && typeof s === "object") s = safeJson(s);
  if (typeof s !== "string") return s;
  const flat = s.replace(/[\u0000-\u001f\u007f-\u009f\u2028\u2029]/g, "?");
  return hide(flat.length > MAX_ARG ? flat.slice(0, MAX_ARG) + "…" : flat);
}

function safeJson(v) {
  try {
    return String(JSON.stringify(v));
  } catch {
    return "(object)";
  }
}

/** Text of our own (a stack trace) that may keep its line breaks. */
class Raw {
  constructor(text) {
    this.text = String(text).slice(0, 4000);
  }
}
const raw = (text) => new Raw(text);

function hide(s) {
  return s
    .replace(/(X-Plex-Token["'=:\s]+)[A-Za-z0-9_\-]+/gi, "$1[redacted]")
    .replace(/(plexToken["'=:\s]+)[A-Za-z0-9_\-]+/gi, "$1[redacted]")
    .replace(/(authToken["'=:\s]+)[A-Za-z0-9_\-]+/gi, "$1[redacted]")
    .replace(/("token"\s*:\s*")[^"]*/gi, "$1[redacted]")
    .replace(/([?&]token=)[^&\s"']+/gi, "$1[redacted]")
    .replace(/(discord(?:app)?\.com\/api\/webhooks\/)[^\s"']+/gi, "$1[redacted]");
}

function logI(...args) {
  if (LEVEL === "quiet") return;
  console.log(ts(), "[INFO]", ...args.map(redact));
}

function logD(...args) {
  if (LEVEL !== "debug") return;
  console.log(ts(), "[DEBUG]", ...args.map(redact));
}

function logW(...args) {
  if (LEVEL === "quiet") return;
  console.warn(ts(), "[WARN]", ...args.map(redact));
}

function logE(...args) {
  console.error(ts(), "[ERR ]", ...args.map(redact));
}

module.exports = { logI, logD, logW, logE, redact, raw, ts };

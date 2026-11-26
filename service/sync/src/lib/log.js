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

/** Strip anything that looks like a credential out of free-form text. */
function redact(s) {
  if (typeof s !== "string") return s;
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

module.exports = { logI, logD, logW, logE, redact, ts };

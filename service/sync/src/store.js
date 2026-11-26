"use strict";

/**
 * Durable state: one JSON document in DATA_DIR (the `sync-data` named volume).
 *
 *   { version: 1, serverClientId: "<uuid>", channels: [Channel, ...] }
 *
 * Writes are atomic: the new document goes to a temp file, is fsynced, the previous file is kept
 * as krex.json.bak, and the temp file is renamed over krex.json. A corrupt main file falls back
 * to the backup. Nothing secret is ever stored here: no Plex tokens, no names or emails.
 */

const fs = require("node:fs");
const path = require("node:path");
const crypto = require("node:crypto");

const FILE = "krex.json";

function emptyDoc() {
  return { version: 1, serverClientId: crypto.randomUUID(), channels: [] };
}

function readJson(file) {
  try {
    const doc = JSON.parse(fs.readFileSync(file, "utf8"));
    if (doc && typeof doc === "object" && Array.isArray(doc.channels)) return doc;
  } catch {
    /* missing or corrupt */
  }
  return null;
}

/**
 * @param {string} dir
 * @param {{warn?: Function}} [log]
 */
function openStore(dir, log = {}) {
  const file = path.join(dir, FILE);
  const bak = file + ".bak";
  fs.mkdirSync(dir, { recursive: true });

  let doc = readJson(file);
  if (!doc && fs.existsSync(file)) {
    log.warn?.(`[store] ${file} is unreadable, trying the backup`);
    doc = readJson(bak);
  }
  const fresh = !doc;
  if (!doc) doc = emptyDoc();
  if (typeof doc.serverClientId !== "string" || !doc.serverClientId) doc.serverClientId = crypto.randomUUID();

  function save() {
    const tmp = `${file}.tmp-${process.pid}`;
    const text = JSON.stringify(doc, null, 1);
    const fd = fs.openSync(tmp, "w", 0o600);
    try {
      fs.writeFileSync(fd, text);
      fs.fsyncSync(fd);
    } finally {
      fs.closeSync(fd);
    }
    if (fs.existsSync(file)) {
      try {
        fs.copyFileSync(file, bak);
      } catch {
        /* a missing backup is not fatal */
      }
    }
    fs.renameSync(tmp, file);
    try {
      const dfd = fs.openSync(dir, "r");
      fs.fsyncSync(dfd);
      fs.closeSync(dfd);
    } catch {
      /* directory fsync is best effort */
    }
  }

  if (fresh) save();

  return {
    file,
    get serverClientId() {
      return doc.serverClientId;
    },
    channels() {
      return doc.channels;
    },
    /** Replace the channel list and persist it. */
    setChannels(list) {
      doc.channels = list;
      save();
    },
    save,
  };
}

module.exports = { openStore };

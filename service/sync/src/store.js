"use strict";

/**
 * Durable state: one JSON document in DATA_DIR (the `sync-data` named volume).
 *
 *   { version: 2, serverClientId: "<uuid>", channels: [Channel, ...] }
 *
 * Version 2 (live channels bound to their creator, `creatorAccountId`): a document of an older
 * version (or without one, including a legacy krex.json) keeps its serverClientId but loses its
 * channels, once, with one warning. The first save then leaves the old file as klex.json.bak.
 *
 * Writes are atomic and coalesced (one background write for a burst of changes; flushSync on
 * shutdown): the new document goes to a temp file, is fsynced, the previous file is kept
 * as klex.json.bak, and the temp file is renamed over klex.json. A corrupt main file falls back
 * to the backup; without either, a krex.json from 2.1.0/2.1.1 is read once (LEGACY_FILES).
 * Nothing secret is ever stored here: no Plex tokens, no names or emails.
 */

const fs = require("node:fs");
const fsp = require("node:fs/promises");
const path = require("node:path");
const crypto = require("node:crypto");

const FILE = "klex.json";
/**
 * ✅ 2.1.0/2.1.1 (named "Krex" by mistake) stored the same document as krex.json. It is read once when
 * klex.json doesn't exist yet, so a deploy keeps the live channels; the old file is left as it was.
 */
const LEGACY_FILES = ["krex.json", "krex.json.bak"];

const VERSION = 2;
/** Shortest time between two writes of the document. */
const WRITE_GAP_MS = 1000;

function emptyDoc() {
  return { version: VERSION, serverClientId: crypto.randomUUID(), channels: [] };
}

/**
 * ✅ v1 channels had no creator, so nobody could be allowed to remove or control them: the operator
 * approved deleting them on upgrade. Only a document older than v2 is ever wiped.
 * @returns {number} channels removed (0 when the document is already current)
 */
function upgrade(doc) {
  if (Number(doc.version) >= VERSION) return 0;
  const removed = Array.isArray(doc.channels) ? doc.channels.length : 0;
  doc.channels = [];
  doc.version = VERSION;
  return removed;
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
  let migrated = false;
  if (!doc && !fs.existsSync(file)) {
    for (const name of LEGACY_FILES) {
      doc = readJson(path.join(dir, name));
      if (doc) {
        log.warn?.(`[store] ${FILE} not found: channels taken from ${name}`);
        migrated = true;
        break;
      }
    }
  }
  let upgraded = false;
  if (doc && !(Number(doc.version) >= VERSION)) {
    const from = doc.version ?? 1;
    const removed = upgrade(doc);
    upgraded = true;
    log.warn?.(`[store] data v${from} -> v${VERSION}: removed ${removed} live channel(s) (channels now belong to their creator; see README)`);
  }
  const fresh = !doc || migrated || upgraded;
  if (!doc) doc = emptyDoc();
  if (typeof doc.serverClientId !== "string" || !doc.serverClientId) doc.serverClientId = crypto.randomUUID();

  // Every change bumps `gen`; a write records the generation it captured, and an older write
  // never replaces a newer file (the shutdown flush can overtake a background write).
  let gen = 0;
  let writtenGen = -1;
  let tmpSeq = 0;
  const tmpName = () => `${file}.tmp-${process.pid}-${++tmpSeq}`;

  /** Write the document now (atomically), blocking. Used at boot and on shutdown. */
  function saveSync() {
    const myGen = gen;
    const tmp = tmpName();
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
    writtenGen = Math.max(writtenGen, myGen);
    try {
      const dfd = fs.openSync(dir, "r");
      fs.fsyncSync(dfd);
      fs.closeSync(dfd);
    } catch {
      /* directory fsync is best effort */
    }
  }

  /** The same, without blocking the event loop (fsync can take most of a second on a busy disk). */
  async function saveAsync() {
    const myGen = gen;
    const tmp = tmpName();
    const text = JSON.stringify(doc, null, 1);
    const fh = await fsp.open(tmp, "w", 0o600);
    try {
      await fh.writeFile(text);
      await fh.sync();
    } finally {
      await fh.close();
    }
    if (myGen <= writtenGen) {
      // A newer version is already on disk (written by flushSync meanwhile).
      await fsp.unlink(tmp).catch(() => {});
      return;
    }
    await fsp.copyFile(file, bak).catch(() => {});
    await fsp.rename(tmp, file);
    writtenGen = Math.max(writtenGen, myGen);
    try {
      const dh = await fsp.open(dir, "r");
      await dh.sync().catch(() => {});
      await dh.close();
    } catch {
      /* directory fsync is best effort */
    }
  }

  // ✅ Changes are coalesced into one background write: a reorder or delete used to fsync
  // two or three times in a row, synchronously, stalling every room's tick meanwhile.
  let dirty = false;
  let writing = null;
  function save() {
    gen += 1;
    dirty = true;
    if (writing) return writing;
    writing = (async () => {
      while (dirty) {
        dirty = false;
        try {
          await saveAsync();
        } catch (e) {
          log.warn?.(`[store] write failed: ${e?.message || e}`);
        }
        // ✅ Every write is the whole document: someone pressing pause and play all day must not keep
        // the disk and this thread busy with it. The first change is written at once, more wait.
        if (dirty) await new Promise((r) => setTimeout(r, WRITE_GAP_MS));
      }
    })().finally(() => {
      writing = null;
    });
    return writing;
  }

  /** Persist any pending change before the process exits. */
  function flushSync() {
    if (writtenGen < gen) {
      dirty = false;
      saveSync();
    }
  }

  if (fresh) saveSync();

  return {
    file,
    get serverClientId() {
      return doc.serverClientId;
    },
    channels() {
      return doc.channels;
    },
    /** Replace the channel list and persist it (in the background; see flush). */
    setChannels(list) {
      doc.channels = list;
      return save();
    },
    save,
    /** Resolves when everything changed so far is on disk. */
    flush: () => writing || Promise.resolve(),
    flushSync,
  };
}

module.exports = { openStore, upgrade, VERSION };

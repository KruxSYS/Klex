// Soft subtitles for embedded text tracks, streamed from Plex's transcoder.
//
// Burning a subtitle into the picture forces Plex to re-encode the video, and a
// text subtitle never needs that: the transcoder will stream the track as ASS
// from /video/:/transcode/universal/subtitles, called with the same parameters
// as the video stream. That is what Plex Web does. The document arrives
// progressively while the transcoder works through the file, so it is parsed as
// it streams and turned into cues on a <track>.
//
// Image subtitles (PGS, VobSub) cannot travel as text and are still burned in.

import { el } from "./dom.js?v=__ASSET_V__";
import { logLine } from "./log.js?v=__ASSET_V__";

const RECONNECT_MS = 2000;
const RECONNECT_MAX_MS = 30000;
// Plex Web reopens a subtitle connection that goes quiet; a silent one can
// simply have stalled, and a reconnect only repeats cues, which are de-duplicated.
const IDLE_RECONNECT_MS = 45000;
// Connections that end without even an ASS header before giving up on text.
const MAX_FAILURES = 4;

let session = null;

/** The TextTrack carrying streamed subtitles, if any. */
export function softSubtitleTrack() {
  return session?.trackEl?.track || null;
}

/**
 * Start streaming subtitles into a new <track>.
 *
 * @param {object} o
 * @param {string} o.url      the transcoder's /subtitles URL for this session
 * @param {string} o.label
 * @param {string} o.lang
 * @param {() => void} o.onFail  called once if Plex never sends usable text
 */
export async function startSoftSubtitles({ url, label, lang, onFail }) {
  stopSoftSubtitles();

  const trackEl = document.createElement("track");
  trackEl.kind = "subtitles";
  trackEl.label = label || "Subtitles";
  trackEl.srclang = String(lang || "und").slice(0, 3);
  // An empty document, so the track loads and then takes cues from script.
  const blobUrl = URL.createObjectURL(new Blob(["WEBVTT\n\n"], { type: "text/vtt" }));
  trackEl.src = blobUrl;
  el.video.appendChild(trackEl);

  const s = {
    url,
    trackEl,
    blobUrl,
    onFail,
    ctrl: null,
    timer: null,
    watchdog: null,
    lastData: Date.now(),
    failures: 0,
    keys: new Set(),
    loggedFirst: false,
    stopped: false,
    onSeeked: null,
  };
  session = s;

  await new Promise((resolve) => {
    trackEl.addEventListener("load", resolve, { once: true });
    trackEl.addEventListener("error", resolve, { once: true });
    setTimeout(resolve, 1000);
    try {
      trackEl.track.mode = "hidden";
    } catch {}
  });
  if (s.stopped) return;

  // A seek restarts the transcoder at the new position, and with it the
  // subtitle stream.
  s.onSeeked = () => reconnect(s, 0);
  el.video.addEventListener("seeked", s.onSeeked);
  s.watchdog = setInterval(() => {
    if (!el.video.paused && !el.video.ended && Date.now() - s.lastData > IDLE_RECONNECT_MS) {
      logLine("debug", "subtitle stream idle, reopening");
      reconnect(s, 0);
    }
  }, 5000);

  connect(s);
}

export function stopSoftSubtitles() {
  const s = session;
  if (!s) return;
  session = null;
  s.stopped = true;
  try {
    s.ctrl?.abort();
  } catch {}
  clearTimeout(s.timer);
  clearInterval(s.watchdog);
  if (s.onSeeked) el.video.removeEventListener("seeked", s.onSeeked);
  try {
    s.trackEl.remove();
  } catch {}
  try {
    URL.revokeObjectURL(s.blobUrl);
  } catch {}
}

function reconnect(s, delayMs) {
  if (s.stopped) return;
  try {
    s.ctrl?.abort();
  } catch {}
  clearTimeout(s.timer);
  s.timer = setTimeout(() => connect(s), delayMs);
}

async function connect(s) {
  if (s.stopped) return;
  const ctrl = new AbortController();
  s.ctrl = ctrl;
  s.lastData = Date.now();

  const parser = createAssParser();
  let added = 0;
  try {
    const res = await fetch(s.url, { mode: "cors", cache: "no-store", signal: ctrl.signal });
    if (!res.ok || !res.body) throw new Error(`HTTP ${res.status}`);

    const reader = res.body.pipeThrough(new TextDecoderStream()).getReader();
    for (;;) {
      const { value, done } = await reader.read();
      if (done) break;
      s.lastData = Date.now();
      added += addCues(s, parser.push(value));
    }
    added += addCues(s, parser.end());
  } catch (e) {
    if (ctrl.signal.aborted || s.stopped) return;
    logLine("debug", "subtitle stream failed", e?.message || String(e));
  }
  if (ctrl.signal.aborted || s.stopped) return;

  // A valid document with no dialogue yet is fine - the first line can be far
  // into the file. Only a connection that never sends ASS at all counts.
  if (parser.sawHeader || s.keys.size) s.failures = 0;
  else s.failures++;

  if (s.failures >= MAX_FAILURES) {
    logLine("warn", "Plex never sent these subtitles as text");
    const onFail = s.onFail;
    stopSoftSubtitles();
    onFail?.();
    return;
  }
  if (el.video.ended) return;

  const delay = added > 0 ? RECONNECT_MS : Math.min(RECONNECT_MAX_MS, RECONNECT_MS * 2 ** s.failures);
  s.timer = setTimeout(() => connect(s), delay);
}

function addCues(s, cues) {
  const track = s.trackEl.track;
  let n = 0;
  for (const c of cues) {
    const key = `${c.start}|${c.end}|${c.text}`;
    if (s.keys.has(key)) continue;
    s.keys.add(key);
    try {
      track.addCue(new VTTCue(c.start, c.end, c.text));
      n++;
    } catch {}
    if (!s.loggedFirst) {
      s.loggedFirst = true;
      logLine("info", `streaming subtitles: first cue at ${c.start.toFixed(1)}s, playhead at ${(el.video.currentTime || 0).toFixed(1)}s`);
    }
  }
  return n;
}

// ----------------------------------------------------------------
// ASS, parsed as it streams
// ----------------------------------------------------------------

function createAssParser() {
  let buf = "";
  let inEvents = false;
  let fields = null;
  let sawHeader = false;

  const parseLine = (raw) => {
    const line = raw.replace(/^﻿/, "").trim();
    if (!line) return null;
    if (line[0] === "[") {
      sawHeader = true;
      inEvents = /^\[events\]$/i.test(line);
      return null;
    }
    if (!inEvents) return null;
    if (/^format:/i.test(line)) {
      fields = line.slice(7).split(",").map((f) => f.trim().toLowerCase());
      return null;
    }
    if (!fields || !/^dialogue:/i.test(line)) return null;

    // Text is the last field and may itself contain commas.
    const parts = line.slice(9).split(",");
    const cols = parts.slice(0, fields.length - 1).map((c) => c.trim());
    cols.push(parts.slice(fields.length - 1).join(","));
    const get = (name) => cols[fields.indexOf(name)];

    const start = assTime(get("start"));
    const end = assTime(get("end"));
    const text = assText(get("text"));
    if (start == null || end == null || end <= start || !text) return null;
    return { start, end, text };
  };

  return {
    get sawHeader() {
      return sawHeader;
    },
    push(chunk) {
      buf += chunk;
      const lines = buf.split(/\r?\n/);
      buf = lines.pop();
      return lines.map(parseLine).filter(Boolean);
    },
    end() {
      const last = buf ? parseLine(buf) : null;
      buf = "";
      return last ? [last] : [];
    },
  };
}

/** "0:01:02.34" -> seconds. */
function assTime(value) {
  const m = /^(\d+):(\d{1,2}):(\d{1,2})[.:](\d{1,3})$/.exec(String(value || "").trim());
  if (!m) return null;
  return Number(m[1]) * 3600 + Number(m[2]) * 60 + Number(m[3]) + Number(m[4]) / 10 ** m[4].length;
}

/** ASS dialogue text -> WebVTT cue text. Styling and positioning are dropped. */
function assText(value) {
  const raw = String(value || "");
  // Vector drawings (\p1...) are shapes, not words.
  if (/\{[^}]*\\p[1-9]/.test(raw)) return "";
  return raw
    .replace(/\{[^}]*\}/g, "")
    .replace(/\\N/gi, "\n")
    .replace(/\\h/g, " ")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .split("\n")
    .map((l) => l.trim())
    .filter(Boolean)
    .join("\n");
}

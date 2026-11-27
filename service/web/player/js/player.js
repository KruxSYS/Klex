// Playback engines (dash.js / hls.js), stream loading, and track application.
//
// ── Position ───────────────────────────────────────────────────────────────
// Everything outside this module speaks in absolute media milliseconds, which is
// what the sync protocol carries. Streams are always requested from the start of
// the file and the *engine* is told where to begin, so video.currentTime is the
// absolute position. Use positionMs()/seekTo() rather than touching it directly.

import {
  LOAD_SOFT_TIMEOUT_MS,
  LOAD_HARD_TIMEOUT_MS,
  LOAD_PROGRESS_GRACE_MS,
  TIMELINE_INTERVAL_MS,
  APP,
} from "./config.js?v=__ASSET_V__";
import { el } from "./dom.js?v=__ASSET_V__";
import { state, tokenForCurrent } from "./state.js?v=__ASSET_V__";
import { prefs, getTrackPick, setTrackPick } from "./prefs.js?v=__ASSET_V__";
import { logLine, showToast } from "./log.js?v=__ASSET_V__";
import { uuid, clamp } from "./util.js?v=__ASSET_V__";
import {
  buildPlayable,
  stopTranscodeSession,
  startTranscodeKeepalive,
  stopTranscodeKeepalive,
  isSidecarText,
  describeDecision,
  subtitleMode,
  canBrowserDirectPlay,
  sourceFitsQuality,
  canStreamSoftSubtitle,
  markSoftSubtitleFailed,
  refuseVideoCopy,
} from "./transcode.js?v=__ASSET_V__";
import { startSoftSubtitles, stopSoftSubtitles, softSubtitleTrack } from "./soft-subs.js?v=__ASSET_V__";
import { bindSubtitleTrack, unbindSubtitleTrack } from "./subtitle-overlay.js?v=__ASSET_V__";
import { hevcStreamMode, relabelHevcForDash } from "./hevc-relabel.js?v=__ASSET_V__";
import { fetchMetadata, fetchStreams, setPartStreams, subtitleStreamUrl, reportTimeline, plexUrl } from "./plex-api.js?v=__ASSET_V__";

let dashPlayer = null;
let hls = null;
let sidecarTrackEl = null;
let sidecarObjectUrl = null;

/** Offset of video.currentTime from absolute media time. Always 0: streams start at the beginning of the file. */
let timeBaseMs = 0;

/** Callbacks the UI registers, so this module never touches presentation. */
export const hooks = {
  onStatus: () => {},      // (text|null) — "Starting transcode…"
  onTracksChanged: () => {},
  onStreamInfo: () => {},  // (text) — "Transcoding · 1080p · 12 Mbps"
  onLoadFailed: () => {},  // (reason)
  onLoaded: () => {},
};

export function getEngines() {
  return { dashPlayer, hls };
}

// ----------------------------------------------------------------
// Time base
// ----------------------------------------------------------------

/** Absolute media position, in ms. */
export function positionMs() {
  return Math.max(0, timeBaseMs + Math.floor((el.video.currentTime || 0) * 1000));
}

/** Absolute duration of the title, in ms. */
export function durationMs() {
  const metaDur = state.current?.meta?.durationMs || 0;
  if (metaDur > 0) return metaDur;
  if (Number.isFinite(el.video.duration) && el.video.duration > 0) {
    return timeBaseMs + Math.floor(el.video.duration * 1000);
  }
  return 0;
}

function seekableWindowMs() {
  try {
    const s = el.video.seekable;
    if (!s || !s.length) return null;
    return {
      startMs: timeBaseMs + Math.floor(s.start(0) * 1000),
      endMs: timeBaseMs + Math.floor(s.end(s.length - 1) * 1000),
    };
  } catch {
    return null;
  }
}

/**
 * Seek to an absolute position.
 *
 * Inside the stream's seekable window this is a plain seek. Outside it - seeking
 * back before where the transcode started, say - the stream is rebuilt at the
 * new offset, because the transcoder simply has no data there.
 */
export async function seekTo(absMs, { allowRebuild = true } = {}) {
  const target = Math.max(0, Math.floor(absMs || 0));
  const win = seekableWindowMs();

  if (win && (target < win.startMs - 1000 || target > win.endMs + 1000) && allowRebuild) {
    await rebuildStream("Seeking", { positionMs: target });
    return;
  }

  const local = (target - timeBaseMs) / 1000;
  try {
    el.video.currentTime = Math.max(0, local);
  } catch {}
  await new Promise((r) => setTimeout(r, 80));
}

// ----------------------------------------------------------------
// Subtitles
// ----------------------------------------------------------------

function disableNativeTextTracks() {
  try {
    const tt = el.video.textTracks;
    for (let i = 0; i < tt.length; i++) tt[i].mode = "disabled";
  } catch {}
}

function showFirstNativeTextTrack() {
  try {
    const tt = el.video.textTracks;
    if (!tt || !tt.length) return;
    for (let i = 0; i < tt.length; i++) tt[i].mode = i === 0 ? "showing" : "disabled";
  } catch {}
}

function clearSidecarTrack() {
  if (sidecarTrackEl) {
    try {
      sidecarTrackEl.remove();
    } catch {}
    sidecarTrackEl = null;
  }
  if (sidecarObjectUrl) {
    try {
      URL.revokeObjectURL(sidecarObjectUrl);
    } catch {}
    sidecarObjectUrl = null;
  }
}

export function hasSidecarTrack() {
  return !!(sidecarTrackEl || softSubtitleTrack());
}

/**
 * Attach a sidecar subtitle as a <track>, leaving the video stream alone.
 *
 * This is what makes a subtitle change instant instead of a transcode restart,
 * and it removes the failure mode entirely for the common case of an external
 * SRT. Returns false when the file cannot be fetched or converted, and the
 * caller falls back to letting Plex handle the subtitle.
 */
export async function attachSidecarSubtitle(endpoint, token, stream) {
  clearSidecarTrack();
  if (!isSidecarText(stream)) return false;

  const url = subtitleStreamUrl(endpoint, token, stream);
  if (!url) return false;

  try {
    const res = await fetch(url, { mode: "cors", cache: "no-store", headers: { Accept: "text/plain,*/*" } });
    if (!res.ok) return false;
    const text = await res.text();
    if (!text.trim()) return false;

    const vtt = looksLikeVtt(text) ? text : srtToVtt(text);
    if (!vtt) return false;

    const blob = new Blob([vtt], { type: "text/vtt" });
    sidecarObjectUrl = URL.createObjectURL(blob);

    const track = document.createElement("track");
    track.kind = "subtitles";
    track.label = stream.title || stream.lang || "Subtitles";
    track.srclang = String(stream.langCode || "und").slice(0, 3);
    track.src = sidecarObjectUrl;
    track.default = true;
    el.video.appendChild(track);
    sidecarTrackEl = track;

    // The track element needs a tick before its TextTrack exists.
    await new Promise((r) => setTimeout(r, 0));
    applySubtitleState();

    logLine("info", "attached sidecar subtitle without reloading the stream");
    return true;
  } catch (e) {
    logLine("debug", "sidecar subtitle fetch failed", e?.message || String(e));
    clearSidecarTrack();
    return false;
  }
}

function looksLikeVtt(text) {
  return /^﻿?WEBVTT/.test(text);
}

/** Minimal SubRip -> WebVTT. Timings and text; styling is dropped. */
function srtToVtt(srt) {
  const body = String(srt)
    .replace(/^﻿/, "")
    .replace(/\r\n/g, "\n")
    .replace(/(\d{2}:\d{2}:\d{2}),(\d{3})/g, "$1.$2");
  if (!/\d{2}:\d{2}:\d{2}\.\d{3}\s*-->/.test(body)) return null;
  return `WEBVTT\n\n${body}`;
}

/** Push the current subtitle preference into whichever engine is live. */
export function applySubtitleState() {
  const on = !!prefs.subsOn;

  // A track we fill ourselves: an external file, or text streamed from Plex.
  const ownTrack = sidecarTrackEl?.track || softSubtitleTrack();
  if (ownTrack) {
    disableNativeTextTracksExcept(ownTrack);
    // Drawn by subtitle-overlay.js rather than the browser, so the viewer can
    // position it.
    if (on) {
      bindSubtitleTrack(ownTrack);
    } else {
      unbindSubtitleTrack();
      try {
        ownTrack.mode = "disabled";
      } catch {}
    }
    dashSetText(false);
    hlsSetText(false);
    return;
  }

  unbindSubtitleTrack();
  if (!on) {
    disableNativeTextTracks();
    dashSetText(false);
    hlsSetText(false);
    return;
  }

  dashSetText(true);
  hlsSetText(true);
  showFirstNativeTextTrack();
}

function disableNativeTextTracksExcept(keep) {
  try {
    const tt = el.video.textTracks;
    for (let i = 0; i < tt.length; i++) {
      if (tt[i] !== keep) tt[i].mode = "disabled";
    }
  } catch {}
}

function dashSetText(on) {
  if (!dashPlayer) return;
  try {
    dashPlayer.enableText(!!on);
  } catch {}
  if (!on) {
    try {
      dashPlayer.setTextTrack(-1);
    } catch {}
    return;
  }
  try {
    const txt = dashPlayer.getTracksFor("text") || [];
    if (txt.length) dashPlayer.setTextTrack(0);
  } catch {}
}

function hlsSetText(on) {
  if (!hls) return;
  try {
    hls.subtitleDisplay = !!on;
  } catch {}
  try {
    if (!on) hls.subtitleTrack = -1;
    else if (Array.isArray(hls.subtitleTracks) && hls.subtitleTracks.length) hls.subtitleTrack = 0;
  } catch {}
}

// ----------------------------------------------------------------
// Engine lifecycle
// ----------------------------------------------------------------

export function resetEngines() {
  unbindSubtitleTrack();
  clearSidecarTrack();
  stopSoftSubtitles();

  try {
    if (dashPlayer) dashPlayer.reset();
  } catch {}
  try {
    if (hls) hls.destroy();
  } catch {}
  dashPlayer = null;
  hls = null;

  try {
    el.video.pause();
    el.video.removeAttribute("src");
    el.video.load();
  } catch {}

  timeBaseMs = 0;
  disableNativeTextTracks();
}

/**
 * Wait for the stream to produce metadata, extending the deadline on progress.
 *
 * A cold Plex transcode of a large file regularly needs more than a few seconds
 * to emit its first segment. A flat deadline treated that as failure and fell
 * through to a second engine, which started a *second* transcode and timed out
 * too - the "playback failed" that followed every quality change.
 *
 * So: only real silence or a real error gives up.
 */
let bumpProgress = () => {};

function waitForMetadata(onProgress) {
  return new Promise((resolve) => {
    const started = Date.now();
    let deadline = started + LOAD_SOFT_TIMEOUT_MS;
    let done = false;
    let sawProgress = false;

    bumpProgress = (why) => {
      if (done) return;
      sawProgress = true;
      deadline = Math.min(Math.max(deadline, Date.now() + LOAD_PROGRESS_GRACE_MS), started + LOAD_HARD_TIMEOUT_MS);
      if (typeof onProgress === "function") onProgress(why);
    };

    const finish = (result) => {
      if (done) return;
      done = true;
      bumpProgress = () => {};
      clearInterval(tick);
      el.video.removeEventListener("loadedmetadata", onOk);
      el.video.removeEventListener("loadeddata", onOk);
      el.video.removeEventListener("error", onErr);
      el.video.removeEventListener("progress", onBump);
      el.video.removeEventListener("durationchange", onBump);
      resolve(result);
    };

    const onOk = () => finish({ ok: true });
    const onErr = () => finish({ ok: false, reason: "the browser rejected the stream", hard: true });
    const onBump = () => bumpProgress("media");

    el.video.addEventListener("loadedmetadata", onOk, { once: true });
    el.video.addEventListener("loadeddata", onOk, { once: true });
    el.video.addEventListener("error", onErr, { once: true });
    el.video.addEventListener("progress", onBump);
    el.video.addEventListener("durationchange", onBump);

    const tick = setInterval(() => {
      if (done) return;
      if (el.video.readyState >= 1) return finish({ ok: true });
      if (Date.now() > deadline) {
        finish({
          ok: false,
          reason: sawProgress ? "the stream stalled while starting" : "no response from the transcoder",
          hard: !sawProgress,
        });
      }
    }, 150);
  });
}

function withToken(url, token) {
  if (!token) return url;
  try {
    const u = new URL(url, window.location.href);
    if (!u.searchParams.has("X-Plex-Token")) u.searchParams.set("X-Plex-Token", token);
    return u.toString();
  } catch {
    if (String(url).includes("X-Plex-Token=")) return url;
    return url + (String(url).includes("?") ? "&" : "?") + `X-Plex-Token=${encodeURIComponent(token)}`;
  }
}

/**
 * Load a stream: DASH first, HLS as a genuine fallback.
 * @returns {Promise<{ok: boolean, engine?: string, reason?: string}>}
 */
async function loadIntoPlayer(dashUrl, hlsUrl, token, startMs = 0) {
  resetEngines();
  // Start the engine at the position rather than at zero. Without this dash.js
  // requested - and Plex transcoded - everything from the beginning of the file
  // before reaching the point playback was meant to start at.
  const startSec = Math.max(0, (startMs || 0) / 1000);
  hooks.onStatus("Starting stream…");

  // ---- DASH ----
  let dashFailure = null;
  try {
    dashPlayer = dashjs.MediaPlayer().create();
    if (hevcStreamMode() === "rewrite") relabelHevcForDash(dashPlayer);
    dashPlayer.updateSettings({
      // dash.js logs the exception behind an error (why a SourceBuffer could not
      // be created, say) only to the console; forwarded below.
      debug: { dispatchEvent: true },
      streaming: {
        lowLatencyEnabled: false,
        requestModifier: {
          modifyRequestURL: (url) => withToken(url, token),
          modifyRequestHeader: (xhr) => {
            try {
              xhr.setRequestHeader("X-Plex-Token", token);
              xhr.setRequestHeader("X-Plex-Client-Identifier", APP.clientId);
              xhr.setRequestHeader("X-Plex-Product", APP.product);
              xhr.setRequestHeader("X-Plex-Platform", APP.platform);
              xhr.setRequestHeader("X-Plex-Device", APP.device);
              xhr.setRequestHeader("X-Plex-Version", APP.version);
            } catch {}
            return xhr;
          },
        },
      },
    });

    const E = dashjs.MediaPlayer.events;
    try {
      // Levels: 1 fatal, 2 error.
      dashPlayer.on(E.LOG, (e) => {
        if (e?.level <= 2) logLine("warn", "dash.js:", String(e.message || "").trim());
      });
      dashPlayer.on(E.MANIFEST_LOADED, () => {
        bumpProgress("manifest");
        hooks.onStatus("Preparing stream…");
      });
      dashPlayer.on(E.FRAGMENT_LOADING_STARTED, () => bumpProgress("fragment"));
      dashPlayer.on(E.FRAGMENT_LOADING_COMPLETED, () => bumpProgress("fragment"));
      // Timing of each video segment as the browser saw it: the pause before the
      // player asked for it, the wait for its first byte, and how long its bytes
      // took. A long pause with a fast download is the player holding back; a
      // slow download is delivery.
      let lastVideoEnd = 0;
      dashPlayer.on(E.FRAGMENT_LOADING_COMPLETED, (e) => {
        const r = e?.request;
        if (r?.mediaType !== "video" || !r.requestStartDate || !r.requestEndDate) return;
        const start = r.requestStartDate.getTime();
        const end = r.requestEndDate.getTime();
        const first = r.firstByteDate ? r.firstByteDate.getTime() : end;
        const kb = Math.round((r.bytesTotal || 0) / 1024);
        const downloadMs = Math.max(1, end - first);
        logLine(
          "info",
          `video segment ${r.index}: asked ${lastVideoEnd ? start - lastVideoEnd : 0} ms after the previous one, ` +
            `first byte after ${first - start} ms, ${kb} KB in ${end - first} ms (${((kb * 8) / 1024 / (downloadMs / 1000)).toFixed(1)} Mbps)`
        );
        lastVideoEnd = end;
      });
      dashPlayer.on(E.TEXT_TRACKS_ADDED, () => applySubtitleState());
      dashPlayer.on(E.STREAM_INITIALIZED, () => {
        applySubtitleState();
        hooks.onTracksChanged();
      });
      dashPlayer.on(E.ERROR, (e) => {
        dashFailure = e?.error?.message || e?.error?.code || "dash error";
        logLine("warn", "dash error", String(dashFailure));
      });
    } catch {}

    dashPlayer.initialize(el.video, dashUrl, false, startSec > 0 ? startSec : NaN);

    const r = await waitForMetadata(() => hooks.onStatus("Preparing stream…"));
    // dash.js can fail to create the video buffer and still start the audio, so
    // metadata arrives while the picture stays black. That is a failed load:
    // fall back, and stop asking Plex for copied video on this page.
    const videoRefused = /source ?buffer/i.test(String(dashFailure || ""));
    if (videoRefused) {
      refuseVideoCopy();
      logLine("warn", "the browser could not open the copied video; using re-encoded video from now on");
    }
    if (r.ok && !videoRefused) {
      hooks.onStatus(null);
      applySubtitleState();
      hooks.onLoaded("dash");
      return { ok: true, engine: "dash" };
    }
    dashFailure = dashFailure || r.reason;
  } catch (e) {
    dashFailure = e?.message || String(e);
  }

  try {
    if (dashPlayer) dashPlayer.reset();
  } catch {}
  dashPlayer = null;

  logLine("warn", "falling back to HLS:", String(dashFailure || "unknown"));
  hooks.onStatus("Retrying over HLS…");

  // ---- HLS ----
  try {
    const url = withToken(hlsUrl, token);

    if (window.Hls && Hls.isSupported()) {
      hls = new Hls({ enableWorker: true, lowLatencyMode: false, startPosition: startSec > 0 ? startSec : -1 });
      hls.on(Hls.Events.MANIFEST_LOADED, () => bumpProgress("manifest"));
      hls.on(Hls.Events.FRAG_LOADED, () => bumpProgress("fragment"));
      hls.on(Hls.Events.MANIFEST_PARSED, () => {
        applySubtitleState();
        hooks.onTracksChanged();
      });
      hls.on(Hls.Events.SUBTITLE_TRACKS_UPDATED, () => applySubtitleState());
      hls.on(Hls.Events.ERROR, (_evt, data) => {
        if (data?.fatal) logLine("warn", "hls fatal error", data?.details || "");
      });

      hls.loadSource(url);
      hls.attachMedia(el.video);
    } else {
      el.video.src = url;
    }

    const r = await waitForMetadata(() => hooks.onStatus("Preparing stream…"));
    if (r.ok) {
      hooks.onStatus(null);
      applySubtitleState();
      hooks.onLoaded("hls");
      return { ok: true, engine: "hls" };
    }

    const reason = describeFailure(dashFailure, r.reason);
    hooks.onStatus(null);
    hooks.onLoadFailed(reason);
    return { ok: false, reason };
  } catch (e) {
    const reason = describeFailure(dashFailure, e?.message || String(e));
    hooks.onStatus(null);
    hooks.onLoadFailed(reason);
    return { ok: false, reason };
  }
}

function describeFailure(dashReason, hlsReason) {
  const parts = [];
  if (hlsReason) parts.push(String(hlsReason));
  if (dashReason && String(dashReason) !== String(hlsReason)) parts.push(`DASH: ${dashReason}`);
  return parts.join(" · ") || "playback could not start";
}

// ----------------------------------------------------------------
// Track selection
// ----------------------------------------------------------------

/** The audio and subtitle stream objects the current preferences point at. */
export function selectedStreams() {
  const streams = state.current.streams;
  if (!streams) return { audioStream: null, subStream: null };

  const pick = getTrackPick(state.current.ratingKey);

  const audioStream =
    streams.audio.find((a) => a.id === pick.audio) ||
    streams.audio.find((a) => a.selected) ||
    streams.audio.find((a) => a.default) ||
    streams.audio[0] ||
    null;

  const subStream = prefs.subsOn
    ? streams.subs.find((s) => s.id === pick.subs) ||
      streams.subs.find((s) => s.selected) ||
      streams.subs.find((s) => s.default) ||
      streams.subs[0] ||
      null
    : null;

  return { audioStream, subStream };
}

// ----------------------------------------------------------------
// Loading and rebuilding
// ----------------------------------------------------------------

/**
 * Every path that (re)builds the stream funnels through here.
 *
 * Serialised: the settings controls each used to call a reload independently, so
 * changing audio and subtitles in quick succession started two overlapping
 * rebuilds that fought over `current.session` and left transcoders running.
 */
let inFlight = null;
let queued = null;

export function isLoading() {
  return !!inFlight;
}

export function rebuildStream(reason, opts = {}) {
  if (inFlight) {
    queued = { reason, opts };
    return inFlight;
  }
  inFlight = runRebuild(reason, opts)
    .catch((e) => {
      logLine("error", "stream rebuild failed", e?.message || String(e));
      hooks.onStatus(null);
      hooks.onLoadFailed(e?.message || String(e));
      return { ok: false, reason: e?.message || String(e) };
    })
    .finally(() => {
      inFlight = null;
      const next = queued;
      queued = null;
      if (next) rebuildStream(next.reason, next.opts);
    });
  return inFlight;
}

async function runRebuild(reason, { positionMs: forcedPos = null, autoplay = null } = {}) {
  const cur = state.current;
  if (!cur.endpoint || !cur.ratingKey) return { ok: false };

  const token = tokenForCurrent();
  if (!token) return { ok: false };

  const startMs = forcedPos != null ? Math.max(0, Math.floor(forcedPos)) : positionMs();
  const wasPlaying = autoplay != null ? autoplay : !el.video.paused && !el.video.ended;

  if (reason) logLine("info", "rebuilding stream:", reason);
  hooks.onStatus(reason ? `${reason}…` : "Reloading…");

  const { audioStream, subStream } = selectedStreams();

  // Tell Plex which streams are selected before asking for a decision.
  if (cur.partId) {
    try {
      await setPartStreams(cur.endpoint, token, cur.partId, {
        audioStreamID: audioStream?.id ?? null,
        subtitleStreamID: prefs.subsOn && subStream ? subStream.id : 0,
      });
    } catch (e) {
      logLine("debug", "part stream selection failed; relying on transcode params", e?.message || String(e));
    }
  }

  return startStream({ endpoint: cur.endpoint, token, ratingKey: cur.ratingKey, startMs, autoplay: wasPlaying });
}

/** Play the original file directly in the <video> element. */
async function loadDirectFile(url, startMs) {
  resetEngines();
  hooks.onStatus("Starting stream…");
  // Start at the position as part of the load (a media fragment), rather than
  // loading from the top and seeking afterwards, which has the browser buffer
  // from byte 0 first.
  const startSec = Math.max(0, (startMs || 0) / 1000);
  el.video.src = startSec > 0 ? `${url}#t=${startSec.toFixed(3)}` : url;

  const r = await waitForMetadata(() => hooks.onStatus("Buffering…"));
  hooks.onStatus(null);
  if (!r.ok) {
    resetEngines();
    return { ok: false, reason: r.reason };
  }

  // Correct only if the browser ignored the fragment.
  if (startMs > 0 && Math.abs(positionMs() - startMs) > 2000) await seekTo(startMs, { allowRebuild: false });
  applySubtitleState();
  hooks.onLoaded("direct");
  return { ok: true, engine: "direct" };
}

/**
 * Put the chosen subtitle on screen for a stream Plex is building, without
 * drawing it into the picture.
 *
 * An external text file is fetched directly. Anything else that is text is
 * streamed from the transcoder; if Plex never sends it, the stream is rebuilt
 * with the subtitle burned in, as Plex Web does.
 */
async function attachStreamSubtitles(endpoint, token, subStream, subtitlesUrl) {
  if (!prefs.subsOn || !subStream || state.current.builtBurnedIn) return;

  if (isSidecarText(subStream) && (await attachSidecarSubtitle(endpoint, token, subStream))) {
    applySubtitleState();
    return;
  }
  if (!subtitlesUrl || !canStreamSoftSubtitle(subStream)) return;

  const ratingKey = state.current.ratingKey;
  await startSoftSubtitles({
    url: subtitlesUrl,
    label: subStream.title || subStream.lang,
    lang: subStream.langCode,
    onFail: () => {
      markSoftSubtitleFailed(subStream);
      if (state.current.ratingKey !== ratingKey) return;
      showToast("warn", "Subtitles", "Plex would not send these subtitles as text, so they are being burned into the picture.", 7000);
      rebuildStream("Burning in subtitles");
    },
  });
  applySubtitleState();
}

/**
 * Negotiate a transcode and hand it to the player.
 *
 * Stops the session it is replacing first - leaving that out is what leaked a
 * live transcoder on the Plex server for every settings change.
 */
async function startStream({ endpoint, token, ratingKey, startMs, autoplay }) {
  const cur = state.current;
  // `startMs` may be a function, read just before the engine loads: negotiating
  // a transcode takes seconds, and a viewer following a playing host needs the
  // host's position at the end of that, not at the start.
  const resolveStart = () => Math.max(0, Math.floor((typeof startMs === "function" ? startMs() : startMs) || 0));

  const staleSession = cur.session;
  const staleEndpoint = cur.endpoint || endpoint;
  cur.session = null;

  const { audioStream, subStream } = selectedStreams();

  // Direct play: give the browser the original file. Only when it can play the
  // file with the chosen tracks, within the quality limit; otherwise Plex has to
  // build a stream.
  if (
    prefs.directPlay &&
    sourceFitsQuality(cur.meta?.source, prefs.qualityId) &&
    canBrowserDirectPlay(cur.meta?.source, audioStream, prefs.subsOn ? subStream : null, cur.streams?.audio || [])
  ) {
    await stopTranscodeSession(staleSession, staleEndpoint, token);

    cur.dashUrl = null;
    cur.hlsUrl = null;
    cur.prefs = { ...prefs };
    cur.builtBurnedIn = false;
    cur.decision = { videoDecision: "directplay", height: cur.meta.source.height, bitrateKbps: cur.meta.source.bitrateKbps };
    hooks.onStreamInfo(describeDecision(cur.decision));

    const directUrl = plexUrl(endpoint, cur.meta.source.partKey, token, { "X-Plex-Session-Identifier": cur.playbackSession });
    const direct = await loadDirectFile(directUrl, resolveStart());
    if (direct.ok) {
      if (prefs.subsOn && subStream) await attachSidecarSubtitle(endpoint, token, subStream);
      // Not awaited: play() does not settle until frames are actually playing,
      // and on a slow connection that kept the load "in flight" for many seconds.
      if (autoplay) el.video.play().catch(() => {});
      return direct;
    }
    logLine("warn", "direct play failed, transcoding instead:", direct.reason || "");
  }

  const built = await buildPlayable({
    endpoint,
    token,
    ratingKey,
    playbackSession: cur.playbackSession,
    mediaIndex: cur.meta?.source?.mediaIndex ?? 0,
    source: cur.meta?.source,
    prefs,
    audioStream,
    subStream,
    offsetMs: resolveStart(),
  });

  await stopTranscodeSession(staleSession, staleEndpoint, token);

  cur.session = built.session;
  cur.dashUrl = built.dash;
  cur.hlsUrl = built.hls;
  cur.prefs = { ...prefs };
  cur.decision = built.decision?.summary || null;
  cur.budgetKbps = built.budgetKbps || null;
  // Remember whether this stream has subtitles drawn into the picture. A later
  // subtitle change needs to know, and by then the track pick already points at
  // the *new* choice, so it cannot be worked out after the fact.
  cur.builtBurnedIn = !!(
    prefs.subsOn &&
    subStream &&
    (subtitleMode(subStream) === "burn" || String(cur.decision?.subtitleDecision || "").toLowerCase() === "burn")
  );

  // A real complaint from Plex; its routine "Conversion OK" no longer counts as one.
  if (built.decision && built.decision.ok === false && built.decision.reason) {
    showToast("warn", "Plex", built.decision.reason, 7000);
  }
  hooks.onStreamInfo(describeDecision(cur.decision));

  const loadStartMs = resolveStart();
  const res = await loadIntoPlayer(cur.dashUrl, cur.hlsUrl, token, loadStartMs);
  if (!res.ok) return res;

  await attachStreamSubtitles(endpoint, token, subStream, res.engine === "hls" ? built.hlsSubtitles : built.dashSubtitles);

  // The engines were told where to start; correct only if one ignored it
  // (native HLS has no start-position option).
  if (loadStartMs > 0 && Math.abs(positionMs() - loadStartMs) > 2000) {
    await seekTo(loadStartMs, { allowRebuild: false });
  }

  // Not awaited, as for direct play above.
  if (autoplay) el.video.play().catch(() => {});
  return res;
}

/**
 * Load a title from scratch.
 *
 * Metadata comes from Plex, never from a peer payload, so what is on screen is
 * what the server actually has.
 *
 * `startMs` is a position, or a function returning one that is read just before
 * the stream loads.
 */
export async function openMedia({ serverId, endpoint, token, serverName, ratingKey, startMs = 0, autoplay = true }) {
  // A new title supersedes any queued settings rebuild, and must not race one
  // that is still negotiating a transcode for the previous title.
  queued = null;
  if (inFlight) {
    try {
      await inFlight;
    } catch {}
  }

  const cur = state.current;

  // One Plex playback session per title. Reloading the same title (a sync
  // reload, say) keeps it; a different title ends the old one first rather than
  // leaving it on the server's "Now Playing" list until it times out.
  const sameTitle = cur.ratingKey === String(ratingKey) && cur.endpoint === endpoint;
  if (cur.playbackSession && !sameTitle) sendTimeline("stopped");
  const playbackSession = (sameTitle && cur.playbackSession) || uuid();

  const meta = await fetchMetadata(endpoint, token, ratingKey);
  const streams = await fetchStreams(endpoint, token, ratingKey).catch(() => ({ audio: [], subs: [], partId: null }));

  cur.serverId = String(serverId);
  cur.serverName = serverName || state.serverMap.get(String(serverId))?.name || null;
  cur.endpoint = endpoint;
  cur.ratingKey = String(ratingKey);
  cur.playbackSession = playbackSession;
  cur.meta = meta;
  cur.title = meta?.title || null;
  cur.streams = streams;
  cur.partId = streams?.partId || meta?.source?.partId || null;
  cur.markers = meta?.markers || [];

  // Default this title's track picks if the viewer has never chosen here.
  const pick = getTrackPick(ratingKey);
  if (!pick.audio && streams?.audio?.length) {
    const def = streams.audio.find((a) => a.selected) || streams.audio.find((a) => a.default) || streams.audio[0];
    if (def) setTrackPick(ratingKey, { audio: def.id });
  }
  if (prefs.subsOn && !pick.subs && streams?.subs?.length) {
    const def = streams.subs.find((s) => s.selected) || streams.subs.find((s) => s.default) || streams.subs[0];
    if (def) setTrackPick(ratingKey, { subs: def.id });
  }

  const { audioStream, subStream } = selectedStreams();
  if (cur.partId && (audioStream || subStream)) {
    try {
      await setPartStreams(endpoint, token, cur.partId, {
        audioStreamID: audioStream?.id ?? null,
        subtitleStreamID: prefs.subsOn && subStream ? subStream.id : 0,
      });
    } catch (e) {
      logLine("debug", "part stream selection failed; relying on transcode params", e?.message || String(e));
    }
  }

  const res = await startStream({ endpoint, token, ratingKey, startMs, autoplay });
  if (!res.ok) return res;

  hooks.onTracksChanged();
  beginWatchProgress();
  setMediaSessionMetadata(meta);
  return res;
}

// ----------------------------------------------------------------
// Watch progress
// ----------------------------------------------------------------

let timelineTimer = null;
export function beginWatchProgress() {
  stopTimelineLoop();
  timelineTimer = setInterval(() => {
    if (!el.video.paused && !el.video.ended) sendTimeline("playing");
  }, TIMELINE_INTERVAL_MS);
  startTranscodeKeepalive();
  sendTimeline(el.video.paused ? "paused" : "playing");
}

export function endWatchProgress(playState = "stopped") {
  sendTimeline(playState);
  stopTimelineLoop();
  stopTranscodeKeepalive();
}

function stopTimelineLoop() {
  if (timelineTimer) clearInterval(timelineTimer);
  timelineTimer = null;
}

export function sendTimeline(playState) {
  const cur = state.current;
  if (!cur.ratingKey || !cur.endpoint) return;
  const token = tokenForCurrent();
  if (!token) return;

  const dur = durationMs();
  // Reporting duration=0 makes Plex record nonsense progress.
  if (!dur && playState !== "stopped") return;

  reportTimeline(cur.endpoint, token, {
    ratingKey: cur.ratingKey,
    state: playState,
    timeMs: positionMs(),
    durationMs: dur,
    sessionId: cur.playbackSession,
  }).catch(() => {});
}

// ----------------------------------------------------------------
// OS media controls
// ----------------------------------------------------------------

function setMediaSessionMetadata(meta) {
  if (!("mediaSession" in navigator) || !meta) return;
  try {
    const isEpisode = meta.type === "episode";
    navigator.mediaSession.metadata = new MediaMetadata({
      title: meta.title || "Unknown",
      artist: isEpisode ? meta.grandparentTitle || "" : meta.year ? String(meta.year) : "",
      album: isEpisode ? meta.parentTitle || "" : "",
    });
  } catch {}
}

// ----------------------------------------------------------------
// Misc
// ----------------------------------------------------------------

export function stopPlayback() {
  endWatchProgress("stopped");
  stopTranscodeKeepalive();
  resetEngines();
  hooks.onStatus(null);
  hooks.onStreamInfo("");
}

/** The marker (intro/credits) covering an absolute position, if any. */
export function markerAt(absMs) {
  for (const m of state.current?.markers || []) {
    if (absMs >= m.startMs && absMs < m.endMs - 500) return m;
  }
  return null;
}

export function setPlaybackRate(rate) {
  const r = clamp(Number(rate) || 1, 0.25, 4);
  try {
    el.video.playbackRate = r;
  } catch {}
  return r;
}

/** Buffered ranges as absolute ms, for the scrub bar. */
export function bufferedRangesMs() {
  const out = [];
  try {
    const b = el.video.buffered;
    for (let i = 0; i < b.length; i++) {
      out.push({ startMs: timeBaseMs + b.start(i) * 1000, endMs: timeBaseMs + b.end(i) * 1000 });
    }
  } catch {}
  return out;
}

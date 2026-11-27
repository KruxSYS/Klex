// Server-clock estimation and client-side playback synchronisation.

import {
  CLOCK_PING_MS,
  CLOCK_SAMPLES_MAX,
  DRIFT_SEEK_MS,
  DRIFT_NUDGE_MS,
  NUDGE_MAX,
  TELEMETRY_MS,
  SEEK_COOLDOWN_MS,
  LOAD_COOLDOWN_MS,
  MIN_SYNC_APPLY_MS,
} from "./config.js?v=__ASSET_V__";
import { el } from "./dom.js?v=__ASSET_V__";
import { state, ratingKeyCache, wsOpen, isClient } from "./state.js?v=__ASSET_V__";
import { clamp, median } from "./util.js?v=__ASSET_V__";
import { logLine } from "./log.js?v=__ASSET_V__";
import { pickBestServerUri, resolveRatingKey, fetchMetadata } from "./plex-api.js?v=__ASSET_V__";
import { openMedia, positionMs, seekTo, isLoading, stopPlayback } from "./player.js?v=__ASSET_V__";

/** UI callbacks, so this module stays free of presentation. */
export const syncHooks = {
  onSyncState: () => {},   // (tone, text)
  onMediaChanged: () => {},// (meta)
  onProgress: () => {},    // ()
};

let sendFn = () => {};
export function setSender(fn) {
  sendFn = fn;
}

// ----------------------------------------------------------------
// Server clock
// ----------------------------------------------------------------
// The server reports a position correct at the instant it sends, so a viewer
// that plays it verbatim runs late by roughly half the round trip. Ping, keep a
// rolling median of offset and RTT, and aim at where the host will be when our
// frame is actually on screen.
//
// Medians, not averages: one queued packet or GC pause would otherwise drag the
// estimate around and make the drift correction chase it.

let clockTimer = null;
let clockWarmupTimer = null;

export function addClockSample(sentTs, serverTime) {
  const now = Date.now();
  const rtt = Math.max(0, now - sentTs);
  // Assume a symmetric path: the server's clock read serverTime at sentTs+rtt/2.
  const offset = serverTime - (sentTs + rtt / 2);

  state.clockSamples.push({ offset, rtt });
  if (state.clockSamples.length > CLOCK_SAMPLES_MAX) state.clockSamples.shift();

  // Prefer the low-RTT half: those samples are the least distorted.
  const byRtt = state.clockSamples.slice().sort((a, b) => a.rtt - b.rtt);
  const best = byRtt.slice(0, Math.max(1, Math.ceil(byRtt.length / 2)));

  state.clockOffsetMs = median(best.map((s) => s.offset));
  state.clockRttMs = median(best.map((s) => s.rtt));
}

export function resetClockEstimate() {
  state.clockSamples = [];
  state.clockOffsetMs = 0;
  state.clockRttMs = 0;
}

/** One-way server-to-client delay, capped so a bad estimate cannot cause a wild seek. */
function oneWayDelayMs() {
  return clamp(state.clockRttMs / 2, 0, 2000);
}

function sendClockPing() {
  if (!wsOpen()) return;
  sendFn({ t: "ping", ts: Date.now() });
}

export function startClockLoop() {
  stopClockLoop();
  sendClockPing();
  // A few quick samples up front so the first sync is already compensated.
  let burst = 0;
  clockWarmupTimer = setInterval(() => {
    sendClockPing();
    if (++burst >= 3) {
      clearInterval(clockWarmupTimer);
      clockWarmupTimer = null;
    }
  }, 400);
  clockTimer = setInterval(sendClockPing, CLOCK_PING_MS);
}

export function stopClockLoop() {
  if (clockTimer) clearInterval(clockTimer);
  clockTimer = null;
  if (clockWarmupTimer) clearInterval(clockWarmupTimer);
  clockWarmupTimer = null;
}

/**
 * Where the host is *right now*, as opposed to where it was when the server
 * built the message we are reacting to.
 */
export function projectedHostPos(posMs, playing, syncMsg) {
  const base = Number.isFinite(posMs) ? posMs : 0;
  if (!playing) return base;

  const stampServer = Number.isFinite(syncMsg?.hostClock)
    ? syncMsg.hostClock
    : Number.isFinite(syncMsg?.serverTime)
      ? syncMsg.serverTime
      : null;

  let age;
  if (stampServer != null) {
    const stampLocal = stampServer - state.clockOffsetMs;
    age = Date.now() - stampLocal;
  } else {
    age = oneWayDelayMs();
  }

  // Guard against a bad clock estimate producing an absurd projection.
  return base + clamp(age, 0, 5000);
}

/** Host position in absolute ms, for the scrub bar's drift marker. */
export function hostPositionMs() {
  if (state.wsRole === "host") return positionMs();
  if (state.hostState && Number.isFinite(state.hostState.posMs)) {
    return projectedHostPos(state.hostState.posMs, state.hostState.playing, state.lastSyncMsg);
  }
  return null;
}

// ----------------------------------------------------------------
// Applying host state
// ----------------------------------------------------------------

/**
 * The freshest host state for the title being applied, with the sync message it
 * arrived in. Position and timestamp have to come from the same message: an old
 * position projected with a new timestamp lands behind the host by however long
 * the caller spent waiting in between.
 */
function latestHost(hostState, syncMsg) {
  const live = state.hostState;
  if (live?.media && hostState?.media && String(live.media.id ?? "") === String(hostState.media.id ?? "")) {
    return { host: live, msg: state.lastSyncMsg || syncMsg };
  }
  return { host: hostState, msg: syncMsg };
}

let lastApplyAt = 0;
let lastHardSeekAt = 0;
// Catch-up seeks that followed each other closely - ones that are not working.
let catchUpStreak = 0;
let lastLoadAt = 0;
let ignoreDriftUntil = 0;
let lastLoadedKey = null;
let applyInFlight = null;
// When the last catch-up seek started, while it has not yet resumed playing.
let seekPendingSince = 0;
// How long the last catch-up seek took to play again, so the next one can aim ahead.
let lastSeekRecoveryMs = 0;

// A seek that has not resumed after this long is given up on, so a stuck one
// cannot switch drift correction off for good.
const SEEK_PENDING_MAX_MS = 20000;
// The furthest a catch-up seek aims ahead of the host.
const SEEK_LEAD_MAX_MS = 4000;
// A gap this large is the host jumping, not the viewer falling behind: it is
// followed at once, buffering or not, and does not count against the back-off.
const HOST_JUMP_MS = 30000;
// Catch-up seeks closer together than this count as not having worked, and
// each one doubles the wait before the next, up to the cap.
const CATCH_UP_WINDOW_MS = 60000;
const SEEK_BACKOFF_MAX_MS = 30000;
const SLOW_LINK_TEXT = "falling behind: try a lower quality";

export function resetSyncState() {
  lastApplyAt = 0;
  lastHardSeekAt = 0;
  catchUpStreak = 0;
  lastLoadAt = 0;
  ignoreDriftUntil = 0;
  seekPendingSince = 0;
  lastSeekRecoveryMs = 0;
  lastLoadedKey = null;
  state.lastResolveKey = null;
  state.lastResolved = null;
}

export function applySync(hostState, syncMsg) {
  if (applyInFlight) return applyInFlight;
  applyInFlight = applySyncInner(hostState, syncMsg)
    .catch((e) => logLine("error", "applySync failed", e?.message || String(e)))
    .finally(() => {
      applyInFlight = null;
    });
  return applyInFlight;
}

async function applySyncInner(hostState, syncMsg) {
  if (!isClient()) return;

  if (!hostState || !hostState.media) {
    syncHooks.onSyncState("idle", "host has nothing playing");
    if (state.current.ratingKey) {
      stopPlayback();
      state.current.ratingKey = null;
      state.current.meta = null;
      lastLoadedKey = null;
      syncHooks.onMediaChanged(null);
    }
    return;
  }

  const now = Date.now();
  if (now - lastApplyAt < MIN_SYNC_APPLY_MS) return;
  lastApplyAt = now;

  const serverId = hostState.source?.serverId ? String(hostState.source.serverId) : null;

  if (!state.plexToken) return syncHooks.onSyncState("bad", "sign in to Plex");
  if (state.serverMap.size === 0) return syncHooks.onSyncState("bad", "no Plex servers loaded");
  if (!serverId || !state.serverMap.has(serverId)) {
    return syncHooks.onSyncState("bad", "you do not have access to the host's server");
  }

  const server = state.serverMap.get(serverId);
  const endpoint = await pickBestServerUri(serverId);
  if (!endpoint) return syncHooks.onSyncState("bad", "cannot reach that Plex server");

  const token = server.token;

  // --- resolve the item on our server ---
  const m = hostState.media;
  const resolveKey = [serverId, m.id ?? "", m.guid ?? "", m.type ?? "", m.title ?? "", m.grandparentTitle ?? "", m.parentIndex ?? "", m.index ?? ""].join("|");

  let ratingKey = null;
  if (resolveKey === state.lastResolveKey && state.lastResolved) {
    ratingKey = state.lastResolved;
  } else {
    const cached = ratingKeyCache.get(resolveKey);
    if (cached) {
      ratingKey = cached;
    } else {
      try {
        ratingKey = await resolveRatingKey(endpoint, token, m);
        ratingKeyCache.put(resolveKey, ratingKey);
      } catch (e) {
        logLine("error", "could not resolve host media", e?.message || String(e), m);
        return syncHooks.onSyncState("bad", e?.message || "could not find that item");
      }
    }
    state.lastResolveKey = resolveKey;
    state.lastResolved = ratingKey;
  }
  if (!ratingKey) return syncHooks.onSyncState("bad", "could not find that item");

  // --- title, from Plex rather than from the peer ---
  //
  // The host payload is only ever a hint for *finding* the item. Displaying it
  // directly is how an episode whose parentIndex the relay dropped rendered as
  // "S??E??" - the corrected title was computed and then thrown away.
  const identity = `${serverId}|${endpoint}|${ratingKey}`;

  // A rebuild (a seek, a quality change) empties the player while it swaps
  // streams. Taking that for "nothing loaded" started a full load that waited for
  // the rebuild to finish and then threw it away.
  if (isLoading()) return syncHooks.onSyncState("loading", "loading…");

  const playerEmpty = !el.video.getAttribute("src") && el.video.readyState === 0;

  if (identity !== lastLoadedKey || playerEmpty) {
    if (now - lastLoadAt < LOAD_COOLDOWN_MS) return;
    lastLoadAt = now;
    lastLoadedKey = identity;

    syncHooks.onSyncState("loading", "loading…");

    try {
      const res = await openMedia({
        serverId,
        endpoint,
        token,
        serverName: server.name,
        ratingKey,
        // Read when the stream is about to load, not now: getting there takes
        // seconds, and a position taken here is that far behind the host.
        startMs: () => {
          const { host, msg } = latestHost(hostState, syncMsg);
          const target = projectedHostPos(host.posMs, host.playing, msg);
          return Number.isFinite(target) ? target : host.posMs || 0;
        },
        autoplay: !!hostState.playing,
      });

      syncHooks.onMediaChanged(state.current.meta);

      if (!res.ok) {
        lastLoadedKey = null;
        return syncHooks.onSyncState("bad", res.reason || "playback could not start");
      }
    } catch (e) {
      lastLoadedKey = null;
      logLine("error", "could not start host media", e?.message || String(e));
      return syncHooks.onSyncState("bad", e?.message || "playback could not start");
    }

    ignoreDriftUntil = Date.now() + 1200;
  } else if (!state.current.meta) {
    // Player already holds this item but we have no metadata for it yet.
    try {
      state.current.meta = await fetchMetadata(endpoint, token, ratingKey);
      syncHooks.onMediaChanged(state.current.meta);
    } catch {}
  }

  if (isLoading()) return syncHooks.onSyncState("loading", "loading…");

  // Act on the freshest state, not the possibly-stale one we were called with:
  // a load can take several seconds.
  const { host, msg } = latestHost(hostState, syncMsg);

  // play() is not awaited. While the viewer buffers it does not settle until
  // playback resumes, and waiting on it both held off every sync message for
  // that long and aimed the next catch-up seek at a position that old.
  if (host.playing) {
    if (el.video.paused) el.video.play().catch(() => {});
  } else if (!el.video.paused) {
    try {
      el.video.pause();
    } catch {}
  }

  applyDrift(host.posMs, host.playing, msg);
}

/**
 * Nudge or seek until local playback matches the host.
 *
 * Small drift is corrected by a slight playback-rate change, which is
 * imperceptible; only a large gap justifies a seek, and those are rate-limited
 * so a flapping estimate cannot cause repeated jumps.
 */
function applyDrift(hostPosMs, hostPlaying, syncMsg) {
  if (isLoading()) return;
  if (el.video.readyState < 1) return;

  const localMs = positionMs();
  if (!Number.isFinite(localMs)) return;

  // Aim at the projected position. Without this every viewer sits permanently
  // ~RTT/2 behind the host, and the nudge turns that constant offset into a
  // permanent playback-rate bias.
  const target = projectedHostPos(hostPosMs, hostPlaying, syncMsg);
  const drift = target - localMs;

  syncHooks.onProgress();

  const now = Date.now();

  // A catch-up seek that has not resumed yet. On a transcoded stream Plex
  // restarts the encode at the new position, which takes seconds; meanwhile the
  // position stands still and the drift looks worse every tick. Seeking again
  // from there restarted the transcode each time, so a transcoding viewer never
  // caught up and the picture only changed every ten seconds or so.
  if (seekPendingSince) {
    const stillLanding = el.video.seeking || el.video.readyState < 3;
    if (stillLanding && now - seekPendingSince < SEEK_PENDING_MAX_MS) {
      syncHooks.onSyncState("warn", "catching up");
      return;
    }
    if (!stillLanding) lastSeekRecoveryMs = now - seekPendingSince;
    seekPendingSince = 0;
    // Let playback run a moment before judging the drift again.
    ignoreDriftUntil = now + 1500;
  }

  if (now < ignoreDriftUntil) {
    syncHooks.onSyncState("good", "synced");
    return;
  }

  const hostJumped = Math.abs(drift) >= HOST_JUMP_MS;
  const slowLink = catchUpStreak >= 2;

  if (Math.abs(drift) >= DRIFT_SEEK_MS) {
    // Behind while still buffering: a forward seek throws away the segment being
    // downloaded and asks for one further on, so a viewer whose connection
    // cannot keep up never got to play anything. Play what is arriving.
    const buffering = hostPlaying && (el.video.seeking || el.video.readyState < 3);
    if (buffering && drift > 0 && !hostJumped) {
      el.video.playbackRate = 1.0;
      syncHooks.onSyncState("warn", slowLink ? SLOW_LINK_TEXT : "buffering");
      return;
    }

    // Seeks that keep following each other are not catching up; back off. Only
    // for a playing host: matching a paused one costs no race against the clock.
    const backOff = hostPlaying && !hostJumped;
    const cooldown = backOff ? Math.min(SEEK_BACKOFF_MAX_MS, SEEK_COOLDOWN_MS * 2 ** catchUpStreak) : SEEK_COOLDOWN_MS;

    if (now - lastHardSeekAt > cooldown) {
      if (backOff) {
        catchUpStreak = lastHardSeekAt && now - lastHardSeekAt < CATCH_UP_WINDOW_MS ? catchUpStreak + 1 : 0;
      }
      lastHardSeekAt = now;
      seekPendingSince = now;
      el.video.playbackRate = 1.0;
      // Catching up to a playing host, land where the host will be once the seek
      // has resumed, not where it was when the seek began - otherwise a transcode
      // is behind again the moment it starts playing.
      const lead = hostPlaying && drift > 0 ? Math.min(lastSeekRecoveryMs, SEEK_LEAD_MAX_MS) : 0;
      // Never a stream rebuild: Plex seeks within the running transcode, while a
      // rebuild discards the buffer and negotiates a new session, which on a slow
      // connection lands further behind than it started.
      seekTo(target + lead, { allowRebuild: false });
      syncHooks.onSyncState("warn", "catching up");
      return;
    }
  }

  if (hostPlaying && Math.abs(drift) >= DRIFT_NUDGE_MS) {
    const sign = drift > 0 ? 1 : -1;
    // Ramp to full strength by the hard-seek threshold, so the nudge is doing
    // as much work as it can right up to the point a seek takes over — drift
    // that lingers in this band is drift that never gets the chance to grow
    // into a seek that lands outside the buffered window and has to download
    // from scratch. While seeks are backed off, this is all that corrects drift.
    const mag = clamp(Math.abs(drift) / DRIFT_SEEK_MS, 0, 1);
    el.video.playbackRate = clamp(1.0 + sign * mag * NUDGE_MAX, 1 - NUDGE_MAX, 1 + NUDGE_MAX);
    syncHooks.onSyncState("warn", slowLink ? SLOW_LINK_TEXT : "adjusting");
    return;
  }

  el.video.playbackRate = 1.0;
  syncHooks.onSyncState("good", "synced");
}

export function applyRemoteControl(msg) {
  if (!msg?.action) return;
  const a = msg.action;
  if (a === "pause") el.video.pause();
  else if (a === "play") el.video.play().catch(() => {});
  else if (a === "seek" && Number.isFinite(msg.posMs)) seekTo(msg.posMs);
  else if (a === "stop") stopPlayback();
}

// ----------------------------------------------------------------
// Telemetry
// ----------------------------------------------------------------

let telemetryTimer = null;

export function startTelemetry() {
  stopTelemetry();
  telemetryTimer = setInterval(() => {
    if (!wsOpen() || !isClient() || !state.wsKey) return;

    let bufferedMs = 0;
    try {
      const b = el.video.buffered;
      if (b && b.length) bufferedMs = Math.floor(b.end(b.length - 1) * 1000);
    } catch {}

    const playing = !el.video.paused && !el.video.ended;
    const playbackState = el.video.ended ? "ended" : el.video.readyState < 2 ? "buffering" : playing ? "playing" : "paused";

    sendFn({ t: "clientState", posMs: positionMs(), bufferedMs, playing, playbackState });

    if (state.hostState && Date.now() - state.lastSyncAt > 4000) {
      syncHooks.onSyncState("bad", "no update from host");
    }
  }, TELEMETRY_MS);
}

export function stopTelemetry() {
  if (telemetryTimer) clearInterval(telemetryTimer);
  telemetryTimer = null;
}

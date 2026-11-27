// Playback preferences. Local to this browser; never synced to the room.

import { DEFAULT_PREFS, LS_PREFS, SUBTITLE_POSITIONS } from "./config.js?v=__ASSET_V__";

export let prefs = load();

function load() {
  try {
    const raw = localStorage.getItem(LS_PREFS);
    if (!raw) return { ...DEFAULT_PREFS, trackPicks: {} };
    const obj = JSON.parse(raw);
    const merged = { ...DEFAULT_PREFS, ...(obj && typeof obj === "object" ? obj : {}) };

    merged.qualityId = merged.qualityId || "auto";
    merged.subsOn = !!merged.subsOn;
    merged.directPlay = !!merged.directPlay;
    merged.muted = !!merged.muted;
    merged.volume = clamp01(merged.volume, 1);
    merged.playbackRate = Number.isFinite(merged.playbackRate) ? merged.playbackRate : 1;
    merged.subtitleSize = Number.isFinite(merged.subtitleSize) ? merged.subtitleSize : 100;
    if (!SUBTITLE_POSITIONS.some((p) => p.id === merged.subtitlePosition)) merged.subtitlePosition = DEFAULT_PREFS.subtitlePosition;
    merged.trackPicks = merged.trackPicks && typeof merged.trackPicks === "object" ? merged.trackPicks : {};

    // v3 stored a single global audioPick/subsPick. A stream id from one file is
    // meaningless on another, so those are dropped rather than migrated.
    delete merged.audioPick;
    delete merged.subsPick;

    return merged;
  } catch {
    return { ...DEFAULT_PREFS, trackPicks: {} };
  }
}

function clamp01(v, fallback) {
  const n = Number(v);
  if (!Number.isFinite(n)) return fallback;
  return Math.max(0, Math.min(1, n));
}

/** Merge a patch into prefs and persist. */
export function savePrefs(patch) {
  prefs = { ...prefs, ...(patch || {}) };
  try {
    localStorage.setItem(LS_PREFS, JSON.stringify(prefs));
  } catch {}
  return prefs;
}

// ----------------------------------------------------------------
// Per-title track selection
// ----------------------------------------------------------------
// Plex stream ids are per-file. Keying the choice by rating key means "English
// 5.1" on one film does not silently become a Japanese commentary track on the
// next, which is what a single global id used to do.

const MAX_TRACK_PICKS = 200;

export function getTrackPick(ratingKey) {
  if (!ratingKey) return { audio: null, subs: null };
  const rec = prefs.trackPicks?.[String(ratingKey)];
  return {
    audio: rec?.audio ? String(rec.audio) : null,
    subs: rec?.subs ? String(rec.subs) : null,
  };
}

export function setTrackPick(ratingKey, patch) {
  if (!ratingKey) return;
  const key = String(ratingKey);
  const picks = { ...(prefs.trackPicks || {}) };
  picks[key] = { ...(picks[key] || {}), ...patch, at: Date.now() };

  // Keep the map from growing without bound across a long-lived browser profile.
  const keys = Object.keys(picks);
  if (keys.length > MAX_TRACK_PICKS) {
    keys
      .sort((a, b) => (picks[a].at || 0) - (picks[b].at || 0))
      .slice(0, keys.length - MAX_TRACK_PICKS)
      .forEach((k) => delete picks[k]);
  }

  savePrefs({ trackPicks: picks });
}

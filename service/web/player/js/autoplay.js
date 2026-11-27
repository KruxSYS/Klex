// Host autoplay: skip intros and credits automatically, and roll on to the next
// episode with an "Up next" card that offers to start it early.
//
// Only the host (or someone watching alone) acts on these settings. Viewers
// follow whatever the host does, so they never skip or advance by themselves.

import { el, show, setText } from "./dom.js?v=__ASSET_V__";
import { state, isClient, tokenForCurrent } from "./state.js?v=__ASSET_V__";
import { prefs } from "./prefs.js?v=__ASSET_V__";
import { logLine, showToast } from "./log.js?v=__ASSET_V__";
import { clamp, episodeCode } from "./util.js?v=__ASSET_V__";
import { positionMs, durationMs, markerAt } from "./player.js?v=__ASSET_V__";
import { findNextEpisode, imageUrl } from "./plex-api.js?v=__ASSET_V__";
import { actions } from "./controls.js?v=__ASSET_V__";

export const autoplayHooks = {
  playNext: async () => {}, // (meta) -> Promise
};

// Without a credits marker, offer the next episode this close to the end.
const UP_NEXT_LEAD_MS = 30000;
// Look the next episode up a little before it is needed, so the card is ready.
const PREFETCH_LEAD_MS = 90000;

const ap = {
  key: null,          // rating key the state below belongs to
  next: undefined,    // undefined: not looked up yet · null: there is none · meta
  nextPromise: null,
  dismissed: false,   // viewer pressed Cancel on the card for this episode
  skipped: new Set(), // markers already auto-skipped, so seeking back into one is allowed
  advancing: false,
};

let cardKey = null;

export function initAutoplay() {
  el.video.addEventListener("timeupdate", tick);
  el.video.addEventListener("seeked", tick);
  el.video.addEventListener("ended", onEnded);
  el.video.addEventListener("emptied", () => renderCard(null));

  el.btnUpNextPlay.addEventListener("click", () => advance());
  el.btnUpNextCancel.addEventListener("click", () => {
    ap.dismissed = true;
    renderCard(null);
  });
}

/** Whether the Up next card is on screen (the skip-credits button gives way to it). */
export function upNextVisible() {
  return !el.upNext.hidden;
}

function acting() {
  return !isClient() && !!state.current?.ratingKey;
}

function isEpisode() {
  return state.current?.meta?.type === "episode";
}

function syncKey() {
  const key = state.current?.ratingKey || null;
  if (key === ap.key) return;
  ap.key = key;
  ap.next = undefined;
  ap.nextPromise = null;
  ap.dismissed = false;
  ap.skipped = new Set();
  renderCard(null);
}

/** The credits that run to the end of the episode, as opposed to a mid-show tag. */
function finalCredits(dur) {
  const credits = (state.current?.markers || []).filter((m) => m.type === "credits");
  if (!credits.length) return null;
  const flagged = credits.find((m) => m.final);
  if (flagged) return flagged;
  const last = credits.reduce((a, b) => (b.startMs > a.startMs ? b : a));
  return !dur || last.endMs >= dur - 120000 ? last : null;
}

function upNextStartMs(dur) {
  const fc = finalCredits(dur);
  if (fc) return fc.startMs;
  return dur ? Math.max(0, dur - UP_NEXT_LEAD_MS) : Infinity;
}

function tick() {
  syncKey();
  if (!acting() || ap.advancing) {
    renderCard(null);
    return;
  }

  const pos = positionMs();
  const dur = durationMs();

  const marker = markerAt(pos);
  if (marker) handleMarker(marker, dur);

  if (!isEpisode() || !prefs.autoPlayNext || ap.dismissed) {
    renderCard(null);
    return;
  }

  const start = upNextStartMs(dur);
  if (pos >= start - PREFETCH_LEAD_MS) ensureNext();

  if (pos >= start && ap.next) {
    renderCard(ap.next, dur > start ? (pos - start) / (dur - start) : 1);
    // A transcoded stream can stop a moment short of the reported duration
    // without firing `ended`, so treat the last second as the end.
    if (dur && pos >= dur - 1000 && !el.video.paused) advance();
  } else {
    renderCard(null);
  }
}

function handleMarker(m, dur) {
  const id = `${m.type}:${m.startMs}`;
  if (ap.skipped.has(id)) return;

  if (m.type === "intro" && prefs.autoSkipIntro) {
    ap.skipped.add(id);
    actions.seek(m.endMs);
    showToast("info", "Autoplay", "Skipped the intro", 2500);
    return;
  }

  if (m.type === "credits" && prefs.autoSkipCredits) {
    ap.skipped.add(id);
    const rollOn = m === finalCredits(dur) && isEpisode() && prefs.autoPlayNext && !ap.dismissed;
    if (!rollOn) {
      actions.seek(m.endMs);
      showToast("info", "Autoplay", "Skipped the credits", 2500);
      return;
    }
    const key = ap.key;
    ensureNext().then((next) => {
      if (ap.key !== key) return;
      if (next) advance();
      else actions.seek(m.endMs);
    });
  }
}

function ensureNext() {
  if (ap.next !== undefined) return Promise.resolve(ap.next);
  if (ap.nextPromise) return ap.nextPromise;

  const cur = state.current;
  const key = ap.key;
  ap.nextPromise = findNextEpisode(cur.endpoint, tokenForCurrent(), cur.meta)
    .catch((e) => {
      logLine("warn", "could not find the next episode", e?.message || String(e));
      return null;
    })
    .then((next) => {
      if (ap.key !== key) return null;
      ap.next = next || null;
      return ap.next;
    });
  return ap.nextPromise;
}

function onEnded() {
  syncKey();
  if (!acting() || !isEpisode() || !prefs.autoPlayNext || ap.dismissed) return;
  const key = ap.key;
  ensureNext().then((next) => {
    if (next && ap.key === key) advance();
  });
}

async function advance() {
  syncKey();
  const next = ap.next;
  if (!next || ap.advancing || !acting()) return;

  ap.advancing = true;
  renderCard(null);
  logLine("info", "autoplay: next episode", [episodeCode(next), next.title].filter(Boolean).join(" · "));
  try {
    await autoplayHooks.playNext(next);
  } catch (e) {
    logLine("warn", "autoplay failed", e?.message || String(e));
  } finally {
    ap.advancing = false;
  }
}

function renderCard(next, progress = 0) {
  if (!next) {
    if (!el.upNext.hidden) show(el.upNext, false);
    cardKey = null;
    return;
  }

  if (cardKey !== next.ratingKey) {
    cardKey = next.ratingKey;
    setText(el.upNextTitle, next.title || "Next episode");
    setText(el.upNextSub, [episodeCode(next), next.grandparentTitle].filter(Boolean).join(" · "));

    const cur = state.current;
    const path = next.thumb || next.parentThumb || next.grandparentThumb;
    const src = path && cur.endpoint ? imageUrl(cur.endpoint, tokenForCurrent(), path, 320, 180) : null;
    if (src) el.upNextArt.src = src;
    else el.upNextArt.removeAttribute("src");
    show(el.upNextArtWrap, !!src);
  }

  el.upNextBar.style.width = `${(clamp(progress, 0, 1) * 100).toFixed(1)}%`;
  show(el.upNext, true);
}

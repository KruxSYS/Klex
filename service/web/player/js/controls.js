// Custom video controls: scrub bar, transport, volume, fullscreen, PiP,
// keyboard shortcuts, and the auto-hide behaviour.
//
// Transport actions are routed through `actions` rather than applied directly,
// because a client must ask the host to move the room rather than moving only
// itself.

import { el, show, setText } from "./dom.js?v=__ASSET_V__";
import { state } from "./state.js?v=__ASSET_V__";
import { prefs, savePrefs } from "./prefs.js?v=__ASSET_V__";
import { clamp, msToClock } from "./util.js?v=__ASSET_V__";
import { positionMs, durationMs, bufferedRangesMs, markerAt, setPlaybackRate } from "./player.js?v=__ASSET_V__";
import { hostPositionMs } from "./sync.js?v=__ASSET_V__";

export const actions = {
  play: () => {},
  pause: () => {},
  seek: () => {},      // (absMs)
  seekBy: () => {},    // (deltaMs)
};

const IDLE_MS = 2600;
let idleTimer = null;
let scrubbing = false;
let scrubPreviewMs = null;
let rafHandle = null;

// ----------------------------------------------------------------
// Setup
// ----------------------------------------------------------------

export function initControls() {
  const v = el.video;

  // Restore per-viewer audio preferences.
  v.volume = clamp(prefs.volume ?? 1, 0, 1);
  v.muted = !!prefs.muted;
  el.volSlider.value = String(v.muted ? 0 : v.volume);
  renderVolumeIcon();
  updateSeekLabels();

  // --- transport ---
  el.btnPlayPause.addEventListener("click", togglePlay);
  el.centerPlay.addEventListener("click", togglePlay);
  el.btnSeekBack.addEventListener("click", () => actions.seekBy(-seekStepMs()));
  el.btnSeekFwd.addEventListener("click", () => actions.seekBy(seekStepMs()));

  // Clicking the picture toggles playback, as every video player does.
  v.addEventListener("click", (e) => {
    if (e.target !== v) return;
    togglePlay();
  });
  v.addEventListener("dblclick", (e) => {
    if (e.target !== v) return;
    toggleFullscreen();
  });

  // --- volume ---
  el.btnMute.addEventListener("click", () => {
    v.muted = !v.muted;
    savePrefs({ muted: v.muted });
    el.volSlider.value = String(v.muted ? 0 : v.volume);
    renderVolumeIcon();
  });
  el.volSlider.addEventListener("input", () => {
    const next = clamp(Number(el.volSlider.value), 0, 1);
    v.volume = next;
    v.muted = next === 0;
    savePrefs({ volume: next, muted: v.muted });
    renderVolumeIcon();
  });

  // --- theater / fullscreen / pip ---
  applyTheater(!!prefs.theater);
  el.btnTheater.addEventListener("click", toggleTheater);
  el.btnFullscreen.addEventListener("click", toggleFullscreen);
  document.addEventListener("fullscreenchange", renderFullscreenIcon);

  if (!document.pictureInPictureEnabled) {
    show(el.btnPip, false);
  } else {
    el.btnPip.addEventListener("click", async () => {
      try {
        if (document.pictureInPictureElement) await document.exitPictureInPicture();
        else await v.requestPictureInPicture();
      } catch {}
    });
  }

  // --- scrub bar ---
  wireScrub();

  // --- skip intro / credits ---
  el.btnSkipMarker.addEventListener("click", () => {
    const m = markerAt(positionMs());
    if (m) actions.seek(m.endMs);
  });

  // --- media element state ---
  for (const evt of ["play", "pause", "ended", "emptied"]) {
    v.addEventListener(evt, renderTransport);
  }
  v.addEventListener("waiting", () => setBuffering(true));
  v.addEventListener("playing", () => setBuffering(false));
  v.addEventListener("canplay", () => setBuffering(false));
  v.addEventListener("stalled", () => setBuffering(true));

  // --- auto-hide ---
  const wake = () => wakeControls();
  el.playerShell.addEventListener("pointermove", wake);
  el.playerShell.addEventListener("pointerdown", wake);
  el.playerShell.addEventListener("focusin", wake);
  el.playerShell.addEventListener("pointerleave", () => {
    if (!v.paused) goIdle();
  });

  // --- keyboard ---
  document.addEventListener("keydown", onKeyDown);

  // --- OS media keys ---
  if ("mediaSession" in navigator) {
    try {
      navigator.mediaSession.setActionHandler("play", () => actions.play());
      navigator.mediaSession.setActionHandler("pause", () => actions.pause());
      navigator.mediaSession.setActionHandler("seekbackward", () => actions.seekBy(-seekStepMs()));
      navigator.mediaSession.setActionHandler("seekforward", () => actions.seekBy(seekStepMs()));
    } catch {}
  }

  startRenderLoop();
  renderTransport();
}

function seekStepMs() {
  return 10000;
}

function updateSeekLabels() {
  const s = Math.round(seekStepMs() / 1000);
  setText(el.seekBackLabel, String(s));
  setText(el.seekFwdLabel, String(s));
  el.btnSeekBack.setAttribute("aria-label", `Back ${s} seconds`);
  el.btnSeekFwd.setAttribute("aria-label", `Forward ${s} seconds`);
}

function togglePlay() {
  if (el.video.paused || el.video.ended) actions.play();
  else actions.pause();
}

function toggleTheater() {
  applyTheater(!el.shell.classList.contains("is-theater"));
  savePrefs({ theater: el.shell.classList.contains("is-theater") });
}

// Expanded layout: the video takes the full width and the dock (library, rooms,
// chat) drops beneath it instead of sitting in a side column.
function applyTheater(on) {
  el.shell.classList.toggle("is-theater", on);
  el.btnTheater.querySelector(".ic-theaterOn").toggleAttribute("hidden", on);
  el.btnTheater.querySelector(".ic-theaterOff").toggleAttribute("hidden", !on);
  el.btnTheater.setAttribute("aria-pressed", String(on));
  el.btnTheater.setAttribute("aria-label", on ? "Default player size" : "Expand player");
}

async function toggleFullscreen() {
  try {
    if (document.fullscreenElement) await document.exitFullscreen();
    else await el.playerShell.requestFullscreen();
  } catch {}
}

// ----------------------------------------------------------------
// Scrub bar
// ----------------------------------------------------------------

function scrubRatioFromEvent(e) {
  const rect = el.scrub.getBoundingClientRect();
  if (!rect.width) return 0;
  return clamp((e.clientX - rect.left) / rect.width, 0, 1);
}

function wireScrub() {
  const onMove = (e) => {
    const dur = durationMs();
    if (!dur) return;
    const ms = scrubRatioFromEvent(e) * dur;
    scrubPreviewMs = ms;
    showTip(ms, e);
    if (scrubbing) renderScrub();
  };

  el.scrub.addEventListener("pointermove", (e) => {
    if (!scrubbing) {
      const dur = durationMs();
      if (dur) showTip(scrubRatioFromEvent(e) * dur, e);
    }
    onMove(e);
  });

  el.scrub.addEventListener("pointerleave", () => {
    if (!scrubbing) {
      scrubPreviewMs = null;
      show(el.scrubTip, false);
    }
  });

  el.scrub.addEventListener("pointerdown", (e) => {
    const dur = durationMs();
    if (!dur) return;
    scrubbing = true;
    el.scrub.setPointerCapture?.(e.pointerId);
    el.playerShell.dataset.scrubbing = "true";
    onMove(e);
  });

  const finish = (e) => {
    if (!scrubbing) return;
    scrubbing = false;
    el.playerShell.dataset.scrubbing = "false";
    try {
      el.scrub.releasePointerCapture?.(e.pointerId);
    } catch {}
    if (scrubPreviewMs != null) actions.seek(scrubPreviewMs);
    scrubPreviewMs = null;
    show(el.scrubTip, false);
  };
  el.scrub.addEventListener("pointerup", finish);
  el.scrub.addEventListener("pointercancel", finish);

  // Keyboard access on the slider itself.
  el.scrub.addEventListener("keydown", (e) => {
    const dur = durationMs();
    if (!dur) return;
    const step = e.shiftKey ? 60000 : 10000;
    if (e.key === "ArrowLeft") {
      e.preventDefault();
      actions.seekBy(-step);
    } else if (e.key === "ArrowRight") {
      e.preventDefault();
      actions.seekBy(step);
    } else if (e.key === "Home") {
      e.preventDefault();
      actions.seek(0);
    } else if (e.key === "End") {
      e.preventDefault();
      actions.seek(Math.max(0, dur - 5000));
    }
  });
}

function showTip(ms, e) {
  setText(el.scrubTip, msToClock(ms));
  const rect = el.scrub.getBoundingClientRect();
  const x = clamp(e.clientX - rect.left, 0, rect.width);
  el.scrubTip.style.left = `${x}px`;
  show(el.scrubTip, true);
}

// ----------------------------------------------------------------
// Render loop
// ----------------------------------------------------------------

function startRenderLoop() {
  const tick = () => {
    renderScrub();
    rafHandle = requestAnimationFrame(tick);
  };
  if (rafHandle) cancelAnimationFrame(rafHandle);
  rafHandle = requestAnimationFrame(tick);
}

export function renderScrub() {
  const dur = durationMs();
  const pos = scrubbing && scrubPreviewMs != null ? scrubPreviewMs : positionMs();

  setText(el.timeCurrent, msToClock(pos));
  setText(el.timeDuration, dur ? msToClock(dur) : "0:00");

  if (!dur) {
    el.scrubPlayed.style.width = "0%";
    el.scrubBuffered.style.width = "0%";
    el.scrubHandle.style.left = "0%";
    show(el.scrubHost, false);
    return;
  }

  const pct = clamp((pos / dur) * 100, 0, 100);
  el.scrubPlayed.style.width = `${pct}%`;
  el.scrubHandle.style.left = `${pct}%`;

  el.scrub.setAttribute("aria-valuemax", String(Math.round(dur / 1000)));
  el.scrub.setAttribute("aria-valuenow", String(Math.round(pos / 1000)));
  el.scrub.setAttribute("aria-valuetext", `${msToClock(pos)} of ${msToClock(dur)}`);

  // Buffered: the range covering the playhead is the one that matters.
  const ranges = bufferedRangesMs();
  const active = ranges.find((r) => pos >= r.startMs - 500 && pos <= r.endMs + 500) || ranges[ranges.length - 1];
  if (active) {
    const bStart = clamp((active.startMs / dur) * 100, 0, 100);
    const bEnd = clamp((active.endMs / dur) * 100, 0, 100);
    el.scrubBuffered.style.left = `${bStart}%`;
    el.scrubBuffered.style.width = `${Math.max(0, bEnd - bStart)}%`;
  } else {
    el.scrubBuffered.style.width = "0%";
  }

  // Host marker: this is a watch-along player, so seeing your own drift matters.
  const hostMs = state.wsRole === "client" ? hostPositionMs() : null;
  if (hostMs != null && Math.abs(hostMs - pos) > 400) {
    el.scrubHost.style.left = `${clamp((hostMs / dur) * 100, 0, 100)}%`;
    el.scrubHost.title = `Host is at ${msToClock(hostMs)}`;
    show(el.scrubHost, true);
  } else {
    show(el.scrubHost, false);
  }

  renderMarkerButton(pos);
}

function renderMarkerButton(pos) {
  const m = markerAt(pos);
  // The Up next card offers "Play now" in place of skipping the credits.
  if (!m || (m.type === "credits" && !el.upNext.hidden)) {
    show(el.btnSkipMarker, false);
    return;
  }
  setText(el.btnSkipMarker, m.type === "credits" ? "Skip credits" : "Skip intro");
  show(el.btnSkipMarker, true);
}

export function renderTransport() {
  const playing = !el.video.paused && !el.video.ended;

  el.btnPlayPause.querySelector(".ic-play").toggleAttribute("hidden", playing);
  el.btnPlayPause.querySelector(".ic-pause").toggleAttribute("hidden", !playing);
  el.btnPlayPause.setAttribute("aria-label", playing ? "Pause" : "Play");

  const empty = el.playerShell.dataset.state === "empty";
  show(el.centerPlay, !playing && !empty);

  if (playing) goIdleSoon();
  else wakeControls();
}

function renderVolumeIcon() {
  const muted = el.video.muted || el.video.volume === 0;
  el.btnMute.querySelector(".ic-vol").toggleAttribute("hidden", muted);
  el.btnMute.querySelector(".ic-muted").toggleAttribute("hidden", !muted);
  el.btnMute.setAttribute("aria-label", muted ? "Unmute" : "Mute");
}

function renderFullscreenIcon() {
  const on = !!document.fullscreenElement;
  el.btnFullscreen.querySelector(".ic-fsEnter").toggleAttribute("hidden", on);
  el.btnFullscreen.querySelector(".ic-fsExit").toggleAttribute("hidden", !on);
  el.btnFullscreen.setAttribute("aria-label", on ? "Exit fullscreen" : "Fullscreen");
}

function setBuffering(on) {
  show(el.playerSpinner, !!on && el.playerShell.dataset.state !== "empty");
}

// ----------------------------------------------------------------
// Auto-hide
// ----------------------------------------------------------------

export function wakeControls() {
  el.playerShell.dataset.idle = "false";
  if (idleTimer) clearTimeout(idleTimer);
  if (!el.video.paused) goIdleSoon();
}

function goIdleSoon() {
  if (idleTimer) clearTimeout(idleTimer);
  idleTimer = setTimeout(goIdle, IDLE_MS);
}

function goIdle() {
  // Never hide while a menu is open or the viewer is mid-scrub.
  if (scrubbing) return;
  if (!el.settingsMenu.hidden) return;
  // Only keyboard focus keeps the controls up; a mouse click (e.g. on the
  // fullscreen button) leaves focus on the button but shouldn't pin them.
  const a = document.activeElement;
  if (el.playerShell.contains(a) && a !== el.video && a.matches(":focus-visible")) return;
  el.playerShell.dataset.idle = "true";
}

// ----------------------------------------------------------------
// Keyboard
// ----------------------------------------------------------------

function typingInField(target) {
  const t = target;
  if (!t) return false;
  const tag = String(t.tagName || "").toLowerCase();
  return tag === "input" || tag === "textarea" || tag === "select" || t.isContentEditable;
}

function onKeyDown(e) {
  if (typingInField(e.target)) return;
  if (e.metaKey || e.ctrlKey || e.altKey) return;
  if (!el.playerShell.isConnected) return; // no player in the page (not in a room)
  if (el.playerShell.dataset.state === "empty") return;

  const k = e.key;

  switch (k) {
    case " ":
    case "k":
    case "K":
      e.preventDefault();
      togglePlay();
      break;
    case "ArrowLeft":
      e.preventDefault();
      actions.seekBy(-(e.shiftKey ? 60000 : 10000));
      break;
    case "ArrowRight":
      e.preventDefault();
      actions.seekBy(e.shiftKey ? 60000 : 10000);
      break;
    case "j":
    case "J":
      e.preventDefault();
      actions.seekBy(-30000);
      break;
    case "l":
    case "L":
      e.preventDefault();
      actions.seekBy(30000);
      break;
    case "ArrowUp":
      e.preventDefault();
      nudgeVolume(0.05);
      break;
    case "ArrowDown":
      e.preventDefault();
      nudgeVolume(-0.05);
      break;
    case "m":
    case "M":
      e.preventDefault();
      el.btnMute.click();
      break;
    case "f":
    case "F":
      e.preventDefault();
      toggleFullscreen();
      break;
    case "t":
    case "T":
      e.preventDefault();
      toggleTheater();
      break;
    case "c":
    case "C":
      e.preventDefault();
      el.playerShell.dispatchEvent(new CustomEvent("klex:toggleSubs"));
      break;
    case "Escape":
      if (!el.settingsMenu.hidden) {
        e.preventDefault();
        el.playerShell.dispatchEvent(new CustomEvent("klex:closeMenu"));
      }
      break;
    default:
      if (k >= "0" && k <= "9") {
        const dur = durationMs();
        if (dur) {
          e.preventDefault();
          actions.seek((Number(k) / 10) * dur);
        }
      }
      return;
  }
  wakeControls();
}

function nudgeVolume(delta) {
  const next = clamp((el.video.volume || 0) + delta, 0, 1);
  el.video.volume = next;
  el.video.muted = next === 0;
  el.volSlider.value = String(next);
  savePrefs({ volume: next, muted: el.video.muted });
  renderVolumeIcon();
}

/** Speed applies locally; while syncing, the sync engine owns playbackRate. */
export function applyStoredPlaybackRate() {
  if (state.wsRole === "client") return;
  setPlaybackRate(prefs.playbackRate || 1);
}

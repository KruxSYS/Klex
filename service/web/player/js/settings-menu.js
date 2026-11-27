// The ⚙ popover: quality, audio, subtitles, speed, direct play.
//
// Quality is built from what the file actually is, so a 1080p source never
// offers a 4K tier.

import { QUALITY_TIERS, QUALITY_PRESETS, getQualityById, SUBTITLE_POSITIONS, SUBTITLE_SIZES } from "./config.js?v=__ASSET_V__";
import { layoutSubtitles } from "./subtitle-overlay.js?v=__ASSET_V__";
import { el, show, setText } from "./dom.js?v=__ASSET_V__";
import { state, tokenForCurrent } from "./state.js?v=__ASSET_V__";
import { prefs, savePrefs, getTrackPick, setTrackPick } from "./prefs.js?v=__ASSET_V__";
import { escapeHtml, formatBitrate, resolutionLabel, resolutionClass } from "./util.js?v=__ASSET_V__";
import { showToast } from "./log.js?v=__ASSET_V__";
import {
  rebuildStream,
  selectedStreams,
  attachSidecarSubtitle,
  applySubtitleState,
  setPlaybackRate,
  hasSidecarTrack,
} from "./player.js?v=__ASSET_V__";
import { subtitleMode, isSidecarText } from "./transcode.js?v=__ASSET_V__";

const SPEEDS = [0.5, 0.75, 1, 1.25, 1.5, 2];

let open = false;

export function initSettingsMenu() {
  el.btnSettings.addEventListener("click", (e) => {
    e.stopPropagation();
    toggleMenu();
  });

  el.settingsMenu.addEventListener("click", (e) => {
    const nav = e.target.closest("[data-goto]");
    if (nav) {
      e.stopPropagation();
      gotoPane(nav.dataset.goto);
    }
  });

  el.btnQualityAdvanced.addEventListener("click", (e) => {
    e.stopPropagation();
    gotoPane("qualityAdvanced");
  });

  el.mrDirectPlay.addEventListener("click", async (e) => {
    e.stopPropagation();
    const next = !prefs.directPlay;
    savePrefs({ directPlay: next });
    renderRootValues();
    showToast(
      "info",
      "Direct play",
      next
        ? "On — plays the original file when your browser can open it. Otherwise Plex streams it, copying the video untouched where possible."
        : "Off — Plex always builds the stream, copying the video untouched where possible.",
      5000
    );
    if (state.current.ratingKey) await rebuildStream(next ? "Direct play on" : "Direct play off");
  });

  const autoplayToggles = [
    [el.mrAutoNext, "autoPlayNext"],
    [el.mrSkipIntro, "autoSkipIntro"],
    [el.mrSkipCredits, "autoSkipCredits"],
  ];
  for (const [node, key] of autoplayToggles) {
    node.addEventListener("click", (e) => {
      e.stopPropagation();
      savePrefs({ [key]: !prefs[key] });
      renderRootValues();
    });
  }

  // Close on outside click / Escape.
  document.addEventListener("click", (e) => {
    if (!open) return;
    if (el.settingsMenu.contains(e.target) || el.btnSettings.contains(e.target)) return;
    closeMenu();
  });
  el.playerShell.addEventListener("krex:closeMenu", closeMenu);
  el.playerShell.addEventListener("krex:toggleSubs", () => toggleSubtitles());

  renderAll();
}

export function toggleMenu() {
  if (open) closeMenu();
  else openMenu();
}

export function openMenu() {
  renderAll();
  show(el.settingsMenu, true);
  el.btnSettings.setAttribute("aria-expanded", "true");
  open = true;
  gotoPane("root");
}

export function closeMenu() {
  show(el.settingsMenu, false);
  el.btnSettings.setAttribute("aria-expanded", "false");
  open = false;
}

function gotoPane(name) {
  for (const pane of el.settingsMenu.querySelectorAll(".menu__pane")) {
    pane.hidden = pane.dataset.pane !== name;
  }
}

// ----------------------------------------------------------------
// Rendering
// ----------------------------------------------------------------

export function renderAll() {
  renderRootValues();
  renderQuality();
  renderAudio();
  renderSubs();
  renderSubsStyle();
  renderSpeed();
}

function renderRootValues() {
  const q = getQualityById(prefs.qualityId);
  setText(el.mvQuality, q?.label || "Auto");

  const { audioStream, subStream } = selectedStreams();
  setText(el.mvAudio, audioStream ? audioLabel(audioStream) : "—");
  setText(el.mvSubs, prefs.subsOn && subStream ? subsLabel(subStream) : "Off");
  setText(el.mvSubsStyle, `${subtitlePosition().label} · ${prefs.subtitleSize || 100}%`);
  setText(el.mvSpeed, `${prefs.playbackRate || 1}x`);

  el.mrDirectPlay.setAttribute("aria-checked", prefs.directPlay ? "true" : "false");
  el.mrDirectPlay.classList.toggle("is-on", !!prefs.directPlay);

  // Autoplay is the host's call; viewers follow whatever the host does.
  show(el.mrAutoplayRow, state.wsRole !== "client");
  const skipping = prefs.autoSkipIntro || prefs.autoSkipCredits;
  setText(el.mvAutoplay, prefs.autoPlayNext ? (skipping ? "On · skipping" : "On") : skipping ? "Skipping" : "Off");
  for (const [node, on] of [
    [el.mrAutoNext, prefs.autoPlayNext],
    [el.mrSkipIntro, prefs.autoSkipIntro],
    [el.mrSkipCredits, prefs.autoSkipCredits],
  ]) {
    node.setAttribute("aria-checked", on ? "true" : "false");
    node.classList.toggle("is-on", !!on);
  }

  // Speed is a local preference, but the sync engine owns playbackRate while a
  // client is following a host, so say so rather than appearing broken.
  show(el.speedHint, state.wsRole === "client");
}

function optionRow(label, sub, selected, onPick, extra = "") {
  const b = document.createElement("button");
  b.type = "button";
  b.className = `menu__opt${selected ? " is-selected" : ""}`;
  b.setAttribute("role", "menuitemradio");
  b.setAttribute("aria-checked", selected ? "true" : "false");
  b.innerHTML = `
    <span class="menu__optCheck" aria-hidden="true">${selected ? "✓" : ""}</span>
    <span class="menu__optText">
      <span class="menu__optLabel">${escapeHtml(label)}</span>
      ${sub ? `<span class="menu__optSub">${escapeHtml(sub)}</span>` : ""}
    </span>
    ${extra}
  `;
  b.addEventListener("click", (e) => {
    e.stopPropagation();
    onPick();
  });
  return b;
}

// ---- quality ----

function sourceInfo() {
  const src = state.current?.meta?.source;
  if (!src) return null;
  return {
    height: src.height,
    width: src.width,
    bitrateKbps: src.bitrateKbps,
    tier: resolutionClass(src.height, src.width),
    label: [resolutionLabel(src.height, src.width), formatBitrate(src.bitrateKbps)].filter(Boolean).join(" · "),
  };
}

function renderQuality() {
  el.qualityList.innerHTML = "";
  const src = sourceInfo();

  // Offering a tier larger than the source is meaningless: Plex will not upscale
  // and the viewer just pays for a pointless transcode. Compare resolution
  // classes, not raw heights: a 3832x2152 or 3840x1600 file is 4K, and comparing
  // its height against 2160 is what hid every 4K option.
  const tiers = QUALITY_TIERS.filter((t) => {
    if (!t.height) return true;
    if (!src?.tier) return true;
    return t.height <= src.tier;
  });

  // A re-encode gets the smallest budget that keeps its resolution, found when
  // the stream is built; show it against the option in use.
  const budgetKbps = state.current?.budgetKbps;

  for (const t of tiers) {
    const sub =
      budgetKbps && prefs.qualityId === t.id
        ? `Re-encoded at ${formatBitrate(budgetKbps)} for this file`
        : t.id === "original" && src?.label
          ? src.label
          : t.note;
    el.qualityList.appendChild(
      optionRow(t.label, sub, prefs.qualityId === t.id, () => pickQuality(t.id))
    );
  }

  el.qualityAdvancedList.innerHTML = "";
  const advanced = QUALITY_PRESETS.filter((p) => !p.height || !src?.tier || p.height <= src.tier);
  for (const p of advanced) {
    el.qualityAdvancedList.appendChild(
      optionRow(
        p.label,
        "",
        prefs.qualityId === p.id,
        () => pickQuality(p.id)
      )
    );
  }
}

async function pickQuality(id) {
  if (prefs.qualityId === id) return closeMenu();
  savePrefs({ qualityId: id });
  renderQuality();
  renderRootValues();
  closeMenu();
  if (state.current.ratingKey) await rebuildStream("Changing quality");
}

// ---- audio ----

function audioLabel(s) {
  const bits = [];
  if (s.title) bits.push(s.title);
  else if (s.lang) bits.push(s.lang);
  if (s.channels) bits.push(channelName(s.channels));
  if (s.codec) bits.push(s.codec.toUpperCase());
  return bits.filter(Boolean).join(" · ") || `Audio ${s.id}`;
}

function channelName(ch) {
  if (ch === 1) return "Mono";
  if (ch === 2) return "Stereo";
  if (ch === 6) return "5.1";
  if (ch === 8) return "7.1";
  return `${ch}ch`;
}

function renderAudio() {
  el.audioList.innerHTML = "";
  const streams = state.current?.streams?.audio || [];

  if (!streams.length) {
    el.audioList.innerHTML = `<p class="menu__empty">No audio tracks reported.</p>`;
    return;
  }

  const pick = getTrackPick(state.current.ratingKey);
  const { audioStream } = selectedStreams();

  // Group by language so a disc with a dozen tracks is still readable.
  const groups = new Map();
  for (const s of streams) {
    const key = s.lang || "Other";
    if (!groups.has(key)) groups.set(key, []);
    groups.get(key).push(s);
  }

  for (const [lang, list] of groups) {
    if (groups.size > 1) {
      const h = document.createElement("div");
      h.className = "menu__group";
      h.textContent = lang;
      el.audioList.appendChild(h);
    }
    for (const s of list) {
      const selected = audioStream?.id === s.id || pick.audio === s.id;
      const badge = s.default ? `<span class="menu__tag">default</span>` : "";
      el.audioList.appendChild(
        optionRow(audioLabel(s), "", selected, () => pickAudio(s), badge)
      );
    }
  }
}

async function pickAudio(stream) {
  setTrackPick(state.current.ratingKey, { audio: stream.id });
  renderAudio();
  renderRootValues();
  closeMenu();
  // Audio always needs a new transcode: it is baked into the stream.
  if (state.current.ratingKey) await rebuildStream("Changing audio");
}

// ---- subtitles ----

function subsLabel(s) {
  const bits = [];
  if (s.title) bits.push(s.title);
  else if (s.lang) bits.push(s.lang);
  if (s.forced) bits.push("forced");
  if (s.hearingImpaired) bits.push("SDH");
  return bits.filter(Boolean).join(" · ") || `Subtitles ${s.id}`;
}

function renderSubs() {
  el.subsList.innerHTML = "";
  const streams = state.current?.streams?.subs || [];

  el.subsList.appendChild(optionRow("Off", "", !prefs.subsOn, () => pickSubs(null)));

  if (!streams.length) {
    const p = document.createElement("p");
    p.className = "menu__empty";
    p.textContent = "This file has no subtitle tracks.";
    el.subsList.appendChild(p);
    return;
  }

  const { subStream } = selectedStreams();

  for (const s of streams) {
    const selected = prefs.subsOn && subStream?.id === s.id;
    // Say up front when a choice will restart the stream, so the pause that
    // follows reads as expected rather than as a fault.
    const instant = isSidecarText(s);
    const burns = subtitleMode(s) === "burn";
    const note = instant ? "instant" : burns ? "burned in · restarts stream" : "restarts stream";
    el.subsList.appendChild(
      optionRow(subsLabel(s), note, selected, () => pickSubs(s))
    );
  }
}

async function pickSubs(stream) {
  const cur = state.current;

  if (!stream) {
    savePrefs({ subsOn: false });
    setTrackPick(cur.ratingKey, { subs: null });
    applySubtitleState();
    renderSubs();
    renderRootValues();
    closeMenu();
    // Turning subtitles off only needs a rebuild if they were burned into the
    // picture; a soft or sidecar track just stops being displayed.
    if (cur.ratingKey && wasBurnedIn()) await rebuildStream("Turning subtitles off");
    return;
  }

  savePrefs({ subsOn: true });
  setTrackPick(cur.ratingKey, { subs: stream.id });
  renderSubs();
  renderRootValues();
  closeMenu();

  if (!cur.ratingKey) return;

  // A sidecar text subtitle can be attached as a <track> with no transcode at
  // all - instant, and with no way to fail playback.
  if (isSidecarText(stream)) {
    const token = tokenForCurrent();
    const ok = await attachSidecarSubtitle(cur.endpoint, token, stream);
    if (ok) {
      applySubtitleState();
      if (!wasBurnedIn()) return;
    }
  }

  await rebuildStream("Changing subtitles");
}

/**
 * Whether the *running* stream has subtitles drawn into the picture.
 *
 * Read from what the stream was built with: by the time this is asked the track
 * pick already names the new choice, so looking it up would answer for the wrong
 * subtitle and leave an old burned-in track on screen.
 */
function wasBurnedIn() {
  return !!state.current?.builtBurnedIn;
}

export async function toggleSubtitles() {
  const streams = state.current?.streams?.subs || [];
  if (prefs.subsOn) return pickSubs(null);
  if (!streams.length) {
    showToast("info", "Subtitles", "This file has no subtitle tracks.", 3500);
    return;
  }
  const pick = getTrackPick(state.current.ratingKey);
  const target = streams.find((s) => s.id === pick.subs) || streams.find((s) => s.default) || streams[0];
  return pickSubs(target);
}

// ---- subtitle position & size ----

function subtitlePosition() {
  return SUBTITLE_POSITIONS.find((p) => p.id === prefs.subtitlePosition) || SUBTITLE_POSITIONS.find((p) => p.id === "bottom");
}

function renderSubsStyle() {
  el.subsStyleList.innerHTML = "";
  const group = (text) => {
    const g = document.createElement("div");
    g.className = "menu__group";
    g.textContent = text;
    el.subsStyleList.appendChild(g);
  };

  group("Position");
  const current = subtitlePosition();
  for (const p of SUBTITLE_POSITIONS) {
    el.subsStyleList.appendChild(
      optionRow(p.label, p.note || "", current.id === p.id, () => pickSubsStyle({ subtitlePosition: p.id }))
    );
  }

  group("Size");
  for (const size of SUBTITLE_SIZES) {
    el.subsStyleList.appendChild(
      optionRow(`${size}%`, size === 100 ? "Default" : "", (prefs.subtitleSize || 100) === size, () =>
        pickSubsStyle({ subtitleSize: size })
      )
    );
  }
}

// The menu stays open, so the change can be judged on screen straight away.
function pickSubsStyle(patch) {
  const scroll = el.subsStyleList.scrollTop;
  savePrefs(patch);
  layoutSubtitles();
  renderSubsStyle();
  renderRootValues();
  el.subsStyleList.scrollTop = scroll;
}

// ---- speed ----

function renderSpeed() {
  el.speedList.innerHTML = "";
  for (const s of SPEEDS) {
    el.speedList.appendChild(
      optionRow(s === 1 ? "Normal" : `${s}x`, "", (prefs.playbackRate || 1) === s, () => {
        savePrefs({ playbackRate: s });
        if (state.wsRole !== "client") setPlaybackRate(s);
        renderSpeed();
        renderRootValues();
        closeMenu();
      })
    );
  }
}

/** Called when a new title loads and the track lists change. */
export function onTracksChanged() {
  if (!hasSidecarTrack()) applySubtitleState();
  renderAll();
}

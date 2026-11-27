// Draws text subtitles over the picture ourselves, so they can be placed where
// the viewer wants them.
//
// The browser's own cue rendering cannot be positioned consistently (every
// browser lays cues out its own way), stays inside the picture on letterboxed
// films, and sits under the control bar. So the track runs "hidden" - the
// browser still works out which cues are active - and this module draws them.

import { SUBTITLE_POSITIONS } from "./config.js?v=__ASSET_V__";
import { el } from "./dom.js?v=__ASSET_V__";
import { prefs } from "./prefs.js?v=__ASSET_V__";

let track = null;
let observing = false;

function observe() {
  if (observing) return;
  observing = true;
  new ResizeObserver(layoutSubtitles).observe(el.playerShell);
  // The control bar showing or hiding moves bottom-anchored subtitles.
  new MutationObserver(layoutSubtitles).observe(el.playerShell, {
    attributes: true,
    attributeFilter: ["data-idle", "data-state"],
  });
  // The picture's shape is only known once the video reports its size.
  el.video.addEventListener("loadedmetadata", layoutSubtitles);
}

/** Draw this track's active cues from now on. */
export function bindSubtitleTrack(textTrack) {
  observe();
  if (track !== textTrack) {
    unbindSubtitleTrack();
    track = textTrack;
    track.addEventListener("cuechange", render);
  }
  try {
    track.mode = "hidden";
  } catch {}
  layoutSubtitles();
  render();
}

export function unbindSubtitleTrack() {
  if (track) track.removeEventListener("cuechange", render);
  track = null;
  el.subsText.replaceChildren();
  el.subsOverlay.hidden = true;
}

function render() {
  const cues = track?.activeCues ? Array.from(track.activeCues) : [];
  // Earliest first, so a line that is already on screen does not jump.
  cues.sort((a, b) => a.startTime - b.startTime);

  const lines = cues.map((cue) => {
    const line = document.createElement("span");
    line.className = "subs__line";
    // getCueAsHTML only produces WebVTT's own markup (<i>, <b>...), never
    // arbitrary HTML, so subtitle files cannot inject anything.
    line.appendChild(typeof cue.getCueAsHTML === "function" ? cue.getCueAsHTML() : document.createTextNode(cue.text || ""));
    return line;
  });

  el.subsText.replaceChildren(...lines);
  el.subsOverlay.hidden = lines.length === 0;
}

/** Re-place the subtitles; call after a position or size preference changes. */
export function layoutSubtitles() {
  const { width: W, height: H } = el.playerShell.getBoundingClientRect();
  if (!W || !H) return;

  // The picture inside the player, after object-fit: contain.
  const vw = el.video.videoWidth;
  const vh = el.video.videoHeight;
  const pictureH = vw && vh ? Math.min(H, (W * vh) / vw) : H;
  const bar = (H - pictureH) / 2;

  const pos = SUBTITLE_POSITIONS.find((p) => p.id === prefs.subtitlePosition) || SUBTITLE_POSITIONS.find((p) => p.id === "bottom");
  const size = (Number(prefs.subtitleSize) || 100) / 100;
  el.subsOverlay.style.fontSize = `${Math.max(13, pictureH * 0.045) * size}px`;

  if (pos.anchor === "top") {
    el.subsOverlay.style.top = `${bar + pictureH * pos.offset}px`;
    el.subsOverlay.style.bottom = "auto";
    return;
  }

  // "edge" measures from the player's edge, which on a letterboxed film is in
  // the black bar; "bottom" measures from the bottom of the picture.
  let bottom = pos.anchor === "edge" ? H * pos.offset : bar + pictureH * pos.offset;

  const controlsUp = el.playerShell.dataset.idle !== "true" && el.playerShell.dataset.state !== "empty";
  if (controlsUp) bottom = Math.max(bottom, (el.controls?.offsetHeight || 0) + 4);

  el.subsOverlay.style.top = "auto";
  el.subsOverlay.style.bottom = `${bottom}px`;
}

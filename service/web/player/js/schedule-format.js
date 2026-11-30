// Pure text for the Schedule tab's rows (no DOM), so it can be tested with `node --test`
// (service/test/schedule-format.test.mjs).

import { episodeCode } from "./util.js?v=__ASSET_V__";

/** An episode: the show, then "S01E02 · Episode title". A movie: its title, then the year. */
export function rowTitles(it) {
  if (it.type === "episode" && it.grandparentTitle) {
    const code = episodeCode(it);
    return { title: it.grandparentTitle, sub: [code, it.title].filter(Boolean).join(" · ") };
  }
  return { title: it.title || "Untitled", sub: it.year ? String(it.year) : "" };
}

/** "45 min", "1 h 05 min". */
export function minutes(ms) {
  const m = Math.max(0, Math.round(ms / 60000));
  if (m < 60) return `${m} min`;
  return `${Math.floor(m / 60)} h ${String(m % 60).padStart(2, "0")} min`;
}

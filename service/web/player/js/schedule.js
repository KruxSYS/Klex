// The Schedule tab of a live channel's room: what is on now (with its progress) and what comes
// next, with local start times.
//
// The sync server sends `schedule {key, paused, items[{ratingKey, type, title, grandparentTitle,
// parentIndex, index, year, durationMs, startMs, endMs}]}` on join, after every pause / play / skip
// or edit, and when the item changes; `channelSchedule {key}` asks for it again.
//
// The list is rebuilt only when a new schedule arrives (keeping the scroll position and the focused
// row). Between those, a 1 s timer updates the current row's progress and, while paused, the start
// times, in place: they are computed from the room's own position, so a paused channel shows the
// times it would have if it resumed now.

import { el, show, setText } from "./dom.js?v=__ASSET_V__";
import { state } from "./state.js?v=__ASSET_V__";
import { escapeHtml, episodeCode } from "./util.js?v=__ASSET_V__";
import { requestSchedule } from "./ws.js?v=__ASSET_V__";

let timer = null;
let lastAskAt = 0;

/** Server wall-clock "now", from the clock offset the sync engine measures. */
function serverNow() {
  return Date.now() + (state.clockOffsetMs || 0);
}

/** Local HH:MM for a server wall-clock time. */
export function clockLabel(serverMs) {
  const local = new Date(serverMs - (state.clockOffsetMs || 0));
  return local.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", hour12: false });
}

/** "Show · S01E02" + the episode title, or the movie title + year. */
export function rowTitles(it) {
  if (it.type === "episode" && it.grandparentTitle) {
    const code = episodeCode(it);
    return { title: it.grandparentTitle, sub: [code, it.title].filter(Boolean).join(" · ") };
  }
  return { title: it.title || "Untitled", sub: it.year ? String(it.year) : "" };
}

function minutes(ms) {
  const m = Math.max(0, Math.round(ms / 60000));
  if (m < 60) return `${m} min`;
  return `${Math.floor(m / 60)} h ${String(m % 60).padStart(2, "0")} min`;
}

/** Where the room's current item is now (ms), from the last sync; null when it isn't the list's first. */
function currentPos(first) {
  const hs = state.hostState;
  if (!hs?.media || String(hs.media.ratingKey ?? hs.media.id ?? "") !== String(first.ratingKey)) return null;
  let pos = Number(hs.posMs) || 0;
  const stamp = Number(state.lastSyncMsg?.hostClock);
  if (hs.playing && Number.isFinite(stamp)) pos += Math.max(0, serverNow() - stamp);
  return Math.min(Math.max(0, pos), first.durationMs);
}

/** Show or hide the tab and its Paused marks. */
export function renderScheduleChrome() {
  const on = !!state.channel;
  show(el.tabSchedule, on);
  const paused = on && !!(state.schedule?.paused ?? state.channel?.paused);
  show(el.tabSchedulePaused, paused);
  show(el.schedPaused, paused);
  setText(el.schedTitle, on ? `On ${state.channel.name || "this channel"}` : "On this channel");
  setText(
    el.schedHint,
    !on ? "" : state.channel.canControl ? "You can pause, play and skip this channel." : "Plays for everyone on its own schedule."
  );
  if (on) startTimer();
  else stopTimer();
}

/** Rebuild the list from state.schedule. */
export function renderSchedule() {
  renderScheduleChrome();
  const list = el.schedList;
  const sched = state.schedule;
  if (!state.channel) {
    list.innerHTML = "";
    return;
  }
  if (!sched || !Array.isArray(sched.items) || !sched.items.length) {
    list.innerHTML = `<li class="row row--empty">${sched ? "Nothing scheduled." : "Loading the schedule…"}</li>`;
    return;
  }

  // Keep the scroll position and the focused row across the rebuild.
  const scrollTop = list.scrollTop;
  const focusedIdx = [...list.children].indexOf(document.activeElement);

  const first = sched.items[0];
  list.innerHTML = sched.items
    .map((it, i) => {
      const t = rowTitles(it);
      const rel = it.startMs - first.startMs;
      return `<li class="row row--compact sched__row${i === 0 ? " is-now" : ""}" tabindex="0" data-rel="${rel}"
          aria-label="${escapeHtml(`${i === 0 ? "On now" : clockLabel(it.startMs)}: ${t.title}${t.sub ? ", " + t.sub : ""}`)}">
        <span class="sched__time">${i === 0 ? "Now" : escapeHtml(clockLabel(it.startMs))}</span>
        <div class="row__main">
          <div class="sched__name">${escapeHtml(t.title)}</div>
          ${t.sub ? `<div class="row__sub">${escapeHtml(t.sub)}</div>` : ""}
          ${i === 0 ? `<div class="sched__bar" aria-hidden="true"><i></i></div>` : ""}
        </div>
        <span class="sched__dur">${i === 0 ? "" : escapeHtml(minutes(it.durationMs))}</span>
      </li>`;
    })
    .join("");

  list.scrollTop = scrollTop;
  if (focusedIdx >= 0) list.children[Math.min(focusedIdx, list.children.length - 1)]?.focus({ preventScroll: true });
  tickSchedule();
}

/** Once a second: the current item's progress and, while paused, the start times. */
export function tickSchedule() {
  const sched = state.schedule;
  if (!state.channel || !sched?.items?.length) return;
  const first = sched.items[0];
  const pos = currentPos(first);
  if (pos == null) {
    // The room moved to another item before its schedule arrived: ask once in a while.
    if (Date.now() - lastAskAt > 5000 && state.hostState?.media) {
      lastAskAt = Date.now();
      requestSchedule();
    }
    return;
  }
  const rows = el.schedList.children;
  const now = rows[0];
  const bar = now?.querySelector(".sched__bar > i");
  if (bar) bar.style.width = `${((pos / first.durationMs) * 100).toFixed(2)}%`;
  const dur = now?.querySelector(".sched__dur");
  if (dur) {
    const left = `${minutes(first.durationMs - pos)} left`;
    if (dur.textContent !== left) dur.textContent = left;
  }
  // Start of the list "now" minus where we are in it; rows follow at their offsets.
  const base = serverNow() - pos;
  for (let i = 1; i < rows.length; i++) {
    const span = rows[i].querySelector(".sched__time");
    const rel = Number(rows[i].dataset.rel);
    if (!span || !Number.isFinite(rel)) continue;
    const label = clockLabel(base + rel);
    if (span.textContent !== label) span.textContent = label;
  }
}

function startTimer() {
  if (timer) return;
  timer = setInterval(tickSchedule, 1000);
}

function stopTimer() {
  if (timer) clearInterval(timer);
  timer = null;
}

/** Up / Down / Home / End move between the rows (remote and keyboard). */
export function initSchedule() {
  el.schedList.addEventListener("keydown", (e) => {
    const rows = [...el.schedList.children];
    const i = rows.indexOf(document.activeElement);
    if (i < 0) return;
    let j = null;
    if (e.key === "ArrowDown") j = Math.min(rows.length - 1, i + 1);
    else if (e.key === "ArrowUp") j = Math.max(0, i - 1);
    else if (e.key === "Home") j = 0;
    else if (e.key === "End") j = rows.length - 1;
    if (j == null) return;
    e.preventDefault();
    rows[j].focus();
    rows[j].scrollIntoView({ block: "nearest" });
  });
}

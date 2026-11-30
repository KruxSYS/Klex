// Media picker: a modal with a library rail, a Home view (Continue Watching,
// On Deck, Recently Added), paged library grids with sort and filters,
// server-side search, and a details pane with Play / Resume.
//
// Everything is paged. The old browser fetched an entire library in one XML
// document and filtered it in JavaScript, which is why it fell over on anything
// large and could never find an item it had not already loaded.

import { BROWSE_PAGE_SIZE, SEARCH_DEBOUNCE_MS } from "./config.js?v=__ASSET_V__";
import { el, show, setText, setDisabled } from "./dom.js?v=__ASSET_V__";
import { logLine, showToast } from "./log.js?v=__ASSET_V__";
import { escapeHtml, debounce, msToClock, episodeCode, resolutionLabel, clamp } from "./util.js?v=__ASSET_V__";
import {
  ensureEndpoint,
  listSections,
  listSectionHubs,
  listSectionItems,
  listChildren,
  listHomeHubs,
  listContinueWatching,
  listHubItems,
  listGenres,
  searchLibrary,
  searchSection,
  imageUrl,
} from "./plex-api.js?v=__ASSET_V__";

export const browserHooks = {
  onPlay: async () => {},  // (meta, { startMs }) -> Promise
  canPlay: () => true,     // whether picking something would actually play it
};

const POSTER_W = 240;
const POSTER_H = 360;
const STILL_W = 400;
const STILL_H = 225;
const PRELOAD_PX = 800;

const nav = {
  ctx: null,        // { serverId, endpoint, token, serverName }
  sections: [],
  stack: [],        // [{ label, render }]
  view: null,       // { kind: "home"|"section"|"children"|"hub"|"search", loadPage?, section? }
  items: [],        // items rendered in the grid
  page: { start: 0, total: 0, loading: false, done: true },
  gen: 0,           // bumped on every view change so stale responses are dropped
  railKey: "home",  // "home" or a section key
  searchAbort: null,
};

let loadingCtx = null;

export function currentItems() {
  return nav.items;
}

export function hasContext() {
  return !!nav.ctx;
}

/** The endpoint/token/name the browser is currently pointed at. */
export function context() {
  return nav.ctx;
}

// ----------------------------------------------------------------
// Watched / resume
// ----------------------------------------------------------------

function watchInfo(meta) {
  const vc = meta?.viewCount || 0;
  const vo = meta?.viewOffsetMs || 0;
  const dur = meta?.durationMs || 0;

  if (vc > 0 && vo <= 0) return { kind: "watched", percent: 100 };
  if (dur > 0 && vo > 0) {
    const pct = clamp((vo / dur) * 100, 0, 100);
    if (pct >= 92) return { kind: "watched", percent: 100 };
    return { kind: "resume", percent: pct, resumeMs: vo };
  }
  if (vc > 0) return { kind: "watched", percent: 100 };

  // Shows and seasons report progress as a leaf count instead.
  if (meta?.leafCount > 0 && meta?.viewedLeafCount >= 0) {
    const pct = clamp((meta.viewedLeafCount / meta.leafCount) * 100, 0, 100);
    if (pct >= 100) return { kind: "watched", percent: 100 };
    if (pct > 0) return { kind: "progress", percent: pct };
  }
  return { kind: "new", percent: 0 };
}

/** Resume where the viewer left off, unless they were essentially finished. */
export function resumeStartMs(meta) {
  const vo = meta?.viewOffsetMs || 0;
  const dur = meta?.durationMs || 0;
  if (vo > 30000 && (!dur || vo < dur * 0.95)) return vo;
  return 0;
}

// ----------------------------------------------------------------
// Item helpers
// ----------------------------------------------------------------

function isPlayable(meta) {
  return meta?.type === "movie" || meta?.type === "episode" || meta?.type === "clip";
}

function isContainer(meta) {
  return meta?.type === "show" || meta?.type === "season" || meta?.type === "collection";
}

/** Video only: hubs and search also return tracks, photos and playlists. */
function isBrowsable(meta) {
  return isPlayable(meta) || isContainer(meta);
}

function sectionType(sec) {
  return sec?.type === "movie" ? 1 : sec?.type === "show" ? 2 : null;
}

function currentSection() {
  if (nav.railKey === "home") return null;
  return nav.sections.find((s) => s.key === nav.railKey) || null;
}

function artFor(meta) {
  const { endpoint, token } = nav.ctx || {};
  if (!endpoint) return null;
  const path = meta.thumb || meta.parentThumb || meta.grandparentThumb;
  if (!path) return null;
  return meta.type === "episode"
    ? imageUrl(endpoint, token, path, STILL_W, STILL_H)
    : imageUrl(endpoint, token, path, POSTER_W, POSTER_H);
}

// `series` puts the show name first, for episodes shown outside their season
// (Continue Watching, search) where the episode title alone means nothing.
function cardTitle(meta, series = false) {
  if (meta.type === "episode") {
    return (series ? meta.grandparentTitle || meta.title : meta.title) || "(untitled)";
  }
  if (meta.type === "season") return meta.title || (meta.index != null ? `Season ${meta.index}` : "Season");
  return meta.title || "(untitled)";
}

function cardSub(meta, series = false) {
  switch (meta.type) {
    case "episode":
      return series
        ? [episodeCode(meta), meta.title].filter(Boolean).join(" · ")
        : [episodeCode(meta), meta.durationMs ? msToClock(meta.durationMs) : ""].filter(Boolean).join(" · ");
    case "season":
      return [
        series ? meta.parentTitle : "",
        meta.leafCount ? `${meta.leafCount} episode${meta.leafCount === 1 ? "" : "s"}` : "",
      ]
        .filter(Boolean)
        .join(" · ");
    case "show":
      return [meta.year, meta.leafCount ? `${meta.leafCount} episodes` : ""].filter(Boolean).join(" · ");
    case "movie":
      return [meta.year, meta.durationMs ? msToClock(meta.durationMs) : "", resolutionLabel(meta.source?.height, meta.source?.width)]
        .filter(Boolean)
        .join(" · ");
    default:
      return meta.year ? String(meta.year) : "";
  }
}

// ----------------------------------------------------------------
// Cards
// ----------------------------------------------------------------

function buildCard(meta, { series = false } = {}) {
  const playable = isPlayable(meta);
  const wi = watchInfo(meta);
  const art = artFor(meta);
  const wide = meta.type === "episode";
  const title = cardTitle(meta, series);

  const card = document.createElement("button");
  card.type = "button";
  card.className = `card ${wide ? "card--wide" : "card--poster"}`;
  card.dataset.type = meta.type || "item";
  card.dataset.ratingKey = meta.ratingKey || "";
  card.setAttribute("aria-label", `${title}${playable ? " — details" : " — open"}`);

  const badge =
    wi.kind === "watched"
      ? `<span class="card__badge card__badge--watched" title="Watched" aria-hidden="true">✓</span>`
      : "";

  const progress =
    wi.kind === "resume" || wi.kind === "progress"
      ? `<span class="card__progress"><span style="width:${wi.percent.toFixed(1)}%"></span></span>`
      : "";

  const overlay = playable
    ? `<span class="card__play" aria-hidden="true"><span class="card__playBtn" title="Play"><svg viewBox="0 0 24 24"><path d="M8 5.2v13.6L19 12z"/></svg></span></span>`
    : `<span class="card__open" aria-hidden="true"><svg viewBox="0 0 24 24"><path d="M9 5l7 7-7 7"/></svg></span>`;

  card.innerHTML = `
    <span class="card__art">
      ${art ? `<img loading="lazy" decoding="async" src="${escapeHtml(art)}" alt="" />` : `<span class="card__artFallback">${escapeHtml(title.slice(0, 1))}</span>`}
      ${overlay}
      ${badge}
      ${progress}
    </span>
    <span class="card__title">${escapeHtml(title)}</span>
    <span class="card__sub">${escapeHtml(cardSub(meta, series))}</span>
  `;

  card.addEventListener("click", (e) => {
    // The play glyph plays straight away; anywhere else opens the details.
    if (playable && e.target.closest(".card__playBtn")) {
      play(meta, { resume: true });
      return;
    }
    activate(meta, card);
  });
  card.addEventListener("dblclick", () => {
    if (playable) play(meta, { resume: true });
  });
  return card;
}

function activate(meta, card) {
  if (isPlayable(meta)) {
    openDetail(meta, card);
    return;
  }
  if (isContainer(meta) && meta.ratingKey) openChildren(meta);
}

// ----------------------------------------------------------------
// Grid, hubs, status
// ----------------------------------------------------------------

function clearGrid() {
  el.browserGrid.innerHTML = "";
  el.browserGrid.className = "grid-media";
  nav.items = [];
  show(el.browserGrid, false);
  show(el.browseHubs, false);
  el.browseHubs.innerHTML = "";
  setGridTitle("");
  show(el.browseSentinel, false);
  el.browseRoot.scrollTop = 0;
}

function appendItems(items) {
  if (!items.length) return;
  // A season's episodes are all stills; give them a grid sized for 16:9.
  if (!nav.items.length && items.every((m) => m.type === "episode")) {
    el.browserGrid.classList.add("grid-media--wide");
  }
  const series = nav.view?.kind !== "children";
  const frag = document.createDocumentFragment();
  for (const meta of items) frag.appendChild(buildCard(meta, { series }));
  el.browserGrid.appendChild(frag);
  nav.items.push(...items);
  show(el.browserGrid, true);
  show(el.browseHint, false);
}

function renderHubRows(rows) {
  el.browseHubs.innerHTML = "";
  for (const hub of rows) {
    const items = (hub.items || []).filter(isBrowsable);
    if (!items.length) continue;

    const row = document.createElement("section");
    row.className = "hub";

    const head = document.createElement("div");
    head.className = "hub__head";
    const h = document.createElement("h3");
    h.className = "hub__title";
    h.textContent = hub.title || "";
    head.appendChild(h);

    if (hub.hubKey && (hub.more || items.length >= 12)) {
      const more = document.createElement("button");
      more.type = "button";
      more.className = "hub__more";
      more.textContent = "See all";
      more.addEventListener("click", () => {
        clearSearchSilently();
        pushView(hub.title || "More", () => renderHubAll(hub));
      });
      head.appendChild(more);
    }
    row.appendChild(head);

    const strip = document.createElement("div");
    strip.className = "hub__strip";
    for (const meta of items.slice(0, 24)) strip.appendChild(buildCard(meta, { series: true }));
    row.appendChild(strip);

    el.browseHubs.appendChild(row);
  }
  const any = el.browseHubs.childElementCount > 0;
  show(el.browseHubs, any);
  if (any) show(el.browseHint, false);
}

function setGridTitle(text) {
  setText(el.browseGridTitle, text || "");
  show(el.browseGridTitle, !!text);
}

function setStatus(text) {
  setText(el.browseStatus, text || "");
  show(el.browseStatus, !!text);
}

function setHint(text) {
  setText(el.browseHint, text || "");
  show(el.browseHint, !!text);
}

// ----------------------------------------------------------------
// Navigation stack
// ----------------------------------------------------------------

function resetTo(label, render) {
  nav.stack = [{ label, render }];
  renderCrumbs();
  return render();
}

function pushView(label, render) {
  nav.stack.push({ label, render });
  renderCrumbs();
  return render();
}

function renderTop() {
  const top = nav.stack[nav.stack.length - 1];
  return top ? top.render() : undefined;
}

function renderCrumbs() {
  el.crumbs.innerHTML = "";
  show(el.crumbs, nav.stack.length > 0);

  nav.stack.forEach((entry, i) => {
    const isLast = i === nav.stack.length - 1;
    const node = document.createElement(isLast ? "span" : "button");
    node.className = `crumb${isLast ? " crumb--current" : ""}`;
    node.textContent = entry.label || "…";
    if (!isLast) {
      node.type = "button";
      node.addEventListener("click", () => {
        nav.stack = nav.stack.slice(0, i + 1);
        clearSearchSilently();
        renderCrumbs();
        entry.render();
      });
    }
    el.crumbs.appendChild(node);

    if (!isLast) {
      const sep = document.createElement("span");
      sep.className = "crumb__sep";
      sep.textContent = "›";
      sep.setAttribute("aria-hidden", "true");
      el.crumbs.appendChild(sep);
    }
  });

  setDisabled(el.btnBrowseBack, nav.stack.length < 2);
}

export function goBack() {
  if (nav.stack.length < 2) return;
  nav.stack.pop();
  clearSearchSilently();
  renderCrumbs();
  renderTop();
}

function renderToolbar() {
  const inSection = nav.view?.kind === "section";
  show(el.librarySort, inSection);
  show(el.libraryFilter, inSection);
  show(el.libraryGenre, inSection);

  const sec = currentSection();
  el.librarySearch.placeholder = sec ? `Search ${sec.title}…` : "Search all libraries…";
}

function markRail() {
  for (const node of el.mmRail.querySelectorAll(".mm__navItem")) {
    const on = node.dataset.key === nav.railKey;
    node.classList.toggle("is-active", on);
    if (on) node.setAttribute("aria-current", "page");
    else node.removeAttribute("aria-current");
  }
}

// ----------------------------------------------------------------
// Paging
// ----------------------------------------------------------------

/** Start a view that renders once, without paging. Returns its generation. */
function beginStatic(view) {
  nav.gen += 1;
  nav.view = view;
  nav.page = { start: 0, total: 0, loading: false, done: true };
  closeDetail();
  clearGrid();
  setHint("");
  setStatus("");
  renderToolbar();
  return nav.gen;
}

/** Start a paged view and load its first page. */
function beginView(view) {
  beginStatic(view);
  nav.page.done = false;
  return loadNextPage();
}

async function loadNextPage() {
  if (nav.page.loading || nav.page.done || !nav.view?.loadPage) return;
  const gen = nav.gen;
  const view = nav.view;
  nav.page.loading = true;
  setStatus("Loading…");

  try {
    const res = await view.loadPage(nav.page.start);
    if (gen !== nav.gen) return;

    appendItems(res.items.filter(isBrowsable));
    nav.page.start += res.items.length;
    const total = res.totalSize || nav.page.start;
    const done = !res.items.length || nav.page.start >= total;
    nav.page.total = total;
    nav.page.done = done;
    show(el.browseSentinel, !done);

    if (view.kind === "section") setGridTitle(sectionCountLabel(view.section, total));
    setStatus(done ? "" : `${nav.page.start.toLocaleString()} of ${total.toLocaleString()}`);

    if (done && !nav.items.length) {
      setHint(view.kind === "section" && Object.keys(currentFilters()).length ? "Nothing matches these filters." : "Nothing here.");
    }
  } catch (e) {
    if (gen !== nav.gen) return;
    logLine("warn", "browse page failed", e?.message || String(e));
    setStatus("Could not load more.");
    nav.page.done = true;
    show(el.browseSentinel, false);
  } finally {
    if (gen === nav.gen) {
      nav.page.loading = false;
      // A short first page may leave the sentinel on screen, and the observer
      // only fires on a change, so check again.
      requestAnimationFrame(maybeLoadMore);
    }
  }
}

function maybeLoadMore() {
  if (!el.mediaModal.open || nav.page.done || nav.page.loading) return;
  const root = el.browseRoot.getBoundingClientRect();
  const s = el.browseSentinel.getBoundingClientRect();
  if (s.top - root.bottom < PRELOAD_PX) loadNextPage();
}

function sectionCountLabel(sec, total) {
  const noun = sec?.type === "show" ? (total === 1 ? "show" : "shows") : total === 1 ? "movie" : "movies";
  const parts = [`${total.toLocaleString()} ${noun}`];
  if (el.libraryFilter.value === "unwatched") parts.push("unwatched");
  if (el.libraryFilter.value === "inProgress") parts.push("in progress");
  if (el.libraryGenre.value) parts.push(el.libraryGenre.selectedOptions[0]?.textContent || "");
  return parts.filter(Boolean).join(" · ");
}

// ----------------------------------------------------------------
// Opening and closing the picker
// ----------------------------------------------------------------

export function initPicker() {
  new IntersectionObserver(
    (entries) => {
      if (entries.some((e) => e.isIntersecting)) loadNextPage();
    },
    { root: el.browseRoot, rootMargin: `${PRELOAD_PX}px 0px` }
  ).observe(el.browseSentinel);

  el.btnMediaClose.addEventListener("click", closePicker);
  // A click on the dialog element itself is a click on the backdrop.
  el.mediaModal.addEventListener("click", (e) => {
    if (e.target === el.mediaModal) closePicker();
  });
  // Escape peels back one layer at a time: search text, then details, then the picker.
  el.mediaModal.addEventListener("cancel", (e) => {
    if (document.activeElement === el.librarySearch && el.librarySearch.value) {
      e.preventDefault();
      clearSearch();
    } else if (!el.mmDetail.hidden) {
      e.preventDefault();
      closeDetail();
    }
  });

  el.mmHome.addEventListener("click", () => {
    if (nav.ctx) goHome();
  });
  el.btnBrowseBack.addEventListener("click", goBack);
  el.librarySearch.addEventListener("input", onSearchInput);
  el.librarySearchClear.addEventListener("click", clearSearch);
  for (const node of [el.librarySort, el.libraryFilter, el.libraryGenre]) {
    node.addEventListener("change", onBrowseOptionsChange);
  }
}

async function ensureContext() {
  const serverId = String(el.hostServer.value || "");
  if (!serverId) throw new Error("Choose a Plex server first.");
  if (nav.ctx?.serverId === serverId) return nav.ctx;
  if (loadingCtx?.serverId === serverId) return loadingCtx.promise;

  const promise = (async () => {
    const ctx = await ensureEndpoint(serverId);
    const sections = await listSections(ctx.endpoint, ctx.token);
    nav.ctx = { serverId, ...ctx };
    nav.sections = sections;
    return nav.ctx;
  })();
  loadingCtx = { serverId, promise };
  try {
    return await promise;
  } finally {
    if (loadingCtx?.promise === promise) loadingCtx = null;
  }
}

export async function openPicker() {
  if (!el.mediaModal.open) el.mediaModal.showModal();
  if (matchMedia("(pointer: fine)").matches) el.librarySearch.focus({ preventScroll: true });

  // Reopening returns to wherever the viewer left off.
  const serverId = String(el.hostServer.value || "");
  if (nav.ctx?.serverId === serverId && nav.stack.length) return;

  setText(el.mmServer, el.hostServer.selectedOptions[0]?.textContent || "");
  beginStatic({ kind: "loading" });
  nav.stack = [];
  renderCrumbs();
  el.mmLibs.innerHTML = "";
  setHint("Connecting to your Plex server…");

  try {
    await ensureContext();
  } catch (e) {
    logLine("warn", "could not load libraries", e?.message || String(e));
    setHint(e?.message || "Could not reach this Plex server.");
    return;
  }
  setText(el.mmServer, nav.ctx.serverName || el.mmServer.textContent);
  renderRail();
  await goHome();
}

export function closePicker() {
  if (el.mediaModal.open) el.mediaModal.close();
}

function renderRail() {
  el.mmLibs.innerHTML = "";
  const playableSections = nav.sections.filter((s) => s.type === "movie" || s.type === "show");

  if (!playableSections.length) {
    const empty = document.createElement("p");
    empty.className = "mm__railEmpty";
    empty.textContent = "No movie or TV libraries on this server.";
    el.mmLibs.appendChild(empty);
  }

  for (const sec of playableSections) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "mm__navItem";
    btn.dataset.key = sec.key;
    btn.innerHTML =
      sec.type === "show"
        ? `<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="3" y="6" width="18" height="12" rx="2"/><path d="M8 21h8M9 2.5l3 3.5 3-3.5"/></svg>`
        : `<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="3" y="4" width="18" height="16" rx="2"/><path d="M7.5 4v16M16.5 4v16M3 9h4.5M3 15h4.5M16.5 9H21M16.5 15H21"/></svg>`;
    const label = document.createElement("span");
    label.textContent = sec.title;
    btn.appendChild(label);
    btn.addEventListener("click", () => openSection(sec));
    el.mmLibs.appendChild(btn);
  }
  markRail();
}

// ----------------------------------------------------------------
// Views
// ----------------------------------------------------------------

function goHome() {
  nav.railKey = "home";
  markRail();
  clearSearchSilently();
  return resetTo("Home", renderHome);
}

async function renderHome() {
  const gen = beginStatic({ kind: "home" });
  const { endpoint, token } = nav.ctx;
  setStatus("Loading…");

  const [continuing, hubs] = await Promise.all([
    listContinueWatching(endpoint, token, { size: 30 }).catch(() => []),
    listHomeHubs(endpoint, token, { count: 24 }).catch(() => []),
  ]);
  if (gen !== nav.gen) return;
  setStatus("");

  const rows = [];
  if (continuing.some(isBrowsable)) {
    rows.push({ title: "Continue Watching", items: continuing, hubKey: null });
  }
  for (const hub of hubs) {
    // The dedicated endpoint already covered this row.
    if (rows.length && /continue/i.test(hub.identifier || hub.key || "")) continue;
    rows.push(hub);
  }

  renderHubRows(rows);
  if (!el.browseHubs.childElementCount) {
    setHint("Nothing to show here yet. Pick a library on the left.");
  }
}

function renderHubAll(hub) {
  const { endpoint, token } = nav.ctx;
  return beginView({
    kind: "hub",
    loadPage: (start) => listHubItems(endpoint, token, hub.hubKey, { start, size: BROWSE_PAGE_SIZE }),
  });
}

export function openSection(sec) {
  nav.railKey = sec.key;
  markRail();
  clearSearchSilently();
  el.libraryFilter.value = "all";
  loadGenres(sec);
  return resetTo(sec.title, () => renderSection(sec));
}

function currentFilters() {
  const filters = {};
  if (el.libraryFilter.value === "unwatched") filters.unwatched = 1;
  else if (el.libraryFilter.value === "inProgress") filters.inProgress = 1;
  if (el.libraryGenre.value) filters.genre = el.libraryGenre.value;
  return filters;
}

function renderSection(sec) {
  const { endpoint, token } = nav.ctx;
  const type = sectionType(sec);
  const sort = el.librarySort.value || "titleSort";
  const filters = currentFilters();
  const filtered = Object.keys(filters).length > 0;

  const loading = beginView({
    kind: "section",
    section: sec,
    loadPage: (start) => listSectionItems(endpoint, token, sec.key, { start, size: BROWSE_PAGE_SIZE, type, sort, filters }),
  });
  const gen = nav.gen;

  // Continue Watching / Recently Added sit above the full grid, unless a filter
  // is narrowing it, when they would only be noise.
  if (!filtered) {
    listSectionHubs(endpoint, token, sec.key)
      .then((hubs) => {
        if (gen !== nav.gen) return;
        const rows = hubs
          .filter((h) => /continue|ondeck|inprogress|recentlyadded|recently/i.test(h.identifier || h.key || h.title))
          .slice(0, 3);
        if (rows.length) renderHubRows(rows);
      })
      .catch(() => {});
  }
  return loading;
}

async function loadGenres(sec) {
  el.libraryGenre.innerHTML = `<option value="">All genres</option>`;
  el.libraryGenre.value = "";
  setDisabled(el.libraryGenre, true);

  try {
    const genres = await listGenres(nav.ctx.endpoint, nav.ctx.token, sec.key, { type: sectionType(sec) });
    if (nav.railKey !== sec.key) return;
    const frag = document.createDocumentFragment();
    for (const g of genres) {
      const opt = document.createElement("option");
      opt.value = g.id;
      opt.textContent = g.title;
      frag.appendChild(opt);
    }
    el.libraryGenre.appendChild(frag);
    setDisabled(el.libraryGenre, !genres.length);
  } catch (e) {
    logLine("debug", "genres unavailable", e?.message || String(e));
  }
}

export function openChildren(meta) {
  clearSearchSilently();
  return pushView(cardTitle(meta, true), () => renderChildren(meta));
}

function renderChildren(meta) {
  const { endpoint, token } = nav.ctx;
  return beginView({
    kind: "children",
    loadPage: (start) => listChildren(endpoint, token, meta.ratingKey, { start, size: BROWSE_PAGE_SIZE }),
  });
}

function onBrowseOptionsChange() {
  if (nav.view?.kind === "section") renderTop();
}

// ----------------------------------------------------------------
// Details pane
// ----------------------------------------------------------------

function openDetail(meta, card) {
  for (const node of el.browseRoot.querySelectorAll(".card.is-selected")) node.classList.remove("is-selected");
  card?.classList.add("is-selected");
  renderDetail(meta);
}

function closeDetail() {
  if (el.mmDetail.hidden) return;
  show(el.mmDetail, false);
  el.mmDetail.innerHTML = "";
  for (const node of el.browseRoot.querySelectorAll(".card.is-selected")) node.classList.remove("is-selected");
}

function renderDetail(meta) {
  const { endpoint, token } = nav.ctx || {};
  const episode = meta.type === "episode";

  const artPath = episode ? meta.thumb || meta.art : meta.art || meta.thumb;
  const art = endpoint && artPath ? imageUrl(endpoint, token, artPath, 720, 405) : null;

  const heading = episode ? meta.grandparentTitle || meta.title : meta.title;
  const sub = episode ? [episodeCode(meta), meta.title].filter(Boolean).join(" · ") : "";
  const facts = [
    episode ? meta.originallyAvailableAt : meta.year,
    meta.durationMs ? msToClock(meta.durationMs) : "",
    resolutionLabel(meta.source?.height, meta.source?.width),
    meta.contentRating,
    meta.rating ? `★ ${Number(meta.rating).toFixed(1)}` : "",
  ].filter(Boolean);

  const wi = watchInfo(meta);
  const resumeMs = resumeStartMs(meta);
  const canPlay = browserHooks.canPlay();

  const actions = resumeMs
    ? `<button type="button" class="btn btn--primary" data-act="resume">Resume from ${escapeHtml(msToClock(resumeMs))}</button>
       <button type="button" class="btn" data-act="start">Play from start</button>`
    : `<button type="button" class="btn btn--primary" data-act="start">Play</button>`;

  const jumps = [
    episode && meta.parentRatingKey ? `<button type="button" class="btn btn--ghost" data-act="season">Go to season</button>` : "",
    episode && meta.grandparentRatingKey ? `<button type="button" class="btn btn--ghost" data-act="show">Go to show</button>` : "",
  ].join("");

  el.mmDetail.innerHTML = `
    <button type="button" class="btn btn--icon mmDetail__close" aria-label="Close details">
      <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M6 6l12 12M18 6L6 18"/></svg>
    </button>
    <div class="mmDetail__art">${art ? `<img src="${escapeHtml(art)}" alt="" decoding="async" />` : ""}</div>
    <div class="mmDetail__body">
      <h3 class="mmDetail__title">${escapeHtml(heading || "(untitled)")}</h3>
      ${sub ? `<p class="mmDetail__sub">${escapeHtml(sub)}</p>` : ""}
      ${facts.length ? `<p class="mmDetail__facts">${facts.map((f) => escapeHtml(String(f))).join(" · ")}</p>` : ""}
      ${
        wi.kind === "resume" && meta.durationMs
          ? `<div class="mmDetail__progress"><span style="width:${wi.percent.toFixed(1)}%"></span></div>
             <p class="mmDetail__left">${escapeHtml(msToClock(meta.durationMs - (meta.viewOffsetMs || 0)))} left</p>`
          : wi.kind === "watched"
            ? `<p class="mmDetail__left">Watched</p>`
            : ""
      }
      <div class="mmDetail__actions">${actions}${jumps}</div>
      ${canPlay ? "" : `<p class="mmDetail__note">Start hosting a room to play this.</p>`}
      ${meta.summary ? `<p class="mmDetail__summary">${escapeHtml(meta.summary)}</p>` : ""}
    </div>
  `;

  for (const btn of el.mmDetail.querySelectorAll('[data-act="resume"], [data-act="start"]')) {
    btn.disabled = !canPlay;
  }

  el.mmDetail.querySelector(".mmDetail__close").addEventListener("click", closeDetail);
  for (const btn of el.mmDetail.querySelectorAll("[data-act]")) {
    btn.addEventListener("click", () => {
      switch (btn.dataset.act) {
        case "resume":
          play(meta, { resume: true });
          break;
        case "start":
          play(meta, { resume: false });
          break;
        case "season":
          closeDetail();
          openChildren({
            ratingKey: meta.parentRatingKey,
            type: "season",
            title: meta.parentTitle || (meta.parentIndex != null ? `Season ${meta.parentIndex}` : "Season"),
          });
          break;
        case "show":
          closeDetail();
          openChildren({ ratingKey: meta.grandparentRatingKey, type: "show", title: meta.grandparentTitle || "Show" });
          break;
      }
    });
  }

  show(el.mmDetail, true);
  el.mmDetail.scrollTop = 0;
  el.mmDetail.querySelector(".btn--primary:not(:disabled)")?.focus({ preventScroll: true });
}

function play(meta, { resume }) {
  if (!browserHooks.canPlay()) {
    openDetail(meta, el.browseRoot.querySelector(`.card[data-rating-key="${CSS.escape(meta.ratingKey || "")}"]`));
    return;
  }
  const startMs = resume ? resumeStartMs(meta) : 0;
  closePicker();
  browserHooks.onPlay(meta, { startMs });
}

// ----------------------------------------------------------------
// Search
// ----------------------------------------------------------------

const runSearch = debounce(async (q) => {
  if (!nav.ctx) return;
  const { endpoint, token } = nav.ctx;

  if (nav.searchAbort) nav.searchAbort.abort();
  nav.searchAbort = new AbortController();
  const { signal } = nav.searchAbort;

  // Inside a library, scope the search to it; on Home, search everything.
  const sec = currentSection();
  const gen = beginStatic({ kind: "search" });
  setStatus("Searching…");

  try {
    const results = sec
      ? await searchSection(endpoint, token, sec.key, q, { type: sectionType(sec), signal })
      : await searchLibrary(endpoint, token, q, { signal });
    if (signal.aborted || gen !== nav.gen) return;

    const items = results.filter(isBrowsable);
    setStatus("");
    if (!items.length) {
      setHint(`Nothing matching “${q}”${sec ? ` in ${sec.title}` : ""}.`);
      return;
    }
    setGridTitle(`${items.length} result${items.length === 1 ? "" : "s"} for “${q}”`);
    appendItems(items);
  } catch (e) {
    if (signal.aborted || gen !== nav.gen) return;
    logLine("warn", "search failed", e?.message || String(e));
    setStatus("Search failed.");
  }
}, SEARCH_DEBOUNCE_MS);

export function onSearchInput() {
  const q = String(el.librarySearch.value || "").trim();
  show(el.librarySearchClear, !!q);

  if (!q) {
    runSearch.cancel();
    if (nav.searchAbort) nav.searchAbort.abort();
    // Back to the view the search replaced.
    renderTop();
    return;
  }
  runSearch(q);
}

export function clearSearch() {
  el.librarySearch.value = "";
  onSearchInput();
  el.librarySearch.focus({ preventScroll: true });
}

function clearSearchSilently() {
  runSearch.cancel();
  if (nav.searchAbort) nav.searchAbort.abort();
  el.librarySearch.value = "";
  show(el.librarySearchClear, false);
}

// ----------------------------------------------------------------
// Random pick
// ----------------------------------------------------------------

/** The libraries "Surprise me" can pick from: movie and TV sections of the current server. */
export async function randomSections() {
  await ensureContext();
  return nav.sections.filter((s) => s.type === "movie" || s.type === "show");
}

/**
 * Play something random from one library: a movie from a movie library, an episode from a TV one.
 * One request learns the size, a second fetches the item at a random offset.
 */
export async function playRandomFrom(sec) {
  try {
    await ensureContext();
  } catch (e) {
    showToast("warn", "Surprise me", e?.message || "Could not reach this Plex server.", 6500);
    return;
  }
  const type = sec.type === "show" ? 4 : 1; // 4 = episode, 1 = movie
  const { endpoint, token } = nav.ctx;
  try {
    const head = await listSectionItems(endpoint, token, sec.key, { start: 0, size: 1, type });
    if (!head.totalSize) {
      showToast("warn", "Surprise me", `${sec.title} is empty.`, 6500);
      return;
    }
    const idx = Math.floor(Math.random() * head.totalSize);
    const res = idx === 0 ? head : await listSectionItems(endpoint, token, sec.key, { start: idx, size: 1, type });
    const pick = res.items[0];
    if (!pick) return;
    const label = pick.type === "episode" && pick.grandparentTitle ? `${pick.grandparentTitle} · ${pick.title}` : pick.title;
    showToast("success", "Surprise me", label || "Something good", 4000);
    await browserHooks.onPlay(pick, { startMs: resumeStartMs(pick) });
  } catch (e) {
    logLine("warn", "random pick failed", e?.message || String(e));
    showToast("error", "Surprise me", `Could not pick something from ${sec.title}.`, 6500);
  }
}

export function reset() {
  nav.gen += 1;
  nav.ctx = null;
  nav.sections = [];
  nav.stack = [];
  nav.view = null;
  nav.railKey = "home";
  loadingCtx = null;
  clearSearchSilently();
  closeDetail();
  clearGrid();
  renderCrumbs();
  setStatus("");
  setHint("");
  el.mmLibs.innerHTML = "";
  markRail();
  closePicker();
}

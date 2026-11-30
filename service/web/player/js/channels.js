// Live channels: the programme manager for Plex server owners.
//
// Visible only when the sync server's `auth` reply lists a server we may manage (owners; shared
// users too when the server runs with CHANNEL_MANAGERS=shared). Everything about the library is
// read here, in the browser, from the owner's own Plex server; the sync server receives only item
// metadata (rating key, type, titles, numbers, guid, running time) and never a token.
//
// Messages: channelList / channelSave / channelDelete / channelReorder / channelControl -> `channels`
// reply. A channel belongs to whoever made it: its creator and the server's owner see Pause/Play,
// Skip, Edit and Delete on its row (`canAdmin`); other managers see it read-only (and may reorder).

import { el, show, setText } from "./dom.js?v=__ASSET_V__";
import { state, wsOpen } from "./state.js?v=__ASSET_V__";
import { showToast, logLine } from "./log.js?v=__ASSET_V__";
import { escapeHtml, msToClock } from "./util.js?v=__ASSET_V__";

/** "Created by you" / "by Carol" / "by another user". */
export function creatorLabel(c) {
  if (c.mine) return "Created by you";
  return c.creatorName ? `Created by ${c.creatorName}` : "Created by another user";
}
import { send, wsHooks, errorText } from "./ws.js?v=__ASSET_V__";
import { ensureEndpoint, plexGet, plexUrl, pageParams, listSections, searchLibrary, normaliseMeta, listChildren, listAllLeaves } from "./plex-api.js?v=__ASSET_V__";

const ch = {
  serverId: null,
  list: [],
  editing: null, // { id|null, name, group, mode, sources: [{kind, ratingKey, title, sub}] }
  busy: false,
  sections: [],
};

// ----------------------------------------------------------------
// Visibility and server choice
// ----------------------------------------------------------------

/** Every server the sync server verified for us, managers or not (the auth reply's order). */
function allServers() {
  return state.authServers || [];
}

/** Whether the channel manager has any server to show (the choice screen's link uses it). */
export function hasChannelServers() {
  return allServers().length > 0;
}

/** The one-line reason under the picker when a server can't be managed by us. */
const NOT_MANAGER_REASON = "Only the server owner can add channels";

function updateReason() {
  const s = allServers().find((x) => x.serverId === ch.serverId);
  const blocked = !!s && !s.canManage;
  setText(el.chReason, blocked ? `${NOT_MANAGER_REASON} on ${s.serverName}.` : "");
  show(el.chReason, blocked);
}

/**
 * Keep the server picker in step with the auth reply. ✅ Every server is listed, those we can't
 * manage greyed out with a reason: hiding them made a second (shared) server look broken.
 */
export function onAuth() {
  const servers = allServers();
  show(el.tabChannels, servers.length > 0);
  el.chServer.innerHTML = "";
  for (const s of servers) {
    const o = document.createElement("option");
    o.value = s.serverId;
    o.textContent = s.canManage ? (s.owned ? s.serverName : `${s.serverName} (shared)`) : `${s.serverName} (shared – owner only)`;
    o.disabled = !s.canManage;
    el.chServer.appendChild(o);
  }
  const manageable = servers.filter((s) => s.canManage);
  if (!manageable.length) {
    ch.serverId = servers[0]?.serverId ?? null;
    if (ch.serverId) el.chServer.value = ch.serverId;
    ch.list = [];
    renderList();
    el.btnChNew.disabled = true;
    updateReason();
    return;
  }
  // Keep the picked server across re-auths (every reconnect sends one).
  if (!manageable.some((s) => s.serverId === ch.serverId)) ch.serverId = manageable[0].serverId;
  el.chServer.value = ch.serverId;
  updateReason();
  const l = state.authLimits;
  setText(
    el.chLimits,
    l ? `Up to ${l.channelsPerServer} channels per server, ${l.itemsPerChannel} items each.` : ""
  );
  requestList();
}

function canManageCurrent() {
  return allServers().some((s) => s.serverId === ch.serverId && s.canManage);
}

function requestList() {
  if (!ch.serverId || !wsOpen()) return;
  if (!canManageCurrent()) {
    // Nothing to ask for: the sync server would only answer NOT_MANAGER.
    ch.list = [];
    renderList();
    el.btnChNew.disabled = true;
    return;
  }
  send({ t: "channelList", serverId: ch.serverId });
}

// ----------------------------------------------------------------
// The channel list
// ----------------------------------------------------------------

export function onChannels(msg) {
  if (String(msg.serverId) !== String(ch.serverId)) return;
  ch.list = Array.isArray(msg.channels) ? msg.channels : [];
  ch.busy = false;
  renderList();
  if (ch.editing?.saving) {
    ch.editing = null;
    renderEditor();
    showToast("success", "Live channels", "Channel saved. It's on air now.", 3500);
  }
}

function fmtDuration(ms) {
  const m = Math.round(ms / 60000);
  if (m < 60) return `${m} min`;
  const h = Math.floor(m / 60);
  return h >= 48 ? `${Math.round(h / 24)} days` : `${h} h ${m % 60} min`;
}

function renderList() {
  el.chList.innerHTML = "";
  const max = state.authLimits?.channelsPerServer ?? 5;
  setText(el.chCount, `${ch.list.length} / ${max}`);
  el.btnChNew.disabled = ch.list.length >= max || !!ch.editing || !canManageCurrent();

  if (!ch.list.length) {
    el.chList.innerHTML = `<div class="row row--empty">No channels on this server yet. A channel plays shows, seasons, movies, a collection or a playlist around the clock, and everyone with access to this server can tune in.</div>`;
    return;
  }

  ch.list.forEach((c, i) => {
    const row = document.createElement("div");
    row.className = "row chRow";
    row.dataset.channelId = c.id;
    const now = c.now ? `${c.now.grandparentTitle ? c.now.grandparentTitle + " · " : ""}${c.now.title} (${msToClock(c.now.offsetMs)} in)` : "—";
    row.innerHTML = `
      <div class="row__main">
        <div class="row__title">${escapeHtml(c.name)}
          <span class="pill pill--quiet">${escapeHtml(c.group || "Channels")}</span>
          <span class="pill pill--quiet">${c.mode === "shuffle" ? "shuffle" : "in order"}</span>
          ${c.paused ? `<span class="pill pill--warn chRow__paused">Paused</span>` : ""}
        </div>
        <div class="row__sub">${c.paused ? "Paused on" : "On now"}: ${escapeHtml(now)}</div>
        <div class="row__meta"><span class="chRow__by">${escapeHtml(creatorLabel(c))}</span> · ${c.itemCount} items · ${fmtDuration(c.totalMs)} loop · ${c.viewers} watching · room ${escapeHtml(c.roomKey || "")}</div>
      </div>
      <div class="row__actions chRow__actions"></div>`;
    const actions = row.querySelector(".chRow__actions");
    const btn = (label, title, onClick, disabled = false, cls = "btn btn--sm") => {
      const b = document.createElement("button");
      b.type = "button";
      b.className = cls;
      b.textContent = label;
      b.title = title;
      b.setAttribute("aria-label", `${title}: ${c.name}`);
      b.disabled = disabled || ch.busy;
      b.addEventListener("click", onClick);
      actions.appendChild(b);
    };
    if (c.canAdmin) {
      btn(c.paused ? "Play" : "Pause", c.paused ? "Resume the channel for everyone" : "Pause the channel for everyone", () => control(c, c.paused ? "play" : "pause"), false, "btn btn--sm chRow__toggle");
      btn("Skip", "Skip to the next item for everyone", () => control(c, "skip"), false, "btn btn--sm chRow__skip");
    }
    btn("↑", "Move up", () => move(i, -1), i === 0);
    btn("↓", "Move down", () => move(i, 1), i === ch.list.length - 1);
    // ✅ Only the creator and the server owner may change or remove a channel (the server checks too).
    if (c.canAdmin) {
      btn("Edit", "Edit", () => startEdit(c));
      btn("Delete", "Delete", () => remove(c), false, "btn btn--sm btn--danger");
    }
    el.chList.appendChild(row);
  });
}

function move(i, d) {
  const ids = ch.list.map((c) => c.id);
  const j = i + d;
  if (j < 0 || j >= ids.length) return;
  [ids[i], ids[j]] = [ids[j], ids[i]];
  ch.busy = true;
  send({ t: "channelReorder", serverId: ch.serverId, ids });
}

/** Pause, play or skip a channel for everyone watching it (creator / server owner only). */
function control(c, action) {
  ch.busy = true;
  renderList();
  send({ t: "channelControl", serverId: ch.serverId, id: c.id, action, ratingKey: c.now?.ratingKey });
}

function remove(c) {
  if (!window.confirm(`Delete the channel "${c.name}"? Anyone watching it is dropped.`)) return;
  ch.busy = true;
  send({ t: "channelDelete", serverId: ch.serverId, id: c.id });
}

// ----------------------------------------------------------------
// The editor
// ----------------------------------------------------------------

function startEdit(c) {
  ch.editing = c
    ? {
        id: c.id,
        name: c.name,
        group: c.group,
        mode: c.mode,
        sources: (c.sources || []).map((s) => ({ ...s, sub: kindLabel(s.kind) })),
      }
    : { id: null, name: "", group: "", mode: "inOrder", sources: [] };
  renderEditor();
  renderList();
  loadSections();
  el.chName.focus();
}

function kindLabel(kind) {
  return { show: "Whole show", season: "Season", movie: "Movie", collection: "Collection", playlist: "Playlist" }[kind] || kind;
}

function renderEditor() {
  const e = ch.editing;
  show(el.chEditor, !!e);
  el.btnChNew.disabled = !!e || ch.list.length >= (state.authLimits?.channelsPerServer ?? 5);
  if (!e) return;
  setText(el.chEditorTitle, e.id ? "Edit channel" : "New channel");
  el.chName.value = e.name;
  el.chGroup.value = e.group;
  el.chMode.value = e.mode;
  renderSources();
  setText(el.chStatus, "");
}

function renderSources() {
  const e = ch.editing;
  el.chSources.innerHTML = "";
  if (!e.sources.length) {
    el.chSources.innerHTML = `<div class="chHint">Nothing added yet. Search your library below and add shows, seasons, movies, collections or playlists.</div>`;
  }
  e.sources.forEach((s, i) => {
    const chip = document.createElement("div");
    chip.className = "chSource";
    chip.innerHTML = `<span class="chSource__kind">${escapeHtml(s.sub || kindLabel(s.kind))}</span><span class="chSource__title">${escapeHtml(s.title)}</span>`;
    const x = document.createElement("button");
    x.type = "button";
    x.className = "btn btn--icon btn--ghost btn--sm";
    x.textContent = "×";
    x.setAttribute("aria-label", `Remove ${s.title}`);
    x.addEventListener("click", () => {
      e.sources.splice(i, 1);
      renderSources();
    });
    chip.appendChild(x);
    el.chSources.appendChild(chip);
  });
  el.btnChSave.disabled = !e.sources.length;
}

function addSource(src) {
  const e = ch.editing;
  if (!e) return;
  if (e.sources.some((s) => s.kind === src.kind && s.ratingKey === src.ratingKey)) return;
  e.sources.push(src);
  if (!el.chName.value.trim()) el.chName.value = src.title;
  renderSources();
}

// ----------------------------------------------------------------
// Library picking (all from the owner's Plex server, in the browser)
// ----------------------------------------------------------------

async function ctx() {
  return ensureEndpoint(ch.serverId);
}

async function loadSections() {
  try {
    const { endpoint, token } = await ctx();
    ch.sections = (await listSections(endpoint, token)).filter((s) => s.type === "movie" || s.type === "show");
    el.chSection.innerHTML = `<option value="">All libraries</option>`;
    for (const s of ch.sections) {
      const o = document.createElement("option");
      o.value = s.key;
      o.textContent = s.title;
      el.chSection.appendChild(o);
    }
  } catch (err) {
    setText(el.chStatus, `Can't reach this Plex server from your browser: ${err?.message || err}`);
  }
}

function resultRow(label, sub, actions) {
  const row = document.createElement("div");
  row.className = "row chResult";
  row.innerHTML = `<div class="row__main"><div class="row__title">${escapeHtml(label)}</div><div class="row__meta">${escapeHtml(sub)}</div></div><div class="row__actions"></div>`;
  const box = row.querySelector(".row__actions");
  for (const [text, fn] of actions) {
    const b = document.createElement("button");
    b.type = "button";
    b.className = "btn btn--sm";
    b.textContent = text;
    b.addEventListener("click", fn);
    box.appendChild(b);
  }
  el.chResults.appendChild(row);
}

function showResults(items) {
  el.chResults.innerHTML = "";
  if (!items.length) {
    el.chResults.innerHTML = `<div class="row row--empty">Nothing found.</div>`;
    return;
  }
  for (const m of items) {
    if (m.type === "show") {
      resultRow(m.title, `Show${m.year ? " · " + m.year : ""}${m.leafCount ? " · " + m.leafCount + " episodes" : ""}`, [
        ["Add show", () => addSource({ kind: "show", ratingKey: m.ratingKey, title: m.title, sub: "Whole show" })],
        ["Seasons…", () => showSeasons(m)],
      ]);
    } else if (m.type === "season") {
      resultRow(`${m.parentTitle || ""} · ${m.title}`, `${m.leafCount || "?"} episodes`, [
        ["Add season", () => addSource({ kind: "season", ratingKey: m.ratingKey, title: `${m.parentTitle || ""} · ${m.title}`, sub: "Season" })],
      ]);
    } else if (m.type === "movie") {
      resultRow(m.title, `Movie${m.year ? " · " + m.year : ""}${m.durationMs ? " · " + fmtDuration(m.durationMs) : ""}`, [
        ["Add movie", () => addSource({ kind: "movie", ratingKey: m.ratingKey, title: m.year ? `${m.title} (${m.year})` : m.title, sub: "Movie" })],
      ]);
    } else if (m.type === "collection") {
      resultRow(m.title, `Collection${m.childCount ? " · " + m.childCount + " items" : ""}`, [
        ["Add collection", () => addSource({ kind: "collection", ratingKey: m.ratingKey, title: m.title, sub: "Collection" })],
      ]);
    } else if (m.type === "playlist") {
      resultRow(m.title, `Playlist${m.leafCount ? " · " + m.leafCount + " items" : ""}`, [
        ["Add playlist", () => addSource({ kind: "playlist", ratingKey: m.ratingKey, title: m.title, sub: "Playlist" })],
      ]);
    }
  }
}

async function search() {
  const q = el.chSearch.value.trim();
  if (!q) return;
  setText(el.chStatus, "Searching…");
  try {
    const { endpoint, token } = await ctx();
    let items;
    if (el.chSection.value) {
      const mc = await plexGet(
        plexUrl(endpoint, `/library/sections/${encodeURIComponent(el.chSection.value)}/all`, token, { title: q, ...pageParams(0, 40) }),
        { token }
      );
      items = (mc.Metadata || []).map((m) => normaliseMeta(m));
    } else {
      items = await searchLibrary(endpoint, token, q, { searchTypes: "movies,tv", limit: 40 });
    }
    showResults(items.filter((m) => ["show", "movie", "season"].includes(m.type)));
    setText(el.chStatus, "");
  } catch (err) {
    setText(el.chStatus, `Search failed: ${err?.message || err}`);
  }
}

async function showSeasons(show) {
  try {
    const { endpoint, token } = await ctx();
    const res = await listChildren(endpoint, token, show.ratingKey, { start: 0, size: 200 });
    showResults(res.items.filter((m) => m.type === "season").map((m) => ({ ...m, parentTitle: show.title })));
  } catch (err) {
    setText(el.chStatus, `Couldn't load seasons: ${err?.message || err}`);
  }
}

async function listCollections() {
  try {
    const { endpoint, token } = await ctx();
    const keys = el.chSection.value ? [el.chSection.value] : ch.sections.map((s) => s.key);
    const out = [];
    for (const k of keys) {
      const mc = await plexGet(plexUrl(endpoint, `/library/sections/${encodeURIComponent(k)}/collections`, token, pageParams(0, 200)), { token });
      for (const m of mc.Metadata || []) out.push({ ...normaliseMeta(m), type: "collection" });
    }
    showResults(out);
  } catch (err) {
    setText(el.chStatus, `Couldn't load collections: ${err?.message || err}`);
  }
}

async function listPlaylists() {
  try {
    const { endpoint, token } = await ctx();
    const mc = await plexGet(plexUrl(endpoint, "/playlists", token, { playlistType: "video", ...pageParams(0, 200) }), { token });
    showResults((mc.Metadata || []).map((m) => ({ ...normaliseMeta(m), type: "playlist" })));
  } catch (err) {
    setText(el.chStatus, `Couldn't load playlists: ${err?.message || err}`);
  }
}

/** Page through a Plex list endpoint. */
async function allPages(fetchPage, cap) {
  const out = [];
  for (let start = 0; start < 20000; start += 200) {
    const { items, totalSize } = await fetchPage(start);
    out.push(...items);
    if (!items.length || out.length >= totalSize || out.length > cap) break;
  }
  return out;
}

async function pagedList(endpoint, token, path, extra = {}) {
  return async (start) => {
    const mc = await plexGet(plexUrl(endpoint, path, token, { ...extra, ...pageParams(start, 200) }), { token, timeoutMs: 15000 });
    return { items: (mc.Metadata || []).map((m) => normaliseMeta(m)), totalSize: Number(mc.totalSize ?? mc.size ?? 0) };
  };
}

/** Turn the picked sources into the item list the server stores. */
async function expandSources(sources, cap) {
  const { endpoint, token } = await ctx();
  const items = [];
  const seen = new Set();
  const push = (m) => {
    if (!m || seen.has(m.ratingKey)) return;
    if (m.type !== "movie" && m.type !== "episode") return;
    if (!(m.durationMs > 30000)) return;
    seen.add(m.ratingKey);
    items.push({
      ratingKey: String(m.ratingKey),
      type: m.type,
      title: m.title || "Untitled",
      grandparentTitle: m.grandparentTitle || null,
      parentTitle: m.parentTitle || null,
      parentIndex: Number.isFinite(m.parentIndex) ? m.parentIndex : null,
      index: Number.isFinite(m.index) ? m.index : null,
      year: Number.isFinite(m.year) ? m.year : null,
      guid: m.guid || null,
      durationMs: Math.round(m.durationMs),
    });
  };
  const byEpisode = (a, b) => (a.parentIndex ?? 0) - (b.parentIndex ?? 0) || (a.index ?? 0) - (b.index ?? 0);

  for (const s of sources) {
    setText(el.chStatus, `Reading ${s.title}…`);
    if (s.kind === "show") {
      // Whole show: every episode in broadcast order, specials (season 0) left out.
      const eps = await allPages((start) => listAllLeaves(endpoint, token, s.ratingKey, { start, size: 200 }), cap);
      eps.filter((m) => (m.parentIndex ?? 1) > 0).sort(byEpisode).forEach(push);
    } else if (s.kind === "season") {
      const res = await listChildren(endpoint, token, s.ratingKey, { start: 0, size: 1000 });
      res.items.sort(byEpisode).forEach(push);
    } else if (s.kind === "movie") {
      const mc = await plexGet(plexUrl(endpoint, `/library/metadata/${encodeURIComponent(s.ratingKey)}`, token), { token });
      push(normaliseMeta((mc.Metadata || [])[0]));
    } else if (s.kind === "collection") {
      const list = await allPages(await pagedList(endpoint, token, `/library/collections/${encodeURIComponent(s.ratingKey)}/children`), cap);
      for (const m of list) {
        if (m.type === "show") {
          const eps = await allPages((start) => listAllLeaves(endpoint, token, m.ratingKey, { start, size: 200 }), cap);
          eps.filter((e) => (e.parentIndex ?? 1) > 0).sort(byEpisode).forEach(push);
        } else push(m);
      }
    } else if (s.kind === "playlist") {
      const list = await allPages(await pagedList(endpoint, token, `/playlists/${encodeURIComponent(s.ratingKey)}/items`), cap);
      list.forEach(push);
    }
    if (items.length > cap) break;
  }
  return items;
}

async function save() {
  const e = ch.editing;
  if (!e || ch.busy) return;
  e.name = el.chName.value.trim();
  e.group = el.chGroup.value.trim();
  e.mode = el.chMode.value === "shuffle" ? "shuffle" : "inOrder";
  if (!e.name) {
    setText(el.chStatus, "Give the channel a name.");
    el.chName.focus();
    return;
  }
  const cap = state.authLimits?.itemsPerChannel ?? 500;
  el.btnChSave.disabled = true;
  try {
    const items = await expandSources(e.sources, cap);
    if (!items.length) {
      setText(el.chStatus, "None of these has anything playable with a running time.");
      return;
    }
    if (items.length > cap) {
      setText(el.chStatus, `That's more than ${cap} items. Remove something, or pick seasons instead of whole shows.`);
      return;
    }
    const total = items.reduce((sum, it) => sum + it.durationMs, 0);
    setText(el.chStatus, `Saving ${items.length} items (${fmtDuration(total)})…`);
    e.saving = true;
    send({
      t: "channelSave",
      serverId: ch.serverId,
      channel: {
        id: e.id,
        name: e.name,
        group: e.group,
        mode: e.mode,
        sources: e.sources.map(({ kind, ratingKey, title }) => ({ kind, ratingKey, title })),
        items,
      },
    });
  } catch (err) {
    logLine("warn", "channel expand failed", err?.message || String(err));
    setText(el.chStatus, `Couldn't read the library: ${err?.message || err}`);
  } finally {
    el.btnChSave.disabled = !e.sources.length;
  }
}

// ----------------------------------------------------------------
// Wiring
// ----------------------------------------------------------------

export function initChannels() {
  el.chServer.addEventListener("change", () => {
    ch.serverId = el.chServer.value;
    ch.editing = null;
    updateReason();
    renderEditor();
    requestList();
  });
  el.btnChNew.addEventListener("click", () => startEdit(null));
  el.btnChRefresh.addEventListener("click", requestList);
  el.btnChCancel.addEventListener("click", () => {
    ch.editing = null;
    renderEditor();
    renderList();
  });
  el.btnChSave.addEventListener("click", save);
  el.btnChSearch.addEventListener("click", search);
  el.chSearch.addEventListener("keydown", (ev) => {
    if (ev.key === "Enter") search();
  });
  el.btnChCollections.addEventListener("click", listCollections);
  el.btnChPlaylists.addEventListener("click", listPlaylists);

  const prevAuth = wsHooks.onAuth;
  wsHooks.onAuth = (msg) => {
    prevAuth(msg);
    onAuth();
  };
  const prevChannels = wsHooks.onChannels;
  wsHooks.onChannels = (msg) => {
    prevChannels(msg);
    onChannels(msg);
  };
  const prevErr = wsHooks.onServerError;
  wsHooks.onServerError = (msg) => {
    prevErr(msg);
    if (!["LIMIT_REACHED", "BAD_CHANNEL", "NOT_MANAGER", "NOT_CHANNEL_OWNER", "STALE_CONTROL"].includes(msg.code)) return;
    ch.busy = false;
    // The list moved on (another control, the next item): fetch it again.
    if (msg.code === "STALE_CONTROL" || msg.code === "NOT_CHANNEL_OWNER") requestList();
    if (ch.editing) {
      ch.editing.saving = false;
      setText(el.chStatus, errorText(msg.code, msg.message));
    }
    renderList();
  };
}

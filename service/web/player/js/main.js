// Wiring: setup flow, dock panels, and the glue between the player, the sync
// engine and the WebSocket layer.

import { LS_TOKEN, LS_WS_URL, LS_NAME, CHAT_MAX_LINES, defaultWsUrl } from "./config.js?v=__ASSET_V__";
import { el, show, setText, setDisabled, setTone } from "./dom.js?v=__ASSET_V__";
import { state, resetCurrent, clearMediaCaches, wsOpen, isHost, isClient, tokenForCurrent } from "./state.js?v=__ASSET_V__";
import { logLine, showToast, setLogLevel, getLogLevel } from "./log.js?v=__ASSET_V__";
import {
  escapeHtml,
  buildDisplayTitle,
  decodeHtmlEntities,
  msToClock,
  driftLabel,
  clamp,
} from "./util.js?v=__ASSET_V__";
import { plexLoginPin, refreshPlexResources } from "./plex-api.js?v=__ASSET_V__";
import { stopCurrentTranscode, stopTranscodeKeepalive } from "./transcode.js?v=__ASSET_V__";
import * as player from "./player.js?v=__ASSET_V__";
import * as sync from "./sync.js?v=__ASSET_V__";
import * as ws from "./ws.js?v=__ASSET_V__";
import * as browser from "./browser.js?v=__ASSET_V__";
import { initControls, actions, renderTransport, renderScrub, wakeControls } from "./controls.js?v=__ASSET_V__";
import { initSettingsMenu, onTracksChanged as menuTracksChanged, renderAll as renderMenu } from "./settings-menu.js?v=__ASSET_V__";
import { initAutoplay, autoplayHooks } from "./autoplay.js?v=__ASSET_V__";
import { initChannels, onAuth as channelsOnAuth } from "./channels.js?v=__ASSET_V__";

// Boot runs at the very bottom of this file: the `const` declarations below are
// in their temporal dead zone until then.

// ----------------------------------------------------------------
// Setup flow
// ----------------------------------------------------------------

function setStepState(step, value) {
  if (step) step.dataset.state = value;
}

function wireSetup() {
  el.btnPlexLogin.addEventListener("click", async () => {
    setDisabled(el.btnPlexLogin, true);
    setText(el.plexTokenState, "Waiting for the Plex sign-in window…");
    try {
      await plexLoginPin();
      await refreshPlexResources();
      // Already connected: tell the sync server who we are now, and refresh the scoped list.
      if (wsOpen()) {
        ws.sendAuth();
        ws.listRooms();
      }
      showToast("success", "Plex", "Signed in", 2500);
    } catch (e) {
      showToast("error", "Plex", e?.message || "Sign-in failed", 7000);
    } finally {
      setDisabled(el.btnPlexLogin, false);
      renderPlexState();
      renderModeUi();
    }
  });

  el.btnPlexLogout.addEventListener("click", () => {
    // The sync server verified this connection with the old token; leave it.
    ws.disconnect();
    state.plexToken = null;
    localStorage.removeItem(LS_TOKEN);
    state.serverMap.clear();
    clearMediaCaches();
    browser.reset();
    renderPlexState();
    renderModeUi();
    showToast("warn", "Plex", "Signed out", 2500);
  });

  el.btnRefreshResources.addEventListener("click", async () => {
    setDisabled(el.btnRefreshResources, true);
    try {
      await refreshPlexResources();
      showToast("success", "Plex", "Servers refreshed", 2500);
    } catch {
      showToast("error", "Plex", "Could not refresh servers", 6000);
    } finally {
      setDisabled(el.btnRefreshResources, false);
      renderPlexState();
      renderModeUi();
    }
  });

  el.btnWsConnect.addEventListener("click", () => ws.connect());
  el.btnWsDisconnect.addEventListener("click", () => ws.disconnect());

  for (const btn of [el.modeClient, el.modeHost]) {
    btn.addEventListener("click", () => {
      state.mode = btn.dataset.mode;
      renderModeUi();
    });
  }

  el.btnStartHost.addEventListener("click", () => ws.startHosting());
  el.btnStopHost.addEventListener("click", () => ws.stopHosting());

  el.btnInvite.addEventListener("click", async () => {
    if (!state.wsKey) return;
    const url = new URL(window.location.href);
    url.searchParams.set("key", state.wsKey);
    try {
      await navigator.clipboard.writeText(url.toString());
      showToast("success", "Invite", "Link copied to your clipboard", 3000);
    } catch {
      showToast("info", "Invite", url.toString(), 12000);
    }
  });
}

function renderPlexState() {
  const has = !!state.plexToken;
  const count = state.serverMap.size;

  setDisabled(el.btnPlexLogin, has);
  setDisabled(el.btnPlexLogout, !has);
  setDisabled(el.btnRefreshResources, !has);

  setText(el.plexTokenState, has ? (count ? `Signed in · ${count} server${count === 1 ? "" : "s"}` : "Signed in") : "Not signed in");
  setText(el.resourcesState, `${count} server${count === 1 ? "" : "s"}`);
  setStepState(el.stepPlex, has ? "done" : "active");

  renderServerDropdown();
}

function renderServerDropdown() {
  const prev = el.hostServer.value || "";
  el.hostServer.innerHTML = `<option value="">Select server…</option>`;
  for (const [id, srv] of state.serverMap) {
    const opt = document.createElement("option");
    opt.value = id;
    opt.textContent = srv.name;
    el.hostServer.appendChild(opt);
  }
  const keep = Array.from(el.hostServer.options).some((o) => o.value === prev);
  el.hostServer.value = keep ? prev : "";

  // One server: nothing to choose, so choose it.
  if (!el.hostServer.value && state.serverMap.size === 1) {
    el.hostServer.value = state.serverMap.keys().next().value;
  }
}

function renderModeUi() {
  const connected = wsOpen();
  const hasPlex = !!state.plexToken;
  const hostMode = state.mode === "host";

  // Step 2
  setDisabled(el.btnWsConnect, !hasPlex || connected);
  setDisabled(el.btnWsDisconnect, !connected);
  setText(el.wsStateSub, connected ? "Connected" : hasPlex ? "Ready to connect" : "Sign in to Plex first");
  setStepState(el.stepConnect, connected ? "done" : hasPlex ? "active" : "pending");

  // Step 3
  el.modeClient.classList.toggle("is-active", !hostMode);
  el.modeHost.classList.toggle("is-active", hostMode);
  el.modeClient.setAttribute("aria-checked", String(!hostMode));
  el.modeHost.setAttribute("aria-checked", String(hostMode));
  show(el.hostStartRow, hostMode);

  setDisabled(el.btnStartHost, !(connected && hostMode && !isHost()));
  setDisabled(el.btnStopHost, !(connected && isHost()));

  const roleText = isHost()
    ? `Hosting room ${state.wsKey || "…"}`
    : isClient()
      ? `In room ${state.wsKey}`
      : connected
        ? hostMode
          ? "Ready to host"
          : "Pick a room below"
        : "Choose a role";
  setText(el.modeStateSub, roleText);
  setStepState(el.stepMode, state.wsRole ? "done" : connected ? "active" : "pending");

  // Once someone is in a room the setup panel has done its job.
  el.setupPanel.dataset.collapsed = state.wsRole ? "true" : "false";

  // Header
  show(el.pillRoom, !!state.wsKey);
  setText(el.pillRoomCode, state.wsKey || "—");
  show(el.btnInvite, !!state.wsKey);

  // Dock
  show(el.tabLibrary, hostMode);
  setDisabled(el.btnRefreshRooms, !connected);
  setDisabled(el.btnLeave, !(connected && isClient() && !!state.wsKey));

  const canBrowse = hasPlex && state.serverMap.size > 0 && hostMode;
  setDisabled(el.hostServer, !canBrowse);
  setDisabled(el.btnOpenMedia, !canBrowse || !el.hostServer.value);

  const server = state.serverMap.get(String(el.hostServer.value || ""));
  setText(
    el.libraryHint,
    !hasPlex
      ? "Sign in to Plex to browse."
      : !state.serverMap.size
        ? "No Plex servers found."
        : !server
          ? "Choose a server to browse."
          : isHost()
            ? `Browsing ${server.name}`
            : `${server.name} · start hosting to play`
  );
  renderRandomButton();

  const chatOn = connected && !!state.wsRole;
  setDisabled(el.chatTo, !chatOn);
  setDisabled(el.chatText, !chatOn);
  setDisabled(el.btnChatSend, !chatOn);

  if (hostMode && el.tabRooms.getAttribute("aria-selected") === "true" && !isClient()) selectTab("library");
  if (!hostMode && el.tabLibrary.getAttribute("aria-selected") === "true") selectTab("rooms");
}

function renderRandomButton() {
  setDisabled(el.btnHostRandomMovie, !(isHost() && !!state.plexToken && !!el.hostServer.value));
}

// ----------------------------------------------------------------
// Tabs
// ----------------------------------------------------------------

const TABS = {
  library: [el.tabLibrary, el.panelLibrary],
  rooms: [el.tabRooms, el.panelRooms],
  viewers: [el.tabViewers, el.panelViewers],
  chat: [el.tabChat, el.panelChat],
  channels: [el.tabChannels, el.panelChannels],
};

let unreadChat = 0;

function selectTab(name) {
  for (const [key, [tab, panel]] of Object.entries(TABS)) {
    const on = key === name;
    tab.classList.toggle("is-active", on);
    tab.setAttribute("aria-selected", String(on));
    show(panel, on);
  }
  if (name === "chat") {
    unreadChat = 0;
    show(el.tabChatCount, false);
    el.chatText.focus({ preventScroll: true });
  }
}

function wireTabs() {
  for (const [key, [tab]] of Object.entries(TABS)) {
    tab.addEventListener("click", () => selectTab(key));
  }
}

// ----------------------------------------------------------------
// Library
// ----------------------------------------------------------------

function wireLibrary() {
  el.hostServer.addEventListener("change", () => {
    // Libraries belong to a server; the picker reloads for the new one.
    browser.reset();
    renderModeUi();
  });

  el.btnOpenMedia.addEventListener("click", () => browser.openPicker());
  el.btnHostRandomMovie.addEventListener("click", async () => {
    setDisabled(el.btnHostRandomMovie, true);
    try {
      await browser.playRandom();
    } finally {
      renderRandomButton();
    }
  });

  browser.initPicker();
  browser.browserHooks.canPlay = () => isHost();
  browser.browserHooks.onPlay = async (meta, opts = {}) => {
    if (!isHost()) {
      showToast("warn", "Hosting", "Start hosting a room before picking something to play.", 6500);
      return;
    }
    const ctx = browser.context();
    if (!ctx) return;
    await hostPlay(ctx, meta, opts.startMs ?? browser.resumeStartMs(meta));
  };

  // The next episode comes from the server already playing, which need not be
  // the one selected in the library launcher.
  autoplayHooks.playNext = async (meta) => {
    const cur = state.current;
    if (!cur.endpoint) return;
    await hostPlay(
      { serverId: cur.serverId, endpoint: cur.endpoint, token: tokenForCurrent(), serverName: cur.serverName },
      meta,
      0
    );
  };
}

async function hostPlay(ctx, meta, startMs) {
  try {
    renderPlayerState("loading", meta);
    await player.openMedia({
      serverId: ctx.serverId,
      endpoint: ctx.endpoint,
      token: ctx.token,
      serverName: ctx.serverName,
      ratingKey: meta.ratingKey,
      startMs,
      autoplay: true,
    });
    renderNowPlaying();
    ws.sendHostState();
  } catch (e) {
    logLine("error", "could not start playback", e?.message || String(e));
    showToast("error", "Playback", e?.message || "Could not start playback", 8000);
    renderPlayerState();
  }
}

// ----------------------------------------------------------------
// Rooms
// ----------------------------------------------------------------

function wireRooms() {
  el.btnRefreshRooms.addEventListener("click", () => ws.listRooms());
  el.btnLeave.addEventListener("click", () => {
    ws.leaveRoom();
    player.stopPlayback();
    resetCurrent();
    renderPlayerState();
    ws.listRooms();
    renderModeUi();
  });
}

function renderRooms(hosts, servers = []) {
  el.hosts.innerHTML = "";
  setText(el.hostsState, `${hosts.length} room${hosts.length === 1 ? "" : "s"}`);

  if (!state.plexToken) {
    el.hosts.innerHTML = `<div class="row row--empty">Sign in to Plex to see rooms on your servers.</div>`;
    return;
  }
  if (!hosts.length) {
    el.hosts.innerHTML = `<div class="row row--empty">No rooms or channels on your Plex servers right now.</div>`;
    return;
  }

  // The server lists only rooms on Plex servers we can reach, and says which ones in `servers`.
  // One heading per server, then people's rooms, then live channels under their groups.
  const order = servers.length
    ? servers.map((s) => ({ id: String(s.serverId), name: s.serverName || s.serverId }))
    : [];
  const known = new Set(order.map((s) => s.id));
  for (const h of hosts) {
    const id = String(h.serverId || h.source?.serverId || "");
    if (id && !known.has(id)) {
      known.add(id);
      order.push({ id, name: h.source?.serverName || id });
    }
  }

  const heading = (text, cls = "rows__head") => {
    const head = document.createElement("div");
    head.className = cls;
    head.textContent = text;
    el.hosts.appendChild(head);
  };

  for (const srv of order) {
    const mine = hosts.filter((h) => String(h.serverId || h.source?.serverId || "") === srv.id);
    if (!mine.length) continue;
    heading(srv.name, "rows__head rows__head--server");
    const userRooms = mine.filter((h) => !h.isAutoHost);
    const channels = mine
      .filter((h) => h.isAutoHost)
      .sort((a, b) => (a.channel?.order ?? 1e9) - (b.channel?.order ?? 1e9));
    if (userRooms.length) {
      heading(`Rooms · ${userRooms.length}`);
      for (const h of userRooms) renderRoomRow(h);
    }
    // Each group once, in the order of its first channel (as the TV app lists them).
    const groups = new Map();
    for (const h of channels) {
      const group = h.channel?.group || "Channels";
      if (!groups.has(group)) groups.set(group, []);
      groups.get(group).push(h);
    }
    for (const [group, list] of groups) {
      heading(`${group} · ${list.length}`);
      for (const h of list) renderRoomRow(h);
    }
  }
}

function renderRoomRow(h) {
  const title = h.media ? buildDisplayTitle(h.media, null, true) : "Nothing playing";
  const server = h.source?.serverName || h.source?.serverId || "unknown server";
  const mine = state.wsKey === h.key;

  const div = document.createElement("div");
  div.className = `row${mine ? " row--mine" : ""}`;
  div.innerHTML = `
    <div class="row__main">
      <div class="row__title">
        ${escapeHtml(h.hostName || "Host")}
        <span class="pill pill--quiet">${escapeHtml(h.key)}</span>
        ${h.playing ? `<span class="pill pill--dot pill--good">playing</span>` : `<span class="pill pill--dot">paused</span>`}
      </div>
      <div class="row__sub">${escapeHtml(decodeHtmlEntities(title))}</div>
      <div class="row__meta">${escapeHtml(server)} · ${Number(h.clientCount) || 0} watching</div>
    </div>
    <div class="row__actions"></div>
  `;

  const btn = document.createElement("button");
  btn.type = "button";
  btn.className = mine ? "btn" : "btn btn--primary";
  btn.textContent = mine ? "Joined" : "Join";
  btn.disabled = mine;
  btn.addEventListener("click", () => {
    player.stopPlayback();
    resetCurrent();
    renderPlayerState("loading");
    ws.joinRoom(h.key);
    renderModeUi();
  });
  div.querySelector(".row__actions").appendChild(btn);

  el.hosts.appendChild(div);
}

// ----------------------------------------------------------------
// Viewers
// ----------------------------------------------------------------

let viewersTimer = null;

function startViewersLoop() {
  stopViewersLoop();
  viewersTimer = setInterval(renderViewers, 700);
}

function stopViewersLoop() {
  if (viewersTimer) clearInterval(viewersTimer);
  viewersTimer = null;
}

function peerIcon(p) {
  const st = String(p.playbackState || "").toLowerCase();
  if (st === "buffering" || st === "loading") return "⏳";
  if (st === "ended") return "⏹";
  if (p.playing) return "▶";
  if (st === "paused" || p.playing === false) return "⏸";
  return "•";
}

function renderViewers() {
  const peers = Array.from(state.peerStates.values());
  setText(el.pillViewersCount, String(peers.length));
  setText(el.tabViewersCount, String(peers.length));
  show(el.pillViewers, peers.length > 0);

  el.viewers.innerHTML = "";
  if (!peers.length) {
    el.viewers.innerHTML = `<div class="row row--empty">No one else is here yet.</div>`;
    return;
  }

  const hostMs = sync.hostPositionMs();

  peers.sort((a, b) => {
    const ar = a.role === "host" ? 0 : 1;
    const br = b.role === "host" ? 0 : 1;
    if (ar !== br) return ar - br;
    return String(a.name || "").localeCompare(String(b.name || ""));
  });

  for (const p of peers) {
    const name = p.name || (p.role === "host" ? "Host" : "Viewer");
    const pos = Number.isFinite(p.posMs) ? msToClock(p.posMs) : "—";
    const drift = hostMs != null && Number.isFinite(p.posMs) && p.role !== "host" ? p.posMs - hostMs : null;
    const stale = p.updatedAt && Date.now() - p.updatedAt > 3500;
    const isMe = p.id === state.wsId;

    const driftTone = drift == null ? "" : Math.abs(drift) < 500 ? "good" : Math.abs(drift) < 2000 ? "warn" : "bad";

    const div = document.createElement("div");
    div.className = "row row--compact";
    div.innerHTML = `
      <div class="row__main">
        <div class="row__title">
          ${escapeHtml(name)}${isMe ? ` <span class="pill pill--quiet">you</span>` : ""}
          ${p.role === "host" ? `<span class="pill pill--quiet">host</span>` : ""}
          ${stale ? `<span class="pill pill--dot pill--warn">stale</span>` : ""}
        </div>
        <div class="row__meta">${peerIcon(p)} ${escapeHtml(pos)}</div>
      </div>
      <div class="row__actions">
        ${drift != null ? `<span class="pill pill--dot pill--${driftTone}">${escapeHtml(driftLabel(drift))}</span>` : ""}
      </div>
    `;
    el.viewers.appendChild(div);
  }
}

// ----------------------------------------------------------------
// Chat
// ----------------------------------------------------------------

function wireChat() {
  el.btnChatSend.addEventListener("click", sendChat);
  el.chatText.addEventListener("keydown", (e) => {
    if (e.key === "Enter" && !e.shiftKey) {
      e.preventDefault();
      sendChat();
    }
  });
}

function sendChat() {
  const ok = ws.sendChat({ text: el.chatText.value, to: el.chatTo.value || "all" });
  if (ok) el.chatText.value = "";
}

function addChatLine({ at, fromName, text, level }) {
  const empty = el.chatLog.querySelector(".chatLog__empty");
  if (empty) empty.remove();

  const time = new Date(at || Date.now()).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
  const line = document.createElement("div");
  line.className = `chatLine chatLine--${level || "info"}`;
  line.innerHTML = `
    <span class="chatLine__time">${escapeHtml(time)}</span>
    <span class="chatLine__who">${escapeHtml(fromName || "unknown")}</span>
    <span class="chatLine__text">${escapeHtml(text)}</span>
  `;
  el.chatLog.appendChild(line);

  while (el.chatLog.childNodes.length > CHAT_MAX_LINES) el.chatLog.removeChild(el.chatLog.firstChild);
  el.chatLog.scrollTop = el.chatLog.scrollHeight;

  if (el.tabChat.getAttribute("aria-selected") !== "true") {
    unreadChat += 1;
    setText(el.tabChatCount, String(unreadChat));
    show(el.tabChatCount, true);
  }
}

function rebuildChatRecipients() {
  const prev = el.chatTo.value || "all";
  el.chatTo.innerHTML = `<option value="all">Everyone</option>`;
  for (const p of state.lastPeers) {
    if (!p?.id || p.id === state.wsId) continue;
    const opt = document.createElement("option");
    opt.value = `peer:${p.id}`;
    opt.textContent = p.name || (p.role === "host" ? "Host" : "Viewer");
    el.chatTo.appendChild(opt);
  }
  const keep = Array.from(el.chatTo.options).some((o) => o.value === prev);
  el.chatTo.value = keep ? prev : "all";
}

// ----------------------------------------------------------------
// Log drawer
// ----------------------------------------------------------------

function wireLog() {
  const toggle = () => {
    const open = el.logDrawer.hidden;
    show(el.logDrawer, open);
    el.btnLogToggle.setAttribute("aria-expanded", String(open));
  };
  el.btnLogToggle.addEventListener("click", toggle);
  el.btnLogClose.addEventListener("click", () => {
    show(el.logDrawer, false);
    el.btnLogToggle.setAttribute("aria-expanded", "false");
  });
  el.logLevel.addEventListener("change", () => setLogLevel(el.logLevel.value));
}

// ----------------------------------------------------------------
// Now playing
// ----------------------------------------------------------------

/**
 * Render the title from `current.meta`, which comes from Plex.
 *
 * The old client painted the host's payload straight onto the screen and then
 * computed a corrected title that it never applied - the line that would have
 * done it was commented out. That is what produced "S??E??" for viewers whose
 * host had not sent season and episode numbers.
 */
function renderNowPlaying() {
  const meta = state.current.meta;

  if (!meta) {
    setText(el.nowPlaying, "(none)");
    show(el.watchedPill, false);
    show(el.resumePill, false);
    return;
  }

  el.nowPlaying.textContent = decodeHtmlEntities(buildDisplayTitle(meta, state.current.ratingKey, true));

  const dur = meta.durationMs || 0;
  const vo = meta.viewOffsetMs || 0;
  const watched = meta.viewCount > 0 || (dur > 0 && vo / dur >= 0.92);
  const resumable = !watched && dur > 0 && vo > 30000;

  show(el.watchedPill, watched);
  show(el.resumePill, resumable);
  if (resumable) setText(el.resumePill, `Resume ${msToClock(vo)}`);

  renderMenu();
}

function renderPlayerState(forced, pendingMeta) {
  const hasMedia = !!state.current.ratingKey;
  const st = forced || (hasMedia ? "playing" : "empty");
  el.playerShell.dataset.state = st;

  show(el.playerPlaceholder, st === "empty");
  if (st === "empty") {
    setText(el.playerPlaceholderText, "Nothing playing yet");
    setText(
      el.playerPlaceholderHint,
      state.mode === "host"
        ? "Start hosting, then pick something from your library."
        : "Join a room to watch along."
    );
    setText(el.nowPlaying, "(none)");
    setText(el.nowMeta, "");
    show(el.watchedPill, false);
    show(el.resumePill, false);
    show(el.streamInfoPill, false);
  }

  if (st === "loading" && pendingMeta) {
    el.nowPlaying.textContent = decodeHtmlEntities(buildDisplayTitle(pendingMeta, pendingMeta.ratingKey, true));
  }

  renderTransport();
}

function setSyncBadge(tone, text) {
  const show_ = !!state.wsRole;
  show(el.syncBadge, show_);
  setTone(el.syncBadge, tone);
  setText(el.syncBadgeText, text);

  setTone(el.pillSync, tone);
  setText(el.pillSync, text);
}

// ----------------------------------------------------------------
// Hooks
// ----------------------------------------------------------------

function wirePlayerHooks() {
  player.hooks.onStatus = (text) => {
    if (text) {
      setText(el.playerSpinnerText, text);
      show(el.playerSpinner, true);
      el.playerShell.dataset.state = "loading";
      show(el.playerPlaceholder, false);
    } else {
      show(el.playerSpinner, false);
      if (state.current.ratingKey) el.playerShell.dataset.state = "playing";
    }
  };

  player.hooks.onTracksChanged = () => {
    menuTracksChanged();
    renderNowPlaying();
  };

  player.hooks.onStreamInfo = (text) => {
    setText(el.streamInfoPill, text);
    show(el.streamInfoPill, !!text);
  };

  player.hooks.onLoadFailed = (reason) => {
    setSyncBadge("bad", "playback failed");
    setText(el.nowMeta, reason || "");
    showToast("error", "Playback", reason || "Playback could not start", 9000);
    logLine("error", "playback failed:", reason || "");
  };

  player.hooks.onLoaded = () => {
    setText(el.nowMeta, "");
    renderPlayerState();
    renderNowPlaying();
  };
}

function wireSyncHooks() {
  sync.syncHooks.onSyncState = (tone, text) => setSyncBadge(tone, text);
  sync.syncHooks.onMediaChanged = () => {
    renderPlayerState();
    renderNowPlaying();
  };
  sync.syncHooks.onProgress = () => {};
}

function wireWsHooks() {
  ws.wsHooks.onConnectionChanged = (connected) => {
    if (connected) startViewersLoop();
    else {
      stopViewersLoop();
      player.stopPlayback();
      resetCurrent();
      renderPlayerState();
      el.hosts.innerHTML = "";
      setText(el.hostsState, "0 rooms");
      channelsOnAuth();
      if (el.tabChannels.getAttribute("aria-selected") === "true") selectTab("rooms");
    }
    renderModeUi();
    renderViewers();
  };

  ws.wsHooks.onRoleChanged = () => {
    renderModeUi();
    renderMenu();
  };

  ws.wsHooks.onRooms = (hosts, servers) => renderRooms(hosts, servers);

  ws.wsHooks.onPeers = () => {
    rebuildChatRecipients();
    renderViewers();
  };

  ws.wsHooks.onChat = (line) => addChatLine(line);

  ws.wsHooks.onHostControl = (msg) => {
    const a = msg.action;
    if (a === "play") el.video.play().catch(() => {});
    else if (a === "pause") el.video.pause();
    else if (a === "seek" && Number.isFinite(msg.posMs)) player.seekTo(msg.posMs);
    else if (a === "stop") {
      player.stopPlayback();
      resetCurrent();
      renderPlayerState();
    }
  };

  ws.wsHooks.onRoomEnded = (code) => {
    player.stopPlayback();
    resetCurrent();
    ws.leaveRoom();
    renderPlayerState();
    renderModeUi();
    ws.listRooms();
    setSyncBadge("idle", code === "HOST_LEFT" ? "host left" : "room closed");
  };
}

// ----------------------------------------------------------------
// Transport (role-aware)
// ----------------------------------------------------------------

function wireTransport() {
  // Sync corrects drift by nudging playbackRate a few percent (see sync.js).
  // With pitch preservation on (the browser default), every nudge makes the
  // engine time-stretch audio in real time, and doing that every second is a
  // reliable source of crackling. Off, a small rate change just resamples.
  el.video.preservesPitch = false;
  el.video.mozPreservesPitch = false;
  el.video.webkitPreservesPitch = false;

  // A client asks the host to move the room; only the host acts directly.
  actions.play = () => {
    if (isClient()) ws.sendControl("play");
    else {
      el.video.play().catch(() => {});
      if (isHost()) setTimeout(ws.sendHostState, 50);
    }
  };

  actions.pause = () => {
    if (isClient()) ws.sendControl("pause");
    else {
      el.video.pause();
      if (isHost()) setTimeout(ws.sendHostState, 50);
    }
  };

  actions.seek = (absMs) => {
    const target = clamp(Math.floor(absMs || 0), 0, Math.max(0, player.durationMs() - 1000));
    if (isClient()) {
      ws.sendControl("seek", target);
      setSyncBadge("warn", "asking host to seek");
    } else {
      player.seekTo(target).then(() => {
        if (isHost()) ws.sendHostState();
      });
    }
  };

  actions.seekBy = (deltaMs) => actions.seek(player.positionMs() + deltaMs);

  // Host: mirror local transport onto the room.
  for (const evt of ["play", "pause", "seeking", "ended"]) {
    el.video.addEventListener(evt, () => {
      if (isHost()) ws.sendHostState();
    });
  }

  el.video.addEventListener("play", () => player.sendTimeline("playing"));
  el.video.addEventListener("pause", () => player.sendTimeline("paused"));
  el.video.addEventListener("ended", () => player.endWatchProgress("stopped"));
  el.video.addEventListener("error", () => setSyncBadge("bad", "video error"));
}

// ----------------------------------------------------------------
// Lifecycle
// ----------------------------------------------------------------

function wireLifecycle() {
  // Release the transcoder and file the final watch-progress report. Without
  // this every closed tab leaves a transcode running until Plex times it out.
  window.addEventListener("pagehide", () => {
    stopTranscodeKeepalive();
    try {
      player.endWatchProgress("stopped");
    } catch {}
    try {
      stopCurrentTranscode();
    } catch {}
  });

  // Keep the scrub bar honest when the tab comes back to the foreground.
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden) {
      renderScrub();
      wakeControls();
    }
  });
}

// ----------------------------------------------------------------
// Boot
// ----------------------------------------------------------------

function boot() {
  el.wsUrl.value = localStorage.getItem(LS_WS_URL) || "";
  el.wsUrl.placeholder = `${defaultWsUrl()} (automatic)`;
  el.clientName.value = localStorage.getItem(LS_NAME) || "WebClient";
  el.logLevel.value = getLogLevel();

  initControls();
  initSettingsMenu();
  initAutoplay();
  wireSetup();
  wireTabs();
  wireLibrary();
  wireRooms();
  wireChat();
  wireLog();
  wirePlayerHooks();
  wireSyncHooks();
  wireWsHooks();
  initChannels();
  wireTransport();
  wireLifecycle();

  renderPlexState();
  renderModeUi();
  renderPlayerState();
  renderViewers();
  selectTab(state.mode === "host" ? "library" : "rooms");

  if (state.plexToken) {
    refreshPlexResources()
      .then(() => {
        renderPlexState();
        renderModeUi();
      })
      .catch((e) => logLine("warn", "could not load Plex servers", e?.message || String(e)));
  }

  logLine("info", "Krex web player ready");
}

boot();

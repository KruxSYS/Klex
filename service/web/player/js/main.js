// Wiring: setup flow, dock panels, and the glue between the player, the sync
// engine and the WebSocket layer.

import { LS_TOKEN, LS_WS_URL, LS_NAME, LS_SERVER, CHAT_MAX_LINES, defaultWsUrl } from "./config.js?v=__ASSET_V__";
import { el, show, setText, setDisabled, setTone } from "./dom.js?v=__ASSET_V__";
import { flow, go, currentScreen, renderSteps, initFlow } from "./flow.js?v=__ASSET_V__";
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
import { initChannels, onAuth as channelsOnAuth, hasChannelServers } from "./channels.js?v=__ASSET_V__";
import { initSchedule, renderSchedule, renderScheduleChrome } from "./schedule.js?v=__ASSET_V__";

// Boot runs at the very bottom of this file: the `const` declarations below are
// in their temporal dead zone until then.

// ----------------------------------------------------------------
// Flow: sign in → server → host or join → watch (screens in js/flow.js)
// ----------------------------------------------------------------

/** The Plex server picked on the server screen (or the only one). */
function selectedServerId() {
  const id = flowState.serverId;
  return id && state.serverMap.has(id) ? id : null;
}

function selectedServerName() {
  const id = selectedServerId();
  return id ? state.serverMap.get(id)?.name || "your server" : "";
}

const flowState = {
  serverId: localStorage.getItem(LS_SERVER) || null,
  loadingServers: false,
  lastHosts: [],
  lastServers: [],
};

function chooseServer(id) {
  flowState.serverId = id;
  try {
    localStorage.setItem(LS_SERVER, id);
  } catch {}
  // Host, the picker and "Surprise me" all browse the server in #hostServer.
  if (el.hostServer.value !== id) {
    el.hostServer.value = id;
    browser.reset();
  }
}

/** Where a signed-in user belongs when not in a room: the server screen until one is chosen. */
function homeScreen() {
  if (!state.plexToken) return "signin";
  if (!state.serverMap.size) return flowState.loadingServers ? "signin" : "server";
  if (!selectedServerId()) {
    if (state.serverMap.size === 1) chooseServer(state.serverMap.keys().next().value);
    else return "server";
  }
  return "choice";
}

/** Show the screen a user belongs on, unless they are in a room (the player stays). */
function goHome() {
  if (state.wsRole && currentScreen() === "watch") return;
  go(homeScreen());
  renderFlow();
}

function ensureConnected() {
  if (state.plexToken && state.serverMap.size && !state.ws) ws.connect();
}

/** Enter the room screen: mount the player, then play/join. */
function enterWatch() {
  if (currentScreen() !== "watch") go("watch");
  selectTab(isHost() ? "library" : state.channel ? "schedule" : "viewers");
  renderFlow();
}

/** "Leave room": end hosting or leave, stop playback, unmount the player, back to the choice. */
function leaveRoomFlow() {
  const wasHost = isHost();
  player.stopPlayback();
  resetCurrent();
  if (wasHost) ws.restart(); // the server closes a host's room with its socket
  else {
    ws.leaveRoom();
    ws.listRooms();
  }
  renderPlayerState();
  go(selectedServerId() ? "choice" : homeScreen());
  renderFlow();
}

function wireFlow() {
  initFlow();
  flow.onStep = (step, target) => {
    if (currentScreen() === "watch") return; // "Leave room" is the way out of a room
    if (step === 2) {
      if (isHost()) ws.restart();
      go("server");
    } else if (step === 3) {
      if (isHost() && currentScreen() === "host") ws.restart();
      go(target || "choice");
    }
    renderFlow();
  };

  el.btnPlexLogin.addEventListener("click", async () => {
    setDisabled(el.btnPlexLogin, true);
    setText(el.plexTokenState, "Waiting for the Plex sign-in window…");
    try {
      await plexLoginPin();
      flowState.loadingServers = true;
      renderFlow();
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
      flowState.loadingServers = false;
      setDisabled(el.btnPlexLogin, false);
      renderPlexState();
      ensureConnected();
      goHome();
    }
  });

  el.btnPlexLogout.addEventListener("click", () => {
    // The sync server verified this connection with the old token; leave it.
    player.stopPlayback();
    resetCurrent();
    ws.disconnect();
    state.plexToken = null;
    localStorage.removeItem(LS_TOKEN);
    state.serverMap.clear();
    clearMediaCaches();
    browser.reset();
    renderPlexState();
    go("signin");
    renderFlow();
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
      ensureConnected();
      renderFlow();
    }
  });

  el.btnServerContinue.addEventListener("click", () => {
    const picked = el.serverList.querySelector("input:checked")?.value;
    if (!picked) return;
    chooseServer(picked);
    ensureConnected();
    if (wsOpen()) ws.listRooms();
    go("choice");
    renderFlow();
  });
  el.btnChangeServer.addEventListener("click", () => {
    go("server");
    renderFlow();
  });

  el.btnChooseHost.addEventListener("click", () => {
    state.mode = "host";
    go("host");
    if (!isHost()) ws.startHosting();
    renderFlow();
  });
  el.btnChooseJoin.addEventListener("click", () => {
    state.mode = "client";
    go("join");
    ws.listRooms();
    renderFlow();
  });
  el.btnOpenChannels.addEventListener("click", () => {
    go("channels");
    renderFlow();
  });
  el.btnJoinHostInstead.addEventListener("click", () => el.btnChooseHost.click());
  el.btnJoinRefresh.addEventListener("click", () => ws.listRooms());
  el.btnWsReconnect.addEventListener("click", () => {
    ws.restart();
    showToast("info", "Connection", "Reconnecting…", 2500);
  });

  el.btnLeave.addEventListener("click", leaveRoomFlow);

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

  show(el.btnPlexLogout, has);
  setText(
    el.plexTokenState,
    has ? (flowState.loadingServers ? "Signed in · loading your Plex servers…" : count ? `Signed in · ${count} server${count === 1 ? "" : "s"}` : "Signed in · no Plex servers found") : "Not signed in"
  );
  setText(el.resourcesState, `${count} server${count === 1 ? "" : "s"}`);

  renderServerDropdown();
  renderServerList();
}

function renderServerDropdown() {
  el.hostServer.innerHTML = `<option value="">Select server…</option>`;
  for (const [id, srv] of state.serverMap) {
    const opt = document.createElement("option");
    opt.value = id;
    opt.textContent = srv.name;
    el.hostServer.appendChild(opt);
  }
  el.hostServer.value = selectedServerId() || "";
}

/** The server screen: one radio card per server, the current choice preselected. */
function renderServerList() {
  const cur = selectedServerId();
  el.serverList.innerHTML = "";
  if (!state.serverMap.size) {
    el.serverList.innerHTML = `<div class="row row--empty">No Plex servers found for this account. Refresh, or sign in with another account.</div>`;
  }
  let i = 0;
  for (const [id, srv] of state.serverMap) {
    const label = document.createElement("label");
    label.className = "choiceList__opt";
    const input = document.createElement("input");
    input.type = "radio";
    input.name = "plexServer";
    input.value = id;
    input.checked = cur ? id === cur : i === 0;
    input.addEventListener("change", () => setDisabled(el.btnServerContinue, false));
    const text = document.createElement("span");
    text.innerHTML = `<strong>${escapeHtml(srv.name)}</strong><small>${srv.owned ? "Your server" : "Shared with you"}</small>`;
    label.append(input, text);
    el.serverList.appendChild(label);
    i += 1;
  }
  setDisabled(el.btnServerContinue, !state.serverMap.size);
}

/** Everything on the flow screens that depends on state. */
function renderFlow() {
  const connected = wsOpen();
  const serverName = selectedServerName();
  renderSteps(serverName);

  // Choice
  setText(el.choiceServer, serverName ? `On ${serverName}` : "Choose a Plex server first");
  setDisabled(el.btnChooseHost, !connected || !serverName);
  setDisabled(el.btnChooseJoin, !connected || !serverName);
  const info = ws.connectionInfo();
  setText(
    el.wsStateSub,
    connected
      ? "Connected to the sync server."
      : info.lastFailure
        ? `Can't reach the sync server (${info.url}): ${info.lastFailure}. Retrying…`
        : "Connecting to the sync server…"
  );
  el.wsStateSub.dataset.tone = connected ? "good" : info.lastFailure ? "bad" : "idle";
  show(el.btnChangeServer, state.serverMap.size > 1);
  show(el.btnOpenChannels, connected && hasChannelServers());

  // Join
  setText(el.joinServer, serverName ? `Rooms and live channels on ${serverName}.` : "");
  setDisabled(el.btnRefreshRooms, !connected);

  // Host
  const server = state.serverMap.get(String(el.hostServer.value || ""));
  setText(
    el.hostRoomState,
    isHost() && state.wsKey
      ? `Room ${state.wsKey} is open on ${serverName}. Pick something to start watching; others can join from their TV or this page.`
      : !connected
        ? "Waiting for the sync server…"
        : "Opening your room…"
  );
  setDisabled(el.btnOpenMedia, !(isHost() && state.wsKey && server));
  setText(el.libraryHint, !server ? "" : `Browsing ${server.name}`);
  renderRandomButton();

  // Watch
  setText(el.watchTitle, isHost() ? `Hosting room ${state.wsKey || "…"}` : isClient() ? `Room ${state.wsKey}` : "Room");
  setText(el.watchSub, serverName);
  show(el.btnLeave, currentScreen() === "watch");
  show(el.tabLibrary, isHost());
  renderChannelRoom();

  // Header: a client's pill follows its sync state (setSyncBadge); a host's says it is hosting.
  if (isHost()) {
    setTone(el.pillSync, "good");
    setText(el.pillSync, state.wsKey ? "hosting" : "opening room");
  } else if (!state.wsRole) {
    setTone(el.pillSync, connected ? "idle" : "warn");
    setText(el.pillSync, connected ? "not in a room" : "no sync");
  }
  show(el.pillRoom, !!state.wsKey);
  setText(el.pillRoomCode, state.wsKey || "—");
  show(el.btnInvite, !!state.wsKey);

  const chatOn = connected && !!state.wsRole;
  setDisabled(el.chatTo, !chatOn);
  setDisabled(el.chatText, !chatOn);
  setDisabled(el.btnChatSend, !chatOn);
}

function renderRandomButton() {
  const off = !(isHost() && !!state.wsKey && !!state.plexToken && !!el.hostServer.value);
  setDisabled(el.btnHostRandomMovie, off);
  setDisabled(el.btnHostRandomWatch, off);
}

/** "Surprise me": the server's movie and TV libraries as buttons; a pick plays something random from it. */
async function openRandomPicker() {
  el.randomLibs.innerHTML = "";
  setText(el.randomModalStatus, "Loading libraries…");
  show(el.randomModalStatus, true);
  if (!el.randomModal.open) el.randomModal.showModal();
  el.btnRandomCancel.focus();
  let sections;
  try {
    sections = await browser.randomSections();
  } catch (e) {
    setText(el.randomModalStatus, e?.message || "Could not reach this Plex server.");
    return;
  }
  if (!sections.length) {
    setText(el.randomModalStatus, "This server has no movie or TV libraries.");
    return;
  }
  show(el.randomModalStatus, false);
  for (const sec of sections) {
    const b = document.createElement("button");
    b.type = "button";
    b.className = "btn pickModal__opt";
    b.innerHTML = `<strong>${escapeHtml(sec.title)}</strong><span>${sec.type === "show" ? "A random episode" : "A random movie"}</span>`;
    b.addEventListener("click", async () => {
      el.randomModal.close();
      setDisabled(el.btnHostRandomMovie, true);
      setDisabled(el.btnHostRandomWatch, true);
      try {
        await browser.playRandomFrom(sec);
      } finally {
        renderRandomButton();
      }
    });
    el.randomLibs.appendChild(b);
  }
  el.randomLibs.firstElementChild?.focus();
}

// ----------------------------------------------------------------
// Tabs
// ----------------------------------------------------------------

const TABS = {
  library: [el.tabLibrary, el.panelLibrary],
  schedule: [el.tabSchedule, el.panelSchedule],
  viewers: [el.tabViewers, el.panelViewers],
  chat: [el.tabChat, el.panelChat],
};

let unreadChat = 0;

function selectTab(name, { focusChat = true } = {}) {
  for (const [key, [tab, panel]] of Object.entries(TABS)) {
    const on = key === name;
    tab.classList.toggle("is-active", on);
    tab.setAttribute("aria-selected", String(on));
    // Roving tabindex: Tab reaches the selected tab, the arrows the others.
    tab.tabIndex = on ? 0 : -1;
    show(panel, on);
  }
  if (name === "chat") {
    unreadChat = 0;
    show(el.tabChatCount, false);
    if (focusChat) el.chatText.focus({ preventScroll: true });
  }
}

/** The tab that is selected now. */
function activeTab() {
  return Object.entries(TABS).find(([, [tab]]) => tab.getAttribute("aria-selected") === "true")?.[0] || null;
}

/**
 * A live channel's room: the Schedule tab and, for its creator / the server owner, the Skip button.
 * A hidden tab never stays selected.
 */
function renderChannelRoom() {
  renderScheduleChrome();
  show(el.btnChannelSkip, !!state.channel?.canControl && isClient());
  const cur = activeTab();
  if (cur && TABS[cur][0].hidden) selectTab("viewers");
}

function wireTabs() {
  // Left / Right (and Home / End) move between the visible tabs, as a tablist should.
  el.tabViewers.parentElement.addEventListener("keydown", (e) => {
    if (!["ArrowLeft", "ArrowRight", "Home", "End"].includes(e.key)) return;
    const tabs = Object.values(TABS).map(([tab]) => tab).filter((t) => !t.hidden);
    const i = tabs.indexOf(document.activeElement);
    if (i < 0) return;
    e.preventDefault();
    const j = e.key === "Home" ? 0 : e.key === "End" ? tabs.length - 1 : (i + (e.key === "ArrowRight" ? 1 : -1) + tabs.length) % tabs.length;
    tabs[j].focus();
    selectTab(tabs[j].dataset.tab, { focusChat: false });
  });
  for (const [key, [tab]] of Object.entries(TABS)) {
    tab.addEventListener("click", () => selectTab(key));
  }
}

// ----------------------------------------------------------------
// Library
// ----------------------------------------------------------------

function wireLibrary() {
  el.btnOpenMedia.addEventListener("click", () => browser.openPicker());
  el.btnOpenMediaWatch.addEventListener("click", () => browser.openPicker());
  // Surprise me (host screen and the Library tab): pick a library first, then play something random from it.
  el.btnHostRandomMovie.addEventListener("click", openRandomPicker);
  el.btnHostRandomWatch.addEventListener("click", openRandomPicker);
  el.btnRandomCancel.addEventListener("click", () => el.randomModal.close());
  el.randomModal.addEventListener("click", (e) => {
    if (e.target === el.randomModal) el.randomModal.close(); // a click on the backdrop
  });

  browser.initPicker();
  browser.browserHooks.canPlay = () => isHost();
  browser.browserHooks.onPlay = async (meta, opts = {}) => {
    if (!isHost() || !state.wsKey) {
      showToast("warn", "Hosting", "Your room isn't open yet. Wait a moment and pick again.", 6500);
      return;
    }
    const ctx = browser.context();
    if (!ctx) return;
    // ✅ The player is mounted before anything is loaded into it.
    enterWatch();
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
}

/** The join screen: rooms and channels on the chosen server only (the sync server sends all of ours). */
function renderRooms(allHosts, servers = []) {
  flowState.lastHosts = allHosts;
  flowState.lastServers = servers;
  const sid = selectedServerId();
  const hosts = sid ? allHosts.filter((h) => String(h.serverId || h.source?.serverId || "") === sid) : allHosts;
  el.hosts.innerHTML = "";
  setText(el.hostsState, `${hosts.length} room${hosts.length === 1 ? "" : "s"}`);

  const empty = !hosts.length;
  show(el.joinEmpty, empty);
  show(el.hosts, !empty);
  if (empty) {
    setText(el.joinEmptyText, `No rooms or live channels on ${selectedServerName() || "this server"} right now. Host one, or check again in a moment.`);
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
    // ✅ Mount the player first: joining starts loading the host's item into it.
    enterWatch();
    renderPlayerState("loading");
    ws.joinRoom(h.key);
    renderFlow();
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
      isHost() ? "Pick something from your library (Library tab)." : "Waiting for the host to play something."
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
      channelsOnAuth();
    }
    renderFlow();
    renderViewers();
  };

  ws.wsHooks.onRoleChanged = (role) => {
    if (role === "client" && currentScreen() !== "watch") {
      // An invite link (?key=) joins straight away: the player goes up first.
      enterWatch();
    } else if (!role && !ws.isRejoining()) {
      // Out of a room (ended, refused, lost as host): the player comes down again.
      if (currentScreen() === "watch") {
        player.stopPlayback();
        resetCurrent();
        go(homeScreen());
      } else if (currentScreen() === "host" && state.ws == null) {
        go(homeScreen());
      }
    }
    renderFlow();
    renderMenu();
  };

  ws.wsHooks.onRooms = (hosts, servers) => renderRooms(hosts, servers);

  // Joining a live channel opens its Schedule; a people's room has none.
  ws.wsHooks.onChannelRoom = (channel) => {
    renderSchedule();
    renderChannelRoom();
    if (channel) selectTab("schedule");
  };
  ws.wsHooks.onSchedule = () => {
    renderSchedule();
    renderChannelRoom();
  };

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
    if (currentScreen() === "watch" || currentScreen() === "host") go(homeScreen());
    renderFlow();
    ws.listRooms();
    setSyncBadge("idle", code === "HOST_LEFT" ? "host left" : "room closed");
  };

  // The choice screen shows "Manage live channels" once the auth reply lists a server.
  const prevAuth = ws.wsHooks.onAuth;
  ws.wsHooks.onAuth = (msg) => {
    prevAuth(msg);
    renderFlow();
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
  wireFlow();
  wireTabs();
  initSchedule();
  // A live channel's creator / server owner: skip to the next item for everyone.
  el.btnChannelSkip.addEventListener("click", () => {
    if (state.channel?.canControl) ws.sendControl("skip");
  });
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
  renderPlayerState();
  renderViewers();
  selectTab("viewers");

  if (state.plexToken) {
    flowState.loadingServers = true;
    renderPlexState();
    refreshPlexResources()
      .catch((e) => logLine("warn", "could not load Plex servers", e?.message || String(e)))
      .finally(() => {
        flowState.loadingServers = false;
        renderPlexState();
        ensureConnected();
        goHome();
      });
  }
  goHome();

  logLine("info", "Klex web player ready");
}

boot();

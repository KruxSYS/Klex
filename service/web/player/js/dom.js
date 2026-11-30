// Single place that reaches into player.html. Everything else takes elements
// from here, so a markup rename is a one-file change.

// ✅ The player (video, controls, settings menu) is not in the page until a room is hosted or
// joined (js/flow.js). Its markup is the #tplStage template: it is cloned here once, detached, so
// every module can take its elements at import and wire them as before; mountStage() puts the
// node into the page and unmountStage() takes it out again. A detached <video> must never be
// given a source: everything that loads media runs after mountStage().
const tplStage = document.getElementById("tplStage");
export const stageNode = tplStage?.content?.firstElementChild?.cloneNode(true) || null;

const $ = (id) => document.getElementById(id) || stageNode?.querySelector(`#${CSS.escape(id)}`) || null;

/** Put the player into the page (idempotent). */
export function mountStage() {
  const mount = document.getElementById("stageMount");
  if (stageNode && mount && !stageNode.isConnected) mount.appendChild(stageNode);
}

/** Take the player out of the page again (idempotent). Stop playback before calling this. */
export function unmountStage() {
  if (stageNode?.isConnected) stageNode.remove();
}

export function isStageMounted() {
  return !!stageNode?.isConnected;
}

export const el = {
  // live channels (js/channels.js)
  tabChannels: $("tabChannels"),
  panelChannels: $("panelChannels"),
  chServer: $("chServer"),
  chCount: $("chCount"),
  chLimits: $("chLimits"),
  chReason: $("chReason"),
  btnChNew: $("btnChNew"),
  btnChRefresh: $("btnChRefresh"),
  chList: $("chList"),
  chEditor: $("chEditor"),
  chEditorTitle: $("chEditorTitle"),
  chName: $("chName"),
  chGroup: $("chGroup"),
  chMode: $("chMode"),
  chSources: $("chSources"),
  chSection: $("chSection"),
  chSearch: $("chSearch"),
  btnChSearch: $("btnChSearch"),
  btnChCollections: $("btnChCollections"),
  btnChPlaylists: $("btnChPlaylists"),
  chResults: $("chResults"),
  chStatus: $("chStatus"),
  btnChSave: $("btnChSave"),
  btnChCancel: $("btnChCancel"),

  // header
  pillSync: $("pillSync"),
  pillRoom: $("pillRoom"),
  pillRoomCode: $("pillRoomCode"),
  pillViewers: $("pillViewers"),
  pillViewersCount: $("pillViewersCount"),
  btnInvite: $("btnInvite"),
  btnLogToggle: $("btnLogToggle"),

  // flow (js/flow.js)
  flowSteps: $("flowSteps"),
  stepSignin: $("stepSignin"),
  stepServer: $("stepServer"),
  stepServerLabel: $("stepServerLabel"),
  stepChoice: $("stepChoice"),
  stepWatch: $("stepWatch"),
  scrSignin: $("scrSignin"),
  scrServer: $("scrServer"),
  scrChoice: $("scrChoice"),
  scrJoin: $("scrJoin"),
  scrHost: $("scrHost"),
  scrChannels: $("scrChannels"),
  scrWatch: $("scrWatch"),
  btnPlexLogin: $("btnPlexLogin"),
  btnPlexLogout: $("btnPlexLogout"),
  plexTokenState: $("plexTokenState"),
  serverList: $("serverList"),
  btnServerContinue: $("btnServerContinue"),
  btnRefreshResources: $("btnRefreshResources"),
  resourcesState: $("resourcesState"),
  choiceServer: $("choiceServer"),
  btnChooseHost: $("btnChooseHost"),
  btnChooseJoin: $("btnChooseJoin"),
  btnOpenChannels: $("btnOpenChannels"),
  btnChangeServer: $("btnChangeServer"),
  clientName: $("clientName"),
  wsUrl: $("wsUrl"),
  wsStateSub: $("wsStateSub"),
  btnWsReconnect: $("btnWsReconnect"),
  joinServer: $("joinServer"),
  joinEmpty: $("joinEmpty"),
  joinEmptyText: $("joinEmptyText"),
  btnJoinHostInstead: $("btnJoinHostInstead"),
  btnJoinRefresh: $("btnJoinRefresh"),
  hostRoomState: $("hostRoomState"),
  watchTitle: $("watchTitle"),
  watchSub: $("watchSub"),
  btnOpenMediaWatch: $("btnOpenMediaWatch"),

  // player shell
  shell: $("shell"),
  playerShell: $("playerShell"),
  video: $("video"),
  subsOverlay: $("subsOverlay"),
  subsText: $("subsText"),
  playerPlaceholder: $("playerPlaceholder"),
  playerPlaceholderText: $("playerPlaceholderText"),
  playerPlaceholderHint: $("playerPlaceholderHint"),
  playerSpinner: $("playerSpinner"),
  playerSpinnerText: $("playerSpinnerText"),
  playerTop: $("playerTop"),
  nowPlaying: $("nowPlaying"),
  nowMeta: $("nowMeta"),
  watchedPill: $("watchedPill"),
  resumePill: $("resumePill"),
  streamInfoPill: $("streamInfoPill"),
  centerPlay: $("centerPlay"),
  btnSkipMarker: $("btnSkipMarker"),
  upNext: $("upNext"),
  upNextArtWrap: $("upNextArtWrap"),
  upNextArt: $("upNextArt"),
  upNextTitle: $("upNextTitle"),
  upNextSub: $("upNextSub"),
  upNextBar: $("upNextBar"),
  btnUpNextPlay: $("btnUpNextPlay"),
  btnUpNextCancel: $("btnUpNextCancel"),

  // controls
  controls: $("controls"),
  scrub: $("scrub"),
  scrubBuffered: $("scrubBuffered"),
  scrubPlayed: $("scrubPlayed"),
  scrubHost: $("scrubHost"),
  scrubMarkers: $("scrubMarkers"),
  scrubHandle: $("scrubHandle"),
  scrubTip: $("scrubTip"),
  btnPlayPause: $("btnPlayPause"),
  btnChannelSkip: $("btnChannelSkip"),
  btnSeekBack: $("btnSeekBack"),
  btnSeekFwd: $("btnSeekFwd"),
  seekBackLabel: $("seekBackLabel"),
  seekFwdLabel: $("seekFwdLabel"),
  btnMute: $("btnMute"),
  volSlider: $("volSlider"),
  timeCurrent: $("timeCurrent"),
  timeDuration: $("timeDuration"),
  syncBadge: $("syncBadge"),
  syncBadgeText: $("syncBadgeText"),
  btnSettings: $("btnSettings"),
  btnPip: $("btnPip"),
  btnTheater: $("btnTheater"),
  btnFullscreen: $("btnFullscreen"),

  // settings menu
  settingsMenu: $("settingsMenu"),
  mvQuality: $("mvQuality"),
  mvAudio: $("mvAudio"),
  mvSubs: $("mvSubs"),
  mvSpeed: $("mvSpeed"),
  mrDirectPlay: $("mrDirectPlay"),
  mrAutoplayRow: $("mrAutoplayRow"),
  mvAutoplay: $("mvAutoplay"),
  mrAutoNext: $("mrAutoNext"),
  mrSkipIntro: $("mrSkipIntro"),
  mrSkipCredits: $("mrSkipCredits"),
  qualityList: $("qualityList"),
  qualityAdvancedList: $("qualityAdvancedList"),
  btnQualityAdvanced: $("btnQualityAdvanced"),
  audioList: $("audioList"),
  subsList: $("subsList"),
  mvSubsStyle: $("mvSubsStyle"),
  subsStyleList: $("subsStyleList"),
  speedList: $("speedList"),
  speedHint: $("speedHint"),

  // dock
  tabLibrary: $("tabLibrary"),
  tabSchedule: $("tabSchedule"),
  tabSchedulePaused: $("tabSchedulePaused"),
  panelSchedule: $("panelSchedule"),
  schedTitle: $("schedTitle"),
  schedPaused: $("schedPaused"),
  schedHint: $("schedHint"),
  schedList: $("schedList"),
  tabViewers: $("tabViewers"),
  tabViewersCount: $("tabViewersCount"),
  tabChat: $("tabChat"),
  tabChatCount: $("tabChatCount"),
  panelLibrary: $("panelLibrary"),
  panelRooms: $("panelRooms"),
  panelViewers: $("panelViewers"),
  panelChat: $("panelChat"),

  // library (sidebar launcher)
  hostServer: $("hostServer"),
  btnOpenMedia: $("btnOpenMedia"),
  btnHostRandomMovie: $("btnHostRandomMovie"),
  btnHostRandomWatch: $("btnHostRandomWatch"),
  randomModal: $("randomModal"),
  randomModalStatus: $("randomModalStatus"),
  randomLibs: $("randomLibs"),
  btnRandomCancel: $("btnRandomCancel"),
  libraryHint: $("libraryHint"),

  // media picker modal
  mediaModal: $("mediaModal"),
  mmServer: $("mmServer"),
  btnMediaClose: $("btnMediaClose"),
  mmRail: $("mmRail"),
  mmHome: $("mmHome"),
  mmLibs: $("mmLibs"),
  mmDetail: $("mmDetail"),
  libraryTools: $("libraryTools"),
  btnBrowseBack: $("btnBrowseBack"),
  librarySearch: $("librarySearch"),
  librarySearchClear: $("librarySearchClear"),
  librarySort: $("librarySort"),
  libraryFilter: $("libraryFilter"),
  libraryGenre: $("libraryGenre"),
  crumbs: $("crumbs"),
  browseRoot: $("browseRoot"),
  browseHint: $("browseHint"),
  browseHubs: $("browseHubs"),
  browseGridTitle: $("browseGridTitle"),
  browserGrid: $("browserGrid"),
  browseSentinel: $("browseSentinel"),
  browseStatus: $("browseStatus"),

  // rooms
  btnRefreshRooms: $("btnRefreshRooms"),
  btnLeave: $("btnLeave"),
  hostsState: $("hostsState"),
  hosts: $("hosts"),

  // viewers
  viewers: $("viewers"),

  // chat
  chatLog: $("chatLog"),
  chatCompose: document.querySelector(".chatCompose"),
  chatTo: $("chatTo"),
  chatText: $("chatText"),
  btnChatSend: $("btnChatSend"),

  // log
  logDrawer: $("logDrawer"),
  logLevel: $("logLevel"),
  btnLogClose: $("btnLogClose"),
  log: $("log"),

  toastArea: $("toastArea"),
};

/** Show/hide via the `hidden` attribute, which the stylesheet enforces. */
export function show(node, on = true) {
  if (!node) return;
  node.hidden = !on;
}

export function setText(node, text) {
  if (!node) return;
  node.textContent = text == null ? "" : String(text);
}

export function setDisabled(node, disabled) {
  if (!node) return;
  node.disabled = !!disabled;
}

/** Set a `data-tone` used by the stylesheet for good/warn/bad colouring. */
export function setTone(node, tone) {
  if (!node) return;
  node.dataset.tone = tone || "idle";
}

// Single place that reaches into player.html. Everything else takes elements
// from here, so a markup rename is a one-file change.

const $ = (id) => document.getElementById(id);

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

  // setup
  setupPanel: $("setupPanel"),
  stepPlex: $("stepPlex"),
  stepConnect: $("stepConnect"),
  stepMode: $("stepMode"),
  btnPlexLogin: $("btnPlexLogin"),
  btnPlexLogout: $("btnPlexLogout"),
  plexTokenState: $("plexTokenState"),
  btnRefreshResources: $("btnRefreshResources"),
  resourcesState: $("resourcesState"),
  clientName: $("clientName"),
  wsUrl: $("wsUrl"),
  wsStateSub: $("wsStateSub"),
  btnWsConnect: $("btnWsConnect"),
  btnWsDisconnect: $("btnWsDisconnect"),
  modeStateSub: $("modeStateSub"),
  modeClient: $("modeClient"),
  modeHost: $("modeHost"),
  hostStartRow: $("hostStartRow"),
  btnStartHost: $("btnStartHost"),
  btnStopHost: $("btnStopHost"),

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
  tabRooms: $("tabRooms"),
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

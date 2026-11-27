// Constants, tunables and persisted-key names.
// Nothing here reads the DOM; the only I/O is localStorage (keys and the one-time migration below).

// Earlier builds of this player stored everything under "plexsync_*", and 2.1.0/2.1.1 (named "Krex" by
// mistake) under "krex_*". Move those values to the "klex_*" names, so people keep their Plex sign-in,
// client id, server and preferences. ✅ No done-flag: it only does work while old keys are left, and a
// flag set by the plexsync pass would have skipped the krex one.
(function migrateStorage() {
  try {
    const old = [];
    for (let i = 0; i < localStorage.length; i++) {
      const k = localStorage.key(i);
      if (k && (k.startsWith("plexsync_") || k.startsWith("krex_"))) old.push(k);
    }
    for (const k of old) {
      const krex = k.startsWith("krex_");
      const nk = "klex_" + k.slice(krex ? "krex_".length : "plexsync_".length);
      // krex_* is the newest of the three, so it wins over a klex_* value left by an older build.
      if (krex || localStorage.getItem(nk) == null) localStorage.setItem(nk, localStorage.getItem(k));
      localStorage.removeItem(k);
    }
    // Old default server addresses are not ours to keep (krex.kruxsys.com never resolved).
    const ws = localStorage.getItem("klex_ws_url");
    if (ws && /209\.wf|krex\.kruxsys\.com/i.test(ws)) localStorage.removeItem("klex_ws_url");
  } catch {
    /* storage unavailable: nothing to migrate */
  }
})();

/** A v4 UUID. crypto.randomUUID exists only on https (and localhost) pages; a LAN http address has
 * just getRandomValues. */
function newUuid() {
  if (crypto.randomUUID) return crypto.randomUUID();
  const b = crypto.getRandomValues(new Uint8Array(16));
  b[6] = (b[6] & 0x0f) | 0x40;
  b[8] = (b[8] & 0x3f) | 0x80;
  const h = [...b].map((x) => x.toString(16).padStart(2, "0")).join("");
  return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`;
}

export const APP = {
  product: "Klex",
  device: "Web",
  platform: "Web",
  version: "3.0.0",
  clientId: localStorage.getItem("klex_client_id") || newUuid(),
};
localStorage.setItem("klex_client_id", APP.clientId);

// ---- localStorage keys ----
export const LS_TOKEN = "klex_plex_token";
export const LS_LOG_LEVEL = "klex_log_level"; // "debug" | "info" | "quiet"
export const LS_PREFS = "klex_play_prefs_v4_local";
export const LS_BEST_ENDPOINT_PREFIX = "klex_best_endpoint_v1:";
export const LS_LOCAL_OK = "klex_local_ok";
export const LS_WS_URL = "klex_ws_url";
export const LS_NAME = "klex_name";
export const LS_SERVER = "klex_server"; // the Plex server picked on the "Choose a server" screen

// ---- Sync server ----
/**
 * Set to a ws:// or wss:// URL to pin the sync server for a self-hosted build. Empty means: the
 * server this page came from (wss://<host>/ on https, ws://<host>/ on http), which is how
 * klex.kruxsys.com serves both the player and the sync server.
 */
export const WS_URL_OVERRIDE = "";

/** The sync server: the user's Advanced setting, else the override, else this page's own host. */
export function defaultWsUrl() {
  if (WS_URL_OVERRIDE) return WS_URL_OVERRIDE;
  const scheme = location.protocol === "https:" ? "wss:" : "ws:";
  return `${scheme}//${location.host}/`;
}

// ---- Playback prefs (persisted, LOCAL ONLY) ----
// audioPick/subsPick are Plex Stream IDs (numeric strings), scoped per rating key
// so a stream id from one file is never applied to another.
export const DEFAULT_PREFS = {
  qualityId: "auto",
  subsOn: false,
  // Off by default: transcoding everything gives predictable output for
  // synchronised playback. On, it spares the Plex server's CPU when the browser
  // can play the original file as-is.
  directPlay: false,
  subtitleSize: 100,
  subtitlePosition: "bottom",
  playbackRate: 1,
  volume: 1,
  muted: false,
  // Expanded player: video full width with the library beneath it.
  theater: false,
  // Host autoplay: roll on to the next episode, and skip intro/credits markers.
  autoPlayNext: true,
  autoSkipIntro: false,
  autoSkipCredits: false,
  // { [ratingKey]: { audio: "123", subs: "456" | null } }
  trackPicks: {},
};

// ---- Sync tuning ----
export const DRIFT_SEEK_MS = 1200;
export const DRIFT_NUDGE_MS = 300;
export const NUDGE_MAX = 0.08;
export const TELEMETRY_MS = 1000;
export const SEEK_COOLDOWN_MS = 1500;
export const LOAD_COOLDOWN_MS = 4000;
export const MIN_SYNC_APPLY_MS = 250;

// ---- Server clock estimation ----
export const CLOCK_PING_MS = 5000;
export const CLOCK_SAMPLES_MAX = 9;

// ---- Polling / caches ----
export const ROOMS_POLL_MS = 2000;
export const ENDPOINT_CACHE_MS = 10 * 60 * 1000;
export const RATINGKEY_CACHE_MS = 30 * 60 * 1000;
export const METADATA_CACHE_MS = 5 * 60 * 1000;
export const STREAM_META_CACHE_MS = 10 * 60 * 1000;

// ---- Transcode session lifecycle ----
export const TRANSCODE_KEEPALIVE_MS = 20000;
export const TIMELINE_INTERVAL_MS = 10_000;

// How long to wait for a stream to produce `loadedmetadata`.
// A cold Plex transcode of a large file routinely needs more than a few seconds,
// so we wait on *progress* rather than a flat deadline: the soft budget is
// extended every time the engine shows signs of life, up to the hard ceiling.
export const LOAD_SOFT_TIMEOUT_MS = 12000;
export const LOAD_HARD_TIMEOUT_MS = 45000;
export const LOAD_PROGRESS_GRACE_MS = 8000;

// ---- Library browsing ----
export const BROWSE_PAGE_SIZE = 60;
export const SEARCH_LIMIT = 40;
export const SEARCH_DEBOUNCE_MS = 260;

export const CHAT_MAX_LINES = 120;

// ---- Reconnection ----
export const RECONNECT_BASE_MS = 1000;
export const RECONNECT_MAX_MS = 30000;

/**
 * Codecs a browser can be expected to decode when Plex passes audio through
 * untouched. Anything outside this set must be transcoded, so `directStreamAudio`
 * has to be off for it - passing TrueHD or DTS-HD to a browser is a guaranteed
 * playback failure.
 */
export const BROWSER_SAFE_AUDIO_CODECS = new Set([
  "aac", "mp3", "opus", "vorbis", "flac", "pcm", "lpcm",
]);

/**
 * Text subtitle codecs a browser renders happily once converted to WebVTT.
 * ASS/SSA is deliberately absent: simple ASS converts fine, but styled ASS does
 * not, and Plex Web burns it for the same reason.
 */
export const TEXT_SUBTITLE_CODECS = new Set([
  "srt", "subrip", "webvtt", "vtt", "mov_text", "text",
]);

/**
 * Every subtitle format Plex can stream to the browser as text (see
 * soft-subs.js), so none of these needs burning in. What is left out is
 * image-based - PGS, VobSub, DVB - and can only be burned in.
 */
/**
 * Where text subtitles are drawn (subtitle-overlay.js). `offset` is a fraction
 * of the picture's height, measured from its top or bottom edge; for "edge" it
 * is a fraction of the player's height from its bottom, which on a widescreen
 * film lands in the black bar.
 */
export const SUBTITLE_POSITIONS = [
  { id: "top", label: "Top", anchor: "top", offset: 0.05 },
  { id: "high", label: "High", anchor: "bottom", offset: 0.3 },
  { id: "raised", label: "Raised", anchor: "bottom", offset: 0.15 },
  { id: "bottom", label: "Bottom", note: "Default", anchor: "bottom", offset: 0.05 },
  { id: "edge", label: "Lowest", note: "In the black bars on widescreen films", anchor: "edge", offset: 0.02 },
];

/** Percent. Burned-in subtitles use the same setting when a stream is built. */
export const SUBTITLE_SIZES = [75, 100, 125, 150, 200];

export const SOFT_SUBTITLE_CODECS = new Set([
  ...TEXT_SUBTITLE_CODECS, "ass", "ssa",
]);

// ---- Quality ----
// Tier list shown by default. `maxVideoBitrate` is in kbps, matching Plex.
// Tiers above the source resolution are filtered out at render time. When a
// tier needs a re-encode its bitrate is a ceiling, not a target: the stream gets
// the smallest budget that keeps its resolution (buildPlayable).
export const QUALITY_TIERS = [
  { id: "original", label: "Original", note: "No quality limit", params: null },
  { id: "auto", label: "Auto", note: "Source resolution", params: {} },
  { id: "t_2160", label: "4K", note: "Up to 60 Mbps", height: 2160, params: { videoResolution: "3840x2160", maxVideoBitrate: 60000 } },
  { id: "t_1080", label: "1080p", note: "Up to 20 Mbps", height: 1080, params: { videoResolution: "1920x1080", maxVideoBitrate: 20000 } },
  { id: "t_720", label: "720p", note: "Up to 10 Mbps", height: 720, params: { videoResolution: "1280x720", maxVideoBitrate: 10000 } },
  { id: "t_480", label: "480p", note: "Up to 4 Mbps", height: 480, params: { videoResolution: "854x480", maxVideoBitrate: 4000 } },
];

// Budgets tried when searching for the smallest one at which Plex keeps a
// re-encode's resolution. Plex compares the budget (video and audio together)
// with its own estimate of what the stream needs - from the file's peak bitrate,
// not its average - shrinks the picture when the budget is short, and encodes
// at a constant rate equal to the budget.
export const BUDGET_STEPS_KBPS = [1500, 2000, 3000, 4000, 5000, 6000, 8000, 10000, 12000, 15000, 20000, 30000, 40000, 60000];

// Full grid, exposed behind "Advanced". Grouped by height for rendering.
export const QUALITY_PRESETS = [
  { id: "auto", label: "Auto (Plex default)", height: null, params: {} },

  { id: "80m_4k", label: "4K • 80 Mbps", height: 2160, params: { videoResolution: "3840x2160", maxVideoBitrate: 80000 } },
  { id: "60m_4k", label: "4K • 60 Mbps", height: 2160, params: { videoResolution: "3840x2160", maxVideoBitrate: 60000 } },
  { id: "40m_4k", label: "4K • 40 Mbps", height: 2160, params: { videoResolution: "3840x2160", maxVideoBitrate: 40000 } },
  { id: "30m_4k", label: "4K • 30 Mbps", height: 2160, params: { videoResolution: "3840x2160", maxVideoBitrate: 30000 } },
  { id: "20m_4k", label: "4K • 20 Mbps", height: 2160, params: { videoResolution: "3840x2160", maxVideoBitrate: 20000 } },
  { id: "15m_4k", label: "4K • 15 Mbps", height: 2160, params: { videoResolution: "3840x2160", maxVideoBitrate: 15000 } },

  { id: "30m_1440", label: "1440p • 30 Mbps", height: 1440, params: { videoResolution: "2560x1440", maxVideoBitrate: 30000 } },
  { id: "20m_1440", label: "1440p • 20 Mbps", height: 1440, params: { videoResolution: "2560x1440", maxVideoBitrate: 20000 } },
  { id: "12m_1440", label: "1440p • 12 Mbps", height: 1440, params: { videoResolution: "2560x1440", maxVideoBitrate: 12000 } },
  { id: "8m_1440", label: "1440p • 8 Mbps", height: 1440, params: { videoResolution: "2560x1440", maxVideoBitrate: 8000 } },

  { id: "30m_1080", label: "1080p • 30 Mbps", height: 1080, params: { videoResolution: "1920x1080", maxVideoBitrate: 30000 } },
  { id: "20m_1080", label: "1080p • 20 Mbps", height: 1080, params: { videoResolution: "1920x1080", maxVideoBitrate: 20000 } },
  { id: "15m_1080", label: "1080p • 15 Mbps", height: 1080, params: { videoResolution: "1920x1080", maxVideoBitrate: 15000 } },
  { id: "12m_1080", label: "1080p • 12 Mbps", height: 1080, params: { videoResolution: "1920x1080", maxVideoBitrate: 12000 } },
  { id: "10m_1080", label: "1080p • 10 Mbps", height: 1080, params: { videoResolution: "1920x1080", maxVideoBitrate: 10000 } },
  { id: "8m_1080", label: "1080p • 8 Mbps", height: 1080, params: { videoResolution: "1920x1080", maxVideoBitrate: 8000 } },
  { id: "6m_1080", label: "1080p • 6 Mbps", height: 1080, params: { videoResolution: "1920x1080", maxVideoBitrate: 6000 } },
  { id: "4m_1080", label: "1080p • 4 Mbps", height: 1080, params: { videoResolution: "1920x1080", maxVideoBitrate: 4000 } },

  { id: "10m_720", label: "720p • 10 Mbps", height: 720, params: { videoResolution: "1280x720", maxVideoBitrate: 10000 } },
  { id: "8m_720", label: "720p • 8 Mbps", height: 720, params: { videoResolution: "1280x720", maxVideoBitrate: 8000 } },
  { id: "6m_720", label: "720p • 6 Mbps", height: 720, params: { videoResolution: "1280x720", maxVideoBitrate: 6000 } },
  { id: "4m_720", label: "720p • 4 Mbps", height: 720, params: { videoResolution: "1280x720", maxVideoBitrate: 4000 } },
  { id: "3m_720", label: "720p • 3 Mbps", height: 720, params: { videoResolution: "1280x720", maxVideoBitrate: 3000 } },
  { id: "2m_720", label: "720p • 2 Mbps", height: 720, params: { videoResolution: "1280x720", maxVideoBitrate: 2000 } },

  { id: "4m_480", label: "480p • 4 Mbps", height: 480, params: { videoResolution: "854x480", maxVideoBitrate: 4000 } },
  { id: "3m_480", label: "480p • 3 Mbps", height: 480, params: { videoResolution: "854x480", maxVideoBitrate: 3000 } },
  { id: "2m_480", label: "480p • 2 Mbps", height: 480, params: { videoResolution: "854x480", maxVideoBitrate: 2000 } },
  { id: "1500_480", label: "480p • 1.5 Mbps", height: 480, params: { videoResolution: "854x480", maxVideoBitrate: 1500 } },

  { id: "2m_360", label: "360p • 2 Mbps", height: 360, params: { videoResolution: "640x360", maxVideoBitrate: 2000 } },
  { id: "1500_360", label: "360p • 1.5 Mbps", height: 360, params: { videoResolution: "640x360", maxVideoBitrate: 1500 } },
  { id: "1200_360", label: "360p • 1.2 Mbps", height: 360, params: { videoResolution: "640x360", maxVideoBitrate: 1200 } },
  { id: "800_360", label: "360p • 0.8 Mbps", height: 360, params: { videoResolution: "640x360", maxVideoBitrate: 800 } },

  { id: "900_240", label: "240p • 0.9 Mbps", height: 240, params: { videoResolution: "426x240", maxVideoBitrate: 900 } },
  { id: "500_240", label: "240p • 0.5 Mbps", height: 240, params: { videoResolution: "426x240", maxVideoBitrate: 500 } },
];

/** Look up a quality entry across both the tier list and the advanced grid. */
export function getQualityById(id) {
  const key = String(id || "auto");
  return (
    QUALITY_TIERS.find((q) => q.id === key) ||
    QUALITY_PRESETS.find((q) => q.id === key) ||
    QUALITY_TIERS.find((q) => q.id === "auto")
  );
}

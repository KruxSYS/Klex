// Plex universal transcoder: parameter building, the decision preflight, and
// session lifecycle.

import {
  APP,
  TRANSCODE_KEEPALIVE_MS,
  BROWSER_SAFE_AUDIO_CODECS,
  TEXT_SUBTITLE_CODECS,
  SOFT_SUBTITLE_CODECS,
  QUALITY_TIERS,
  BUDGET_STEPS_KBPS,
  getQualityById,
} from "./config.js?v=__ASSET_V__";
import { state } from "./state.js?v=__ASSET_V__";
import { logLine } from "./log.js?v=__ASSET_V__";
import { uuid, toNumOrNull, resolutionClass } from "./util.js?v=__ASSET_V__";
import { serverHeaders, plexUrl } from "./plex-api.js?v=__ASSET_V__";
import { el } from "./dom.js?v=__ASSET_V__";
import { hevcProbe, hevcStreamMode, hevcDecodeLevel } from "./hevc-relabel.js?v=__ASSET_V__";

// ----------------------------------------------------------------
// Subtitle and audio decisions
// ----------------------------------------------------------------

/**
 * How Plex should handle the chosen subtitle.
 *
 * Any text subtitle stays soft: an external file is fetched and attached as a
 * <track>, an embedded one is streamed from the transcoder (soft-subs.js).
 * Burning in forces a video re-encode, so only image subtitles get it - or a
 * text track Plex has already failed to stream.
 */
export function subtitleMode(stream) {
  if (!stream) return "none";
  return isSidecarText(stream) || canStreamSoftSubtitle(stream) ? "auto" : "burn";
}

// Stream ids Plex would not stream as text on this page load. Plex's stream ids
// are unique across the library, so this is safe to share between titles.
const softSubtitleFailures = new Set();

/** True when Plex can stream this subtitle to the browser as text. */
export function canStreamSoftSubtitle(stream) {
  if (!stream || softSubtitleFailures.has(String(stream.id))) return false;
  return SOFT_SUBTITLE_CODECS.has(String(stream.codec || "").toLowerCase());
}

/** Plex sent no text for this subtitle; burn it in from now on. */
export function markSoftSubtitleFailed(stream) {
  if (stream?.id != null) softSubtitleFailures.add(String(stream.id));
}

/** True when this subtitle can be fetched as a file and attached as a <track>. */
export function isSidecarText(stream) {
  if (!stream?.key) return false;
  return TEXT_SUBTITLE_CODECS.has(String(stream.codec || "").toLowerCase());
}

/**
 * Whether Plex may pass the audio through untouched.
 *
 * Left on unconditionally, this hands TrueHD or DTS-HD straight to a browser
 * that cannot decode it, and playback dies with no useful error.
 */
export function canDirectStreamAudio(stream) {
  if (!stream) return false;
  return decodesAudio(stream.codec, mseSupports);
}

// ----------------------------------------------------------------
// Browser capabilities
// ----------------------------------------------------------------
// Two different questions: a plain <video src> (direct play) goes through
// canPlayType, while dash.js and hls.js feed Media Source Extensions.

function canPlay(type) {
  try {
    return el.video.canPlayType(type) !== "";
  } catch {
    return false;
  }
}

function mseSupports(type) {
  try {
    return !!window.MediaSource?.isTypeSupported?.(type);
  } catch {
    return false;
  }
}

/** HEVC Main or Main 10 at a level (153 is 4K-capable, 123 is 1080p), under any of `tags`. */
function supportsHevc(test, main10, level = 153, tags = ["hvc1", "hev1"]) {
  const profile = main10 ? "2.4" : "1.6";
  return tags.some((tag) => test(`video/mp4; codecs="${tag}.${profile}.L${level}.B0"`));
}

/**
 * The HEVC the browser really decodes, 10-bit or 8-bit: 153 (4K), 123 (1080p)
 * or 0.
 *
 * From the decode test in hevc-relabel.js, not isTypeSupported: Firefox's
 * answer to that changed between page loads and did not match what it could
 * decode.
 */
function hevcLevel(main10) {
  return hevcDecodeLevel(main10);
}

let loggedCapabilities = false;

// Set when the browser refused a copied video stream despite claiming support.
// From then on this page asks Plex for video it re-encodes to H.264.
let videoCopyRefused = false;

export function refuseVideoCopy() {
  videoCopyRefused = true;
}

const AV1_10BIT = 'video/mp4; codecs="av01.0.12M.10"';

function decodesAudio(codec, test) {
  const c = String(codec || "").toLowerCase();
  if (BROWSER_SAFE_AUDIO_CODECS.has(c)) return true;
  if (c === "ac3") return test('audio/mp4; codecs="ac-3"');
  if (c === "eac3") return test('audio/mp4; codecs="ec-3"');
  return false;
}

/**
 * Whether this browser can take the source's video untouched in a Plex stream,
 * going by the same capabilities the client profile declares.
 */
function canCopyVideo(source) {
  if (!source || videoCopyRefused) return false;
  const codec = String(source.videoCodec || "").toLowerCase();
  const tenBit = /\b10\b/.test(String(source.videoProfile || ""));
  if (codec === "h264") return !tenBit;
  if (codec === "hevc") {
    const level = hevcDecodeLevel(tenBit);
    return level === 153 || (level === 123 && (resolutionClass(source.height, source.width) ?? 0) <= 1080);
  }
  if (codec === "av1") return mseSupports(AV1_10BIT);
  return false;
}

/**
 * Whether the original file is within the chosen quality limit.
 *
 * Direct play used to ignore it: picking 720p still sent the full 4K file.
 */
export function sourceFitsQuality(source, qualityId) {
  const qp = getQualityById(qualityId)?.params;
  if (!qp || !source) return true;
  const kbps = toNumOrNull(source.bitrateKbps);
  if (Number.isFinite(qp.maxVideoBitrate) && kbps != null && kbps > qp.maxVideoBitrate) return false;
  if (qp.videoResolution) {
    const [w, h] = String(qp.videoResolution).split("x").map(Number);
    if ((resolutionClass(source.height, source.width) ?? 0) > (resolutionClass(h, w) ?? Infinity)) return false;
  }
  return true;
}

/**
 * Whether the browser can play the original file as-is, with the chosen tracks.
 *
 * Only then is direct play attempted. A browser plays the file's first audio
 * track and cannot show embedded or image subtitles, so choosing anything else
 * means Plex has to produce a stream.
 */
export function canBrowserDirectPlay(source, audioStream, subStream, allAudio = []) {
  if (!source?.partKey) return false;

  const container = String(source.container || "").toLowerCase();
  // No Matroska, even where canPlayType says yes. Chrome does claim it, but it
  // reaches a mid-file position in an MKV by downloading everything before it:
  // resuming a 4.9 GB film pulled 3.26 GB and never played. Plex's direct
  // stream repackages MKV without re-encoding, so nothing is lost by using it.
  if (!["mp4", "m4v", "mov", "webm"].includes(container)) return false;

  const codec = String(source.videoCodec || "").toLowerCase();
  const tenBit = /\b10\b/.test(String(source.videoProfile || ""));
  const videoOk =
    (codec === "h264" && !tenBit) ||
    // canPlayType alone is not trusted for HEVC; the decode test has to agree.
    (codec === "hevc" && supportsHevc(canPlay, tenBit) && hevcDecodeLevel(tenBit) > 0) ||
    (codec === "vp9" && canPlay('video/webm; codecs="vp9"')) ||
    (codec === "av1" && canPlay(AV1_10BIT));
  if (!videoOk) return false;

  if (audioStream) {
    if (!decodesAudio(audioStream.codec, canPlay)) return false;
    if (allAudio.length > 1 && allAudio[0]?.id !== audioStream.id) return false;
  }

  if (subStream && !isSidecarText(subStream)) return false;
  return true;
}

// ----------------------------------------------------------------
// Client profile
// ----------------------------------------------------------------

/**
 * Tell Plex what this browser can actually play.
 *
 * Without it Plex guesses conservatively and transcodes things it did not need
 * to.
 */
export function buildClientProfileExtra() {
  const v = el.video;
  const can = (type) => {
    try {
      return v.canPlayType(type) !== "";
    } catch {
      return false;
    }
  };

  const parts = ["add-direct-play-profile(type=videoProfile&container=mp4&videoCodec=h264&audioCodec=aac,mp3)"];

  if (can('video/mp4; codecs="hvc1.1.6.L93.B0"') || can('video/mp4; codecs="hev1.1.6.L93.B0"')) {
    parts.push("add-direct-play-profile(type=videoProfile&container=mp4&videoCodec=hevc&audioCodec=aac,mp3)");
  }
  if (can('video/webm; codecs="vp9"')) {
    parts.push("add-direct-play-profile(type=videoProfile&container=webm&videoCodec=vp9&audioCodec=opus,vorbis)");
  }
  if (can('video/mp4; codecs="av01.0.05M.08"')) {
    parts.push("add-direct-play-profile(type=videoProfile&container=mp4&videoCodec=av1&audioCodec=aac,opus)");
  }
  if (can('audio/mp4; codecs="ec-3"')) {
    parts.push("add-direct-play-profile(type=videoProfile&container=mp4&videoCodec=h264&audioCodec=eac3)");
  }

  // Plex applies its Web profile to this client, and that profile lets a DASH
  // stream carry only 8-bit H.264 with AAC. Everything else - every HEVC or
  // 10-bit file, which is nearly all 4K - was re-encoded even when the browser
  // could play it. Widen the targets to what this browser's MSE decodes, so Plex
  // copies the video into the stream instead.
  const target = (kind, codec) =>
    `append-transcode-target-codec(type=videoProfile&context=streaming&protocol=dash&${kind}=${codec})`;
  const bitDepth = (codec, value, replace = false) =>
    `add-limitation(scope=videoCodec&scopeName=${codec}&type=upperBound&name=video.bitDepth&value=${value}${replace ? "&replace=true" : ""})`;

  const hevc8 = videoCopyRefused ? 0 : hevcLevel(false);
  const hevc10 = videoCopyRefused ? 0 : hevcLevel(true);
  const av1 = !videoCopyRefused && mseSupports(AV1_10BIT);
  if (hevc10 || av1) {
    // The profile caps every codec (`*`) at 8 bits; lift that, then put the cap
    // back on the codecs a browser cannot decode at 10 bits.
    parts.push(bitDepth("*", 10, true), bitDepth("h264", 8));
  }
  if (hevc8 || hevc10) {
    parts.push(target("videoCodec", "hevc"));
    if (!hevc10) parts.push(bitDepth("hevc", 8));
    if (Math.max(hevc8, hevc10) < 153) {
      // Copy HEVC only up to 1080p; a 4K HEVC file still gets a stream the
      // decoder can handle.
      for (const [name, value] of [["width", 1920], ["height", 1080]]) {
        parts.push(
          `add-limitation(scope=videoTranscodeTarget&scopeName=hevc&scopeType=videoCodec&context=streaming&protocol=dash&type=upperBound&name=video.${name}&value=${value})`
        );
      }
    }
  }
  if (av1) parts.push(target("videoCodec", "av1"));

  const audio = [["eac3", "ec-3"], ["ac3", "ac-3"]].filter(([, mime]) => mseSupports(`audio/mp4; codecs="${mime}"`));
  for (const [codec] of audio) {
    parts.push(`add-transcode-target-audio-codec(type=videoProfile&context=streaming&protocol=dash&audioCodec=${codec})`);
  }

  // What this browser said it decodes is the first thing to check when a viewer
  // gets a transcode nobody else does.
  if (!loggedCapabilities) {
    loggedCapabilities = true;
    const hevcText = (level) => (level === 153 ? "up to 4K" : level === 123 ? "up to 1080p" : "no");
    logLine(
      "info",
      `browser stream decoding: HEVC ${hevcText(hevc8)}, HEVC 10-bit ${hevcText(hevc10)}` +
        ` (Plex stream: ${{ asis: "as sent", rewrite: "codec string rewritten", none: "cannot open" }[hevcStreamMode()]}), AV1 ${av1 ? "yes" : "no"}, ` +
        `extra audio ${audio.map(([c]) => c).join(", ") || "none"}`
    );
  }

  return parts.join("+");
}

function guessLocation(serverUri) {
  try {
    let host = new URL(serverUri).hostname;
    // plex.direct names carry the address: 192-168-1-5.<hash>.plex.direct.
    // Reading those as "wan" put LAN viewers under the remote bitrate limit.
    const direct = host.match(/^(\d{1,3}(?:-\d{1,3}){3})\.[^.]+\.plex\.direct$/i);
    if (direct) host = direct[1].replace(/-/g, ".");
    const parts = host.split(".");
    if (parts.length !== 4) return "wan";
    const p0 = Number(parts[0]);
    const p1 = Number(parts[1]);
    if (Number.isNaN(p0) || Number.isNaN(p1)) return "wan";
    const isPrivate = p0 === 10 || p0 === 127 || (p0 === 192 && p1 === 168) || (p0 === 172 && p1 >= 16 && p1 <= 31);
    return isPrivate ? "lan" : "wan";
  } catch {
    return "wan";
  }
}

// ----------------------------------------------------------------
// Parameters
// ----------------------------------------------------------------

/**
 * @param {object} o
 * @param {string} o.endpoint  Plex base URI
 * @param {string} o.token
 * @param {string} o.ratingKey
 * @param {object} o.prefs
 * @param {object|null} o.audioStream  chosen audio stream, for the codec decision
 * @param {object|null} o.subStream    chosen subtitle stream, for the burn decision
 * @param {number} o.offsetMs          where playback should start
 */
export function buildTranscodeParams({ endpoint, token, ratingKey, mediaIndex = 0, source = null, prefs, audioStream, subStream, offsetMs = 0, session, playbackSession }) {
  session = session || uuid();

  const p = new URLSearchParams({
    hasMDE: "1",
    path: `/library/metadata/${ratingKey}`,
    // The version picked in pickMedia, not always the first.
    mediaIndex: String(mediaIndex),
    partIndex: "0",
    fastSeek: "1",
    // The transcoder endpoint cannot direct play: asking start.mpd for
    // directPlay=1 is what came back as HTTP 400. Direct play is handled by
    // pointing the player at the file instead (see canBrowserDirectPlay).
    directPlay: "0",
    directStream: "1",
    location: guessLocation(endpoint),
    copyts: "1",
    // Official Plex clients use ~20MB here. The 100MB the app used to send just
    // delays the first frame.
    mediaBufferSize: "20971",
    session,

    "X-Plex-Client-Identifier": APP.clientId,
    "X-Plex-Product": APP.product,
    "X-Plex-Platform": APP.platform,
    "X-Plex-Device": APP.device,
    "X-Plex-Version": APP.version,
    "X-Plex-Token": token,
  });

  // The playback session, not the transcode session. Plex lists one "Now
  // Playing" entry per playback session, and a fresh one per rebuild left an
  // entry behind for every quality or subtitle change. Plex Web does the same:
  // playbackSessionID here, a separate transcodeSessionID as `session`.
  p.set("X-Plex-Session-Identifier", playbackSession || session);
  p.set("X-Plex-Features", "external-media,indirect-media,hub-style-list");

  const profile = buildClientProfileExtra();
  if (profile) p.set("X-Plex-Client-Profile-Extra", profile);

  // No `offset`: with it Plex's DASH timeline stops lining up with the file and
  // the player cannot tell where it really is. The engine is given the start
  // position instead (see loadIntoPlayer in player.js).

  // --- quality ---
  const q = getQualityById(prefs?.qualityId);
  const qp = q?.params || {};
  p.set("autoAdjustQuality", qp.autoAdjustQuality ? "1" : "0");
  // Plex's own logs show it plays no part in how a stream is sized.
  p.set("videoQuality", "100");

  // Resolution is always stated: the option's, never above the source's, and
  // for Auto and Original the source's own. Given only a bitrate, Plex picks a
  // resolution to suit it from its own ladder, and a 1080p episode capped at
  // 1.9 Mbps came out at 404p.
  const sourceWidth = toNumOrNull(source?.width);
  const sourceHeight = toNumOrNull(source?.height);
  let resolution = qp.videoResolution ? String(qp.videoResolution) : null;
  if (sourceWidth && sourceHeight) {
    const [w, h] = (resolution || "").split("x").map(Number);
    if (!resolution || w * h > sourceWidth * sourceHeight) resolution = `${sourceWidth}x${sourceHeight}`;
  }
  if (resolution) p.set("videoResolution", resolution);

  // Bitrate. Plex treats maxVideoBitrate as the budget for video and audio
  // together and compares it with its own estimate of what the stream needs,
  // taken from the file's peak bitrate rather than its average. A short budget
  // makes it shrink the picture and downmix the audio; otherwise it encodes at a
  // constant rate equal to the budget. So no fixed figure works for every file:
  // 720p at 2 Mbps came out at 404p for a 1.4 Mbps episode that peaks at 9 Mbps,
  // and with no limit Auto re-encoded that same episode at 21 Mbps.
  //
  // - Video the browser can take untouched: the option's own limit, none on
  //   Auto, so Plex copies it.
  // - A re-encode under a main option: the smallest budget at which Plex keeps
  //   the resolution, up to the option's ceiling - found by asking Plex
  //   (buildPlayable).
  // - An Advanced preset: exactly what its label says.
  const copyable = canCopyVideo(source) && sourceFitsQuality(source, prefs?.qualityId);
  const tierKbps = Number.isFinite(qp.maxVideoBitrate) ? qp.maxVideoBitrate : null;
  let budgetSearch = null;
  if (!copyable && resolution && QUALITY_TIERS.some((t) => t.id === q?.id)) {
    const [w, h] = resolution.split("x").map(Number);
    const ceiling = tierKbps ?? ((resolutionClass(h, w) ?? 0) > 1080 ? 60000 : 20000);
    budgetSearch = {
      resolution,
      steps: BUDGET_STEPS_KBPS.filter((kbps) => kbps <= ceiling),
      key: [ratingKey, mediaIndex, resolution, audioStream?.id ?? "", videoCopyRefused ? "h264" : ""].join("|"),
    };
    p.set("maxVideoBitrate", String(ceiling));
  } else if (tierKbps) {
    p.set("maxVideoBitrate", String(tierKbps));
  }

  logLine(
    "info",
    `stream request: ${resolution || "any resolution"}, video ${copyable ? "can be copied" : "needs re-encoding"}, ` +
      (budgetSearch ? "budget to be found" : tierKbps ? `up to ${tierKbps} kbps` : "no bitrate limit")
  );

  // --- audio ---
  if (audioStream?.id) p.set("audioStreamID", String(audioStream.id));
  p.set("directStreamAudio", canDirectStreamAudio(audioStream) ? "1" : "0");

  // --- subtitles ---
  p.set("autoAdjustSubtitle", "0");
  const wantSubs = !!prefs?.subsOn && !!subStream;
  if (wantSubs) {
    const mode = subtitleMode(subStream);
    p.set("subtitleStreamID", String(subStream.id));
    p.set("subtitles", mode);
    if (mode === "burn") {
      p.set("subtitleSize", String(toNumOrNull(prefs?.subtitleSize) ?? 100));
    } else {
      // Without this Plex burns in styled ASS rather than sending it as text.
      p.set("advancedSubtitles", "text");
    }
  } else {
    p.set("subtitles", "none");
    p.set("subtitleStreamID", "0");
  }

  return { session, params: p, budgetSearch };
}

export function buildUrls(endpoint, params) {
  const base = endpoint.replace(/\/?$/, "");
  const dashP = new URLSearchParams(params);
  dashP.set("protocol", "dash");
  const hlsP = new URLSearchParams(params);
  hlsP.set("protocol", "hls");
  return {
    dash: `${base}/video/:/transcode/universal/start.mpd?${dashP.toString()}`,
    hls: `${base}/video/:/transcode/universal/start.m3u8?${hlsP.toString()}`,
    // The session's subtitle track as streamed text; Plex Web calls it with the
    // same parameters as the stream it belongs to.
    dashSubtitles: `${base}/video/:/transcode/universal/subtitles?${dashP.toString()}`,
    hlsSubtitles: `${base}/video/:/transcode/universal/subtitles?${hlsP.toString()}`,
  };
}

// ----------------------------------------------------------------
// Decision preflight
// ----------------------------------------------------------------

/**
 * Ask Plex whether it can serve this, before handing a URL to the player.
 *
 * Also reports back *how* it intends to serve it, which is what the UI shows
 * instead of guessing.
 */
export async function transcodeDecision(endpoint, token, params, { protocol = "dash", timeoutMs = 9000 } = {}) {
  const p = new URLSearchParams(params);
  p.set("protocol", protocol);

  const url = `${endpoint.replace(/\/?$/, "")}/video/:/transcode/universal/decision?${p.toString()}`;

  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), timeoutMs);
  try {
    const res = await fetch(url, {
      method: "GET",
      mode: "cors",
      cache: "no-store",
      signal: ctrl.signal,
      headers: serverHeaders(token),
    });
    if (!res.ok) return { ok: false, reason: `HTTP ${res.status}`, session: null, summary: null };

    const body = await res.json().catch(() => null);
    const mc = body?.MediaContainer;
    if (!mc) return { ok: false, reason: "Unreadable decision response", session: null, summary: null };

    const generalCode = mc.generalDecisionCode != null ? String(mc.generalDecisionCode) : null;
    const mdeCode = mc.mdeDecisionCode != null ? String(mc.mdeDecisionCode) : null;

    // 1000 and 2000 mean "fine", and 1001 is "Direct play not available;
    // Conversion OK" - Plex's answer for every stream it builds, which used to
    // raise a warning toast on each one. Anything else is a real complaint.
    const okCode = (c) => c == null || c === "1000" || c === "1001" || c === "2000";
    const bad = !okCode(generalCode) || !okCode(mdeCode);

    const reason =
      [mc.generalDecisionText, mc.mdeDecisionText, mc.transcodeDecisionText].filter(Boolean).join("; ") ||
      (bad ? `decision codes ${generalCode}/${mdeCode}` : "");

    const media = Array.isArray(mc.Metadata?.[0]?.Media) ? mc.Metadata[0].Media[0] : null;
    // The per-track decisions ("copy" or "transcode") are on the part's streams.
    const part = Array.isArray(media?.Part) ? media.Part[0] : null;
    const streamDecision = (type) =>
      (Array.isArray(part?.Stream) ? part.Stream : []).find((s) => String(s.streamType) === type && s.decision)?.decision || null;
    const summary = media
      ? {
          protocol: media.protocol || protocol,
          videoDecision: streamDecision("1") || media.videoDecision || null,
          audioDecision: streamDecision("2") || media.audioDecision || null,
          subtitleDecision: streamDecision("3") || media.subtitleDecision || null,
          bitrateKbps: toNumOrNull(media.bitrate),
          width: toNumOrNull(media.width),
          height: toNumOrNull(media.height),
          videoCodec: media.videoCodec || null,
          audioCodec: media.audioCodec || null,
          container: media.container || null,
        }
      : null;

    if (bad) {
      logLine("warn", "transcode decision refused:", reason);
      return { ok: false, reason, session: mc.session || null, summary };
    }

    return { ok: true, reason: "", session: mc.session || null, summary };
  } catch (e) {
    return { ok: false, reason: e?.name === "AbortError" ? "decision timed out" : e?.name || "request failed", session: null, summary: null };
  } finally {
    clearTimeout(timer);
  }
}

// Budgets already found, by title, version, resolution and audio track, so a
// rebuild for a seek or subtitle change does not search again.
const budgetCache = new Map();

/**
 * The smallest budget at which Plex keeps a re-encode's resolution.
 *
 * Asks Plex's decision endpoint, which reports the size it would produce, and
 * halves the candidate range each time. When even the ceiling is not enough,
 * the ceiling is used and Plex shrinks the picture as it must.
 */
async function findBudget(opts, params, search) {
  const [w, h] = search.resolution.split("x").map(Number);
  const wanted = resolutionClass(h, w) ?? h;
  const keepsResolution = (summary) =>
    !!summary?.height && (resolutionClass(summary.height, summary.width) ?? summary.height) >= wanted;

  let lo = 0;
  let hi = search.steps.length - 1;
  let best = search.steps[hi];
  let asked = 0;
  while (lo <= hi) {
    const mid = (lo + hi) >> 1;
    params.set("maxVideoBitrate", String(search.steps[mid]));
    const decision = await transcodeDecision(opts.endpoint, opts.token, params);
    asked++;
    if (!decision.summary) break; // Plex gave no answer to judge by; keep the ceiling
    if (keepsResolution(decision.summary)) {
      best = search.steps[mid];
      hi = mid - 1;
    } else {
      lo = mid + 1;
    }
  }
  logLine("info", `re-encode budget: ${best} kbps keeps ${search.resolution} (${asked} decisions asked)`);
  return best;
}

/** Build parameters, preflight them, and return playable URLs. */
export async function buildPlayable(opts) {
  // The client profile depends on what the HEVC probe found.
  await hevcProbe;
  const built = buildTranscodeParams(opts);

  let budgetKbps = null;
  if (built.budgetSearch) {
    budgetKbps = budgetCache.get(built.budgetSearch.key);
    if (!budgetKbps) {
      budgetKbps = await findBudget(opts, built.params, built.budgetSearch);
      budgetCache.set(built.budgetSearch.key, budgetKbps);
    }
    built.params.set("maxVideoBitrate", String(budgetKbps));
  }

  const decision = await transcodeDecision(opts.endpoint, opts.token, built.params);
  if (decision.session && decision.session !== built.session) {
    built.session = decision.session;
    built.params.set("session", decision.session);
  }

  const urls = buildUrls(opts.endpoint, built.params);
  return {
    session: built.session,
    dash: urls.dash,
    hls: urls.hls,
    dashSubtitles: urls.dashSubtitles,
    hlsSubtitles: urls.hlsSubtitles,
    decision,
    budgetKbps,
  };
}

// ----------------------------------------------------------------
// Session lifecycle
// ----------------------------------------------------------------
// Plex keeps a transcoder running per session. Every abandoned session sits
// there burning CPU until it times out, so each one is explicitly stopped.

export async function stopTranscodeSession(session, endpoint, token) {
  if (!session || !endpoint || !token) return;
  try {
    await fetch(plexUrl(endpoint, "/video/:/transcode/universal/stop", token, { session }), {
      method: "GET",
      mode: "cors",
      cache: "no-store",
      keepalive: true, // so it still goes out during page unload
      headers: serverHeaders(token),
    });
    logLine("debug", "stopped transcode session", session);
  } catch (e) {
    // Best effort: if the server is gone the session dies with it anyway.
    logLine("debug", "could not stop transcode session", session, e?.message || String(e));
  }
}

/** Stop whatever session `current` holds, and forget it. */
export async function stopCurrentTranscode() {
  const { session, endpoint, serverId } = state.current;
  if (!session) return;
  const token = serverId && state.serverMap.has(String(serverId))
    ? state.serverMap.get(String(serverId))?.token
    : state.plexToken;
  state.current.session = null;
  await stopTranscodeSession(session, endpoint, token || state.plexToken);
}

let keepaliveTimer = null;

/** Plex reaps idle sessions, which would kill playback for a paused viewer. */
export function startTranscodeKeepalive() {
  stopTranscodeKeepalive();
  keepaliveTimer = setInterval(() => {
    const { session, endpoint, serverId } = state.current;
    if (!session || !endpoint) return;
    // Only needed while paused; a playing stream keeps itself alive.
    if (!el.video.paused) return;

    const token =
      (serverId && state.serverMap.get(String(serverId))?.token) || state.plexToken;
    if (!token) return;

    fetch(plexUrl(endpoint, "/video/:/transcode/universal/ping", token, { session }), {
      method: "GET",
      mode: "cors",
      cache: "no-store",
      headers: serverHeaders(token),
    }).catch(() => {});
  }, TRANSCODE_KEEPALIVE_MS);
}

export function stopTranscodeKeepalive() {
  if (keepaliveTimer) clearInterval(keepaliveTimer);
  keepaliveTimer = null;
}

/** One-line description of what Plex is doing, for the UI. */
export function describeDecision(summary) {
  if (!summary) return "";
  const bits = [];
  const v = String(summary.videoDecision || "").toLowerCase();
  if (v === "directplay") bits.push("Direct play");
  // Video passed through untouched, only repackaged: no re-encode.
  else if (v === "copy") bits.push("Direct stream");
  else if (v === "transcode") bits.push("Transcoding");
  else if (v) bits.push(v);

  if (summary.height) bits.push(`${summary.height}p`);
  if (summary.bitrateKbps) {
    const mbps = summary.bitrateKbps / 1000;
    bits.push(mbps >= 1 ? `${mbps >= 10 ? Math.round(mbps) : mbps.toFixed(1)} Mbps` : `${summary.bitrateKbps} kbps`);
  }
  const a = String(summary.audioDecision || "").toLowerCase();
  if (a === "transcode") bits.push("audio transcoded");
  if (String(summary.subtitleDecision || "").toLowerCase() === "burn") bits.push("subtitles burned in");
  return bits.join(" · ");
}

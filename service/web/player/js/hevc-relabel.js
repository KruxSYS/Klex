// HEVC in Plex's streams: whether the browser can really play it, and
// presenting the stream in a form it accepts.
//
// Browsers' answers cannot be taken on trust. Firefox on Windows said yes to
// isTypeSupported and then threw creating the buffer (audio over a black
// picture); on another load it accepted every buffer while isTypeSupported said
// no; on a reload a minute later it refused them all. So the probe creates real
// SourceBuffers, then decodes a real HEVC sample, and only a decoded frame
// counts.
//
// `hev1` and `hvc1` differ only in whether parameter sets may also travel inside
// the samples; `hvc1` requires them in the hvcC box, and Plex's init segments
// carry them there (VPS, SPS and PPS). Renaming the tag in the manifest's codec
// string and in the init segment's sample entry is therefore enough.

import { logLine } from "./log.js?v=__ASSET_V__";
import { HEVC_MAIN10_CLIP_BASE64, HEVC_MAIN_CLIP_BASE64 } from "./hevc-probe-clip.js?v=__ASSET_V__";

// Plex writes codec strings like hev1.2.4.L120.90. Browsers differ on which
// spellings a SourceBuffer accepts - the tag, and the constraint byte format -
// so each is tried, Plex's own form first.
const CANDIDATES = [
  "hev1.2.4.L123.90", "hev1.1.6.L123.90",
  "hev1.2.4.L123.B0", "hev1.1.6.L123.B0",
  "hvc1.2.4.L123.90", "hvc1.1.6.L123.90",
  "hvc1.2.4.L123.B0", "hvc1.1.6.L123.B0",
];

/** "asis": Plex's stream opens as sent. "rewrite": rename its codec string (and tag). "none": HEVC cannot be copied. */
let mode = "none";
// The accepted codec string for Main 10 and for Main, used by "rewrite".
let accepted = { main10: null, main: null };
// Per bit depth - 153: HEVC up to 4K. 123: up to 1080p. 0: none. A decoder can
// manage 8-bit HEVC and not 10-bit.
let levels = { main10: 0, main: 0 };

export function hevcStreamMode() {
  return mode;
}

export function hevcDecodeLevel(main10) {
  return main10 ? levels.main10 : levels.main;
}

/** Resolves once the probe has run; stream building waits on it. */
export const hevcProbe = probe().catch((e) => {
  mode = "none";
  levels = { main10: 0, main: 0 };
  logLine("warn", "HEVC test failed to run:", e?.message || String(e));
});

async function probe() {
  if (!window.MediaSource) return;

  const results = [];
  for (const codec of CANDIDATES) {
    results.push({ codec, error: await createBufferError(codec) });
  }
  const firstOk = (profile) => results.find((r) => !r.error && r.codec.slice(5, 6) === profile)?.codec || null;
  accepted = { main10: firstOk("2"), main: firstOk("1") };
  const refused = results.filter((r) => r.error).map((r) => `${r.codec} (${r.error})`);

  if (!accepted.main10 && !accepted.main) {
    logLine("info", `HEVC test (none): no buffer accepted - ${refused.join(", ")}`);
    return;
  }

  // The real question: does a frame come out? 8-bit first, so a failed 10-bit
  // decode cannot spoil the other result.
  const outcome = [];
  for (const [key, label, clipBase64] of [
    ["main", "8-bit", HEVC_MAIN_CLIP_BASE64],
    ["main10", "10-bit", HEVC_MAIN10_CLIP_BASE64],
  ]) {
    const codec = accepted[key];
    if (!codec) {
      outcome.push(`${label}: no buffer`);
      continue;
    }
    const clip = Uint8Array.from(atob(clipBase64), (c) => c.charCodeAt(0));
    if (codec.startsWith("hvc1")) relabelInitSegment(clip);
    const error = await decodeClipError(codec, clip);
    if (error) {
      outcome.push(`${label}: not decoded (${error})`);
      continue;
    }
    levels[key] = (await decodes4k(codec)) ? 153 : 123;
    outcome.push(`${label}: decoded via ${codec}, up to ${levels[key] === 153 ? "4K" : "1080p"}`);
  }

  const used = [levels.main && accepted.main, levels.main10 && accepted.main10].filter(Boolean);
  if (used.length) mode = used.every((c) => c === CANDIDATES[0] || c === CANDIDATES[1]) ? "asis" : "rewrite";
  logLine("info", `HEVC test (${mode}): ${outcome.join("; ")}`);
}

/** Null when the clip decodes to a picture through MSE, else what went wrong. */
function decodeClipError(codec, bytes) {
  return new Promise((resolve) => {
    const mediaSource = new MediaSource();
    const video = document.createElement("video");
    video.muted = true;
    video.playsInline = true;
    // In the document but invisible: a detached element may never decode.
    video.style.cssText = "position:fixed;left:0;top:0;width:2px;height:2px;opacity:0;pointer-events:none";
    document.body.appendChild(video);
    const url = URL.createObjectURL(mediaSource);

    const finish = (error) => {
      clearTimeout(timer);
      try {
        URL.revokeObjectURL(url);
      } catch {}
      video.removeAttribute("src");
      try {
        video.load();
      } catch {}
      video.remove();
      resolve(error);
    };
    const timer = setTimeout(() => finish("timed out"), 5000);

    video.addEventListener("error", () => finish(`media error ${video.error?.code ?? ""}`.trim()), { once: true });
    // loadeddata fires once the first frame has been decoded.
    video.addEventListener("loadeddata", () => finish(video.videoWidth > 0 ? null : "no picture"), { once: true });

    mediaSource.addEventListener(
      "sourceopen",
      () => {
        try {
          const buffer = mediaSource.addSourceBuffer(`video/mp4; codecs="${codec}"`);
          buffer.addEventListener(
            "updateend",
            () => {
              try {
                mediaSource.endOfStream();
              } catch {}
            },
            { once: true }
          );
          buffer.addEventListener("error", () => finish("append failed"), { once: true });
          buffer.appendBuffer(bytes);
        } catch (e) {
          finish(e?.name || String(e));
        }
      },
      { once: true }
    );
    video.src = url;
  });
}

/** Whether the browser claims 4K HEVC. Without a clear yes, copying stops at 1080p. */
async function decodes4k(codec) {
  try {
    const info = await navigator.mediaCapabilities?.decodingInfo({
      type: "media-source",
      video: { contentType: `video/mp4; codecs="${codec}"`, width: 3840, height: 2160, bitrate: 20000000, framerate: 24 },
    });
    return !!info?.supported;
  } catch {
    return false;
  }
}

/** Null when a SourceBuffer of this codec can be created, else the error's name. */
function createBufferError(codec) {
  return new Promise((resolve) => {
    const mediaSource = new MediaSource();
    const video = document.createElement("video");
    const url = URL.createObjectURL(mediaSource);

    const finish = (error) => {
      clearTimeout(timer);
      try {
        URL.revokeObjectURL(url);
      } catch {}
      video.removeAttribute("src");
      try {
        video.load();
      } catch {}
      resolve(error);
    };
    const timer = setTimeout(() => finish("MediaSource never opened"), 3000);

    mediaSource.addEventListener(
      "sourceopen",
      () => {
        try {
          mediaSource.addSourceBuffer(`video/mp4; codecs="${codec}"`);
          finish(null);
        } catch (e) {
          finish(e?.name || String(e));
        }
      },
      { once: true }
    );
    video.src = url;
  });
}

const HVC1 = [0x68, 0x76, 0x63, 0x31];

/**
 * Make a dash.js player present Plex's HEVC stream in a form this browser
 * accepts. Call before initialize().
 */
export function relabelHevcForDash(player) {
  // The codec string dash.js creates the SourceBuffer from. Custom capability
  // filters run over the parsed manifest before any buffer exists.
  player.registerCustomCapabilitiesFilter((representation) => {
    if (typeof representation.codecs === "string") {
      representation.codecs = representation.codecs.replace(/^(?:hev1|hvc1)\.(\d)[^,]*/i, (original, profile) =>
        (profile === "2" ? accepted.main10 : accepted.main) || accepted.main10 || accepted.main || original
      );
    }
    return true;
  });

  // Only a change of tag needs the init segment's sample entry to match.
  if (!String(accepted.main10 || accepted.main).startsWith("hvc1")) return;

  // The sample entry in the init segment, before it is appended.
  player.extend(
    "SegmentResponseModifier",
    function () {
      return {
        modifyResponseAsync(chunk) {
          if (chunk?.segmentType === "InitializationSegment" && chunk.mediaInfo?.type === "video" && chunk.bytes) {
            relabelInitSegment(chunk.bytes);
          }
          return Promise.resolve(chunk);
        },
      };
    },
    true
  );
}

/** Rename hev1 sample entries to hvc1, in place. */
function relabelInitSegment(data) {
  const bytes = data instanceof ArrayBuffer ? new Uint8Array(data) : new Uint8Array(data.buffer, data.byteOffset, data.byteLength);
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);

  const walk = (start, end) => {
    let offset = start;
    while (offset + 8 <= end) {
      const size = view.getUint32(offset);
      if (size < 8 || offset + size > end) return;
      const type = String.fromCharCode(bytes[offset + 4], bytes[offset + 5], bytes[offset + 6], bytes[offset + 7]);
      if (type === "moov" || type === "trak" || type === "mdia" || type === "minf" || type === "stbl") {
        walk(offset + 8, offset + size);
      } else if (type === "stsd") {
        // Full box header (version and flags) and entry count come first.
        walk(offset + 16, offset + size);
      } else if (type === "hev1") {
        bytes.set(HVC1, offset + 4);
      }
      offset += size;
    }
  };
  walk(0, bytes.byteLength);
}

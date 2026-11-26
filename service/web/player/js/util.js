// Small pure helpers. No DOM state, no network.

export function clamp(x, a, b) {
  return Math.max(a, Math.min(b, x));
}

export function escapeHtml(s) {
  return String(s ?? "")
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;")
    .replaceAll('"', "&quot;")
    .replaceAll("'", "&#039;");
}

export function uuid() {
  if (crypto.randomUUID) return crypto.randomUUID();
  // Insecure contexts (http on a LAN address) have getRandomValues but not randomUUID.
  const b = crypto.getRandomValues(new Uint8Array(16));
  b[6] = (b[6] & 0x0f) | 0x40;
  b[8] = (b[8] & 0x3f) | 0x80;
  const h = [...b].map((x) => x.toString(16).padStart(2, "0")).join("");
  return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`;
}

export function median(values) {
  if (!values.length) return 0;
  const s = values.slice().sort((a, b) => a - b);
  const mid = s.length >> 1;
  return s.length % 2 ? s[mid] : (s[mid - 1] + s[mid]) / 2;
}

/** Coerce to a finite number, or null. Accepts numeric strings. */
export function toNumOrNull(v) {
  if (v == null || v === "") return null;
  const n = Number(v);
  return Number.isFinite(n) ? n : null;
}

export function msToClock(ms) {
  ms = Math.max(0, Math.floor(ms || 0));
  const s = Math.floor(ms / 1000);
  const hh = Math.floor(s / 3600);
  const mm = Math.floor((s % 3600) / 60);
  const ss = s % 60;
  if (hh > 0) return `${hh}:${String(mm).padStart(2, "0")}:${String(ss).padStart(2, "0")}`;
  return `${mm}:${String(ss).padStart(2, "0")}`;
}

/**
 * Two-digit index for season/episode numbers.
 *
 * Coerces first: a relay or bot host that JSON-encodes indices as strings used to
 * render a perfectly good `"3"` as `"??"`.
 */
export function pad2(n) {
  const v = toNumOrNull(n);
  if (v == null) return null;
  return String(Math.max(0, Math.floor(v))).padStart(2, "0");
}

/** Human drift, signed. */
export function driftLabel(ms) {
  if (!Number.isFinite(ms)) return "-";
  const sign = ms >= 0 ? "+" : "−";
  ms = Math.abs(ms);
  if (ms < 1000) return `${sign}${Math.round(ms)}ms`;
  return `${sign}${(ms / 1000).toFixed(ms < 10000 ? 1 : 0)}s`;
}

export function decodeHtmlEntities(s, maxPasses = 3) {
  let out = String(s ?? "");
  for (let i = 0; i < maxPasses; i++) {
    const ta = document.createElement("textarea");
    ta.innerHTML = out;
    const dec = ta.value;
    if (dec === out) break;
    out = dec;
  }
  return out;
}

/**
 * Title for a media item.
 *
 * `full` produces the long form used for "now playing"; the short form is for
 * lists. Season/episode numbers are only shown when both are actually known -
 * printing `S??E??` tells the viewer nothing and looks broken.
 */
export function buildDisplayTitle(metaLike, fallbackId, full = false) {
  const type = String(metaLike?.type || "").toLowerCase();

  const year =
    metaLike?.year != null && String(metaLike.year).trim() !== ""
      ? String(metaLike.year).trim()
      : metaLike?.grandparentYear != null && String(metaLike.grandparentYear).trim() !== ""
        ? String(metaLike.grandparentYear).trim()
        : metaLike?.originallyAvailableAt
          ? String(metaLike.originallyAvailableAt).slice(0, 4)
          : metaLike?.addedAt
            ? String(new Date(Number(metaLike.addedAt) * 1000).getFullYear())
            : "";

  const withYear = (t) => (t ? (year ? `${t} (${year})` : t) : t);

  if (type === "episode") {
    const series = metaLike?.grandparentTitle || "";
    const epTitle = metaLike?.title || "";

    if (!full) return epTitle || "(episode)";

    const seriesPart = withYear(series || "(series)");
    const code = episodeCode(metaLike);
    return [seriesPart, code, epTitle].filter(Boolean).join(" • ");
  }

  const base =
    metaLike?.title || metaLike?.grandparentTitle || metaLike?.parentTitle || fallbackId || "(unknown)";

  return withYear(base);
}

/**
 * `S03E07`, or a partial form when only one index is known, or null when neither
 * is. Callers omit the segment entirely rather than rendering placeholders.
 */
export function episodeCode(metaLike) {
  const s = pad2(metaLike?.parentIndex);
  const e = pad2(metaLike?.index);
  if (s && e) return `S${s}E${e}`;
  if (e) return `E${e}`;
  if (s) return `S${s}`;
  return null;
}

/** Subtitle for a browser row: series and episode code where they are known. */
export function episodeSubtitle(metaLike) {
  const code = episodeCode(metaLike);
  return [metaLike?.grandparentTitle || "", code].filter(Boolean).join(" • ");
}

/** Trailing-edge debounce. */
export function debounce(fn, ms) {
  let t = null;
  const wrapped = (...args) => {
    if (t) clearTimeout(t);
    t = setTimeout(() => {
      t = null;
      fn(...args);
    }, ms);
  };
  wrapped.cancel = () => {
    if (t) clearTimeout(t);
    t = null;
  };
  return wrapped;
}

/** Bitrate in kbps -> "12 Mbps" / "800 kbps". */
export function formatBitrate(kbps) {
  const n = toNumOrNull(kbps);
  if (n == null || n <= 0) return "";
  if (n >= 1000) {
    const m = n / 1000;
    return `${m >= 10 ? Math.round(m) : m.toFixed(1).replace(/\.0$/, "")} Mbps`;
  }
  return `${Math.round(n)} kbps`;
}

/**
 * Frame size -> the nominal tier it belongs to: 2160, 1440, 1080, 720, 480, 360.
 *
 * Width counts as much as height. Scope films are letterboxed (3840x1600) and
 * encodes get cropped (3832x2152); both are 4K, though neither is 2160 tall.
 */
export function resolutionClass(height, width) {
  const h = toNumOrNull(height);
  const w = toNumOrNull(width);
  if (h == null && w == null) return null;
  const eff = Math.max(h ?? 0, Math.round((w ?? 0) * 9 / 16));
  if (eff >= 2000) return 2160;
  if (eff >= 1400) return 1440;
  if (eff >= 1000) return 1080;
  if (eff >= 700) return 720;
  if (eff >= 460) return 480;
  if (eff >= 340) return 360;
  return eff;
}

/** Frame size -> a label people recognise. */
export function resolutionLabel(height, width) {
  const c = resolutionClass(height, width);
  if (c == null) return "";
  return c === 2160 ? "4K" : `${c}p`;
}

/** Wait, cancellably. */
export function sleep(ms) {
  return new Promise((r) => setTimeout(r, ms));
}

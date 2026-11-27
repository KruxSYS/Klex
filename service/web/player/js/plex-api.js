// Every Plex URL in the app is built here.
//
// Talks JSON (`Accept: application/json`), which Plex recommends for new
// clients and which removes a pile of DOMParser code.

import {
  APP,
  LS_TOKEN,
  LS_BEST_ENDPOINT_PREFIX,
  LS_LOCAL_OK,
  ENDPOINT_CACHE_MS,
  BROWSE_PAGE_SIZE,
  SEARCH_LIMIT,
} from "./config.js?v=__ASSET_V__";
import { state, metadataCache, streamMetaCache } from "./state.js?v=__ASSET_V__";
import { logLine } from "./log.js?v=__ASSET_V__";
import { toNumOrNull, clamp, resolutionClass } from "./util.js?v=__ASSET_V__";

// ----------------------------------------------------------------
// Headers & fetch
// ----------------------------------------------------------------

export function buildPlexHeaders(extra = {}) {
  return {
    Accept: "application/json",
    "X-Plex-Product": APP.product,
    "X-Plex-Version": APP.version,
    "X-Plex-Client-Identifier": APP.clientId,
    "X-Plex-Platform": APP.platform,
    "X-Plex-Device": APP.device,
    ...(state.plexToken ? { "X-Plex-Token": state.plexToken } : {}),
    ...extra,
  };
}

/** Headers for a specific server, whose token differs from the account token. */
export function serverHeaders(token, extra = {}) {
  return {
    Accept: "application/json",
    "X-Plex-Token": token,
    "X-Plex-Client-Identifier": APP.clientId,
    "X-Plex-Product": APP.product,
    "X-Plex-Version": APP.version,
    "X-Plex-Platform": APP.platform,
    "X-Plex-Device": APP.device,
    ...extra,
  };
}

export class PlexHttpError extends Error {
  constructor(status, url) {
    super(`Plex HTTP ${status}`);
    this.status = status;
    this.url = url;
  }
}

/** GET JSON from a Plex server, with a timeout. Returns the MediaContainer. */
export async function plexGet(url, { token, timeoutMs = 8000, signal } = {}) {
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), timeoutMs);
  const onAbort = () => ctrl.abort();
  if (signal) signal.addEventListener("abort", onAbort, { once: true });

  try {
    const res = await fetch(url, {
      method: "GET",
      mode: "cors",
      cache: "no-store",
      signal: ctrl.signal,
      headers: token ? serverHeaders(token) : buildPlexHeaders(),
    });
    if (!res.ok) throw new PlexHttpError(res.status, url);
    const body = await res.json();
    return body?.MediaContainer ?? body ?? {};
  } finally {
    clearTimeout(timer);
    if (signal) signal.removeEventListener("abort", onAbort);
  }
}

/** Build a URL with params, always including the token. */
export function plexUrl(endpoint, path, token, params = {}) {
  const u = new URL(String(path).replace(/^\//, ""), endpoint.replace(/\/?$/, "/"));
  for (const [k, v] of Object.entries(params)) {
    if (v === null || v === undefined || v === "") continue;
    u.searchParams.set(k, String(v));
  }
  if (token) u.searchParams.set("X-Plex-Token", token);
  return u.toString();
}

/**
 * Pagination params.
 *
 * Plex ignores a size without a start, so both always go together. The response
 * carries `totalSize` so callers know when to stop.
 */
export function pageParams(start = 0, size = BROWSE_PAGE_SIZE) {
  return {
    "X-Plex-Container-Start": Math.max(0, Math.floor(start)),
    "X-Plex-Container-Size": clamp(Math.floor(size), 1, 500),
  };
}

// ----------------------------------------------------------------
// plex.tv: sign-in and server discovery
// ----------------------------------------------------------------

export async function plexLoginPin(onOpened) {
  const pinRes = await fetch("https://plex.tv/api/v2/pins?strong=true", {
    method: "POST",
    headers: buildPlexHeaders(),
  });
  if (!pinRes.ok) throw new Error("PIN create failed: HTTP " + pinRes.status);
  const pin = await pinRes.json();

  const frag = new URLSearchParams({ clientID: APP.clientId, code: pin.code });
  frag.set("context[device][product]", APP.product);

  const authUrl = "https://app.plex.tv/auth#?" + frag.toString();
  const win = window.open(authUrl, "_blank", "noopener,noreferrer,width=980,height=780");
  if (typeof onOpened === "function") onOpened(authUrl, win);

  const deadline = Date.now() + 5 * 60 * 1000;
  while (Date.now() < deadline) {
    await new Promise((r) => setTimeout(r, 1500));
    const poll = await fetch(`https://plex.tv/api/v2/pins/${pin.id}`, { headers: buildPlexHeaders() });
    if (!poll.ok) continue;
    const data = await poll.json();
    if (data?.authToken) {
      state.plexToken = data.authToken;
      localStorage.setItem(LS_TOKEN, state.plexToken);
      return state.plexToken;
    }
  }
  throw new Error("Timed out waiting for Plex sign-in.");
}

export async function refreshPlexResources() {
  if (!state.plexToken) throw new Error("No Plex token yet.");
  state.serverMap.clear();

  const url = "https://plex.tv/api/v2/resources?includeHttps=1&includeRelay=1&includeIPv6=1";
  const res = await fetch(url, { headers: buildPlexHeaders() });
  if (!res.ok) throw new Error("resources failed: HTTP " + res.status);
  const resources = await res.json();

  for (const r of resources) {
    if (!String(r.provides || "").includes("server")) continue;

    // ✅ clientIdentifier first, as the sync server keys servers (plex/verify.js parseServers).
    const serverId = r.clientIdentifier || r.machineIdentifier || r.resourceIdentifier;
    if (!serverId) continue;

    const conns = Array.isArray(r.connections) ? r.connections : [];
    const candidates = conns
      .filter((c) => c && c.uri)
      .map((c) => ({
        uri: String(c.uri),
        local: !!c.local,
        relay: !!c.relay,
        https: String(c.uri).startsWith("https://"),
      }));
    if (!candidates.length) continue;

    let cached = null;
    try {
      const raw = localStorage.getItem(LS_BEST_ENDPOINT_PREFIX + String(serverId));
      if (raw) cached = JSON.parse(raw);
    } catch {}

    state.serverMap.set(String(serverId), {
      name: r.name || "PMS",
      token: r.accessToken || state.plexToken,
      owned: !!r.owned,
      candidates,
      bestUri: cached?.uri && Date.now() - cached.at < ENDPOINT_CACHE_MS ? cached.uri : null,
      bestAt: cached?.at || 0,
    });
  }

  return state.serverMap;
}

// ----------------------------------------------------------------
// Endpoint selection
// ----------------------------------------------------------------

// A LAN candidate is by far the best on the same network and useless otherwise,
// where it costs a full probe timeout. Remember whether LAN has been working and
// demote it once it has not, so off-network viewers stop paying for it.
let localCandidatesUseful = true;
try {
  if (localStorage.getItem(LS_LOCAL_OK) === "0") localCandidatesUseful = false;
} catch {}

function scoreCandidate(c) {
  let s = 0;
  if (c.local) s += localCandidatesUseful ? 1000 : -200;
  if (c.https) s += 100;
  if (c.relay) s -= 500;
  return s;
}

function noteLocalCandidateResult(anyLocalWorked, hadLocal) {
  if (!hadLocal) return;
  if (localCandidatesUseful === anyLocalWorked) return;
  localCandidatesUseful = anyLocalWorked;
  try {
    localStorage.setItem(LS_LOCAL_OK, anyLocalWorked ? "1" : "0");
  } catch {}
  logLine("info", `local Plex candidates ${anyLocalWorked ? "reachable" : "unreachable"}; probe order updated`);
}

async function probePms(uri, token) {
  const ctrl = new AbortController();
  const t = setTimeout(() => ctrl.abort(), 1500);
  const t0 = performance.now();
  try {
    const res = await fetch(plexUrl(uri, "/identity", token), {
      method: "GET",
      mode: "cors",
      cache: "no-store",
      signal: ctrl.signal,
      headers: { Accept: "application/json" },
    });
    if (!res.ok) return { ok: false, reason: "HTTP_" + res.status };
    const body = await res.json().catch(() => null);
    if (!body?.MediaContainer) return { ok: false, reason: "BAD_BODY" };
    return { ok: true, ms: performance.now() - t0 };
  } catch (e) {
    return { ok: false, reason: e?.name || "FETCH_FAIL" };
  } finally {
    clearTimeout(t);
  }
}

export async function pickBestServerUri(serverId) {
  const rec = state.serverMap.get(String(serverId));
  if (!rec) return null;
  if (rec.bestUri && Date.now() - rec.bestAt < ENDPOINT_CACHE_MS) return rec.bestUri;

  const token = rec.token;
  const list = (rec.candidates || []).slice().sort((a, b) => scoreCandidate(b) - scoreCandidate(a));
  if (!list.length) return null;

  const remember = (uri) => {
    rec.bestUri = uri;
    rec.bestAt = Date.now();
    try {
      localStorage.setItem(LS_BEST_ENDPOINT_PREFIX + String(serverId), JSON.stringify({ uri, at: rec.bestAt }));
    } catch {}
    return uri;
  };

  const toProbe = list.slice(0, Math.min(4, list.length));
  const results = await Promise.allSettled(toProbe.map((c) => probePms(c.uri, token).then((r) => ({ c, r }))));
  const settled = results.filter((x) => x.status === "fulfilled" && x.value?.r).map((x) => x.value);

  const localProbed = settled.filter((x) => x.c.local);
  noteLocalCandidateResult(localProbed.some((x) => x.r.ok), localProbed.length > 0);

  const ok = settled.filter((x) => x.r.ok).sort((a, b) => a.r.ms - b.r.ms)[0];
  if (ok?.c?.uri) return remember(ok.c.uri);

  for (const c of list.slice(toProbe.length)) {
    const r = await probePms(c.uri, token);
    if (r.ok) return remember(c.uri);
  }

  rec.bestUri = null;
  rec.bestAt = Date.now();
  return null;
}

/** Endpoint + token + name for a server, or throws. */
export async function ensureEndpoint(serverId) {
  const srv = state.serverMap.get(String(serverId));
  if (!srv) throw new Error("Unknown server");
  const endpoint = await pickBestServerUri(serverId);
  if (!endpoint) throw new Error("No working connection to this Plex server");
  return { endpoint, token: srv.token, serverName: srv.name || "PMS" };
}

// ----------------------------------------------------------------
// Metadata
// ----------------------------------------------------------------

/** Normalise a Plex metadata node into the shape the rest of the app uses. */
/**
 * Which version of a title to play, when it has several (a 4K and a 1080p file).
 *
 * Plex lists versions in no useful order, and always taking the first one is how
 * a 4K film played - and offered qualities - as its 1080p copy. The highest
 * resolution wins, then bitrate. The choice must not depend on the viewer's
 * browser or quality setting: everyone in a room has to land on the same file,
 * or two cuts of different lengths get synced against each other.
 */
export function pickMedia(node) {
  const list = Array.isArray(node?.Media) ? node.Media : [];
  const rank = (m) => [resolutionClass(m.height, m.width) ?? 0, toNumOrNull(m.bitrate) ?? 0];
  let index = 0;
  for (let i = 1; i < list.length; i++) {
    const [res, kbps] = rank(list[i]);
    const [bestRes, bestKbps] = rank(list[index]);
    if (res > bestRes || (res === bestRes && kbps > bestKbps)) index = i;
  }
  return { media: list[index] || null, index };
}

export function normaliseMeta(node, fallbackRatingKey = null) {
  if (!node) return null;

  const { media, index: mediaIndex } = pickMedia(node);
  const part = media && Array.isArray(media.Part) ? media.Part[0] : null;

  return {
    ratingKey: String(node.ratingKey ?? fallbackRatingKey ?? ""),
    type: node.type ? String(node.type).toLowerCase() : null,
    title: node.title ?? null,
    titleSort: node.titleSort ?? null,
    grandparentTitle: node.grandparentTitle ?? null,
    grandparentRatingKey: node.grandparentRatingKey != null ? String(node.grandparentRatingKey) : null,
    parentTitle: node.parentTitle ?? null,
    parentRatingKey: node.parentRatingKey != null ? String(node.parentRatingKey) : null,
    parentIndex: toNumOrNull(node.parentIndex),
    index: toNumOrNull(node.index),
    year: toNumOrNull(node.year),
    originallyAvailableAt: node.originallyAvailableAt ?? null,
    addedAt: toNumOrNull(node.addedAt),
    guid: node.guid ?? null,
    summary: node.summary ?? null,
    durationMs: toNumOrNull(node.duration),
    viewCount: toNumOrNull(node.viewCount) ?? 0,
    viewOffsetMs: toNumOrNull(node.viewOffset) ?? 0,
    thumb: node.thumb ?? null,
    parentThumb: node.parentThumb ?? null,
    grandparentThumb: node.grandparentThumb ?? null,
    art: node.art ?? null,
    contentRating: node.contentRating ?? null,
    rating: toNumOrNull(node.rating),
    leafCount: toNumOrNull(node.leafCount),
    viewedLeafCount: toNumOrNull(node.viewedLeafCount),
    childCount: toNumOrNull(node.childCount),

    // Source characteristics, used to build a quality list that makes sense for
    // this particular file rather than a generic ladder.
    source: media
      ? {
          width: toNumOrNull(media.width),
          height: toNumOrNull(media.height),
          bitrateKbps: toNumOrNull(media.bitrate),
          videoCodec: media.videoCodec ? String(media.videoCodec).toLowerCase() : null,
          audioCodec: media.audioCodec ? String(media.audioCodec).toLowerCase() : null,
          container: media.container ? String(media.container).toLowerCase() : null,
          videoResolution: media.videoResolution ? String(media.videoResolution).toLowerCase() : null,
          // "main 10", "high 10"...: tells a 10-bit file from an 8-bit one.
          videoProfile: media.videoProfile ? String(media.videoProfile).toLowerCase() : null,
          mediaIndex,
          partId: part?.id != null ? String(part.id) : null,
          // The original file, for direct play.
          partKey: part?.key || null,
        }
      : null,

    markers: Array.isArray(node.Marker)
      ? node.Marker.map((m) => ({
          type: String(m.type || "").toLowerCase(),
          startMs: toNumOrNull(m.startTimeOffset) ?? 0,
          endMs: toNumOrNull(m.endTimeOffset) ?? 0,
          // Plex flags the credits that run to the end, as opposed to a mid-show tag.
          final: m.final === true || m.final === 1 || m.final === "1",
        })).filter((m) => m.endMs > m.startMs)
      : [],
  };
}

/**
 * Authoritative metadata for a rating key.
 *
 * The client used to display whatever the host peer sent, which is how an
 * episode with a missing `parentIndex` became `S??E??`. Everything on screen now
 * comes from here instead; the peer payload is only ever a hint for *finding*
 * the item.
 */
export async function fetchMetadata(endpoint, token, ratingKey, { force = false } = {}) {
  const cacheKey = `${endpoint}|${ratingKey}`;
  if (!force) {
    const hit = metadataCache.get(cacheKey);
    if (hit) return hit;
  }

  const url = plexUrl(endpoint, `/library/metadata/${encodeURIComponent(ratingKey)}`, token, {
    includeMarkers: 1,
    includeChapters: 1,
    includeExternalMedia: 0,
  });

  const mc = await plexGet(url, { token, timeoutMs: 9000 });
  const node = Array.isArray(mc.Metadata) ? mc.Metadata[0] : null;
  if (!node) throw new Error(`No metadata for ratingKey ${ratingKey}`);

  const meta = normaliseMeta(node, ratingKey);
  metadataCache.put(cacheKey, meta);

  // The same document carries the streams, so cache those too rather than
  // fetching /library/metadata a second time.
  const streams = extractStreams(node);
  if (streams) streamMetaCache.put(cacheKey, streams);

  return meta;
}

function extractStreams(node) {
  const { media } = pickMedia(node);
  const part = media && Array.isArray(media.Part) ? media.Part[0] : null;
  if (!part) return null;

  const list = Array.isArray(part.Stream) ? part.Stream : [];
  const audio = [];
  const subs = [];

  for (const st of list) {
    const id = st.id != null ? String(st.id) : null;
    if (!id) continue;

    const common = {
      id,
      lang: st.language || st.languageTag || st.languageCode || "",
      langCode: st.languageCode || st.languageTag || "",
      title: st.displayTitle || st.extendedDisplayTitle || st.title || "",
      codec: st.codec ? String(st.codec).toLowerCase() : "",
      selected: st.selected === true || st.selected === 1 || st.selected === "1",
      default: st.default === true || st.default === 1 || st.default === "1",
    };

    if (st.streamType === 2 || st.streamType === "2") {
      audio.push({
        ...common,
        channels: toNumOrNull(st.channels),
        channelLayout: st.audioChannelLayout || "",
      });
    } else if (st.streamType === 3 || st.streamType === "3") {
      subs.push({
        ...common,
        forced: st.forced === true || st.forced === 1 || st.forced === "1",
        hearingImpaired: st.hearingImpaired === true || st.hearingImpaired === 1,
        // Only external/sidecar subtitle streams carry a `key`; embedded ones do
        // not. That is the signal for whether we can fetch the file directly.
        key: st.key || null,
      });
    }
  }

  return { audio, subs, partId: String(part.id) };
}

/** Audio/subtitle streams, from the metadata cache where possible. */
export async function fetchStreams(endpoint, token, ratingKey) {
  const cacheKey = `${endpoint}|${ratingKey}`;
  const hit = streamMetaCache.get(cacheKey);
  if (hit) return hit;
  await fetchMetadata(endpoint, token, ratingKey, { force: true });
  return streamMetaCache.get(cacheKey) || { audio: [], subs: [], partId: null };
}

// ----------------------------------------------------------------
// Stream selection
// ----------------------------------------------------------------

/**
 * Tell Plex which audio/subtitle stream is selected for a part.
 *
 * This is the same call Plex's own clients make, and it is what makes the
 * transcode decision pick the right tracks. `subtitleStreamID=0` clears.
 */
export async function setPartStreams(endpoint, token, partId, { audioStreamID = null, subtitleStreamID = null } = {}) {
  if (!endpoint || !token || !partId) throw new Error("setPartStreams: missing endpoint/token/partId");

  const params = { allParts: 1 };
  if (audioStreamID != null) params.audioStreamID = String(audioStreamID);
  if (subtitleStreamID != null) params.subtitleStreamID = String(subtitleStreamID);

  const url = plexUrl(endpoint, `/library/parts/${encodeURIComponent(partId)}`, token, params);

  const res = await fetch(url, {
    method: "PUT",
    mode: "cors",
    cache: "no-store",
    headers: serverHeaders(token),
  });

  if (!res.ok) {
    const body = await res.text().catch(() => "");
    throw new Error(`PUT /library/parts failed HTTP ${res.status} ${body.slice(0, 200)}`);
  }

  // The cached streams now have stale `selected` flags.
  streamMetaCache.clear();
}

/** URL for a sidecar subtitle stream, or null when it is embedded. */
export function subtitleStreamUrl(endpoint, token, stream) {
  if (!stream?.key) return null;
  return plexUrl(endpoint, stream.key, token);
}

// ----------------------------------------------------------------
// Artwork
// ----------------------------------------------------------------

/** Server-side resized artwork, so a grid does not pull full-size posters. */
export function imageUrl(endpoint, token, path, width, height) {
  if (!endpoint || !path) return null;
  // Pass the library path as-is, not a full URL. Given an absolute URL, Plex
  // fetches the image from itself over the network (through plex.direct), which
  // fails and left every poster blank.
  const src = /^https?:\/\//i.test(path) ? path : `/${String(path).replace(/^\//, "")}`;
  return plexUrl(endpoint, "/photo/:/transcode", token, {
    width: Math.round(width),
    height: Math.round(height),
    minSize: 1,
    upscale: 1,
    url: src,
  });
}

// ----------------------------------------------------------------
// Browsing
// ----------------------------------------------------------------

export async function listSections(endpoint, token) {
  const mc = await plexGet(plexUrl(endpoint, "/library/sections", token), { token });
  return (mc.Directory || []).map((d) => ({
    key: String(d.key),
    type: String(d.type || "").toLowerCase(),
    title: d.title || "Library",
    agent: d.agent || null,
    thumb: d.thumb || null,
  }));
}

function parseHubs(mc) {
  return (mc.Hub || [])
    .filter((h) => Array.isArray(h.Metadata) && h.Metadata.length)
    .map((h) => ({
      key: h.hubIdentifier || h.key || h.title,
      identifier: String(h.hubIdentifier || ""),
      // The hub's own endpoint, for a paged "See all".
      hubKey: h.key || null,
      more: h.more === true || h.more === 1 || h.more === "1",
      title: h.title || "",
      type: String(h.type || "").toLowerCase(),
      items: h.Metadata.map((m) => normaliseMeta(m)),
    }));
}

/** Hub rows (Continue watching / Recently added) for a section's landing view. */
export async function listSectionHubs(endpoint, token, sectionKey) {
  try {
    const mc = await plexGet(plexUrl(endpoint, `/hubs/sections/${encodeURIComponent(sectionKey)}`, token, { count: 20 }), {
      token,
      timeoutMs: 7000,
    });
    return parseHubs(mc);
  } catch {
    return [];
  }
}

/** Server-wide home hubs: On Deck, Recently Added per library, and so on. */
export async function listHomeHubs(endpoint, token, { count = 20, signal } = {}) {
  try {
    const mc = await plexGet(
      plexUrl(endpoint, "/hubs", token, { count, includeLibraryPlaylists: 0, includeStations: 0, includeRecentChannels: 0 }),
      { token, timeoutMs: 9000, signal }
    );
    return parseHubs(mc);
  } catch (e) {
    if (signal?.aborted) throw e;
    return [];
  }
}

/**
 * Continue Watching across every library.
 *
 * `/hubs/continueWatching/items` is what current Plex apps use; older servers
 * only have the home hub or the legacy On Deck list, so fall back through them.
 */
export async function listContinueWatching(endpoint, token, { size = 30, signal } = {}) {
  for (const path of ["/hubs/continueWatching/items", "/hubs/home/continueWatching", "/library/onDeck"]) {
    try {
      const mc = await plexGet(plexUrl(endpoint, path, token, pageParams(0, size)), { token, timeoutMs: 8000, signal });
      const nodes = Array.isArray(mc.Metadata) ? mc.Metadata : Array.isArray(mc.Hub) ? mc.Hub[0]?.Metadata : null;
      if (Array.isArray(nodes) && nodes.length) return nodes.map((m) => normaliseMeta(m)).filter(Boolean);
    } catch (e) {
      if (signal?.aborted) throw e;
    }
  }
  return [];
}

/** Items behind a hub's `key` (e.g. "/hubs/home/recentlyAdded?type=1"), paged. */
export async function listHubItems(endpoint, token, hubKey, { start = 0, size = BROWSE_PAGE_SIZE, signal } = {}) {
  const [path, qs] = String(hubKey || "").split("?");
  const params = { ...Object.fromEntries(new URLSearchParams(qs || "")), ...pageParams(start, size) };
  const mc = await plexGet(plexUrl(endpoint, path, token, params), { token, timeoutMs: 15000, signal });
  const nodes = Array.isArray(mc.Metadata) ? mc.Metadata : Array.isArray(mc.Hub) ? mc.Hub[0]?.Metadata || [] : [];
  // Some hub endpoints omit totalSize; keep paging while pages come back full.
  const total = toNumOrNull(mc.totalSize) ?? (nodes.length >= size ? start + nodes.length + 1 : start + nodes.length);
  return { items: nodes.map((m) => normaliseMeta(m)).filter(Boolean), totalSize: total };
}

/** Genres in a section, as filter values for `/all?genre=`. */
export async function listGenres(endpoint, token, sectionKey, { type = null, signal } = {}) {
  const mc = await plexGet(
    plexUrl(endpoint, `/library/sections/${encodeURIComponent(sectionKey)}/genre`, token, type ? { type } : {}),
    { token, timeoutMs: 8000, signal }
  );
  return (mc.Directory || [])
    .map((d) => {
      // Older servers give a bare id, newer ones a full filter path.
      const raw = String(d.key ?? "");
      const m = raw.match(/[?&]genre=([^&]+)/);
      return { id: m ? decodeURIComponent(m[1]) : raw, title: d.title || "" };
    })
    .filter((g) => g.id && g.title);
}

/**
 * One page of a section.
 *
 * `type` filters server-side (1 movie, 2 show, 4 episode) and `sort` orders
 * server-side, rather than pulling the whole library down and doing it here.
 */
export async function listSectionItems(endpoint, token, sectionKey, { start = 0, size = BROWSE_PAGE_SIZE, type = null, sort = null, title = null, filters = null, signal } = {}) {
  const params = {
    ...pageParams(start, size),
    includeCollections: 0,
    includeExternalMedia: 0,
  };
  if (type) params.type = type;
  if (sort) params.sort = sort;
  if (title) params.title = title;
  if (filters) Object.assign(params, filters);

  const mc = await plexGet(plexUrl(endpoint, `/library/sections/${encodeURIComponent(sectionKey)}/all`, token, params), {
    token,
    timeoutMs: 15000,
    signal,
  });

  return {
    items: (mc.Metadata || []).map((m) => normaliseMeta(m)),
    totalSize: toNumOrNull(mc.totalSize) ?? toNumOrNull(mc.size) ?? 0,
    offset: toNumOrNull(mc.offset) ?? start,
  };
}

export async function listChildren(endpoint, token, ratingKey, { start = 0, size = BROWSE_PAGE_SIZE, signal } = {}) {
  const mc = await plexGet(
    plexUrl(endpoint, `/library/metadata/${encodeURIComponent(ratingKey)}/children`, token, pageParams(start, size)),
    { token, timeoutMs: 15000, signal }
  );
  return {
    items: (mc.Metadata || []).map((m) => normaliseMeta(m)),
    totalSize: toNumOrNull(mc.totalSize) ?? toNumOrNull(mc.size) ?? 0,
  };
}

/**
 * The episode after this one: next in its season, otherwise the first episode of
 * the next season that has any. Never rolls back into specials (season 0).
 */
export async function findNextEpisode(endpoint, token, meta, { signal } = {}) {
  if (meta?.type !== "episode" || !meta.parentRatingKey) return null;
  const byIndex = (a, b) => (a.index ?? 0) - (b.index ?? 0);

  const season = await listChildren(endpoint, token, meta.parentRatingKey, { start: 0, size: 1000, signal });
  const eps = season.items.filter((m) => m.type === "episode").sort(byIndex);
  const i = eps.findIndex((m) => m.ratingKey === String(meta.ratingKey));
  if (i >= 0 && i + 1 < eps.length) return eps[i + 1];
  if (i < 0 && meta.index != null) {
    const after = eps.find((m) => (m.index ?? -1) > meta.index);
    if (after) return after;
  }

  if (!meta.grandparentRatingKey) return null;
  const seasons = (await listChildren(endpoint, token, meta.grandparentRatingKey, { start: 0, size: 500, signal })).items
    .filter((m) => m.type === "season" && m.index != null && m.index > 0 && m.index > (meta.parentIndex ?? 0))
    .sort(byIndex);

  for (const s of seasons) {
    const res = await listChildren(endpoint, token, s.ratingKey, { start: 0, size: 1000, signal });
    const first = res.items.filter((m) => m.type === "episode").sort(byIndex)[0];
    if (first) return first;
  }
  return null;
}

/** Every episode of a show, paginated. */
export async function listAllLeaves(endpoint, token, showRatingKey, { start = 0, size = 200, signal } = {}) {
  const mc = await plexGet(
    plexUrl(endpoint, `/library/metadata/${encodeURIComponent(showRatingKey)}/allLeaves`, token, pageParams(start, size)),
    { token, timeoutMs: 15000, signal }
  );
  return {
    items: (mc.Metadata || []).map((m) => normaliseMeta(m)),
    totalSize: toNumOrNull(mc.totalSize) ?? toNumOrNull(mc.size) ?? 0,
  };
}

/**
 * Whole-library search.
 *
 * `/library/search` is the modern endpoint and searches everything; the old
 * behaviour of filtering the already-loaded page could never find an item that
 * had not been scrolled to. Falls back to the legacy `/search` on servers that
 * do not have it.
 */
export async function searchLibrary(endpoint, token, query, { searchTypes = "movies,tv", limit = SEARCH_LIMIT, signal } = {}) {
  const q = String(query || "").trim();
  if (!q) return [];

  try {
    const mc = await plexGet(
      plexUrl(endpoint, "/library/search", token, { query: q, searchTypes, limit, includeCollections: 0 }),
      { token, timeoutMs: 9000, signal }
    );

    // Newer servers wrap each hit in a SearchResult; older ones return Metadata.
    if (Array.isArray(mc.SearchResult)) {
      return mc.SearchResult.map((r) => normaliseMeta(r.Metadata)).filter(Boolean);
    }
    if (Array.isArray(mc.Metadata)) {
      return mc.Metadata.map((m) => normaliseMeta(m)).filter(Boolean);
    }
    return [];
  } catch (e) {
    if (e instanceof PlexHttpError && (e.status === 404 || e.status === 400)) {
      const mc = await plexGet(plexUrl(endpoint, "/search", token, { query: q, limit }), {
        token,
        timeoutMs: 9000,
        signal,
      });
      return (mc.Metadata || []).map((m) => normaliseMeta(m)).filter(Boolean);
    }
    throw e;
  }
}

/** Search within one section, which is cheaper and more precise when browsing. */
export async function searchSection(endpoint, token, sectionKey, query, { type = null, size = SEARCH_LIMIT, signal } = {}) {
  const q = String(query || "").trim();
  if (!q) return [];
  const res = await listSectionItems(endpoint, token, sectionKey, { start: 0, size, type, title: q, signal });
  return res.items;
}

// ----------------------------------------------------------------
// Resolution: peer payload -> rating key
// ----------------------------------------------------------------

/**
 * Find the item a host is playing on *our* server.
 *
 * Ordered cheapest-first. The old implementation went straight to a scan that
 * downloaded every episode of every TV section (a 20s timeout each) and scored
 * on episode title alone, ignoring the season and episode numbers it had been
 * given.
 */
export async function resolveRatingKey(endpoint, token, media, { signal } = {}) {
  const directId = String(media?.id ?? media?.ratingKey ?? media?.key ?? "").trim();
  if (/^\d+$/.test(directId)) return directId;

  if (!token) throw new Error("resolveRatingKey: missing Plex token");

  const type = String(media?.type || "").toLowerCase();
  const guid = String(media?.guid || "").trim();

  // 1) GUID is exact when it matches.
  if (/^(plex|imdb|tmdb|tvdb|local):\/\//i.test(guid)) {
    try {
      const mc = await plexGet(plexUrl(endpoint, "/library/all", token, { guid }), { token, signal });
      const hit = (mc.Metadata || [])[0];
      if (hit?.ratingKey) return String(hit.ratingKey);
    } catch {}
  }

  if (type === "episode") {
    const rk = await resolveEpisode(endpoint, token, media, { signal });
    if (rk) return rk;
    throw new Error(`Could not find "${media?.title || "that episode"}" on this server`);
  }

  // 2) Movie (and anything else) by title.
  const title = String(media?.title || "").trim();
  if (!title) throw new Error("resolveRatingKey: nothing to search for");

  const hits = await searchLibrary(endpoint, token, title, {
    searchTypes: type === "movie" ? "movies" : "movies,tv",
    signal,
  });
  const year = toNumOrNull(media?.year);
  const best =
    hits.find((h) => h.type === (type || h.type) && (year == null || h.year === year)) ||
    hits.find((h) => h.type === type) ||
    hits[0];

  if (best?.ratingKey) return best.ratingKey;
  throw new Error(`Could not find "${title}" on this server`);
}

async function resolveEpisode(endpoint, token, media, { signal } = {}) {
  const season = toNumOrNull(media?.parentIndex ?? media?.seasonIndex ?? media?.seasonNumber);
  const episode = toNumOrNull(media?.index ?? media?.episodeIndex ?? media?.episodeNumber);
  const showTitle = String(media?.grandparentTitle || media?.showTitle || "").trim();
  const epTitle = String(media?.title || "").trim();

  // 1) Show by name, then its episodes filtered by season/episode number.
  if (showTitle) {
    const shows = (await searchLibrary(endpoint, token, showTitle, { searchTypes: "tv", signal })).filter(
      (h) => h.type === "show"
    );

    for (const show of shows.slice(0, 3)) {
      let start = 0;
      for (;;) {
        const page = await listAllLeaves(endpoint, token, show.ratingKey, { start, size: 200, signal });
        if (!page.items.length) break;

        const exact = page.items.find(
          (ep) => season != null && episode != null && ep.parentIndex === season && ep.index === episode
        );
        if (exact) return exact.ratingKey;

        if (epTitle) {
          const byTitle = page.items.find((ep) => String(ep.title || "").toLowerCase() === epTitle.toLowerCase());
          if (byTitle) return byTitle.ratingKey;
        }

        start += page.items.length;
        if (start >= (page.totalSize || 0)) break;
      }
    }
  }

  // 2) Episode title across TV libraries.
  if (epTitle) {
    const hits = (await searchLibrary(endpoint, token, epTitle, { searchTypes: "tv", signal })).filter(
      (h) => h.type === "episode"
    );
    const scored = hits
      .map((ep) => {
        let s = 0;
        if (season != null && ep.parentIndex === season) s += 100;
        if (episode != null && ep.index === episode) s += 100;
        if (showTitle && String(ep.grandparentTitle || "").toLowerCase() === showTitle.toLowerCase()) s += 120;
        if (String(ep.title || "").toLowerCase() === epTitle.toLowerCase()) s += 60;
        return { ep, s };
      })
      .sort((a, b) => b.s - a.s);

    if (scored[0]?.s >= 60) return scored[0].ep.ratingKey;
  }

  return null;
}

// ----------------------------------------------------------------
// Watch progress
// ----------------------------------------------------------------

/**
 * Report playback position so Plex records resume points and watched state.
 *
 * `identifier` is what tells Plex which provider the timeline belongs to; some
 * PMS versions silently ignore updates without it.
 */
export async function reportTimeline(endpoint, token, { ratingKey, state: playState, timeMs, durationMs, sessionId, continuing }) {
  if (!endpoint || !token || !ratingKey) return;

  const params = {
    identifier: "com.plexapp.plugins.library",
    key: `/library/metadata/${ratingKey}`,
    ratingKey: String(ratingKey),
    state: playState,
    time: String(Math.max(0, Math.floor(timeMs || 0))),
    duration: String(Math.max(0, Math.floor(durationMs || 0))),
    hasMDE: "1",
  };
  if (playState === "stopped") params.continuing = continuing ? "1" : "0";

  await fetch(plexUrl(endpoint, "/:/timeline", token, params), {
    method: "GET",
    mode: "cors",
    cache: "no-store",
    keepalive: playState === "stopped",
    headers: serverHeaders(token, sessionId ? { "X-Plex-Session-Identifier": sessionId } : {}),
  });
}

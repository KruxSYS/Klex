"use strict";

/**
 * Jellyfin and Emby access verification (the MediaBrowser family): which server does this token belong
 * to, and is its user an administrator?
 *
 * Jellyfin (jellyfin/verify.js re-exports this with dialect "jellyfin"):
 *   GET {url}/System/Info -> the server's Id and ServerName   (401/403: AUTH_FAILED)
 *   GET {url}/Users/Me    -> the user's Id, Name, Policy.IsAdministrator
 * Emby (dialect "emby"; API under {url}/emby, token in X-Emby-Token):
 *   GET /emby/System/Info                  -> Id, ServerName
 *   GET /emby/Sessions?DeviceId=<deviceId> -> the session of the client's device: its UserId (Emby has no
 *                                             /Users/Me, and any token may read any /Users/{id}; a
 *                                             non-admin token only sees its own sessions)
 *   GET /emby/Users/{UserId}               -> Name, Policy.IsAdministrator
 *
 * The client names the URL, so this is an outbound fetch to an address someone else chose. It is
 * kept narrow:
 *   - http/https only, at most 512 characters, no user:password@, no fragment;
 *   - every address the host name resolves to is checked (IPv4-mapped IPv6 as the IPv4 inside), and
 *     the connection goes to a checked address, so a DNS answer can't switch it afterwards; IP-literal
 *     URLs are checked the same way. Loopback, link-local, unspecified, multicast and reserved ranges
 *     are always refused (loopback only allowed under KLEX_TEST_MODE, for the tests' mock); private
 *     (RFC 1918), CGNAT and ULA ranges only with *_PRIVATE_HOSTS=on (a sync server on the LAN);
 *   - ports of services that aren't web servers (mail, databases, SSH…) are refused;
 *   - redirects are never followed, each request and the whole check have a time limit, replies are
 *     capped in size;
 *   - checks are limited per client address (ws/handlers.js), per target server and in number at once, so
 *     this can't be turned into a flood on someone else's server;
 *   - the token is sent only in a header, never logged or stored (the cache is keyed by a salted hash
 *     of url + token, as the Plex verifier does). Logs name the host only.
 *
 * The result has one server, namespaced `jf:<ServerId>` / `emby:<ServerId>` so it can never collide with
 * a Plex machineIdentifier; ids always come from the server's own replies, never from the client. The
 * account id is `jf:<ServerId>:<UserId>` / `emby:<ServerId>:<UserId>`; `owned` means an administrator.
 * ✅ The id is what that address says about itself, so it is never trusted alone: the server's entry
 * carries `scopes`, the address it was verified at (domain/access.js canSeeRoom).
 */

const crypto = require("node:crypto");
const dns = require("node:dns");
const http = require("node:http");
const https = require("node:https");
const net = require("node:net");
const { VerifyError } = require("../plex/verify");
const { ipv6Groups } = require("../lib/ip");
const { WindowCounter } = require("../lib/ratelimit");

/** Ports the Fetch standard blocks: services that could be confused by, or abused with, an HTTP request. */
const BLOCKED_PORTS = new Set([
  1, 7, 9, 11, 13, 15, 17, 19, 20, 21, 22, 23, 25, 37, 42, 43, 53, 69, 77, 79, 87, 95, 101, 102, 103, 104, 109, 110, 111, 113,
  115, 117, 119, 123, 135, 137, 139, 143, 161, 179, 389, 427, 465, 512, 513, 514, 515, 526, 530, 531, 532, 540, 548, 554, 556,
  563, 587, 601, 636, 989, 990, 993, 995, 1719, 1720, 1723, 2049, 3659, 4045, 4190, 5060, 5061, 6000, 6566, 6665, 6666, 6667,
  6668, 6669, 6679, 6697, 10080,
  // Databases, caches and remote access, which that list leaves out.
  1433, 1521, 2375, 2376, 2379, 3306, 3389, 5432, 5900, 6379, 9200, 11211, 27017,
]);
/** Different checks running at the same moment. */
const MAX_INFLIGHT = 128;


/** What the client sees when its server can't be checked (never why: a refused address looks the same). */
function messagesFor(product) {
  return {
    unreachable: `Watch together needs your ${product} server to be reachable from the Klex sync server, or a self-hosted sync server on your network.`,
    rejected: `${product} did not accept this sign-in.`,
    disabled: `${product} sign-in is turned off on this sync server.`,
  };
}
const DIALECTS = {
  jellyfin: { product: "Jellyfin", prefix: "jf:", basePath: "", header: (t) => ({ Authorization: `MediaBrowser Token="${t}"` }) },
  // Emby: its own token header (it also takes the MediaBrowser one; this is the documented form).
  emby: { product: "Emby", prefix: "emby:", basePath: "/emby", header: (t) => ({ "X-Emby-Token": t }) },
};
const JF_MESSAGES = messagesFor("Jellyfin");
const UNREACHABLE_MESSAGE = JF_MESSAGES.unreachable;
const REJECTED_MESSAGE = JF_MESSAGES.rejected;
const DISABLED_MESSAGE = JF_MESSAGES.disabled;
const DEVICE_ID_RE = /^[A-Za-z0-9._:-]{1,128}$/;

const MAX_URL_LENGTH = 512;
const ID_RE = /^[0-9a-f]{32}$/;

/** A failure with a user-facing message (in [messages], Jellyfin's by default) and a log-only detail. */
function failWith(code, detail, messages = JF_MESSAGES) {
  const e = new VerifyError(code, code === "AUTH_FAILED" ? messages.rejected : messages.unreachable);
  e.detail = detail;
  return e;
}

// --- addresses ---------------------------------------------------------------------------------

function ipv4ToInt(ip) {
  return ip.split(".").reduce((n, p) => (n << 8) + Number(p), 0) >>> 0;
}

function inV4(ip, cidr) {
  const [base, bits] = cidr.split("/");
  const mask = Number(bits) === 0 ? 0 : (~0 << (32 - Number(bits))) >>> 0;
  return (ipv4ToInt(ip) & mask) === (ipv4ToInt(base) & mask);
}

/**
 * The kind of address: "public", "loopback", "private" (RFC 1918), "cgnat", "ula", "linklocal",
 * "unspecified", "multicast" or "reserved". IPv4-mapped IPv6 is classified as the IPv4 inside.
 */
function classify(ip) {
  const family = net.isIP(ip);
  if (family === 4) {
    if (inV4(ip, "0.0.0.0/8")) return "unspecified";
    if (inV4(ip, "127.0.0.0/8")) return "loopback";
    if (inV4(ip, "10.0.0.0/8") || inV4(ip, "172.16.0.0/12") || inV4(ip, "192.168.0.0/16")) return "private";
    if (inV4(ip, "100.64.0.0/10")) return "cgnat";
    if (inV4(ip, "169.254.0.0/16")) return "linklocal";
    if (inV4(ip, "224.0.0.0/4")) return "multicast";
    if (
      inV4(ip, "240.0.0.0/4") || // reserved + broadcast
      inV4(ip, "192.0.0.0/24") ||
      inV4(ip, "192.0.2.0/24") ||
      inV4(ip, "198.18.0.0/15") ||
      inV4(ip, "198.51.100.0/24") ||
      inV4(ip, "203.0.113.0/24")
    ) {
      return "reserved";
    }
    return "public";
  }
  if (family === 6) {
    const g = ipv6Groups(ip);
    if (g.length !== 8) return "reserved";
    // ::ffff:a.b.c.d (IPv4-mapped) is the IPv4 address inside.
    if (g.slice(0, 5).every((x) => x === 0) && g[5] === 0xffff) {
      return classify(`${g[6] >>> 8}.${g[6] & 0xff}.${g[7] >>> 8}.${g[7] & 0xff}`);
    }
    if (g.every((x) => x === 0)) return "unspecified";
    if (g.slice(0, 7).every((x) => x === 0) && g[7] === 1) return "loopback";
    if ((g[0] & 0xfe00) === 0xfc00) return "ula";
    if ((g[0] & 0xffc0) === 0xfe80) return "linklocal";
    if ((g[0] & 0xff00) === 0xff00) return "multicast";
    // ✅ Only global unicast (2000::/3) is public; everything else unnamed above is refused: NAT64
    // (64:ff9b::), IPv4-compatible, site-local (fec0::) and whatever is assigned later.
    if ((g[0] & 0xe000) !== 0x2000) return "reserved";
    if (g[0] === 0x2001 && (g[1] & 0xfe00) === 0) return "reserved"; // 2001::/23, Teredo among it: an IPv4 address inside
    if (g[0] === 0x2001 && g[1] === 0x0db8) return "reserved"; // documentation
    if (g[0] === 0x2002) return "reserved"; // 6to4: an IPv4 address inside
    if (g[0] === 0x3fff && g[1] < 0x1000) return "reserved"; // documentation
    return "public";
  }
  return "reserved";
}

/**
 * May the check connect to [ip]? Public: yes. Private, CGNAT, ULA: only with `privateHosts`. Loopback:
 * only with `testMode` (the tests' mock). Link-local (cloud metadata), unspecified, multicast and
 * reserved: never.
 */
function addressAllowed(ip, { privateHosts = false, testMode = false } = {}) {
  switch (classify(ip)) {
    case "public":
      return true;
    case "private":
    case "cgnat":
    case "ula":
      return !!privateHosts;
    case "loopback":
      return !!testMode;
    default:
      return false;
  }
}

/**
 * A `lookup` for http.request: resolves every address, refuses the host when any of them isn't
 * allowed, and hands the request only checked addresses.
 */
function makeLookup(policy, dnsLookup = dns.lookup) {
  return function lookup(hostname, options, callback) {
    if (typeof options === "function") {
      callback = options;
      options = {};
    }
    dnsLookup(hostname, { all: true, family: options?.family || 0 }, (err, addresses) => {
      if (err) return callback(err);
      const list = Array.isArray(addresses) ? addresses : [{ address: addresses, family: net.isIP(addresses) }];
      if (!list.length) return callback(Object.assign(new Error("no address"), { code: "ENOTFOUND" }));
      const refused = list.find((a) => !addressAllowed(a.address, policy));
      if (refused) {
        return callback(Object.assign(new Error("private address refused"), { code: "EADDRREFUSED_KLEX" }));
      }
      if (options?.all) return callback(null, list);
      return callback(null, list[0].address, list[0].family);
    });
  };
}

// --- the check ----------------------------------------------------------------------------------

/** The URL a client sent, as a base URL (no trailing slash), or null when it isn't acceptable. */
function parseBaseUrl(raw) {
  if (typeof raw !== "string" || !raw || raw.length > MAX_URL_LENGTH) return null;
  let u;
  try {
    u = new URL(raw.trim());
  } catch {
    return null;
  }
  if (u.protocol !== "http:" && u.protocol !== "https:") return null;
  if (u.username || u.password || u.hash) return null;
  if (!u.hostname) return null;
  if (u.port && BLOCKED_PORTS.has(Number(u.port))) return null;
  u.search = "";
  return u.toString().replace(/\/+$/, "");
}

/**
 * What makes two sign-ins "the same server": host, port and path of the address. http or https doesn't
 * matter, the port does (shared hosts put many people's servers on one name).
 */
function scopeOf(base) {
  const u = new URL(base);
  const port = u.port || (u.protocol === "https:" ? "443" : "80");
  return `${u.hostname.replace(/\.$/, "")}:${port}${u.pathname.replace(/\/+$/, "")}`;
}

/** "0000…-…" or "0000…" → 32 lowercase hex, or null. */
function normId(v) {
  if (typeof v !== "string") return null;
  const s = v.replace(/-/g, "").toLowerCase();
  return ID_RE.test(s) ? s : null;
}

function displayName(v) {
  if (typeof v !== "string") return null;
  const s = v.replace(/[\u0000-\u001f\u007f]/g, "").trim().slice(0, 48);
  return s && !s.includes("@") ? s : null;
}

/**
 * @param {object} opts
 * @param {"jellyfin"|"emby"} [opts.dialect]
 * @param {boolean} opts.enabled         JELLYFIN_AUTH / EMBY_AUTH
 * @param {boolean} opts.privateHosts    JELLYFIN_PRIVATE_HOSTS
 * @param {boolean} opts.testMode        KLEX_TEST_MODE (loopback allowed)
 * @param {number} opts.ttlMs
 * @param {number} opts.max              cache entries
 * @param {number} [opts.timeoutMs]      each request (default 5000); a whole check gets twice that
 * @param {number} [opts.targetPerMin]   checks per minute sent to one server (default 120)
 * @param {boolean} [opts.matchAddress]  tie the verified server to its address (default; MEDIABROWSER_MATCH)
 * @param {number} [opts.maxBytes]       reply cap (default 64 KB)
 * @param {Function} [opts.dnsLookup]    for tests
 * @param {() => number} [opts.now]
 */
function createMediaBrowserVerifier({
  dialect = "jellyfin",
  enabled = true,
  privateHosts = false,
  testMode = false,
  ttlMs,
  max,
  timeoutMs = 5000,
  maxBytes = 64 * 1024,
  targetPerMin = 120,
  matchAddress = true,
  dnsLookup = dns.lookup,
  now = Date.now,
}) {
  const d = DIALECTS[dialect];
  if (!d) throw new Error(`unknown dialect ${dialect}`);
  const messages = messagesFor(d.product);
  // eslint-disable-next-line no-shadow
  const fail = (code, detail) => failWith(code, detail, messages);
  const salt = crypto.randomBytes(16);
  const cache = new Map();
  const inflight = new Map();
  const targets = new WindowCounter(targetPerMin, 60000, now);
  const entry = (base, name, owned) => ({ name, owned, ...(matchAddress ? { scopes: [scopeOf(base)] } : {}) });
  const policy = { privateHosts, testMode };
  const lookup = makeLookup(policy, dnsLookup);
  const keyOf = (url, token) => crypto.createHash("sha256").update(salt).update(url).update("\n").update(String(token)).digest("hex");

  /** GET base + path as JSON, under every limit above ([cap] bytes at most). */
  function getJson(base, path, token, deadline, cap = maxBytes) {
    return new Promise((resolve, reject) => {
      const left = Math.min(timeoutMs, deadline - Date.now());
      if (left <= 0) return reject(fail("AUTH_UNAVAILABLE", "timed out"));
      const u = new URL(base + d.basePath + path);
      const host = u.hostname.replace(/^\[|\]$/g, "");
      if (net.isIP(host) && !addressAllowed(host, policy)) {
        return reject(fail("AUTH_UNAVAILABLE", "private address refused"));
      }
      const lib = u.protocol === "https:" ? https : http;
      let done = false;
      const finish = (fn, v) => {
        if (done) return;
        done = true;
        clearTimeout(timer);
        fn(v);
      };
      const req = lib.request(
        u,
        {
          method: "GET",
          lookup,
          // Jellyfin: the token form every version accepts (10.10 … 12.x); Emby: X-Emby-Token. No device
          // fields, so nothing is registered.
          headers: { ...d.header(token), Accept: "application/json" },
          agent: false,
        },
        (res) => {
          const status = res.statusCode || 0;
          if (status >= 300 && status < 400) {
            res.resume();
            req.destroy();
            return finish(reject, fail("AUTH_UNAVAILABLE", `redirect refused (HTTP ${status})`));
          }
          if (status === 401 || status === 403) {
            res.resume();
            req.destroy();
            return finish(reject, fail("AUTH_FAILED", `HTTP ${status}`));
          }
          if (status < 200 || status >= 300) {
            res.resume();
            req.destroy();
            return finish(reject, fail("AUTH_UNAVAILABLE", `HTTP ${status}`));
          }
          const declared = Number(res.headers["content-length"]);
          if (Number.isFinite(declared) && declared > cap) {
            req.destroy();
            return finish(reject, fail("AUTH_UNAVAILABLE", "reply too large"));
          }
          const chunks = [];
          let size = 0;
          res.on("data", (c) => {
            size += c.length;
            if (size > cap) {
              req.destroy();
              finish(reject, fail("AUTH_UNAVAILABLE", "reply too large"));
              return;
            }
            chunks.push(c);
          });
          res.on("end", () => {
            try {
              finish(resolve, JSON.parse(Buffer.concat(chunks).toString("utf8")));
            } catch {
              finish(reject, fail("AUTH_UNAVAILABLE", "unreadable reply"));
            }
          });
          res.on("error", () => finish(reject, fail("AUTH_UNAVAILABLE", "reply interrupted")));
        }
      );
      const timer = setTimeout(() => {
        req.destroy();
        finish(reject, fail("AUTH_UNAVAILABLE", "timed out"));
      }, left);
      req.on("error", (e) => {
        finish(reject, fail("AUTH_UNAVAILABLE", e?.code === "EADDRREFUSED_KLEX" ? "private address refused" : e?.code || "unreachable"));
      });
      req.end();
    });
  }

  async function lookupAccess(base, token, extra) {
    const deadline = Date.now() + timeoutMs * 2;
    if (dialect === "emby") return lookupEmby(base, token, deadline, extra);
    const info = await getJson(base, "/System/Info", token, deadline);
    const serverId = normId(info?.Id);
    if (!serverId) throw fail("AUTH_UNAVAILABLE", "not a Jellyfin reply (no server Id)");
    const me = await getJson(base, "/Users/Me", token, deadline);
    const userId = normId(me?.Id);
    if (!userId) throw fail("AUTH_FAILED", "no user in /Users/Me");
    const serverName =
      typeof info.ServerName === "string" && info.ServerName.trim() ? info.ServerName.trim().slice(0, 80) : "Jellyfin server";
    const owned = me?.Policy?.IsAdministrator === true;
    return {
      kind: "jellyfin",
      accountId: `jf:${serverId}:${userId}`,
      name: displayName(me?.Name),
      servers: new Map([[`jf:${serverId}`, entry(base, serverName, owned)]]),
      verifiedAt: now(),
    };
  }

  /**
   * Emby: the server from /System/Info; the user from the session of the client's own device (the
   * token's request keeps that session alive); name and admin flag from /Users/{id}. A userId the client
   * claims must be that session's.
   */
  async function lookupEmby(base, token, deadline, extra = {}) {
    const deviceId = typeof extra.deviceId === "string" ? extra.deviceId.trim() : "";
    if (!DEVICE_ID_RE.test(deviceId)) throw fail("AUTH_FAILED", "missing or malformed deviceId");
    const info = await getJson(base, "/System/Info", token, deadline);
    const serverId = normId(info?.Id);
    if (!serverId) throw fail("AUTH_UNAVAILABLE", "not an Emby reply (no server Id)");
    // A session can carry its now-playing item: a larger cap for this one reply.
    const sessions = await getJson(base, `/Sessions?DeviceId=${encodeURIComponent(deviceId)}`, token, deadline, maxBytes * 4);
    const list = Array.isArray(sessions) ? sessions : [];
    const userIds = [...new Set(list.map((x) => normId(x?.UserId)).filter(Boolean))];
    if (userIds.length !== 1) throw fail("AUTH_FAILED", userIds.length ? "several users on this device" : "no session for this device");
    const userId = userIds[0];
    if (extra.userId != null && normId(String(extra.userId)) !== userId) throw fail("AUTH_FAILED", "user does not match the session");
    const user = await getJson(base, `/Users/${userId}`, token, deadline);
    if (normId(user?.Id) !== userId) throw fail("AUTH_FAILED", "no such user");
    const serverName =
      typeof info.ServerName === "string" && info.ServerName.trim() ? info.ServerName.trim().slice(0, 80) : "Emby server";
    return {
      kind: "emby",
      accountId: `emby:${serverId}:${userId}`,
      name: displayName(user?.Name),
      servers: new Map([[`emby:${serverId}`, entry(base, serverName, user?.Policy?.IsAdministrator === true)]]),
      verifiedAt: now(),
    };
  }

  /**
   * @param {string} rawUrl   the server's address as the client entered it (Emby: without /emby)
   * @param {string} token
   * @param {{deviceId?: string, userId?: string}} [extra]  Emby: the client's DeviceId and user
   * @returns {Promise<{kind: "jellyfin"|"emby", accountId: string, name: string|null, servers: Map, verifiedAt: number}>}
   * @throws {VerifyError} with `detail` for the log (host-level only)
   */
  async function verify(rawUrl, token, extra = {}) {
    if (!enabled) {
      const e = new VerifyError("AUTH_FAILED", messages.disabled);
      e.detail = `${dialect.toUpperCase()}_AUTH=off`;
      throw e;
    }
    if (typeof token !== "string" || token.length < 8 || token.length > 512 || /["\r\n]/.test(token)) {
      throw fail("AUTH_FAILED", "missing or malformed token");
    }
    let base = parseBaseUrl(rawUrl);
    if (!base) throw fail("AUTH_UNAVAILABLE", "bad url");
    // Emby's API path is added here; an address entered with it works the same.
    if (dialect === "emby") base = base.replace(/\/emby$/i, "");
    const key = keyOf(base, `${token}\n${extra?.deviceId || ""}\n${extra?.userId || ""}`);
    const hit = cache.get(key);
    if (hit && now() - hit.at < ttlMs) {
      cache.delete(key);
      cache.set(key, hit);
      return hit.value;
    }
    if (inflight.has(key)) return inflight.get(key);
    if (inflight.size >= MAX_INFLIGHT) throw fail("AUTH_UNAVAILABLE", "too many checks at once");
    if (!targets.hit(new URL(base).hostname)) throw fail("AUTH_UNAVAILABLE", "too many checks for this server");
    const p = lookupAccess(base, token, extra)
      .then((value) => {
        cache.delete(key);
        cache.set(key, { at: now(), value });
        while (cache.size > max) cache.delete(cache.keys().next().value);
        return value;
      })
      .finally(() => inflight.delete(key));
    inflight.set(key, p);
    return p;
  }

  return { verify, cacheSize: () => cache.size, clear: () => cache.clear() };
}

/** The host of a URL for logs (never the path, query or token). */
function hostOf(raw) {
  try {
    return new URL(String(raw)).host.slice(0, 120);
  } catch {
    return "?";
  }
}

/** Jellyfin's verifier (as before Emby). */
function createJellyfinVerifier(opts) {
  return createMediaBrowserVerifier({ ...opts, dialect: "jellyfin" });
}

/** Emby's verifier (EMBY_* settings). */
function createEmbyVerifier(opts) {
  return createMediaBrowserVerifier({ ...opts, dialect: "emby" });
}

module.exports = {
  createMediaBrowserVerifier,
  createJellyfinVerifier,
  createEmbyVerifier,
  messagesFor,
  classify,
  addressAllowed,
  makeLookup,
  parseBaseUrl,
  scopeOf,
  normId,
  hostOf,
  UNREACHABLE_MESSAGE,
  REJECTED_MESSAGE,
  DISABLED_MESSAGE,
};

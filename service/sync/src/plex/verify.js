"use strict";

/**
 * Plex access verification: which Plex servers can this token reach, and which does it own?
 *
 *   GET {plex.tv}/api/v2/user       -> the account id        (401/403: AUTH_FAILED)
 *   GET {plex.tv}/api/v2/resources  -> devices; those that provide "server" are the servers, keyed by
 *                                      clientIdentifier (= the server's machineIdentifier, what the
 *                                      app and the player send as source.serverId), with `owned`.
 *
 * The answer is cached in memory for `ttlMs`, keyed by a salted SHA-256 of the token (the salt is
 * random per process, so the key is useless outside it). Concurrent checks of one token share one
 * request. The token itself is never stored here, never logged and never returned.
 */

const crypto = require("node:crypto");

/** Different tokens being checked at the same moment. */
const MAX_INFLIGHT = 64;

class VerifyError extends Error {
  /** @param {"AUTH_FAILED"|"AUTH_UNAVAILABLE"} code */
  constructor(code, message) {
    super(message);
    this.code = code;
  }
}

/** True when a Plex `provides` list ("server,player") includes "server". */
function providesServer(provides) {
  return String(provides || "")
    .toLowerCase()
    .split(",")
    .map((s) => s.trim())
    .includes("server");
}

/**
 * A short display name for the account (Plex "title", else "username"), shown as a live channel's
 * creator. Kept in memory only; anything that looks like an email address is dropped.
 */
function displayName(user) {
  for (const v of [user?.title, user?.username]) {
    if (typeof v !== "string") continue;
    const s = v.replace(/[\u0000-\u001f\u007f]/g, "").trim().slice(0, 48);
    if (s && !s.includes("@")) return s;
  }
  return null;
}

/**
 * Servers from a /api/v2/resources reply.
 * `ownerId` is the account plex.tv names as the owner: this one for an owned server, `ownerId` of the
 * row for one shared with it (null when the row has none).
 * @returns {Map<string, {name: string, owned: boolean, ownerId: string|null}>}
 */
function parseServers(list, accountId = null) {
  const out = new Map();
  for (const d of Array.isArray(list) ? list : []) {
    if (!d || !providesServer(d.provides)) continue;
    const id = d.clientIdentifier || d.machineIdentifier;
    if (!id || typeof id !== "string") continue;
    const name = typeof d.name === "string" && d.name.trim() ? d.name.trim().slice(0, 80) : "Plex server";
    const owned = d.owned === true || d.owned === 1 || d.owned === "1";
    const prev = out.get(id);
    const isOwner = owned || !!prev?.owned;
    const ownerId = isOwner ? accountId : d.ownerId;
    out.set(id, { name, owned: isOwner, ownerId: ownerId == null || ownerId === "" ? null : String(ownerId) });
  }
  return out;
}

/**
 * @param {object} opts
 * @param {string} opts.baseUrl          plex.tv base (fixed in production)
 * @param {string} opts.clientId         this server's X-Plex-Client-Identifier
 * @param {number} opts.ttlMs
 * @param {number} opts.max              cache entries
 * @param {number} opts.timeoutMs
 * @param {typeof fetch} [opts.fetchImpl]
 * @param {() => number} [opts.now]
 */
function createVerifier({ baseUrl, clientId, ttlMs, max, timeoutMs, fetchImpl = fetch, now = Date.now }) {
  const salt = crypto.randomBytes(16);
  /** @type {Map<string, {at: number, value: object}>} insertion order = LRU order */
  const cache = new Map();
  /** @type {Map<string, Promise<object>>} */
  const inflight = new Map();

  const keyOf = (token) => crypto.createHash("sha256").update(salt).update(String(token)).digest("hex");

  function headers(token) {
    return {
      Accept: "application/json",
      "X-Plex-Token": token,
      "X-Plex-Client-Identifier": clientId,
      "X-Plex-Product": "Klex",
      "X-Plex-Version": "3.0.0",
      "X-Plex-Platform": "Node",
      "X-Plex-Device": "Server",
      "X-Plex-Device-Name": "Klex sync",
    };
  }

  async function getJson(path, token) {
    let lastErr = null;
    for (let attempt = 0; attempt < 2; attempt++) {
      const ctl = new AbortController();
      const timer = setTimeout(() => ctl.abort(), timeoutMs);
      try {
        // ✅ Never follow a redirect: the token would go along to wherever it points.
        const res = await fetchImpl(baseUrl + path, { headers: headers(token), signal: ctl.signal, redirect: "error" });
        if (res.status === 401 || res.status === 403 || res.status === 422) {
          throw new VerifyError("AUTH_FAILED", "Plex did not accept the token.");
        }
        if (res.status === 429 || res.status >= 500) {
          lastErr = new VerifyError("AUTH_UNAVAILABLE", `plex.tv answered HTTP ${res.status}`);
          continue;
        }
        if (!res.ok) throw new VerifyError("AUTH_FAILED", `plex.tv answered HTTP ${res.status}`);
        try {
          return await res.json();
        } catch {
          throw new VerifyError("AUTH_UNAVAILABLE", "plex.tv sent an unreadable reply");
        }
      } catch (e) {
        if (e instanceof VerifyError && e.code === "AUTH_FAILED") throw e;
        lastErr = e instanceof VerifyError ? e : new VerifyError("AUTH_UNAVAILABLE", "plex.tv could not be reached");
      } finally {
        clearTimeout(timer);
      }
    }
    throw lastErr;
  }

  async function lookup(token) {
    const user = await getJson("/api/v2/user", token);
    const accountId = user && (user.id ?? user.uuid);
    if (accountId == null) throw new VerifyError("AUTH_FAILED", "plex.tv did not return an account.");
    const resources = await getJson("/api/v2/resources?includeHttps=1", token);
    return { accountId: String(accountId), name: displayName(user), servers: parseServers(resources, String(accountId)), verifiedAt: now() };
  }

  /**
   * @returns {Promise<{accountId: string, name: string|null, servers: Map<string,{name,owned}>, verifiedAt: number}>}
   * @throws {VerifyError}
   */
  async function verify(token) {
    if (typeof token !== "string" || token.length < 8 || token.length > 512) {
      throw new VerifyError("AUTH_FAILED", "Missing or malformed token.");
    }
    const key = keyOf(token);
    const hit = cache.get(key);
    if (hit && now() - hit.at < ttlMs) {
      cache.delete(key);
      cache.set(key, hit);
      return hit.value;
    }
    if (inflight.has(key)) return inflight.get(key);
    // ✅ A wide attack must not turn into a wide one on plex.tv (which would block this server for everyone).
    if (inflight.size >= MAX_INFLIGHT) throw new VerifyError("AUTH_UNAVAILABLE", "Too many sign-in checks at once.");

    const p = lookup(token)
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

module.exports = { createVerifier, parseServers, providesServer, displayName, VerifyError };

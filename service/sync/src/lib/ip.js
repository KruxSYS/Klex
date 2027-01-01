"use strict";

/**
 * The key the per-address limits count by.
 *
 * ✅ An IPv6 customer gets at least a whole /64 (2^64 addresses), so a limit per IPv6 address is no
 * limit at all: one home connection opened 300 sockets past a limit of 20. IPv6 is counted per /64, and
 * an IPv4-mapped address as the IPv4 inside. IPv4 stays per address.
 */

const net = require("node:net");

/** The 8 groups of an IPv6 address as numbers (handles :: and an embedded dotted IPv4); [] if malformed. */
function ipv6Groups(ip) {
  let s = String(ip).toLowerCase().split("%")[0];
  const dotted = s.match(/(\d+)\.(\d+)\.(\d+)\.(\d+)$/);
  if (dotted) {
    const n = dotted[0].split(".").reduce((a, p) => (a << 8) + Number(p), 0) >>> 0;
    s = s.slice(0, -dotted[0].length) + (n >>> 16).toString(16) + ":" + (n & 0xffff).toString(16);
  }
  const parts = s.split("::");
  if (parts.length > 2) return [];
  const head = parts[0] ? parts[0].split(":") : [];
  const rest = parts.length === 2 && parts[1] ? parts[1].split(":") : [];
  const fill = parts.length === 2 ? 8 - head.length - rest.length : 0;
  if (fill < 0) return [];
  return [...head, ...Array(fill).fill("0"), ...rest].map((x) => parseInt(x, 16));
}

/** Groups of an IPv6 address, or null when `ip` isn't one; a mapped IPv4 comes back as a string. */
function parse(ip) {
  const raw = String(ip || "").trim().replace(/^\[|\]$/g, "");
  const bare = raw.split("%")[0];
  if (net.isIP(bare) === 4) return bare;
  if (net.isIP(bare) !== 6) return null;
  const g = ipv6Groups(bare);
  if (g.length !== 8) return null;
  if (g.slice(0, 5).every((x) => x === 0) && g[5] === 0xffff) {
    return `${g[6] >>> 8}.${g[6] & 0xff}.${g[7] >>> 8}.${g[7] & 0xff}`;
  }
  return g;
}

const prefix = (groups, n) => `${groups.slice(0, n).map((x) => x.toString(16)).join(":")}::/${n * 16}`;

/** "203.0.113.9" as it is; "2001:db8:1:2:3::4" as "2001:db8:1:2::/64"; anything else "?". */
function addressKey(ip) {
  const a = parse(ip);
  if (a == null) return "?";
  return typeof a === "string" ? a : prefix(a, 4);
}

/** The /48 an address key belongs to (a tunnel broker hands out 65536 /64s at once); null for IPv4. */
function siteKey(key) {
  if (!String(key).endsWith("::/64")) return null;
  return String(key).split(":").slice(0, 3).join(":") + "::/48";
}

module.exports = { addressKey, siteKey, ipv6Groups };

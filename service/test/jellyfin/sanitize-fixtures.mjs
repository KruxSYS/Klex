// TEST ONLY: turns a probe.mjs dump into the app's JSON fixtures (app/src/test/resources/jellyfin/).
// Every 32+ hex run (item/server/user ids, tokens, Quick Connect secrets; dashed GUIDs too, also with a
// season/episode suffix) becomes a stable zeroed id (the same input id always gets the same fake one, so
// links between replies hold),
// IP addresses become 192.0.2.x, user names become fake ones, long lists are trimmed.
//
//   node service/test/jellyfin/sanitize-fixtures.mjs <dump-dir> app/src/test/resources/jellyfin
import { readFileSync, writeFileSync, mkdirSync, existsSync } from "node:fs";

const [src, dst] = process.argv.slice(2);
if (!src || !dst) {
  console.error("usage: sanitize-fixtures.mjs <dump-dir> <fixtures-dir>");
  process.exit(2);
}
mkdirSync(dst, { recursive: true });

const ids = new Map();
function fakeId(hex) {
  const key = hex.toLowerCase();
  if (!ids.has(key)) ids.set(key, String(ids.size + 1).padStart(32, "0"));
  return ids.get(key);
}
const dashed = (h) => `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`;

function scrub(text) {
  return text
    // No \b at the end: Jellyfin appends season/episode numbers straight onto a series GUID in
    // UserData "Key" ("<guid>001001"), so the GUID part is replaced and the suffix kept.
    .replace(/\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}/g, (m) => dashed(fakeId(m.replace(/-/g, ""))))
    .replace(/\b[0-9a-fA-F]{32,}\b/g, (m) => fakeId(m.slice(0, 32)))
    .replace(/\b(?:\d{1,3}\.){3}\d{1,3}\b/g, (m) => (m.split(".").every((p) => Number(p) <= 255) ? "192.0.2.10" : m))
    .replace(/klexadmin/g, "example-admin");
}

const TRIM = { "items-movies-page": 4, "items-latest": 4, search: 6 };
const FILES = [
  "system-info-public", "authenticate-by-name", "authenticate-quickconnect", "quickconnect-initiate", "users-me",
  "user-views", "items-movies-page", "items-series", "show-seasons", "show-episodes", "item-movie", "item-movie-mkv",
  "item-series", "item-episode", "search", "items-latest", "user-items-resume", "shows-nextup",
  "playbackinfo-direct", "playbackinfo-transcode",
];

for (const name of FILES) {
  const path = `${src}/${name}.json`;
  if (!existsSync(path)) {
    console.warn(`missing ${name}`);
    continue;
  }
  let json = JSON.parse(readFileSync(path, "utf8"));
  const n = TRIM[name];
  if (n) {
    if (Array.isArray(json)) json = json.slice(0, n);
    else if (Array.isArray(json.Items)) json.Items = json.Items.slice(0, n);
  }
  // Session details (device lists, endpoints) are noise for the parser and identify the rig.
  if (json?.SessionInfo) json.SessionInfo = { Id: json.SessionInfo.Id, UserId: json.SessionInfo.UserId, DeviceId: "klex-test-device" };
  writeFileSync(`${dst}/${name}.json`, scrub(JSON.stringify(json, null, 2)) + "\n");
  console.log(`wrote ${name}.json`);
}

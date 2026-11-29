// DOCS ONLY: takes the web player / watch party / live channel screenshots in the README
// (docs/screenshots/web-*.png) against the mock stack (compose.mock.yaml).
//
// plex.tv and the Plex server are answered by Playwright route interception, as in player-flow.mjs,
// but with a small made-up library: the titles are invented and the artwork in readme-shots/art/
// was generated for them (prompts in readme-shots/README.md). Each title "plays" a still frame
// encoded as a long HLS stream, made once by `readme-shots/make-hls.sh`.
//
//   docker compose -f compose.yaml -f service/test/compose.mock.yaml up -d --build
//   service/test/readme-shots/make-hls.sh <hls dir>
//   NODE_PATH=$(npm root -g)/@playwright/mcp/node_modules \
//     node service/test/readme-shots.mjs http://dind:8899 <hls dir> <out dir>
//
// Accounts (service/sync/test/helpers/plexmock.js): alice owns "Alice's Plex" and hosts; carol has
// it shared and joins; a scripted WebSocket client stands in for a TV in the room ("Living room TV").

import { createRequire } from "node:module";
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const require = createRequire(import.meta.url);
const { chromium } = require("playwright");
const { ACCOUNTS } = require("../sync/test/helpers/plexmock.js");
const WebSocket = createRequire(new URL("../sync/package.json", import.meta.url))("ws");

const HERE = path.dirname(fileURLToPath(import.meta.url));
const BASE = (process.argv[2] || "http://dind:8899").replace(/\/$/, "");
const HLS = process.argv[3] || "/tmp/klex-readme-hls";
const OUT = process.argv[4] || path.join(HERE, "../../docs/screenshots");
const ART = path.join(HERE, "readme-shots/art");
const WS_URL = BASE.replace(/^http/, "ws") + "/";
fs.mkdirSync(OUT, { recursive: true });

const ALICE = "alice-token-0001";
const CAROL = "carol-token-0003";
const SERVER_X = "0000000000000000000000000000000000000a01";

// ---- the library ----------------------------------------------------------------------------------
const MIN = 60000;
const slug = (t) => t.toLowerCase().replace(/[^a-z0-9]+/g, "-").replace(/^-|-$/g, "");
const media = (ms, clip) => [{
  id: 1, duration: ms, container: "mpegts", videoCodec: "h264", audioCodec: "aac", width: 1920, height: 1080, videoResolution: "1080",
  Part: [{
    id: 1, key: `/library/parts/1/${clip}.ts`, duration: ms, container: "mpegts",
    Stream: [
      { id: 2, streamType: 1, codec: "h264", index: 0, width: 1920, height: 1080, displayTitle: "1080p (H.264)" },
      { id: 3, streamType: 2, codec: "aac", index: 1, channels: 2, selected: true, languageCode: "eng", language: "English", displayTitle: "English (AAC Stereo)" },
    ],
  }],
}];

const MOVIE_LIST = [
  ["Northern Lights", 2023, 98, "Drama", "PG-13", 7.4, "A radio host snowed in at a remote cabin starts taking calls from someone who shouldn't be able to reach her."],
  ["The Long Harbour", 2024, 104, "Mystery", "R", 6.9, "A harbour pilot returns to the town she left to find out why the lighthouse went dark."],
  ["Quiet Signal", 2022, 112, "Science Fiction", "PG-13", 8.1, "An observatory picks up a message that repeats every eleven minutes."],
  ["Copper Valley", 2021, 121, "Western", "R", 7.0, "A drifter rides into a mining town in the middle of a strike."],
  ["Glass Orchard", 2020, 109, "Drama", "PG", 7.6, "Three sisters inherit a greenhouse and a debt."],
  ["Midnight Ferry", 2019, 96, "Thriller", "R", 6.8, "The last crossing of the night carries one passenger too many."],
  ["Paper Kites", 2018, 88, "Family", "G", 7.2, "Two kids enter the county kite contest with a kite made from old maps."],
  ["Last Light at Vega", 2025, 131, "Science Fiction", "PG-13", 7.9, "The crew of a survey ship has one orbit to decide whether to come home."],
  ["The Salt Road", 2017, 117, "Adventure", "PG-13", 7.1, "A caravan guide takes a stranger across the salt flats."],
  ["Hollow Pines", 2022, 93, "Horror", "R", 6.4, "Nobody walks the old forest trail after dark. Someone left a lantern burning."],
  ["Summer of Tides", 2024, 101, "Comedy", "PG-13", 7.3, "One last summer at the beach before everyone leaves town."],
  ["Iron Sparrow", 2023, 115, "Action", "PG-13", 6.9, "A mail pilot flies the one route no one else will."],
];
const MOVIES = MOVIE_LIST.map(([title, year, mins, genre, rating, score, summary], i) => {
  const rk = String(201 + i);
  return {
    ratingKey: rk, key: `/library/metadata/${rk}`, guid: `plex://movie/${rk.padStart(24, "0")}`, type: "movie",
    librarySectionID: 1, librarySectionTitle: "Movies", title, year, duration: mins * MIN, summary, contentRating: rating, audienceRating: score, rating: score,
    thumb: `/library/metadata/${rk}/thumb/1`, art: `/library/metadata/${rk}/art/1`, addedAt: 1764000000 - i * 86400,
    Genre: [{ tag: genre }], Media: media(mins * MIN, "northern-lights"), _art: slug(title),
  };
});

const SHOW_LIST = [
  ["Starling Bay", 2022, 22, "Animation", "TV-Y", 2, 8, "starling-bay", "A fox and a seagull run the lost-and-found on the harbour."],
  ["The Cartographers", 2021, 52, "Drama", "TV-14", 2, 6, "northern-lights", "A mapmaker's guild in a city that keeps changing shape."],
  ["Small Hours", 2023, 24, "Comedy", "TV-14", 1, 10, "northern-lights", "The night shift at the last diner open in town."],
];
const EP_TITLES = {
  "Starling Bay": ["The Lost Kite", "Foggy Morning", "Gull Trouble", "The Big Regatta", "Lighthouse Sleepover", "A Hat for Fox", "Treasure at Low Tide", "The Starling Song", "Snow on the Harbour", "Market Day", "The Missing Bell", "Fox's Boat", "Rainy Day Races", "Lantern Night", "Seagull School", "The Long Swim"],
  "The Cartographers": ["Terra Incognita", "The Guild", "Contour Lines", "The Shifting Quarter", "North by Lamplight", "Scale", "Legend", "Compass Rose", "The Unmapped Room", "Meridian", "Edges", "The Last Survey"],
  "Small Hours": ["Pilot", "Open All Night", "The Regulars", "Pie Day", "The Health Inspector", "Neon", "Double Shift", "The Jukebox", "Closing Time", "Sunrise"],
};
const SHOWS = [];
const SEASONS = [];
const EPISODES = [];
SHOW_LIST.forEach(([title, year, mins, genre, rating, nSeasons, perSeason, clip, summary], si) => {
  const rk = String(301 + si);
  const show = {
    ratingKey: rk, key: `/library/metadata/${rk}/children`, guid: `plex://show/${rk.padStart(24, "0")}`, type: "show",
    librarySectionID: 2, librarySectionTitle: "TV Shows", title, year, summary, contentRating: rating, Genre: [{ tag: genre }],
    thumb: `/library/metadata/${rk}/thumb/1`, art: `/library/metadata/${rk}/art/1`, childCount: nSeasons, leafCount: nSeasons * perSeason,
    addedAt: 1764100000 - si * 86400, _art: slug(title),
  };
  SHOWS.push(show);
  let n = 0;
  for (let s = 1; s <= nSeasons; s++) {
    const srk = `${rk}${s}`;
    SEASONS.push({
      ratingKey: srk, key: `/library/metadata/${srk}/children`, type: "season", title: `Season ${s}`, index: s,
      parentRatingKey: rk, parentTitle: title, parentThumb: show.thumb, thumb: show.thumb, art: show.art, leafCount: perSeason, _art: show._art,
    });
    for (let e = 1; e <= perSeason; e++) {
      const erk = `${srk}${String(e).padStart(2, "0")}`;
      EPISODES.push({
        ratingKey: erk, key: `/library/metadata/${erk}`, guid: `plex://episode/${erk.padStart(24, "0")}`, type: "episode",
        librarySectionID: 2, title: EP_TITLES[title][n++ % EP_TITLES[title].length], index: e, parentIndex: s,
        parentRatingKey: srk, parentTitle: `Season ${s}`, grandparentRatingKey: rk, grandparentTitle: title, contentRating: rating,
        year: year + s - 1, originallyAvailableAt: `${year + s - 1}-0${(e % 9) + 1}-1${e % 9}`, duration: mins * MIN + e * 17000,
        thumb: `/library/metadata/${erk}/thumb/1`, art: show.art, grandparentThumb: show.thumb, grandparentArt: show.art,
        summary: `${title}, season ${s}, episode ${e}.`, Media: media(mins * MIN + e * 17000, clip), _art: show._art, _still: clip === "starling-bay",
      });
    }
  }
});
const ALL = [...MOVIES, ...SHOWS, ...SEASONS, ...EPISODES];
const BY_KEY = new Map(ALL.map((m) => [m.ratingKey, m]));
const clean = (m) => Object.fromEntries(Object.entries(m).filter(([k]) => !k.startsWith("_")));

// Continue watching: a movie and an episode part-way through.
const CONTINUE = [
  { ...BY_KEY.get("208"), viewOffset: 47 * MIN, lastViewedAt: 1764200000 },
  { ...BY_KEY.get("301103"), viewOffset: 9 * MIN, lastViewedAt: 1764190000 },
];
const COLLECTIONS = [{ ratingKey: "901", key: "/library/collections/901/children", type: "collection", subtype: "movie", title: "Family Night", childCount: 3, thumb: "/library/metadata/207/thumb/1", _items: ["207", "211", "205"] }];
const PLAYLISTS = [{ ratingKey: "951", key: "/playlists/951/items", type: "playlist", playlistType: "video", title: "Rainy Sunday", leafCount: 4, _items: ["205", "202", "209", "201"] }];

function imageFor(p) {
  const m = p.match(/\/library\/metadata\/(\d+)\/(thumb|art)/);
  const item = m && BY_KEY.get(m[1]);
  const coll = COLLECTIONS.find((c) => p.includes(`/collections/${c.ratingKey}`));
  if (!item) return path.join(ART, coll ? "paper-kites.jpg" : "northern-lights.jpg");
  // Wide art: an episode still, or a backdrop; the two titles with a 16:9 still use it.
  const wide = item.type === "episode" || m[2] === "art";
  if (wide && (item._art === "northern-lights" || item._still || item._art === "starling-bay")) {
    return path.join(ART, `still-${item._art === "starling-bay" ? "starling-bay" : "northern-lights"}.jpg`);
  }
  return path.join(ART, `${item._art}.jpg`);
}

function page(list, url) {
  const start = Number(url.searchParams.get("X-Plex-Container-Start") || 0);
  const size = Number(url.searchParams.get("X-Plex-Container-Size") || 50);
  return { size: Math.min(size, Math.max(0, list.length - start)), totalSize: list.length, offset: start, Metadata: list.slice(start, start + size).map(clean) };
}

function sortItems(list, sort) {
  const [field, dir] = String(sort || "titleSort:asc").split(":");
  const key = { titleSort: "title", addedAt: "addedAt", originallyAvailableAt: "year", year: "year", rating: "audienceRating", audienceRating: "audienceRating", lastViewedAt: "addedAt", duration: "duration" }[field] || "title";
  const out = [...list].sort((a, b) => (a[key] > b[key] ? 1 : a[key] < b[key] ? -1 : 0));
  return dir === "desc" ? out.reverse() : out;
}

function pmsReply(url) {
  const p = url.pathname;
  const q = url.searchParams;
  const mc = (o) => ({ MediaContainer: o });
  const hub = (title, id, type, items, key) => ({ title, hubIdentifier: id, type, size: items.length, more: false, key, Metadata: items.map(clean) });
  if (p === "/identity") return mc({ machineIdentifier: SERVER_X });
  if (p === "/library/sections") {
    return mc({ size: 2, Directory: [{ key: "1", title: "Movies", type: "movie", agent: "tv.plex.agents.movie" }, { key: "2", title: "TV Shows", type: "show", agent: "tv.plex.agents.series" }] });
  }
  if (p === "/hubs") {
    return mc({ size: 3, Hub: [
      hub("Continue Watching", "home.continue", "mixed", CONTINUE),
      hub("Recently Added Movies", "movie.recentlyadded.1", "movie", MOVIES.slice(0, 8)),
      hub("Recently Added TV", "tv.recentlyadded.2", "show", SHOWS),
    ] });
  }
  if (p.startsWith("/hubs/continueWatching") || p === "/hubs/home/continueWatching" || p === "/library/onDeck") return mc({ size: CONTINUE.length, Metadata: CONTINUE.map(clean) });
  if (p === "/hubs/sections/1") return mc({ size: 1, Hub: [hub("Recently Added", "movie.recentlyadded", "movie", MOVIES.slice(0, 10))] });
  if (p === "/hubs/sections/2") return mc({ size: 1, Hub: [hub("Recently Added", "tv.recentlyadded", "show", SHOWS)] });
  let m;
  if ((m = p.match(/^\/library\/sections\/(\d)\/all$/))) {
    const type = q.get("type");
    let list = m[1] === "1" ? MOVIES : type === "4" ? EPISODES : SHOWS;
    const title = (q.get("title") || "").toLowerCase();
    if (title) list = list.filter((x) => x.title.toLowerCase().includes(title));
    const genre = q.get("genre");
    if (genre) list = list.filter((x) => x.Genre?.some((g) => slug(g.tag) === genre));
    return mc(page(sortItems(list, q.get("sort")), url));
  }
  if ((m = p.match(/^\/library\/sections\/(\d)\/genre$/))) {
    const list = m[1] === "1" ? MOVIES : SHOWS;
    const tags = [...new Set(list.flatMap((x) => x.Genre.map((g) => g.tag)))].sort();
    return mc({ size: tags.length, Directory: tags.map((t) => ({ key: slug(t), title: t })) });
  }
  if ((m = p.match(/^\/library\/sections\/(\d)\/collections$/))) return mc(m[1] === "1" ? page(COLLECTIONS, url) : { size: 0, Metadata: [] });
  if ((m = p.match(/^\/library\/collections\/(\d+)\/children$/))) {
    const c = COLLECTIONS.find((x) => x.ratingKey === m[1]);
    return mc(page((c?._items || []).map((k) => BY_KEY.get(k)), url));
  }
  if (p === "/playlists") return mc(page(PLAYLISTS, url));
  if ((m = p.match(/^\/playlists\/(\d+)\/items$/))) {
    const pl = PLAYLISTS.find((x) => x.ratingKey === m[1]);
    return mc(page((pl?._items || []).map((k) => BY_KEY.get(k)), url));
  }
  if (p === "/library/search" || p === "/search") {
    const query = (q.get("query") || "").toLowerCase();
    const hits = [...MOVIES, ...SHOWS].filter((x) => x.title.toLowerCase().includes(query));
    return mc({ size: hits.length, SearchResult: hits.map((x) => ({ score: 1, Metadata: clean(x) })) });
  }
  if (p === "/library/all") {
    const guid = q.get("guid");
    const hits = ALL.filter((x) => x.guid && x.guid === guid);
    return mc({ size: hits.length, Metadata: hits.map(clean) });
  }
  if ((m = p.match(/^\/library\/metadata\/(\d+)\/children$/))) {
    const rk = m[1];
    const kids = SEASONS.filter((s) => s.parentRatingKey === rk).concat(EPISODES.filter((e) => e.parentRatingKey === rk));
    return mc(page(kids, url));
  }
  if ((m = p.match(/^\/library\/metadata\/(\d+)\/allLeaves$/))) return mc(page(EPISODES.filter((e) => e.grandparentRatingKey === m[1]), url));
  if ((m = p.match(/^\/library\/metadata\/(\d+)$/))) {
    const item = BY_KEY.get(m[1]);
    return mc({ size: item ? 1 : 0, Metadata: item ? [clean(item)] : [] });
  }
  if (p.startsWith("/library/metadata/")) return mc({ size: 0, Metadata: [], Hub: [] });
  if (p === "/video/:/transcode/universal/decision") {
    const rk = (q.get("path") || "").split("/").pop();
    const item = BY_KEY.get(rk) || MOVIES[0];
    const it = clean(item);
    return mc({ generalDecisionCode: 1000, generalDecisionText: "OK", transcodeDecisionCode: 1001, Metadata: [{ ...it, Media: [{ ...it.Media[0], Part: [{ ...it.Media[0].Part[0], decision: "transcode" }] }] }] });
  }
  return mc({});
}

const SEG_MS = 6000; // make-hls.sh: -hls_time 6

/** A VOD playlist of the item's clip, cut to the item's running time. */
function playlistFor(url) {
  const rk = (url.searchParams.get("path") || "").split("/").pop();
  const item = BY_KEY.get(rk) || MOVIES[0];
  const clip = item.Media[0].Part[0].key.split("/").pop().replace(/\.ts$/, "");
  const segs = Math.max(1, Math.ceil(item.duration / SEG_MS));
  const lines = ["#EXTM3U", "#EXT-X-VERSION:3", `#EXT-X-TARGETDURATION:${SEG_MS / 1000}`, "#EXT-X-MEDIA-SEQUENCE:0", "#EXT-X-PLAYLIST-TYPE:VOD"];
  for (let i = 0; i < segs; i++) {
    const last = i === segs - 1 ? (item.duration - i * SEG_MS) / 1000 : SEG_MS / 1000;
    lines.push(`#EXTINF:${last.toFixed(3)},`, `https://${url.host}/hls/${clip}/seg${String(i).padStart(4, "0")}.ts`);
  }
  lines.push("#EXT-X-ENDLIST", "");
  return lines.join("\n");
}

async function routePlex(context, token) {
  const acct = ACCOUNTS[token];
  await context.route("https://plex.tv/**", async (route) => {
    const url = new URL(route.request().url());
    const cors = { "access-control-allow-origin": "*", "access-control-allow-headers": "*", "content-type": "application/json" };
    if (route.request().method() === "OPTIONS") return route.fulfill({ status: 204, headers: cors });
    if (url.pathname === "/api/v2/user") return route.fulfill({ headers: cors, body: JSON.stringify({ id: acct.id, uuid: `uuid-${acct.id}`, username: `user${acct.id}`, title: `User ${acct.id}` }) });
    if (url.pathname === "/api/v2/resources") {
      const list = acct.servers.map((s) => ({
        name: s.name, product: "Plex Media Server", provides: "server", clientIdentifier: s.id, owned: s.owned,
        accessToken: token, connections: [{ uri: "https://pms-a01.example.test:32400", local: false, relay: false }],
      }));
      return route.fulfill({ headers: cors, body: JSON.stringify(list) });
    }
    return route.fulfill({ status: 404, headers: cors, body: "{}" });
  });
  await context.route(/https:\/\/pms-[0-9a-f]+\.example\.test(:\d+)?\//, async (route) => {
    const req = route.request();
    const url = new URL(req.url());
    const cors = { "access-control-allow-origin": "*", "access-control-allow-headers": "*", "access-control-allow-methods": "GET,PUT,POST,DELETE,OPTIONS" };
    if (req.method() === "OPTIONS") return route.fulfill({ status: 204, headers: cors });
    if (url.pathname.startsWith("/photo/")) {
      return route.fulfill({ headers: { ...cors, "content-type": "image/jpeg" }, body: fs.readFileSync(imageFor(url.searchParams.get("url") || "")) });
    }
    if (/\/(thumb|art)\//.test(url.pathname)) return route.fulfill({ headers: { ...cors, "content-type": "image/jpeg" }, body: fs.readFileSync(imageFor(url.pathname)) });
    if (url.pathname.endsWith("/start.mpd")) return route.fulfill({ status: 404, headers: cors, body: "" });
    if (url.pathname.endsWith("/start.m3u8")) return route.fulfill({ headers: { ...cors, "content-type": "application/vnd.apple.mpegurl" }, body: playlistFor(url) });
    if (url.pathname.startsWith("/hls/")) {
      const [, , clip, seg] = url.pathname.split("/");
      return route.fulfill({ headers: { ...cors, "content-type": "video/mp2t" }, body: fs.readFileSync(path.join(HLS, path.basename(clip), path.basename(seg))) });
    }
    if (url.pathname.includes("/subtitles")) return route.fulfill({ status: 404, headers: cors, body: "" });
    return route.fulfill({ headers: { ...cors, "content-type": "application/json" }, body: JSON.stringify(pmsReply(url)) });
  });
}

// ---- browser helpers --------------------------------------------------------------------------------
const DESKTOP = { width: 1440, height: 900 };
const PHONE = { width: 390, height: 844 };

async function newPage(browser, token, name, vp = DESKTOP) {
  const phone = vp === PHONE;
  const context = await browser.newContext({ viewport: vp, deviceScaleFactor: phone ? 2 : 1, isMobile: phone, hasTouch: phone });
  await routePlex(context, token);
  await context.addInitScript(([t, n]) => {
    if (!sessionStorage.getItem("klex-shots-init")) {
      sessionStorage.setItem("klex-shots-init", "1");
      localStorage.clear();
      localStorage.setItem("klex_plex_token", t);
      localStorage.setItem("klex_name", n);
    }
  }, [token, name]);
  const page = await context.newPage();
  page.on("pageerror", (e) => console.log(`  [${name}] page error: ${e.message}`));
  if (process.env.SHOTS_DEBUG) {
    page.on("request", (r) => { const u = r.url(); if (/m3u8|\.ts|decision|mpd/.test(u)) console.log(`  [${name}] ${r.method()} ${u.replace(/\?.*/, "").slice(-60)}`); });
    page.on("requestfailed", (r) => console.log(`  [${name}] FAILED ${r.url().slice(-60)} ${r.failure()?.errorText}`));
    page.on("console", (m) => { if (m.type() === "error" || m.type() === "warning") console.log(`  [${name}] console ${m.type()}: ${m.text().slice(0, 200)}`); });
  }
  return { context, page };
}

const shot = async (page, name, opts = {}) => {
  await page.waitForTimeout(opts.settle ?? 600);
  await page.screenshot({ path: path.join(OUT, `${name}.png`), fullPage: !!opts.fullPage });
  console.log(`  shot ${name}.png`);
};

async function toChoice(page) {
  await page.goto(`${BASE}/player/`);
  await page.waitForSelector("#scrChoice:not([hidden])", { timeout: 20000 });
  await page.waitForSelector("#btnChooseJoin:not([disabled])", { timeout: 15000 });
}

async function waitPlaying(page, minS = 0.5) {
  try {
    await page.waitForFunction((t) => { const v = document.querySelector("video"); return v && !v.paused && v.readyState >= 3 && v.currentTime > t; }, minS, { timeout: 30000 });
  } catch (e) {
    const v = await page.evaluate(() => { const v = document.querySelector("video"); return v && { t: v.currentTime, paused: v.paused, rs: v.readyState, d: v.duration, err: v.error?.message, buf: [...Array(v.buffered.length).keys()].map((i) => [v.buffered.start(i), v.buffered.end(i)]) }; });
    await page.screenshot({ path: path.join(OUT, "fail.png") });
    throw new Error(`not playing past ${minS}s: ${JSON.stringify(v)}`);
  }
}

/** Hide the transient corner toasts so they don't sit over the screenshots. */
const hideToasts = (page) => page.addStyleTag({ content: ".toast, .toasts, #toasts { display: none !important; }" });

// ---- channels -------------------------------------------------------------------------------------
const CHANNELS = [
  { name: "Saturday cartoons", group: "Kids", mode: "inOrder", search: "Starling", add: "Add show" },
  { name: "Movie night", group: "Movies", mode: "shuffle", collections: true, add: "Add collection", extra: [{ search: "Quiet", add: "Add movie" }, { search: "Vega", add: "Add movie" }] },
  { name: "Night shift", group: "Comedy", mode: "inOrder", search: "Small", add: "Add show" },
  { name: "Period pieces", group: "Drama", mode: "shuffle", search: "Cartographers", add: "Add show" },
];

async function addFrom(page, { search, add, collections }) {
  if (collections) await page.click("#btnChCollections");
  else {
    await page.fill("#chSearch", search);
    await page.click("#btnChSearch");
  }
  const btn = page.locator("#chResults button", { hasText: add }).first();
  await btn.waitFor({ timeout: 10000 });
  await btn.click();
}

async function makeChannels(page) {
  await page.click("#btnOpenChannels");
  await page.waitForSelector("#scrChannels:not([hidden])");
  await page.waitForTimeout(800);
  // Start clean (an earlier run's channels live in the sync-data volume).
  page.on("dialog", (d) => d.accept());
  for (;;) {
    const del = page.locator("#chList .chRow button", { hasText: "Delete" }).first();
    if (!(await del.count())) break;
    const n = await page.locator("#chList .chRow").count();
    await del.click();
    await page.waitForFunction((k) => document.querySelectorAll("#chList .chRow").length < k, n, { timeout: 10000 });
  }
  for (const [i, c] of CHANNELS.entries()) {
    const before = await page.locator("#chList .chRow").count();
    await page.click("#btnChNew");
    await page.fill("#chName", c.name);
    await page.fill("#chGroup", c.group);
    await page.selectOption("#chMode", c.mode);
    await addFrom(page, c);
    for (const x of c.extra || []) await addFrom(page, x);
    if (i === 1) {
      // The editor with its sources and the search results under them.
      await page.fill("#chSearch", "Glass");
      await page.click("#btnChSearch");
      await page.locator("#chResults button").first().waitFor();
      await page.locator("#chEditor").scrollIntoViewIfNeeded();
      await shot(page, "web-channel-editor");
    }
    await page.click("#btnChSave");
    await page.waitForFunction((n) => document.querySelectorAll("#chList .chRow").length > n, before, { timeout: 15000 });
  }
}

/**
 * A channel's schedule starts when it is saved. To show channels that have been on for a while,
 * move their start times back in the stored file (klex.json in the mock stack's sync-data volume),
 * with `sync` stopped so it can't write its own copy over the change.
 */
const ON_AIR_FOR = { "Saturday cartoons": 107, "Movie night": 151, "Night shift": 53, "Period pieces": 192 };
function backdateChannels() {
  const root = path.join(HERE, "../..");
  const dc = (...a) => execFileSync("docker", ["compose", "-f", "compose.yaml", "-f", "service/test/compose.mock.yaml", ...a], { cwd: root, stdio: ["ignore", "pipe", "inherit"] });
  dc("stop", "sync");
  const js = `const fs=require("fs");const f="/data/klex.json";const d=JSON.parse(fs.readFileSync(f));const back=${JSON.stringify(ON_AIR_FOR)};` +
    `for(const c of d.channels){if(back[c.name])c.epochMs=Date.now()-back[c.name]*60000;}fs.writeFileSync(f,JSON.stringify(d));`;
  dc("run", "--rm", "--no-deps", "-T", "--entrypoint", "node", "sync", "-e", js);
  dc("up", "-d", "--wait", "sync");
}

// ---- a scripted TV in the room ------------------------------------------------------------------------
function tvViewer(token, key, name) {
  const ws = new WebSocket(WS_URL);
  let last = null;
  let timer = null;
  ws.on("open", () => {
    ws.send(JSON.stringify({ t: "auth", token }));
    ws.send(JSON.stringify({ t: "hello", role: "client", key, name }));
    timer = setInterval(() => {
      if (!last?.state?.media) return;
      // A TV that keeps up: the host position projected to now.
      const pos = Math.max(0, last.state.posMs + (last.state.playing ? Date.now() - last.at : 0));
      ws.send(JSON.stringify({ t: "clientState", posMs: Math.round(pos), bufferedMs: 30000, playing: !!last.state.playing, playbackState: last.state.playing ? "playing" : "paused" }));
    }, 1000);
  });
  ws.on("message", (buf) => {
    let m;
    try { m = JSON.parse(String(buf)); } catch { return; }
    if (m.t === "sync" && m.state) last = { state: m.state, at: Date.now() - Math.max(0, (m.serverTime || 0) - (m.hostClock || m.serverTime || 0)) };
  });
  return { close: () => { clearInterval(timer); ws.close(); } };
}

// ---- the run ----------------------------------------------------------------------------------------
const browser = await chromium.launch({ args: ["--autoplay-policy=no-user-gesture-required"] });
let tv = null;
try {
  // Alice owns the server: make the channels, then host a room.
  let host = await newPage(browser, ALICE, "Alice");
  let hp = host.page;
  await toChoice(hp);
  await hideToasts(hp);
  await shot(hp, "web-choice");
  await makeChannels(hp);
  await host.context.close();
  backdateChannels();
  console.log("  channels backdated, sync restarted");

  host = await newPage(browser, ALICE, "Alice");
  hp = host.page;
  await toChoice(hp);
  await hideToasts(hp);
  await hp.click("#btnOpenChannels");
  await hp.waitForSelector("#chList .chRow");
  await shot(hp, "web-channels", { settle: 1500 });
  await hp.click("#scrChannels [data-back]");
  await hp.waitForSelector("#scrChoice:not([hidden])");

  await hp.click("#btnChooseHost");
  await hp.waitForSelector("#btnOpenMedia:not([disabled])", { timeout: 15000 });
  const roomText = await hp.textContent("#hostRoomState");
  const key = (roomText.match(/Room ([\w-]+)/) || [])[1];
  console.log(`  room ${key}`);
  await hp.click("#btnOpenMedia");
  await hp.waitForSelector("#mediaModal[open]");
  await hp.waitForSelector(".hub .card img", { timeout: 15000 });
  await hp.waitForTimeout(1500);
  await shot(hp, "web-library-home");
  await hp.locator(".mm__navItem", { hasText: "Movies" }).click();
  await hp.waitForSelector("#browserGrid .card img", { timeout: 15000 });
  await hp.waitForTimeout(1500);
  await hp.locator('#browserGrid .card[data-rating-key="201"] .card__title').click();
  await hp.waitForSelector('#mmDetail [data-act="start"]', { timeout: 10000 });
  await hp.mouse.move(1300, 700);
  await hp.waitForTimeout(1200);
  await shot(hp, "web-library-detail");
  await hp.click('#mmDetail [data-act="start"]');
  await hp.waitForSelector("#scrWatch:not([hidden]) video", { timeout: 15000 });
  await waitPlaying(hp);
  // Part-way into the film, so the time bar and the viewer list look like an evening in progress.
  await hp.evaluate(() => { document.querySelector("video").currentTime = 38 * 60 + 12; });
  await waitPlaying(hp, 38 * 60 + 13);

  tv = tvViewer(ALICE, key, "Living room TV");

  // Carol has the server shared with her: the room and the channels are on her Join list.
  const viewer = await newPage(browser, CAROL, "Carol");
  const vp = viewer.page;
  await toChoice(vp);
  await hideToasts(vp);
  await vp.click("#btnChooseJoin");
  await vp.waitForSelector(`#hosts .row:has-text("${key}")`, { timeout: 15000 });
  await vp.waitForSelector('#hosts .row:has-text("Saturday cartoons")', { timeout: 15000 });
  // The list scrolls inside its card; show all of it in the picture.
  const unclip = await vp.addStyleTag({ content: "#scrJoin .rows, #hosts { max-height: none !important; overflow: visible !important; }" });
  await shot(vp, "web-join", { settle: 1500, fullPage: true });
  await unclip.evaluate((n) => n.remove());
  await vp.locator(`#hosts .row:has-text("${key}") button`).click();
  await vp.waitForSelector("#scrWatch:not([hidden]) video", { timeout: 15000 });
  await waitPlaying(vp, 38 * 60);
  // Let the drift correction settle before the viewer list is captured.
  await vp.waitForTimeout(12000);

  // A little chat.
  await vp.click("#tabChat");
  await vp.fill("#chatText", "Made it! The aurora scenes look amazing 🌌");
  await vp.click("#btnChatSend");
  await hp.click("#tabChat");
  await hp.fill("#chatText", "Welcome! Popcorn's in the kitchen 🍿");
  await hp.click("#btnChatSend");
  await hp.click("#tabViewers");
  await hp.waitForTimeout(3000);
  await hp.mouse.move(700, 500);
  await shot(hp, "web-watch-host", { settle: 300 });
  await vp.mouse.move(700, 500);
  await shot(vp, "web-watch-chat", { settle: 300 });

  // Carol leaves and tunes into a channel instead.
  await vp.click("#btnLeave");
  await vp.waitForSelector("#scrChoice:not([hidden])");
  await vp.waitForSelector("#btnChooseJoin:not([disabled])", { timeout: 15000 });
  await vp.click("#btnChooseJoin");
  const chRow = vp.locator('#hosts .row:has-text("Saturday cartoons")');
  await chRow.waitFor({ timeout: 15000 });
  await chRow.locator("button").click();
  await vp.waitForSelector("#scrWatch:not([hidden]) video", { timeout: 15000 });
  await waitPlaying(vp, 1);
  await vp.waitForTimeout(4000);
  await vp.mouse.move(700, 500);
  await shot(vp, "web-watch-channel", { settle: 300 });
  await viewer.context.close();

  // The same channel on a phone.
  const phone = await newPage(browser, CAROL, "Carol's phone", PHONE);
  const pp = phone.page;
  await toChoice(pp);
  await hideToasts(pp);
  await pp.click("#btnChooseJoin");
  await pp.waitForSelector('#hosts .row:has-text("Saturday cartoons")', { timeout: 15000 });
  await shot(pp, "web-phone-join", { settle: 1200 });
  await phone.context.close();

  await host.context.close();
} finally {
  tv?.close();
  await browser.close();
}
console.log("done");

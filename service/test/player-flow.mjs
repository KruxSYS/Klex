// TEST ONLY: drives the web player in Chromium against the mock stack (compose.mock.yaml), with
// plex.tv and the Plex servers answered by Playwright route interception (fake accounts from
// service/sync/test/helpers/plexmock.js, a generated test-pattern HLS stream as the "movie").
//
//   docker compose -f compose.yaml -f service/test/compose.mock.yaml up -d --build
//   NODE_PATH=$(npm root -g)/@playwright/mcp/node_modules node service/test/player-flow.mjs http://dind:8899 <screenshot dir>
//
// Checks (exit code 1 on any failure):
//   - the player (<video>) is not in the page on sign in / server / choice / join / host, nor after Leave;
//   - sign in → choose server → host → play → watch; a second account joins the room → leave → choice;
//   - the join screen's empty state;
//   - live channels: created on both servers by an owner of one + shared user of another (dave),
//     and by an owner of two servers (erin); the form lists every server.
//   - live channels v2 (FLOW_ONLY=rights): carol (shared) creates a channel; frank (another shared
//     user) sees it read-only in the manager, joins it (Schedule tab by default, no Skip); alice (the
//     server owner) joins, pauses it (frank's player pauses) and skips it (both move to the next item).

import { createRequire } from "node:module";
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const require = createRequire(import.meta.url);
const { chromium } = require("playwright");
const { ACCOUNTS } = require("../sync/test/helpers/plexmock.js");

const BASE = (process.argv[2] || "http://dind:8899").replace(/\/$/, "");
const SHOTS = process.argv[3] || path.join(os.tmpdir(), "klex-flow-shots");
fs.mkdirSync(SHOTS, { recursive: true });

const DAVE = "dave-token-00004";
const ERIN = "erin-token-00005";
const ALICE = "alice-token-0001";
const CAROL = "carol-token-0003";
const FRANK = "frank-token-0006";

let failures = 0;
const ok = (cond, label, detail = "") => {
  console.log(`${cond ? "  ok  " : "  FAIL"} ${label}${!cond && detail ? ` :: ${detail}` : ""}`);
  if (!cond) failures++;
};

// --- a 20 s test pattern as HLS (the "movie") ------------------------------------------------------
const HLS_DIR = path.join(os.tmpdir(), "klex-flow-hls");
if (!fs.existsSync(path.join(HLS_DIR, "index.m3u8"))) {
  fs.mkdirSync(HLS_DIR, { recursive: true });
  execFileSync("ffmpeg", [
    "-loglevel", "error", "-y",
    "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=25:duration=20",
    "-f", "lavfi", "-i", "sine=frequency=440:duration=20",
    "-c:v", "libx264", "-profile:v", "main", "-pix_fmt", "yuv420p", "-g", "50",
    "-c:a", "aac", "-b:a", "96k",
    "-f", "hls", "-hls_time", "4", "-hls_playlist_type", "vod",
    "-hls_segment_filename", path.join(HLS_DIR, "seg%02d.ts"),
    path.join(HLS_DIR, "index.m3u8"),
  ]);
}

// A 5-minute stream for the channel features (a channel starts them part-way in).
const HLS_LONG = path.join(os.tmpdir(), "klex-flow-hls-long");
if (!fs.existsSync(path.join(HLS_LONG, "index.m3u8"))) {
  fs.mkdirSync(HLS_LONG, { recursive: true });
  execFileSync("ffmpeg", [
    "-loglevel", "error", "-y",
    "-f", "lavfi", "-i", "testsrc2=size=960x540:rate=25:duration=300",
    "-f", "lavfi", "-i", "sine=frequency=330:duration=300",
    "-c:v", "libx264", "-preset", "veryfast", "-profile:v", "main", "-pix_fmt", "yuv420p", "-g", "50",
    "-c:a", "aac", "-b:a", "64k",
    "-f", "hls", "-hls_time", "4", "-hls_playlist_type", "vod",
    "-hls_segment_filename", path.join(HLS_LONG, "seg%03d.ts"),
    path.join(HLS_LONG, "index.m3u8"),
  ]);
}

// --- fake Plex servers ----------------------------------------------------------------------------
const hostFor = (id) => `pms-${id.slice(-3)}.example.test`;
const MOVIE = {
  ratingKey: "101",
  key: "/library/metadata/101",
  guid: "plex://movie/000000000000000000000101",
  type: "movie",
  title: "Test Pattern",
  year: 2026,
  duration: 20000,
  summary: "Twenty seconds of colour bars.",
  thumb: "/library/metadata/101/thumb/1",
  art: "/library/metadata/101/art/1",
  Media: [{
    id: 1, duration: 20000, container: "mpegts", videoCodec: "h264", audioCodec: "aac", width: 1280, height: 720,
    Part: [{
      id: 11, key: "/library/parts/11/file.ts", duration: 20000, container: "mpegts",
      Stream: [
        { id: 111, streamType: 1, codec: "h264", index: 0, width: 1280, height: 720, displayTitle: "720p (H.264)" },
        { id: 112, streamType: 2, codec: "aac", index: 1, channels: 2, selected: true, languageCode: "eng", language: "English", displayTitle: "English (AAC Stereo)" },
      ],
    }],
  }],
};
// A feature-length title for the channel tests (channels skip anything under a minute).
const feature = (rk, title, min) => ({
  ...MOVIE, ratingKey: rk, key: `/library/metadata/${rk}`, guid: `plex://movie/000000000000000000000${rk}`, title,
  duration: min * 60000, Media: [{ ...MOVIE.Media[0], duration: min * 60000, Part: [{ ...MOVIE.Media[0].Part[0], duration: min * 60000 }] }],
});
const FEATURE = feature("102", "Feature Presentation", 90);
const FEATURES = [FEATURE, feature("103", "Second Feature", 45), feature("104", "Late Show", 60)];
const BY_KEY = new Map([MOVIE, ...FEATURES].map((m) => [m.ratingKey, m]));
const PNG = Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=", "base64");

function pmsReply(url) {
  const p = url.pathname;
  const mc = (o) => ({ MediaContainer: o });
  if (p === "/identity") return mc({ machineIdentifier: url.hostname });
  if (p === "/library/sections") return mc({ size: 1, Directory: [{ key: "1", title: "Movies", type: "movie" }] });
  if (p === "/hubs") return mc({ size: 1, Hub: [{ title: "Recently Added Movies", hubIdentifier: "movie.recentlyadded.1", type: "movie", size: 1, Metadata: [MOVIE] }] });
  if (p.startsWith("/hubs/continueWatching") || p === "/library/onDeck" || p.startsWith("/hubs/home")) return mc({ size: 0, Metadata: [] });
  if (p.startsWith("/hubs/sections/")) return mc({ size: 0, Hub: [] });
  if (/^\/library\/sections\/1\/all$/.test(p)) return mc({ size: 1, totalSize: 1, offset: 0, Metadata: [MOVIE] });
  if (/^\/library\/sections\/1\/(genre|collections)$/.test(p) || p === "/playlists") return mc({ size: 0, Directory: [], Metadata: [] });
  if (p === "/library/search") {
    const q = (url.searchParams.get("query") || "").toLowerCase();
    const hits = q.includes("feature") || q.includes("show") ? FEATURES : [FEATURE];
    return mc({ size: hits.length, SearchResult: hits.map((m) => ({ score: 1, Metadata: m })) });
  }
  const meta = p.match(/^\/library\/metadata\/(\d+)$/);
  if (meta && BY_KEY.has(meta[1])) return mc({ size: 1, Metadata: [BY_KEY.get(meta[1])] });
  if (/^\/library\/metadata\/\d+\//.test(p)) return mc({ size: 0, Metadata: [] });
  if (p === "/video/:/transcode/universal/decision") {
    return mc({ generalDecisionCode: 1000, generalDecisionText: "OK", transcodeDecisionCode: 1001, Metadata: [{ ...MOVIE, Media: [{ ...MOVIE.Media[0], Part: [{ ...MOVIE.Media[0].Part[0], decision: "transcode" }] }] }] });
  }
  return mc({});
}

async function routePlex(context, token) {
  const acct = ACCOUNTS[token];
  await context.route("https://plex.tv/**", async (route) => {
    const url = new URL(route.request().url());
    const cors = { "access-control-allow-origin": "*", "access-control-allow-headers": "*", "content-type": "application/json" };
    if (route.request().method() === "OPTIONS") return route.fulfill({ status: 204, headers: cors });
    if (url.pathname === "/api/v2/user") return route.fulfill({ headers: cors, body: JSON.stringify({ id: acct.id, uuid: `uuid-${acct.id}`, username: `user${acct.id}`, title: acct.title || `User ${acct.id}` }) });
    if (url.pathname === "/api/v2/resources") {
      const seen = new Set();
      const list = acct.servers.filter((s) => !seen.has(s.id) && seen.add(s.id)).map((s) => ({
        name: s.name, product: "Plex Media Server", provides: "server", clientIdentifier: s.id, owned: s.owned,
        accessToken: token, connections: [{ uri: `https://${hostFor(s.id)}:32400`, local: false, relay: false }],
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
    if (url.pathname.startsWith("/photo/") || /\/(thumb|art)\//.test(url.pathname)) return route.fulfill({ headers: { ...cors, "content-type": "image/png" }, body: PNG });
    if (url.pathname.endsWith("/start.mpd")) return route.fulfill({ status: 404, headers: cors, body: "" });
    if (url.pathname.endsWith("/start.m3u8")) {
      // The channel features (102-104) get the 5-minute stream.
      const long = /metadata%2F10[2-4]|metadata\/10[2-4]/.test(url.search);
      const dir = long ? HLS_LONG : HLS_DIR;
      const body = fs.readFileSync(path.join(dir, "index.m3u8"), "utf8").replace(/^(seg\d+\.ts)$/gm, `https://${url.host}/${long ? "hlslong" : "hls"}/$1`);
      return route.fulfill({ headers: { ...cors, "content-type": "application/vnd.apple.mpegurl" }, body });
    }
    if (url.pathname.startsWith("/hls/")) return route.fulfill({ headers: { ...cors, "content-type": "video/mp2t" }, body: fs.readFileSync(path.join(HLS_DIR, path.basename(url.pathname))) });
    if (url.pathname.startsWith("/hlslong/")) return route.fulfill({ headers: { ...cors, "content-type": "video/mp2t" }, body: fs.readFileSync(path.join(HLS_LONG, path.basename(url.pathname))) });
    if (url.pathname.includes("/subtitles")) return route.fulfill({ status: 404, headers: cors, body: "" });
    return route.fulfill({ headers: { ...cors, "content-type": "application/json" }, body: JSON.stringify(pmsReply(url)) });
  });
}

const VIEWPORTS = { desktop: { width: 1920, height: 1080 }, phone: { width: 390, height: 844 } };

async function newPage(browser, token, vp, name) {
  const context = await browser.newContext({ viewport: VIEWPORTS[vp], deviceScaleFactor: 1, isMobile: vp === "phone", hasTouch: vp === "phone" });
  await routePlex(context, token || DAVE);
  await context.addInitScript(([t, n]) => {
    if (!sessionStorage.getItem("klex-test-init")) {
      sessionStorage.setItem("klex-test-init", "1");
      localStorage.clear();
      if (t) localStorage.setItem("klex_plex_token", t);
      localStorage.setItem("klex_name", n);
    }
  }, [token, name]);
  const page = await context.newPage();
  page.errors = [];
  page.on("pageerror", (e) => page.errors.push(e.message));
  // Ignored: COOP on a plain-http test origin, and dash.js's notes about its own settings (pre-existing).
  page.on("console", (m) => { if (m.type() === "error" && !/Failed to load resource|net::ERR|example\.test|Cross-Origin-Opener-Policy header has been ignored|Settings parameter streaming\./.test(m.text())) page.errors.push(m.text()); });
  return { context, page };
}

const noVideo = async (page, where) => ok((await page.locator("video").count()) === 0, `${where}: no <video> in the page`);
const shot = (page, name) => page.screenshot({ path: path.join(SHOTS, `${name}.png`), fullPage: false });
const visible = (page, sel) => page.locator(sel).first().isVisible();

async function flow(browser, vp) {
  console.log(`\n== flow (${vp})`);
  // Signed out.
  {
    const { context, page } = await newPage(browser, null, vp, "Viewer");
    await page.goto(`${BASE}/player/`);
    await page.waitForSelector("#scrSignin:not([hidden])");
    await noVideo(page, "sign in");
    ok(await visible(page, "#btnPlexLogin"), "sign in: 'Sign in with Plex' shown");
    await shot(page, `flow-1-signin-${vp}`);
    await context.close();
  }

  // Dave (two servers): server → choice → join (empty) → host → watch.
  const { context, page } = await newPage(browser, DAVE, vp, `Dave ${vp}`);
  await page.goto(`${BASE}/player/`);
  await page.waitForSelector("#scrServer:not([hidden])", { timeout: 15000 });
  await noVideo(page, "server");
  ok((await page.locator("#serverList input[type=radio]").count()) === 2, "server: both servers listed");
  await shot(page, `flow-2-server-${vp}`);
  await page.click("#btnServerContinue");
  await page.waitForSelector("#scrChoice:not([hidden])");
  await page.waitForSelector("#btnChooseJoin:not([disabled])", { timeout: 15000 });
  await noVideo(page, "choice");
  await shot(page, `flow-3-choice-${vp}`);

  await page.click("#btnChooseJoin");
  await page.waitForSelector("#joinEmpty:not([hidden])", { timeout: 10000 });
  await noVideo(page, "join (empty)");
  await shot(page, `flow-4-join-empty-${vp}`);
  await page.click("#scrJoin [data-back]");
  await page.waitForSelector("#scrChoice:not([hidden])");

  await page.click("#btnChooseHost");
  await page.waitForSelector("#scrHost:not([hidden])");
  await page.waitForSelector("#btnOpenMedia:not([disabled])", { timeout: 10000 });
  await noVideo(page, "host (room open)");
  const roomText = await page.textContent("#hostRoomState");
  const key = (roomText.match(/Room (\w+)/) || [])[1];
  ok(!!key, "host: room key shown", roomText);
  await shot(page, `flow-5-host-${vp}`);
  await page.click("#btnOpenMedia");
  await page.waitForSelector("#mediaModal[open]");
  await page.waitForTimeout(800);
  await shot(page, `flow-5b-host-picker-${vp}`);
  await page.click("#btnMediaClose");
  // Surprise me asks which library first, then plays something random from it.
  await page.click("#btnHostRandomMovie");
  await page.waitForSelector("#randomModal[open] #randomLibs .pickModal__opt", { timeout: 10000 });
  ok((await page.locator("#randomLibs .pickModal__opt").count()) === 1, "surprise me: lists the server's movie/TV libraries");
  await shot(page, `flow-5c-surprise-libraries-${vp}`);
  await page.locator("#randomLibs .pickModal__opt", { hasText: "Movies" }).click();
  await page.waitForSelector("#scrWatch:not([hidden]) video", { timeout: 10000 });
  ok((await page.locator("video").count()) === 1, "watch (host): the player is mounted");
  await page.waitForFunction(() => { const v = document.querySelector("video"); return v && v.currentTime > 0.5; }, null, { timeout: 20000 }).then(
    () => ok(true, "watch (host): the test stream plays"),
    () => ok(false, "watch (host): the test stream plays")
  );
  await shot(page, `flow-6-watch-host-${vp}`);
  // The Library tab offers Surprise me under "Play something else", with the same library picker.
  await page.click("#tabLibrary").catch(() => {});
  ok(await page.locator("#btnHostRandomWatch").isVisible(), "watch (host): Surprise me under Play something else");
  await page.click("#btnHostRandomWatch");
  await page.waitForSelector("#randomModal[open] #randomLibs .pickModal__opt", { timeout: 10000 }).then(
    () => ok(true, "watch (host): Surprise me opens the library picker"),
    () => ok(false, "watch (host): Surprise me opens the library picker")
  );
  await shot(page, `flow-6b-surprise-watch-${vp}`);
  await page.click("#btnRandomCancel");
  ok(!(await page.locator("#randomModal[open]").count()), "watch (host): Cancel closes the picker");

  // Erin joins Dave's room from server X.
  const viewer = await newPage(browser, ERIN, vp, `Erin ${vp}`);
  const vpage = viewer.page;
  await vpage.goto(`${BASE}/player/`);
  await vpage.waitForSelector("#scrServer:not([hidden])", { timeout: 15000 });
  // Erin's server list: Z ("Erin 4K") and X ("Erin Main"); Dave's room is on X.
  await vpage.locator("#serverList label", { hasText: "Erin Main" }).click();
  await vpage.click("#btnServerContinue");
  await vpage.waitForSelector("#btnChooseJoin:not([disabled])", { timeout: 15000 });
  await vpage.click("#btnChooseJoin");
  await vpage.waitForSelector(`#hosts .row:has-text("${key}")`, { timeout: 10000 });
  await noVideo(vpage, "join (list)");
  await shot(vpage, `flow-7-join-list-${vp}`);
  await vpage.locator(`#hosts .row:has-text("${key}") button`).click();
  await vpage.waitForSelector("#scrWatch:not([hidden]) video", { timeout: 10000 });
  await vpage.waitForFunction(() => { const v = document.querySelector("video"); return v && v.currentTime > 0.5; }, null, { timeout: 20000 }).then(
    () => ok(true, "watch (viewer): following the host"),
    () => ok(false, "watch (viewer): following the host")
  );
  await shot(vpage, `flow-8-watch-viewer-${vp}`);
  await vpage.click("#btnLeave");
  await vpage.waitForSelector("#scrChoice:not([hidden])");
  await noVideo(vpage, "after Leave (viewer)");
  await shot(vpage, `flow-9-left-viewer-${vp}`);
  ok(vpage.errors.length === 0, "viewer: no page errors", vpage.errors.join(" | "));
  await viewer.context.close();

  await page.click("#btnLeave");
  await page.waitForSelector("#scrChoice:not([hidden])");
  await noVideo(page, "after Leave (host)");
  await page.waitForSelector("#btnChooseHost:not([disabled])", { timeout: 15000 });
  ok(true, "host: reconnected after leaving");
  ok(page.errors.length === 0, "host: no page errors", page.errors.join(" | "));
  await context.close();
}

async function channels(browser, token, label, expectServers, vp = "desktop") {
  console.log(`\n== channels (${label})`);
  const { context, page } = await newPage(browser, token, vp, label);
  await page.goto(`${BASE}/player/`);
  await page.waitForSelector("#scrServer:not([hidden])", { timeout: 15000 });
  await page.click("#btnServerContinue");
  await page.waitForSelector("#btnOpenChannels:not([hidden])", { timeout: 15000 });
  await page.click("#btnOpenChannels");
  await page.waitForSelector("#scrChannels:not([hidden])");
  await noVideo(page, "channels");
  const options = await page.$$eval("#chServer option", (os) => os.map((o) => ({ id: o.value, text: o.textContent, disabled: o.disabled })));
  ok(options.length === expectServers.length, `${label}: the form lists ${expectServers.length} servers`, JSON.stringify(options));
  for (const want of expectServers) {
    const o = options.find((x) => x.text.startsWith(want.name));
    ok(!!o && o.disabled === !want.manage, `${label}: ${want.name} ${want.manage ? "manageable" : "greyed out"}`, JSON.stringify(o));
  }
  await shot(page, `channels-form-${label}`);
  for (const o of options.filter((x) => !x.disabled)) {
    await page.selectOption("#chServer", o.id);
    await page.waitForTimeout(400);
    const before = await page.locator("#chList .chRow").count();
    await page.click("#btnChNew");
    await page.fill("#chName", `${label} on ${o.text}`.slice(0, 60));
    await page.fill("#chSearch", "Test");
    await page.click("#btnChSearch");
    await page.locator("#chResults button", { hasText: "Add movie" }).first().click();
    await page.click("#btnChSave");
    await page.waitForFunction((n) => document.querySelectorAll("#chList .chRow").length > n, before, { timeout: 10000 }).then(
      () => ok(true, `${label}: channel created on ${o.text}`),
      async () => ok(false, `${label}: channel created on ${o.text}`, await page.textContent("#chStatus"))
    );
    await shot(page, `channels-created-${label}-${o.id.slice(-3)}`);
  }
  // Clean up: delete every channel this run made, so the next run's join screen starts empty.
  page.on("dialog", (d) => d.accept());
  for (const o of options.filter((x) => !x.disabled)) {
    await page.selectOption("#chServer", o.id);
    await page.waitForTimeout(400);
    for (;;) {
      const row = page.locator("#chList .chRow", { hasText: label }).first();
      if (!(await row.count())) break;
      const n = await page.locator("#chList .chRow").count();
      await row.locator("button", { hasText: "Delete" }).click();
      await page.waitForFunction((k) => document.querySelectorAll("#chList .chRow").length < k, n, { timeout: 10000 });
    }
  }
  ok(true, `${label}: test channels deleted`);
  const blocked = options.find((x) => x.disabled);
  if (blocked) {
    // Pick it the only way a user can't: the reason line must say why.
    await page.evaluate((id) => { const s = document.querySelector("#chServer"); s.value = id; s.dispatchEvent(new Event("change")); }, blocked.id);
    ok(/Only the server owner can add channels/.test(await page.textContent("#chReason")), `${label}: reason shown for ${blocked.text}`);
    await shot(page, `channels-greyed-${label}`);
  }
  ok(page.errors.length === 0, `${label}: no page errors`, page.errors.join(" | "));
  await context.close();
}

/** Signed in with one Plex server (the server screen is skipped): the choice screen. */
async function signedIn(browser, token, name) {
  const { context, page } = await newPage(browser, token, "desktop", name);
  await page.goto(`${BASE}/player/`);
  await page.waitForSelector("#scrChoice:not([hidden])", { timeout: 15000 });
  await page.waitForSelector("#btnChooseJoin:not([disabled])", { timeout: 15000 });
  return { context, page };
}

async function openManager(page) {
  await page.waitForSelector("#btnOpenChannels:not([hidden])", { timeout: 15000 });
  await page.click("#btnOpenChannels");
  await page.waitForSelector("#scrChannels:not([hidden])");
  await page.waitForTimeout(600);
}

/** From the choice screen: join the channel named `name` from the Join list; resolves when it plays. */
async function joinChannel(page, name) {
  await page.click("#btnChooseJoin");
  const row = page.locator("#hosts .row", { hasText: name }).first();
  await row.waitFor({ timeout: 10000 });
  await row.locator("button").first().click();
  await page.waitForSelector("#scrWatch:not([hidden]) video", { timeout: 10000 });
  return page
    .waitForFunction(() => { const v = document.querySelector("video"); return v && v.currentTime > 0.5 && !v.paused; }, null, { timeout: 30000 })
    .then(() => true, () => false);
}

const nowTitle = (page) => page.locator("#schedList .is-now .sched__name").textContent().catch(() => "");
const videoPaused = (page) => page.evaluate(() => document.querySelector("video")?.paused ?? null);

/** Click a player control, waking the (auto-hiding) controls first. */
async function playerClick(page, sel) {
  await page.hover("#playerShell");
  await page.waitForTimeout(200);
  await page.locator(sel).click({ timeout: 5000 });
}

async function channelRights(browser) {
  console.log("\n== live channels v2: creator, owner, another shared user");
  const NAME = "Carol TV";
  const dir = path.join(SHOTS, "channels-v2");
  fs.mkdirSync(dir, { recursive: true });
  const snap = (page, name) => page.screenshot({ path: path.join(dir, `${name}.png`) });

  // Carol (X shared with her) makes a channel of three features.
  const carol = await signedIn(browser, CAROL, "Carol");
  await openManager(carol.page);
  ok(/Alice's Plex/.test(await carol.page.textContent("#chServer")), "carol: the shared server is in the form");
  await carol.page.click("#btnChNew");
  await carol.page.fill("#chName", NAME);
  await carol.page.fill("#chSearch", "Feature");
  await carol.page.click("#btnChSearch");
  await carol.page.locator("#chResults button", { hasText: "Add movie" }).first().waitFor({ timeout: 10000 });
  for (let i = 0; i < 3; i++) await carol.page.locator("#chResults button", { hasText: "Add movie" }).nth(i).click();
  await carol.page.click("#btnChSave");
  const carolRow = carol.page.locator("#chList .chRow", { hasText: NAME });
  await carolRow.waitFor({ timeout: 15000 }).then(() => ok(true, "carol (shared user) creates a channel"), () => ok(false, "carol (shared user) creates a channel"));
  ok(/Created by you/.test(await carolRow.textContent()), "carol: 'Created by you'");
  for (const b of ["Pause", "Skip", "Edit", "Delete"]) ok((await carolRow.locator("button", { hasText: b }).count()) === 1, `carol: ${b} on her own channel`);
  await snap(carol.page, "manager-creator-carol");

  // Frank (also shared on X): read-only in the manager.
  const frank = await signedIn(browser, FRANK, "Frank");
  await openManager(frank.page);
  const frankRow = frank.page.locator("#chList .chRow", { hasText: NAME });
  await frankRow.waitFor({ timeout: 10000 });
  ok(/Created by Carol/.test(await frankRow.textContent()), "frank: 'Created by Carol'", await frankRow.textContent());
  for (const b of ["Pause", "Skip", "Edit", "Delete"]) ok((await frankRow.locator("button", { hasText: b }).count()) === 0, `frank: no ${b} on carol's channel`);
  ok((await frankRow.locator("button", { hasText: "↑" }).count()) === 1, "frank: may still reorder");
  await snap(frank.page, "d-manager-noncreator-frank");
  await frank.page.click("#scrChannels [data-back]");
  await frank.page.waitForSelector("#scrChoice:not([hidden])");

  // Frank joins: the Schedule tab is open, with the feature on now and start times; no Skip.
  ok(await joinChannel(frank.page, NAME), "frank: the channel plays");
  ok((await frank.page.getAttribute("#tabSchedule", "aria-selected")) === "true", "frank: Schedule is the default tab");
  const rows = await frank.page.locator("#schedList .sched__row").count();
  ok(rows >= 6, `frank: schedule lists now + next (${rows} rows, across loops)`);
  const times = await frank.page.$$eval("#schedList .sched__row .sched__time", (els) => els.slice(1, 4).map((e) => e.textContent));
  ok(times.every((t) => /^\d{2}:\d{2}$/.test(t)), "frank: upcoming rows show HH:MM", JSON.stringify(times));
  ok((await nowTitle(frank.page)) === "Feature Presentation", "frank: the first feature is on now");
  ok(!(await frank.page.locator("#btnChannelSkip").isVisible()), "frank: no Skip button");
  await snap(frank.page, "a-schedule-tab-frank");

  // Alice (owns X) joins: she gets Skip; Pause pauses Frank.
  const alice = await signedIn(browser, ALICE, "Alice");
  ok(await joinChannel(alice.page, NAME), "alice: the channel plays");
  await alice.page.hover("#playerShell");
  ok(await alice.page.locator("#btnChannelSkip").isVisible(), "alice (server owner): Skip shown");
  await snap(alice.page, "b-owner-controls-alice");
  await playerClick(alice.page, "#btnPlayPause");
  await frank.page
    .waitForFunction(() => document.querySelector("video")?.paused === true, null, { timeout: 6000 })
    .then(() => ok(true, "frank: the player pauses when the owner pauses"), () => ok(false, "frank: the player pauses when the owner pauses"));
  await frank.page.waitForSelector("#schedPaused:not([hidden])", { timeout: 5000 }).then(
    () => ok(true, "frank: Schedule shows Paused"),
    () => ok(false, "frank: Schedule shows Paused")
  );
  await frank.page.waitForTimeout(1500);
  ok((await videoPaused(frank.page)) === true, "frank: stays paused (the sync keeps it paused)");
  await snap(frank.page, "b-viewer-paused-frank");
  await snap(alice.page, "b-owner-paused-alice");

  // Skip: both move to the second feature (still paused), then Play resumes it.
  await playerClick(alice.page, "#btnChannelSkip");
  for (const [who, p] of [["alice", alice.page], ["frank", frank.page]]) {
    await p
      .waitForFunction(() => document.querySelector("#schedList .is-now .sched__name")?.textContent === "Second Feature", null, { timeout: 8000 })
      .then(() => ok(true, `${who}: on the next item after Skip`), async () => ok(false, `${who}: on the next item after Skip`, await nowTitle(p)));
  }
  await alice.page.waitForTimeout(700);
  await playerClick(alice.page, "#btnPlayPause");
  await frank.page
    .waitForFunction(() => { const v = document.querySelector("video"); return v && !v.paused && v.currentTime > 0.3; }, null, { timeout: 20000 })
    .then(() => ok(true, "frank: plays the next item after the owner resumes"), () => ok(false, "frank: plays the next item after the owner resumes"));
  await frank.page.waitForTimeout(1500);
  await snap(frank.page, "c-after-skip-frank");
  await snap(alice.page, "c-after-skip-alice");

  // Clean up: Carol (the creator) deletes it; frank and alice are dropped from the room.
  carol.page.on("dialog", (d) => d.accept());
  await carolRow.locator("button", { hasText: "Delete" }).click();
  await carol.page.waitForFunction((n) => ![...document.querySelectorAll("#chList .chRow")].some((r) => r.textContent.includes(n)), NAME, { timeout: 10000 }).then(
    () => ok(true, "carol: deletes her channel"),
    () => ok(false, "carol: deletes her channel")
  );
  for (const [who, x] of [["carol", carol], ["frank", frank], ["alice", alice]]) {
    ok(x.page.errors.length === 0, `${who}: no page errors`, x.page.errors.join(" | "));
    await x.context.close();
  }
}

/**
 * After an upgrade from a v1 klex.json (seeded into the volume by hand; see service/README.md):
 * the owner's manager is empty. FLOW_ONLY=upgrade.
 */
async function afterUpgrade(browser) {
  console.log("\n== after the v1 -> v2 upgrade");
  const alice = await signedIn(browser, ALICE, "Alice");
  await openManager(alice.page);
  ok((await alice.page.locator("#chList .chRow").count()) === 0, "alice: no channels left after the upgrade");
  ok(/No channels on this server yet/.test(await alice.page.textContent("#chList")), "alice: the empty state is shown");
  fs.mkdirSync(path.join(SHOTS, "channels-v2"), { recursive: true });
  await alice.page.screenshot({ path: path.join(SHOTS, "channels-v2", "e-manager-after-upgrade.png") });
  await alice.context.close();
}

const browser = await chromium.launch({ args: ["--autoplay-policy=no-user-gesture-required"] });
try {
  const mode = process.env.FLOW_ONLY || "all";
  if (mode === "all" || mode === "flow") {
    await flow(browser, "desktop");
    await flow(browser, "phone");
  }
  if (mode === "upgrade") await afterUpgrade(browser);
  if (mode === "all" || mode === "rights") await channelRights(browser);
  if (mode === "all" || mode === "channels") {
    const managers = process.env.EXPECT_MANAGERS || "shared";
    await channels(browser, DAVE, `dave-${managers}`, [
      { name: "Dave's Plex", manage: true },
      { name: "Bob's Plex", manage: managers === "shared" },
    ]);
    await channels(browser, ERIN, `erin-${managers}`, [
      { name: "Erin 4K", manage: true },
      { name: "Erin Main", manage: true },
    ]);
  }
} finally {
  await browser.close();
}
console.log(failures ? `\n${failures} check(s) FAILED` : "\nall checks passed");
process.exit(failures ? 1 : 0);

#!/usr/bin/env node
// TEST / DOCS ONLY: people for the Watch together screenshots, on the mock sync stack (service/test/compose.mock.yaml).
//
//   node tools/screenshots/rooms.mjs setup [ws://dind:8899/]   alice makes two live channels; carol hosts a room
//                                                               playing an episode (runs until Ctrl-C)
//   node tools/screenshots/rooms.mjs join  [ws://dind:8899/] [KEY]   carol and frank join the room the TV hosts (Alice's
//                                                               TV) and keep up with it (runs until Ctrl-C)
// Accounts and the server are the mock plex.tv's (plexmock.js); titles are tools/screenshots/catalog.py's.
import { createRequire } from "node:module";
const require = createRequire(new URL("../../service/sync/package.json", import.meta.url));
const WebSocket = require("ws");

const MODE = process.argv[2] || "setup";
const URL_WS = process.argv[3] || "ws://dind:8899/";
const SERVER = "0000000000000000000000000000000000000a01";
const TOK = { alice: "alice-token-0001", carol: "carol-token-0003", frank: "frank-token-0006", dave: "dave-token-00004" };

function connect(token, name, onMsg) {
  const ws = new WebSocket(URL_WS);
  ws.on("open", () => ws.send(JSON.stringify({ t: "auth", token })));
  ws.on("message", (buf) => {
    let m;
    try { m = JSON.parse(String(buf)); } catch { return; }
    onMsg(m, ws);
  });
  ws.on("close", (code) => console.log(`  ${name}: closed ${code}`));
  return ws;
}
const send = (ws, o) => ws.send(JSON.stringify(o));
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const ep = (rk, title, s, e, min) => ({ ratingKey: rk, type: "episode", title, grandparentTitle: s.title, parentIndex: s.n, index: e, durationMs: min * 60000 });
const mv = (rk, title, year, min) => ({ ratingKey: rk, type: "movie", title, year, durationMs: min * 60000 });
const CARTO = { title: "The Cartographers", n: 1 };
const STAR = { title: "Starling Bay", n: 1 };
const CHANNELS = [
  { name: "Saturday mornings", group: "Kids", mode: "inOrder", items: [1, 2, 3, 4, 5, 6].map((e) => ep(`2021${String(e).padStart(2, "0")}`, ["The Big Splash", "Kite Day", "Lost Starlings", "The Sandcastle Contest", "Fog Horn", "Harbour Lights"][e - 1], STAR, e, 22)) },
  { name: "Movie night", group: "Movies", mode: "shuffle", items: [mv("103", "Northern Lights", 2023, 108), mv("107", "Quiet Signal", 2023, 116), mv("105", "Ember Crown", 2024, 141), mv("112", "Last Light at Vega", 2025, 133), mv("118", "The Lantern Keeper", 2022, 111)] },
  { name: "Period pieces", group: "Drama", mode: "inOrder", items: [1, 2, 3, 4, 5, 6].map((e) => ep(`2011${String(e).padStart(2, "0")}`, ["The Apprentice", "Triangulation", "The Coastline", "Heavy Weather", "The Atlas", "True North"][e - 1], CARTO, e, 52)) },
];
// Starling Bay is show 202 (episodes 2021NN), The Cartographers 201 (2011NN), as in catalog.py / mockplex.py.

async function setup() {
  // alice: make the channels (replacing earlier runs' ones of the same name).
  await new Promise((resolve) => {
    const ws = connect(TOK.alice, "alice", (m) => {
      if (m.t === "auth" && m.ok) send(ws, { t: "channelList", serverId: SERVER });
      if (m.t === "channels" && !ws.done) {
        ws.done = true;
        for (const c of m.channels || []) if (CHANNELS.some((x) => x.name === c.name)) send(ws, { t: "channelDelete", serverId: SERVER, id: c.id });
        setTimeout(() => {
          for (const c of CHANNELS) send(ws, { t: "channelSave", serverId: SERVER, channel: c });
          setTimeout(() => { console.log("  alice: channels saved"); ws.close(); resolve(); }, 1500);
        }, 800);
      }
      if (m.t === "error") console.log("  alice error:", m.code, m.message);
    });
  });
  // carol: host a room playing The Cartographers S1E4 (show 201) and keep it going.
  let pos = 1180000;
  let t0 = Date.now();
  const media = { id: 201104, ratingKey: 201104, key: 201104, type: "episode", title: "Heavy Weather", grandparentTitle: "The Cartographers", parentTitle: "Season 1", parentIndex: 1, index: 4, year: 2024, durationMs: 3268000, plex: { ratingKey: "201104" } };
  const ws = connect(TOK.carol, "carol", (m) => {
    if (m.t === "auth" && m.ok) send(ws, { t: "hello", role: "host", name: "Carol's living room", serverId: SERVER });
    if (m.t === "welcome" && m.role === "host" && !ws.key) {
      ws.key = m.key;
      console.log(`  carol hosts room ${m.key}`);
      setTimeout(() => viewer(TOK.dave, m.key, "Dave's tablet", -400), 1500);
    }
    if (m.t === "error") console.log("  carol error:", m.code, m.message);
  });
  setInterval(() => {
    if (ws.readyState !== 1) return;
    send(ws, { t: "state", source: { serverId: SERVER }, media, playing: true, posMs: pos + (Date.now() - t0), rate: 1, durMs: media.durationMs });
  }, 1000);
}

async function join() {
  if (process.argv[4]) {  // the TV's room key, given
    viewer(TOK.carol, process.argv[4], "Carol's TV");
    viewer(TOK.frank, process.argv[4], "Frank's phone", -900);
    return;
  }
  // Find the TV's room (hosted by alice, whose hello name is the TV's room name) and join it as carol and frank.
  const probe = connect(TOK.dave, "probe", (m, ws) => {
    if (m.t === "auth" && m.ok) send(ws, { t: "listHosts" });
    if (m.t === "hosts") {
      const rooms = (m.hosts || m.rows || []).filter((h) => !h.isAutoHost && !/Carol/.test(h.hostName || ""));
      if (!rooms.length) { setTimeout(() => send(ws, { t: "listHosts" }), 2000); return; }
      const key = rooms[0].key;
      console.log(`  joining ${key} (${rooms[0].hostName})`);
      ws.close();
      viewer(TOK.carol, key, "Carol's TV");
      viewer(TOK.frank, key, "Frank's phone", -900);
    }
  });
}

function viewer(token, key, name, lagMs = 0) {
  let last = null;
  const ws = connect(token, name, (m) => {
    if (m.t === "auth" && m.ok) send(ws, { t: "hello", role: "client", key, name });
    if (m.t === "welcome" && m.role === "client" && name === "Carol's TV" && !ws.said) {
      ws.said = true;
      setTimeout(() => send(ws, { t: "notify", text: "Popcorn's ready 🍿", ttlMs: 8000 }), 2500);
    }
    if (m.t === "sync" && m.state) last = { state: m.state, at: Date.now() };
    if (m.t === "error") console.log(`  ${name} error:`, m.code, m.message);
  });
  setInterval(() => {
    if (ws.readyState !== 1 || !last?.state?.media) return;
    const s = last.state;
    const p = Math.max(0, s.posMs + (s.playing ? Date.now() - last.at : 0) + lagMs);
    send(ws, { t: "clientState", posMs: Math.round(p), bufferedMs: 30000, playing: !!s.playing, playbackState: s.playing ? "playing" : "paused" });
  }, 1000);
}

if (MODE === "setup") await setup();
else if (MODE === "join") await join();
else { console.log("usage: rooms.mjs setup|join [ws-url]"); process.exit(1); }

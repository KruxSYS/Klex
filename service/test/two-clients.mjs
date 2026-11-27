#!/usr/bin/env node
// TEST ONLY. Scripted two-client check against a running Klex stack whose sync server uses the
// mock plex.tv (service/test/compose.mock.yaml). Checks, over the real nginx front:
//   1. a client on server X and a client on server Y get isolated `hosts` lists;
//   2. a cross-server join is refused with NO_ACCESS;
//   3. a channel created over the wire is listed to X's shared user, and two viewers of it get the
//      same item and offset (within 1 s).
// Optional: --keep leaves the channel in place (to check it survives a restart), --expect-channel
// only checks that a channel named "Klex check" exists and is in sync.
//
//   node service/test/two-clients.mjs ws://dind:8899/ [--keep | --expect-channel]
import { createRequire } from "node:module";
const require = createRequire(new URL("../sync/package.json", import.meta.url));
const WebSocket = require("ws");

const URL_WS = process.argv[2] || "ws://dind:8899/";
const KEEP = process.argv.includes("--keep");
const EXPECT = process.argv.includes("--expect-channel");
const SERVER_X = "0000000000000000000000000000000000000a01";
const SERVER_Y = "0000000000000000000000000000000000000b02";
const TOK = { alice: "alice-token-0001", bob: "bob-token-000002", carol: "carol-token-0003" };

let fails = 0;
const ok = (c, label, extra = "") => {
  console.log(`${c ? "  ok  " : "  FAIL"} ${label}${extra ? " :: " + extra : ""}`);
  if (!c) fails++;
};

function client(token, path = "") {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(URL_WS.replace(/\/$/, "") + path);
    const msgs = [];
    const c = {
      msgs,
      send: (o) => ws.send(JSON.stringify(o)),
      wait(pred, ms = 5000, fresh = false) {
        const start = fresh ? msgs.length : 0;
        return new Promise((res, rej) => {
          const t0 = Date.now();
          const tick = () => {
            const hit = msgs.slice(start).find(pred);
            if (hit) return res(hit);
            if (Date.now() - t0 > ms) return rej(new Error("timeout"));
            setTimeout(tick, 20);
          };
          tick();
        });
      },
      /** Send `obj`, then wait for a reply matching `pred` that arrives after the send. */
      ask(obj, pred, ms = 5000) {
        const start = msgs.length;
        ws.send(JSON.stringify(obj));
        return new Promise((res, rej) => {
          const t0 = Date.now();
          const tick = () => {
            const hit = msgs.slice(start).find(pred);
            if (hit) return res(hit);
            if (Date.now() - t0 > ms) return rej(new Error(`timeout waiting for a reply to ${obj.t}`));
            setTimeout(tick, 20);
          };
          tick();
        });
      },
      close: () => ws.close(),
    };
    ws.on("message", (d) => msgs.push(JSON.parse(d)));
    ws.on("open", async () => {
      try {
        await c.wait((m) => m.t === "welcome");
        if (token) {
          c.send({ t: "auth", token });
          await c.wait((m) => m.t === "auth");
        }
        resolve(c);
      } catch (e) {
        reject(e);
      }
    });
    ws.on("error", reject);
  });
}

const ITEMS = Array.from({ length: 6 }, (_, i) => ({
  ratingKey: String(100 + i), type: "episode", title: `Episode ${i + 1}`, grandparentTitle: "Check Show",
  parentIndex: 1, index: i + 1, durationMs: (20 + i) * 60000,
}));

let createdId = null;
let createdKey = null;

async function main() {
  console.log(`Klex two-client check against ${URL_WS}`);

  // First welcome on / and /ws, without auth.
  for (const p of ["", "/ws"]) {
    const c = await client(null, p);
    ok(c.msgs[0]?.t === "welcome" && c.msgs[0].role === null, `first welcome on ${p || "/"}`);
    c.close();
  }

  const alice = await client(TOK.alice);
  const bob = await client(TOK.bob);
  const carol = await client(TOK.carol);

  if (!EXPECT) {
    // 1. isolated lists
    alice.send({ t: "hello", role: "host", name: "Alice", serverId: SERVER_X });
    const aw = await alice.wait((m) => m.t === "welcome" && m.role === "host");
    alice.send({ t: "state", source: { serverId: SERVER_X }, media: { id: "7", ratingKey: "7", type: "movie", title: "A film" }, playing: true, posMs: 0, rate: 1, durMs: 5400000 });
    const bobHost = await client(TOK.bob);
    bobHost.send({ t: "hello", role: "host", name: "Bob", serverId: SERVER_Y });
    const bw = await bobHost.wait((m) => m.t === "welcome" && m.role === "host");
    await new Promise((r) => setTimeout(r, 300));

    const cl = await carol.ask({ t: "listHosts" }, (m) => m.t === "hosts");
    const bl = await bob.ask({ t: "listHosts" }, (m) => m.t === "hosts");
    ok(cl.hosts.some((h) => h.key === aw.key) && !cl.hosts.some((h) => h.key === bw.key), "client on X sees X's room, not Y's");
    ok(bl.hosts.some((h) => h.key === bw.key) && !bl.hosts.some((h) => h.key === aw.key), "client on Y sees Y's room, not X's");
    ok(cl.hosts.every((h) => h.serverId === SERVER_X) && bl.hosts.every((h) => h.serverId === SERVER_Y), "every listed room is on the viewer's server");

    // 2. cross-server join
    const be = await bob.ask({ t: "hello", role: "client", name: "Bob", key: aw.key }, (m) => m.t === "error");
    ok(be.code === "NO_ACCESS", "cross-server join refused with NO_ACCESS", be.code);
    bobHost.close();

    // 3. a channel
    const before = await alice.ask({ t: "channelList", serverId: SERVER_X }, (m) => m.t === "channels");
    const oldIds = new Set(before.channels.map((c) => c.id));
    const saved = await alice.ask(
      { t: "channelSave", serverId: SERVER_X, channel: { name: "Klex check", group: "Checks", mode: "shuffle", items: ITEMS } },
      (m) => m.t === "channels" && m.channels.some((c) => c.name === "Klex check")
    );
    createdId = saved.channels.find((c) => !oldIds.has(c.id))?.id;
    createdKey = saved.channels.find((c) => c.id === createdId)?.roomKey;
    ok(!!createdId, "channel created by the owner");
  }

  const list = await carol.ask({ t: "listHosts" }, (m) => m.t === "hosts");
  const chRow = list.hosts.find((h) => h.isAutoHost && h.hostName.endsWith("Klex check") && (!createdKey || h.key === createdKey));
  ok(!!chRow, "channel listed to X's shared user");
  ok(chRow?.channel?.group === "Checks", "channel {group, order} in hosts", JSON.stringify(chRow?.channel));
  const bl2 = await bob.ask({ t: "listHosts" }, (m) => m.t === "hosts");
  ok(!bl2.hosts.some((h) => h.isAutoHost && h.hostName.endsWith("Klex check")), "channel not listed to server Y's user");

  // Two viewers of the channel: same item, offsets within 1 s.
  const v1 = await client(TOK.carol);
  const v2 = await client(TOK.alice);
  v1.send({ t: "hello", role: "client", name: "Viewer 1", key: chRow.key });
  await new Promise((r) => setTimeout(r, 400));
  v2.send({ t: "hello", role: "client", name: "Viewer 2", key: chRow.key });
  const s1 = await v1.wait((m) => m.t === "sync" && m.state?.media);
  const s2 = await v2.wait((m) => m.t === "sync" && m.state?.media);
  const proj = (s) => s.state.posMs + (Date.now() - s.hostClock);
  const d = Math.abs(proj(s1) - proj(s2));
  ok(s1.state.media.ratingKey === s2.state.media.ratingKey, "both viewers on the same item", s1.state.media.ratingKey);
  ok(d < 1000, "offsets within 1 s", `${d} ms`);
  console.log(`  info  on air: ${s1.state.media.title}, ${Math.round(s1.state.posMs / 1000)} s in`);

  if (!KEEP && !EXPECT) {
    await alice.ask({ t: "channelDelete", serverId: SERVER_X, id: createdId }, (m) => m.t === "channels" && !m.channels.some((c) => c.id === createdId));
    ok(true, "channel deleted again");
  }
  for (const c of [alice, bob, carol, v1, v2]) c.close();
  console.log(fails ? `\n${fails} check(s) failed` : "\nall checks passed");
  process.exit(fails ? 1 : 0);
}

main().catch((e) => {
  console.error("error:", e.message);
  process.exit(1);
});

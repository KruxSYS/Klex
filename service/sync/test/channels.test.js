"use strict";

/** The channel manager: validation, limits, persistence across a restart, and the live rooms. */

const test = require("node:test");
const assert = require("node:assert");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");

process.env.LOG_LEVEL = "quiet";
const { openStore } = require("../src/store");
const { createChannelManager } = require("../src/channels/manager");
const { validateChannel } = require("../src/channels/validate");
const rooms = require("../src/domain/rooms");
const { freshSync } = require("../src/domain/sync");

const SX = "0000000000000000000000000000000000000a01";
const SY = "0000000000000000000000000000000000000b02";
const LIMITS = { channelsPerServer: 2, itemsPerChannel: 3, serversPerAccount: 1 };
const ep = (rk, min = 22) => ({ ratingKey: String(rk), type: "episode", title: `E${rk}`, grandparentTitle: "Show", parentIndex: 1, index: rk, durationMs: min * 60000 });
/** A verified peer: `owned` says whether it owns `serverId`. */
const peerOf = (serverId, accountId, owned = true) => ({
  id: `p${accountId}`,
  name: `user ${accountId}`,
  lastControlAt: 0,
  auth: { accountId: String(accountId), servers: new Map([[serverId, { name: "Test Plex", owned }]]) },
});
const ctx = (serverId = SX, accountId = "1001", owned = true) => ({ serverId, serverName: "Test Plex", accountId, peer: peerOf(serverId, accountId, owned) });

/** A fake wall clock the manager reads (tests move it by hand). */
function clock(start = 1_700_000_000_000) {
  const c = { t: start, now: () => c.t, advance: (ms) => (c.t += ms) };
  return c;
}

function fresh({ dir = fs.mkdtempSync(path.join(os.tmpdir(), "klex-ch-")), now } = {}) {
  const store = openStore(dir);
  const mgr = createChannelManager({ store, limits: LIMITS, prefix: "📺", ...(now ? { now } : {}) });
  mgr.start();
  return { dir, store, mgr };
}

test("validation keeps only the item metadata, capped and trimmed", () => {
  const v = validateChannel(
    {
      name: "  Late   night  ",
      group: "",
      mode: "shuffle",
      items: [
        { ...ep(1), token: "secret", "X-Plex-Token": "secret", title: "A\u0000B" },
        { ratingKey: "abc", type: "episode", durationMs: 60000 },
        { ratingKey: "2", type: "episode", durationMs: 5 },
        { ratingKey: "3", type: "track", durationMs: 600000 },
      ],
    },
    { maxItems: 10 }
  );
  assert.equal(v.ok, true);
  assert.equal(v.channel.name, "Late night");
  assert.equal(v.channel.group, "Channels");
  assert.equal(v.channel.mode, "shuffle");
  assert.equal(v.channel.items.length, 1);
  assert.ok(!JSON.stringify(v.channel).includes("secret"));
  assert.equal(v.channel.droppedItems, 3);
  assert.equal(validateChannel({ name: "x", items: [] }, { maxItems: 10 }).code, "BAD_CHANNEL");
  assert.equal(validateChannel({ items: [ep(1)] }, { maxItems: 10 }).code, "BAD_CHANNEL");
});

test("limits: items per channel, channels per server, servers per account", () => {
  const { mgr } = fresh();
  const tooMany = mgr.handle({ t: "channelSave", channel: { name: "Big", items: [ep(1), ep(2), ep(3), ep(4)] } }, ctx());
  assert.equal(tooMany.error.code, "LIMIT_REACHED");
  assert.equal(tooMany.error.extra.limit, "itemsPerChannel");

  assert.ok(!mgr.handle({ t: "channelSave", channel: { name: "One", items: [ep(1)] } }, ctx()).error);
  assert.ok(!mgr.handle({ t: "channelSave", channel: { name: "Two", items: [ep(2)] } }, ctx()).error);
  const third = mgr.handle({ t: "channelSave", channel: { name: "Three", items: [ep(3)] } }, ctx());
  assert.equal(third.error.extra.limit, "channelsPerServer");

  assert.equal(mgr.listForServer(SX)[0].mine, false, "no peer: not mine");
  assert.equal(mgr.listForServer(SX, ctx().peer)[0].mine, true);
  const other = mgr.handle({ t: "channelSave", channel: { name: "Elsewhere", items: [ep(4)] } }, ctx(SY));
  assert.equal(other.error.extra.limit, "serversPerAccount");
  // Another account may use server Y.
  assert.ok(!mgr.handle({ t: "channelSave", channel: { name: "Bob's", items: [ep(4)] } }, ctx(SY, "1002")).error);
  mgr.stop();
});

test("a channel can't be edited or deleted from another server", () => {
  const { mgr } = fresh();
  const { channel } = mgr.handle({ t: "channelSave", channel: { name: "Mine", items: [ep(1)] } }, ctx());
  assert.equal(mgr.handle({ t: "channelSave", channel: { id: channel.id, name: "Stolen", items: [ep(1)] } }, ctx(SY, "1002")).error.code, "NOT_MANAGER");
  assert.equal(mgr.handle({ t: "channelDelete", id: channel.id }, ctx(SY, "1002")).error.code, "NOT_MANAGER");
  assert.equal(mgr.listForServer(SX)[0].name, "Mine");
  mgr.stop();
});

test("reorder renumbers the channels and their rooms", () => {
  const { mgr } = fresh();
  const a = mgr.handle({ t: "channelSave", channel: { name: "A", items: [ep(1)] } }, ctx()).channel;
  const b = mgr.handle({ t: "channelSave", channel: { name: "B", items: [ep(2)] } }, ctx()).channel;
  assert.deepEqual(mgr.listForServer(SX).map((c) => c.name), ["A", "B"]);
  assert.ok(!mgr.handle({ t: "channelReorder", ids: [b.id, a.id] }, ctx()).error);
  assert.deepEqual(mgr.listForServer(SX).map((c) => c.name), ["B", "A"]);
  assert.equal(mgr.roomFor(b.id).autoHostMeta.sortKey, 0);
  assert.equal(mgr.handle({ t: "channelReorder", ids: [a.id] }, ctx()).error.code, "BAD_CHANNEL");
  mgr.stop();
});

test("channels survive a restart: same room key, same schedule, same item and offset", () => {
  const { dir, mgr } = fresh();
  const { channel } = mgr.handle({ t: "channelSave", channel: { name: "Marathon", group: "Series", mode: "shuffle", items: [ep(1), ep(2), ep(3)] } }, ctx());
  const room = mgr.roomFor(channel.id);
  assert.equal(room.serverId, SX);
  assert.equal(room.host.isAuto, true);
  assert.equal(room.host.name, "📺 Marathon");
  const before = freshSync(room).state;
  const beforeAt = Date.now();
  mgr.stop();
  assert.equal(rooms.getRoom(channel.roomKey), null);

  // "Restart": a new store and manager on the same directory.
  const store2 = openStore(dir);
  const mgr2 = createChannelManager({ store: store2, limits: LIMITS, prefix: "📺" });
  mgr2.start();
  const room2 = rooms.getRoom(channel.roomKey);
  assert.ok(room2, "the room comes back under the same key");
  const after = freshSync(room2).state;
  const elapsed = Date.now() - beforeAt;
  // The channel kept "playing" through the restart: same item (22-minute episodes, restart well under
  // that), and the offset moved on by the time that passed, give or take a second.
  assert.equal(after.media.ratingKey, before.media.ratingKey);
  const drift = after.posMs - before.posMs - elapsed;
  assert.ok(Math.abs(drift) < 1000, `offset follows the schedule across a restart (drift ${drift} ms)`);
  assert.deepEqual(mgr2.listForServer(SX)[0].items.map((i) => i.ratingKey), ["1", "2", "3"]);
  const onDisk = fs.readFileSync(path.join(dir, "klex.json"), "utf8");
  assert.ok(!/token/i.test(onDisk), "nothing token-like is stored");
  mgr2.stop();
});

test("the store survives a corrupt main file by reading its backup", async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "klex-bak-"));
  const s1 = openStore(dir);
  await s1.setChannels([{ id: "x" }]);
  await s1.setChannels([{ id: "x" }, { id: "y" }]);
  fs.writeFileSync(path.join(dir, "klex.json"), "{ broken");
  const s2 = openStore(dir);
  assert.deepEqual(s2.channels().map((c) => c.id), ["x"]);
  assert.equal(s2.serverClientId, s1.serverClientId);
});

test("a v1 krex.json from 2.1.0/2.1.1: its server id is kept, its channels are dropped (v2)", async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "klex-legacy-"));
  const legacy = { version: 1, serverClientId: "11111111-2222-3333-4444-555555555555", channels: [{ id: "old" }] };
  fs.writeFileSync(path.join(dir, "krex.json"), JSON.stringify(legacy));
  const warnings = [];
  const s1 = openStore(dir, { warn: (m) => warnings.push(m) });
  assert.deepEqual(s1.channels(), []);
  assert.equal(s1.serverClientId, legacy.serverClientId);
  assert.ok(warnings.some((w) => /removed 1 live channel/.test(w)), warnings.join(" | "));
  const written = JSON.parse(fs.readFileSync(path.join(dir, "klex.json"), "utf8"));
  assert.equal(written.version, 2, "written under the new name at once, as v2");
  assert.equal(JSON.parse(fs.readFileSync(path.join(dir, "krex.json"), "utf8")).channels.length, 1, "krex.json left as it was");
  await s1.setChannels([{ id: "new" }]);
  const s2 = openStore(dir);
  assert.deepEqual(s2.channels().map((c) => c.id), ["new"], "klex.json wins once it exists");
});

test("upgrade: a v1 klex.json loses its channels once, with one warning; the old file is kept as .bak", async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "klex-v1-"));
  const v1 = { version: 1, serverClientId: "aaaaaaaa-2222-3333-4444-555555555555", channels: [{ id: "a" }, { id: "b" }] };
  const v1Text = JSON.stringify(v1);
  fs.writeFileSync(path.join(dir, "klex.json"), v1Text);
  const warnings = [];
  const s1 = openStore(dir, { warn: (m) => warnings.push(m) });
  assert.deepEqual(s1.channels(), []);
  assert.equal(s1.serverClientId, v1.serverClientId);
  assert.equal(warnings.length, 1);
  assert.match(warnings[0], /v1 -> v2: removed 2 live channel\(s\)/);
  assert.equal(fs.readFileSync(path.join(dir, "klex.json.bak"), "utf8"), v1Text, "the v1 file is the backup");
  assert.equal(JSON.parse(fs.readFileSync(path.join(dir, "klex.json"), "utf8")).version, 2);

  // A v2 document is never wiped again.
  await s1.setChannels([{ id: "kept" }]);
  const again = [];
  const s2 = openStore(dir, { warn: (m) => again.push(m) });
  assert.deepEqual(s2.channels().map((c) => c.id), ["kept"]);
  assert.deepEqual(again, []);

  // No version at all counts as v1 too.
  const dir2 = fs.mkdtempSync(path.join(os.tmpdir(), "klex-v0-"));
  fs.writeFileSync(path.join(dir2, "klex.json"), JSON.stringify({ serverClientId: "x-y", channels: [{ id: "z" }] }));
  assert.deepEqual(openStore(dir2).channels(), []);
});

test("editing only the name keeps the schedule; new content restarts it", () => {
  const { mgr } = fresh();
  const { channel } = mgr.handle({ t: "channelSave", channel: { name: "Old", items: [ep(1), ep(2)] } }, ctx());
  const epoch = mgr.listForServer(SX)[0].epochMs;
  mgr.handle({ t: "channelSave", channel: { id: channel.id, name: "New", group: "G", items: [ep(1), ep(2)] } }, ctx());
  assert.equal(mgr.listForServer(SX)[0].epochMs, epoch);
  assert.equal(mgr.roomFor(channel.id).host.name, "📺 New");
  assert.deepEqual(mgr.roomFor(channel.id).autoHostMeta.group, "G");
  mgr.stop();
});

// --- v2: creator binding and live control ------------------------------------------------------

const CAROL = "1003"; // shared on X, the creator below
const ALICE = "1001"; // owns X
const FRANK = "1006"; // shared on X, not the creator

test("only the creator or the server owner may edit or delete a channel; any manager may reorder", () => {
  const { mgr } = fresh();
  const carol = ctx(SX, CAROL, false);
  const alice = ctx(SX, ALICE, true);
  const frank = ctx(SX, FRANK, false);
  const a = mgr.handle({ t: "channelSave", channel: { name: "Carol's", items: [ep(1)] } }, carol).channel;
  assert.equal(a.creatorAccountId, CAROL);
  assert.equal(a.ownerAccountId, undefined, "one field: creatorAccountId");

  const row = (c) => mgr.listForServer(SX, c.peer)[0];
  assert.deepEqual([row(carol).mine, row(carol).canAdmin], [true, true]);
  assert.deepEqual([row(alice).mine, row(alice).canAdmin], [false, true]);
  assert.deepEqual([row(frank).mine, row(frank).canAdmin], [false, false]);

  const edit = (c, name) => mgr.handle({ t: "channelSave", channel: { id: a.id, name, items: [ep(1)] } }, c);
  assert.equal(edit(frank, "Frank's now").error.code, "NOT_CHANNEL_OWNER");
  assert.equal(mgr.handle({ t: "channelDelete", id: a.id }, frank).error.code, "NOT_CHANNEL_OWNER");
  assert.match(mgr.handle({ t: "channelDelete", id: a.id }, frank).error.message, /creator or the server owner can remove it/);
  assert.equal(row(alice).name, "Carol's");

  assert.ok(!edit(carol, "Carol's 2").error);
  assert.ok(!edit(alice, "Renamed by owner").error);
  assert.equal(row(alice).name, "Renamed by owner");

  const b = mgr.handle({ t: "channelSave", channel: { name: "Alice's", items: [ep(2)] } }, alice).channel;
  assert.ok(!mgr.handle({ t: "channelReorder", ids: [b.id, a.id] }, frank).error, "reorder stays open to managers");
  assert.deepEqual(mgr.listForServer(SX).map((c) => c.name), ["Alice's", "Renamed by owner"]);

  assert.ok(!mgr.handle({ t: "channelDelete", id: a.id }, alice).error, "the owner removes the creator's channel");
  assert.equal(mgr.handle({ t: "channelDelete", id: b.id }, carol).error.code, "NOT_CHANNEL_OWNER", "carol can't remove alice's");
  assert.ok(!mgr.handle({ t: "channelDelete", id: b.id }, alice).error);
  assert.equal(mgr.listForServer(SX).length, 0);
  mgr.stop();
});

test("control rights: creator and owner may pause/play/skip; another shared user may not", () => {
  const c = clock();
  const { mgr } = fresh({ now: c.now });
  const carol = ctx(SX, CAROL, false).peer;
  const alice = ctx(SX, ALICE, true).peer;
  const frank = ctx(SX, FRANK, false).peer;
  const ch = mgr.handle({ t: "channelSave", channel: { name: "C", items: [ep(1), ep(2)] } }, ctx(SX, CAROL, false)).channel;
  assert.equal(mgr.control(ch.id, "pause", frank).error.code, "NOT_CHANNEL_OWNER");
  assert.equal(mgr.listForServer(SX)[0].paused, false);
  c.advance(1000);
  assert.deepEqual(mgr.control(ch.id, "pause", carol), { ok: true, changed: true });
  c.advance(1000);
  assert.deepEqual(mgr.control(ch.id, "play", alice), { ok: true, changed: true });
  c.advance(1000);
  assert.deepEqual(mgr.control(ch.id, "skip", alice), { ok: true, changed: true });
  assert.equal(mgr.control(ch.id, "seek", alice).error.code, "BAD_CHANNEL");
  const room = mgr.roomFor(ch.id);
  assert.deepEqual(mgr.welcomeInfo(room, frank), { id: ch.id, name: "C", canControl: false, paused: false });
  assert.equal(mgr.welcomeInfo(room, carol).canControl, true);
  mgr.stop();
});

test("pause freezes the offset; play resumes at exactly that offset", () => {
  const c = clock();
  const { mgr } = fresh({ now: c.now });
  const alice = ctx().peer;
  const ch = mgr.handle({ t: "channelSave", channel: { name: "P", items: [ep(1), ep(2), ep(3)] } }, ctx()).channel;
  const room = mgr.roomFor(ch.id);
  c.advance(7 * 60000 + 123);
  const at = freshSync(room).state;
  assert.deepEqual([at.media.ratingKey, at.posMs, at.playing], ["1", 7 * 60000 + 123, true]);

  const semBefore = room.lastSemanticV;
  mgr.control(ch.id, "pause", alice);
  assert.ok(room.lastSemanticV > semBefore, "pause is a semantic change");
  c.advance(45 * 60000); // longer than two items
  const paused = freshSync(room).state;
  assert.deepEqual([paused.media.ratingKey, paused.posMs, paused.playing], ["1", 7 * 60000 + 123, false]);
  mgr.tick();
  assert.equal(room.state.posMs, 7 * 60000 + 123, "the tick keeps it frozen");
  assert.equal(mgr.control(ch.id, "pause", alice).changed, false, "pausing twice is a no-op");

  c.advance(1000);
  mgr.control(ch.id, "play", alice);
  const resumed = freshSync(room).state;
  assert.deepEqual([resumed.media.ratingKey, resumed.posMs, resumed.playing], ["1", 7 * 60000 + 123, true]);
  c.advance(5000);
  assert.equal(freshSync(room).state.posMs, 7 * 60000 + 5123);
  mgr.stop();
});

/** Item and offset now, through the room the viewers see. */
const onAir = (mgr, id) => {
  const s = freshSync(mgr.roomFor(id)).state;
  return [s.media.ratingKey, s.posMs, s.playing];
};

test("skip goes to the start of the next slot: in order, across the loop, and while paused", () => {
  const c = clock();
  const { mgr } = fresh({ now: c.now });
  const alice = ctx().peer;
  const ch = mgr.handle({ t: "channelSave", channel: { name: "S", items: [ep(1), ep(2), ep(3)] } }, ctx()).channel;
  c.advance(3 * 60000);
  mgr.control(ch.id, "skip", alice);
  assert.deepEqual(onAir(mgr, ch.id), ["2", 0, true]);
  c.advance(1000);
  mgr.control(ch.id, "skip", alice);
  assert.deepEqual(onAir(mgr, ch.id), ["3", 0, true]);
  c.advance(1000);
  mgr.control(ch.id, "skip", alice); // last slot -> the first of the next pass
  assert.deepEqual(onAir(mgr, ch.id), ["1", 0, true]);
  c.advance(10 * 60000);
  mgr.control(ch.id, "pause", alice);
  c.advance(1000);
  mgr.control(ch.id, "skip", alice);
  assert.deepEqual(onAir(mgr, ch.id), ["2", 0, false], "a paused skip stays paused at the next item's start");
  c.advance(60000);
  assert.deepEqual(onAir(mgr, ch.id), ["2", 0, false]);
  c.advance(1000);
  mgr.control(ch.id, "play", alice);
  c.advance(2000);
  assert.deepEqual(onAir(mgr, ch.id), ["2", 2000, true]);
  mgr.stop();
});

test("skip in shuffle mode follows the pass order, into the next pass's own shuffle", () => {
  const { nowPlaying, passOrder } = require("../src/channels/schedule");
  const c = clock();
  const { mgr, store } = fresh({ now: c.now });
  const alice = ctx().peer;
  const items = [ep(1), ep(2), ep(3)]; // LIMITS caps a channel at 3 items
  const ch = mgr.handle({ t: "channelSave", channel: { name: "Sh", mode: "shuffle", items } }, ctx()).channel;
  const stored = () => store.channels().find((x) => x.id === ch.id);
  const n = items.length;
  // Walk two full passes plus one by skipping; each lands on the expected slot of the right pass.
  for (let k = 1; k <= 2 * n + 1; k++) {
    c.advance(1000);
    const before = nowPlaying(stored(), c.t);
    mgr.control(ch.id, "skip", alice);
    const loop = before.slot + 1 >= n ? before.loop + 1 : before.loop;
    const slot = (before.slot + 1) % n;
    const expected = items[passOrder(n, "shuffle", stored().seed, loop)[slot]].ratingKey;
    const [rk, pos] = onAir(mgr, ch.id);
    assert.deepEqual([rk, pos], [expected, 0], `skip ${k}: loop ${loop} slot ${slot}`);
  }
  mgr.stop();
});

test("a control is a semantic change, persisted, and survives a restart (paused stays paused)", async () => {
  const c = clock();
  const { dir, mgr, store } = fresh({ now: c.now });
  const alice = ctx().peer;
  const ch = mgr.handle({ t: "channelSave", channel: { name: "R", items: [ep(1), ep(2)] } }, ctx()).channel;
  c.advance(5 * 60000);
  mgr.control(ch.id, "skip", alice);
  c.advance(60000);
  mgr.control(ch.id, "pause", alice);
  await store.flush();
  mgr.stop();

  c.advance(30 * 60000);
  const store2 = openStore(dir);
  const mgr2 = createChannelManager({ store: store2, limits: LIMITS, prefix: "📺", now: c.now });
  mgr2.start();
  assert.deepEqual(onAir(mgr2, ch.id), ["2", 60000, false]);
  c.advance(1000);
  mgr2.control(ch.id, "play", alice);
  c.advance(1000);
  assert.deepEqual(onAir(mgr2, ch.id), ["2", 61000, true]);
  await store2.flush();
  mgr2.stop();

  // Playing state across a restart: the schedule just carries on.
  const store3 = openStore(dir);
  const mgr3 = createChannelManager({ store: store3, limits: LIMITS, prefix: "📺", now: c.now });
  mgr3.start();
  c.advance(2000);
  assert.deepEqual(onAir(mgr3, ch.id), ["2", 63000, true]);
  mgr3.stop();
});

test("new content restarts the channel from its beginning and clears a pause", () => {
  const c = clock();
  const { mgr } = fresh({ now: c.now });
  const alice = ctx().peer;
  const ch = mgr.handle({ t: "channelSave", channel: { name: "N", items: [ep(1), ep(2)] } }, ctx()).channel;
  c.advance(30 * 60000);
  mgr.control(ch.id, "pause", alice);
  c.advance(1000);
  mgr.handle({ t: "channelSave", channel: { id: ch.id, name: "N", items: [ep(1), ep(2), ep(3)] } }, ctx());
  assert.deepEqual(onAir(mgr, ch.id), ["1", 0, true]);
  assert.equal(mgr.listForServer(SX)[0].paused, false);
  mgr.stop();
});

test("channelControl with a ratingKey that is no longer on is stale", () => {
  const c = clock();
  const { mgr } = fresh({ now: c.now });
  const ch = mgr.handle({ t: "channelSave", channel: { name: "G", items: [ep(1), ep(2)] } }, ctx()).channel;
  assert.equal(mgr.handle({ t: "channelControl", id: ch.id, action: "skip", ratingKey: "2" }, ctx()).error.code, "STALE_CONTROL");
  assert.ok(!mgr.handle({ t: "channelControl", id: ch.id, action: "skip", ratingKey: "1" }, ctx()).error);
  assert.deepEqual(onAir(mgr, ch.id), ["2", 0, true]);
  mgr.stop();
});

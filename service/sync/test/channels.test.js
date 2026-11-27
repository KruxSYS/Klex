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
const ctx = (serverId = SX, accountId = "1001") => ({ serverId, serverName: "Test Plex", accountId });

function fresh() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "klex-ch-"));
  const store = openStore(dir);
  const mgr = createChannelManager({ store, limits: LIMITS, prefix: "📺" });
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

test("channels stored as krex.json by 2.1.0/2.1.1 are carried over to klex.json once", async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "klex-legacy-"));
  const legacy = { version: 1, serverClientId: "11111111-2222-3333-4444-555555555555", channels: [{ id: "old" }] };
  fs.writeFileSync(path.join(dir, "krex.json"), JSON.stringify(legacy));
  const s1 = openStore(dir);
  assert.deepEqual(s1.channels().map((c) => c.id), ["old"]);
  assert.equal(s1.serverClientId, legacy.serverClientId);
  assert.ok(fs.existsSync(path.join(dir, "klex.json")), "written under the new name at once");
  await s1.setChannels([{ id: "new" }]);
  const s2 = openStore(dir);
  assert.deepEqual(s2.channels().map((c) => c.id), ["new"], "klex.json wins once it exists");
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

"use strict";

/**
 * Live channels v2 over the wire (CHANNEL_MANAGERS=shared, the default): a channel belongs to its
 * creator; the creator and the Plex server's owner may edit, delete, pause, play and skip it, from
 * the manager (channelControl) and from inside its room (control); another shared user can only
 * watch. Viewers follow a control through `sync`, and get the `schedule`.
 *
 *   alice owns X · carol and frank have X shared (plexmock)
 */

const test = require("node:test");
const assert = require("node:assert");
const { SERVER_X } = require("./helpers/plexmock");
const { useServer, authed, save, list, ALICE, CAROL, FRANK } = require("./helpers/multiserver");

const srv = useServer(undefined);

const isErr = (code) => (m) => m.t === "error" && m.code === code;
const channelsOf = (c) => c.next((m) => m.t === "error" || (m.t === "channels" && m.serverId === SERVER_X));

async function join(c, key, name) {
  c.send({ t: "hello", role: "client", key, name });
  return c.waitFor((m) => m.t === "welcome" && m.role === "client");
}

/** The next sync whose state matches pred. */
const syncWhere = (c, pred, ms = 3000) => c.next((m) => m.t === "sync" && m.state && pred(m.state), ms);

test("rights over the wire: creator, owner, another shared user", async () => {
  const { c: carol } = await authed(srv.url, CAROL);
  const { c: alice } = await authed(srv.url, ALICE);
  const { c: frank } = await authed(srv.url, FRANK);

  const made = await save(carol, SERVER_X, "Carol TV", 1, [2, 3]);
  assert.equal(made.t, "channels");
  const ch = made.channels.find((x) => x.name === "Carol TV");
  assert.deepEqual([ch.mine, ch.canAdmin, ch.creatorName], [true, true, "Carol"]);

  const forFrank = (await list(frank, SERVER_X)).channels.find((x) => x.id === ch.id);
  assert.deepEqual([forFrank.mine, forFrank.canAdmin, forFrank.creatorName], [false, false, "Carol"]);
  const forAlice = (await list(alice, SERVER_X)).channels.find((x) => x.id === ch.id);
  assert.deepEqual([forAlice.mine, forAlice.canAdmin], [false, true]);

  // Frank: no delete, no edit, no control.
  frank.send({ t: "channelDelete", serverId: SERVER_X, id: ch.id });
  const del = await frank.next((m) => m.t === "error");
  assert.equal(del.code, "NOT_CHANNEL_OWNER");
  assert.equal(del.message, "Only the channel's creator or the server owner can remove it.");
  frank.send({ t: "channelSave", serverId: SERVER_X, channel: { id: ch.id, name: "Mine now", items: ch.items } });
  assert.equal((await frank.next((m) => m.t === "error")).code, "NOT_CHANNEL_OWNER");
  frank.send({ t: "channelControl", serverId: SERVER_X, id: ch.id, action: "pause" });
  assert.equal((await frank.next((m) => m.t === "error")).code, "NOT_CHANNEL_OWNER");
  // Reorder stays open to every manager.
  frank.send({ t: "channelReorder", serverId: SERVER_X, ids: (await list(frank, SERVER_X)).channels.map((x) => x.id) });
  assert.equal((await channelsOf(frank)).t, "channels");

  // Carol edits her own; Alice (owner) pauses it from the manager and then removes it.
  carol.send({ t: "channelSave", serverId: SERVER_X, channel: { id: ch.id, name: "Carol TV 2", items: ch.items } });
  assert.ok((await channelsOf(carol)).channels.some((x) => x.name === "Carol TV 2"));
  alice.send({ t: "channelControl", serverId: SERVER_X, id: ch.id, action: "pause" });
  const paused = await channelsOf(alice);
  assert.equal(paused.channels.find((x) => x.id === ch.id).paused, true);
  alice.send({ t: "channelDelete", serverId: SERVER_X, id: ch.id });
  assert.ok(!(await channelsOf(alice)).channels.some((x) => x.id === ch.id));
  for (const c of [carol, alice, frank]) c.close();
});

test("in the room: the owner pauses and skips for everyone; a viewer's controls are refused", async () => {
  const { c: carol } = await authed(srv.url, CAROL);
  const made = await save(carol, SERVER_X, "Room test", 11, [12, 13]);
  const ch = made.channels.find((x) => x.name === "Room test");

  const { c: frank } = await authed(srv.url, FRANK);
  const fw = await join(frank, ch.roomKey, "Frank's laptop");
  assert.deepEqual(fw.channel, { id: ch.id, name: "Room test", canControl: false, paused: false });
  const sched0 = await frank.waitFor((m) => m.t === "schedule");
  assert.equal(sched0.key, ch.roomKey);
  assert.equal(sched0.paused, false);
  assert.equal(sched0.items[0].ratingKey, "11");
  assert.ok(sched0.items.length > 3, "the list goes on past one pass");

  const { c: alice } = await authed(srv.url, ALICE);
  const aw = await join(alice, ch.roomKey, "Alice's TV");
  assert.equal(aw.channel.canControl, true);

  // A viewer without rights: refused with a notify, nothing changes.
  frank.send({ t: "control", action: "pause" });
  const refused = await frank.next((m) => m.t === "notify");
  assert.match(refused.text, /live channel/);
  const still = await syncWhere(frank, () => true);
  assert.equal(still.state.playing, true);

  // The owner pauses: Frank's next sync is paused, and the position stays put.
  const lastV = alice.msgs.filter((m) => m.t === "sync").pop().stateV;
  alice.send({ t: "control", action: "pause", baseV: lastV });
  const p1 = await syncWhere(frank, (s) => s.playing === false);
  const sp = await frank.waitFor((m) => m.t === "schedule" && m.paused === true); // sent right behind the sync
  assert.equal(sp.paused, true);
  const p2 = await syncWhere(frank, () => true, 2500);
  assert.equal(p2.state.posMs, p1.state.posMs, "frozen while paused");
  assert.ok(!frank.msgs.some((m) => m.t === "control"), "no control frame is relayed");

  // Seek is still refused, even for the owner.
  alice.send({ t: "control", action: "seek", posMs: 1000 });
  assert.match((await alice.next((m) => m.t === "notify")).text, /can't seek/);

  // Skip: Frank moves to the next item, still paused.
  await new Promise((r) => setTimeout(r, 400)); // control cooldown
  alice.send({ t: "control", action: "skip" });
  const s1 = await syncWhere(frank, (s) => s.media?.ratingKey === "12");
  assert.deepEqual([s1.state.posMs, s1.state.playing], [0, false]);
  // Play resumes from 0 of the new item.
  await new Promise((r) => setTimeout(r, 400));
  alice.send({ t: "control", action: "play" });
  const pl = await syncWhere(frank, (s) => s.playing === true);
  assert.equal(pl.state.media.ratingKey, "12");
  assert.ok(pl.state.posMs < 2000);

  // channelSchedule on request, for anyone who can see the room.
  frank.send({ t: "channelSchedule", key: ch.roomKey });
  const asked = await frank.next((m) => m.t === "schedule" || m.t === "error");
  assert.equal(asked.t, "schedule");
  assert.equal(asked.items[0].ratingKey, "12");
  frank.send({ t: "channelSchedule", key: "NOPE00" });
  assert.equal((await frank.next((m) => m.t === "error")).code, "NO_CHANNEL");

  // Carol (creator, shared) can control it from the room too.
  await join(carol, ch.roomKey, "Carol's phone");
  carol.send({ t: "control", action: "skip" });
  await syncWhere(frank, (s) => s.media?.ratingKey === "13");

  for (const c of [carol, alice, frank]) c.close();
});

test("skip in a people's room is not relayed to the host", async () => {
  const { c: host } = await authed(srv.url, ALICE);
  host.send({ t: "hello", role: "host", serverId: SERVER_X, name: "Host" });
  const w = await host.waitFor((m) => m.t === "welcome" && m.role === "host");
  host.send({ t: "state", source: { serverId: SERVER_X }, media: { ratingKey: "5", type: "movie", title: "M" }, playing: true, posMs: 0, durMs: 600000 });
  const { c: viewer } = await authed(srv.url, FRANK);
  await join(viewer, w.key, "V");
  viewer.send({ t: "control", action: "skip" });
  viewer.send({ t: "notify", text: "marker", ttlMs: 1000 });
  await host.waitFor((m) => m.t === "notify" && m.text === "marker");
  assert.ok(!host.msgs.some((m) => m.t === "control"));
  host.close();
  viewer.close();
});

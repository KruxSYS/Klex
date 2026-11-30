"use strict";

/**
 * Channels on several Plex servers with CHANNEL_MANAGERS=owner: an owner of two servers still
 * manages both; a shared server is listed with canManage:false and refuses channel messages.
 */

const test = require("node:test");
const assert = require("node:assert");
const { SERVER_X, SERVER_Y, SERVER_Z } = require("./helpers/plexmock");
const { useServer, authed, save, list, DAVE, ERIN, ALICE, CAROL, FRANK } = require("./helpers/multiserver");

const srv = useServer("owner");

test("owner mode: an owner of two servers creates channels on each", async () => {
  const { c, auth } = await authed(srv.url, ERIN);
  assert.ok(auth.servers.every((s) => s.owned && s.canManage));
  assert.equal((await save(c, SERVER_X, "Erin X", 1)).t, "channels");
  assert.equal((await save(c, SERVER_Z, "Erin Z", 2)).t, "channels");
  c.close();
});

test("owner mode: the shared server is listed, not manageable, and refuses channels", async () => {
  const { c, auth } = await authed(srv.url, DAVE);
  assert.deepEqual(
    auth.servers.map((s) => [s.serverId, s.owned, s.canManage]),
    [
      [SERVER_X, true, true],
      [SERVER_Y, false, false],
    ]
  );
  assert.equal((await save(c, SERVER_X, "Dave X", 3)).t, "channels");
  const onY = await save(c, SERVER_Y, "Dave Y", 4);
  assert.equal(onY.t, "error");
  assert.equal(onY.code, "NOT_MANAGER");
  assert.match(onY.message, /owner/);
  c.close();
});

test("owner mode: shared users can neither make nor remove, edit or control channels", async () => {
  const { c: alice } = await authed(srv.url, ALICE);
  const made = await save(alice, SERVER_X, "Alice owner-mode", 7);
  const ch = made.channels.find((x) => x.name === "Alice owner-mode");
  assert.equal(ch.canAdmin, true);
  for (const token of [CAROL, FRANK]) {
    const { c } = await authed(srv.url, token);
    assert.equal((await save(c, SERVER_X, "Nope", 8)).code, "NOT_MANAGER");
    for (const msg of [
      { t: "channelDelete", serverId: SERVER_X, id: ch.id },
      { t: "channelSave", serverId: SERVER_X, channel: { id: ch.id, name: "Nope", items: ch.items } },
      { t: "channelControl", serverId: SERVER_X, id: ch.id, action: "pause" },
    ]) {
      c.send(msg);
      assert.equal((await c.next((m) => m.t === "error")).code, "NOT_MANAGER", msg.t);
    }
    // In the room, too, they are only viewers.
    c.send({ t: "hello", role: "client", key: ch.roomKey, name: "viewer" });
    const w = await c.waitFor((m) => m.t === "welcome" && m.role === "client");
    assert.equal(w.channel.canControl, false);
    c.close();
  }
  assert.equal((await list(alice, SERVER_X)).channels.find((x) => x.id === ch.id).paused, false);
  alice.close();
});

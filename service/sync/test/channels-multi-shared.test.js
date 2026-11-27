"use strict";

/**
 * Channels on several Plex servers, with the shipped default CHANNEL_MANAGERS (shared):
 * an owner of two servers manages both; a user a server is shared with manages it too.
 */

const test = require("node:test");
const assert = require("node:assert");
const { SERVER_X, SERVER_Y, SERVER_Z } = require("./helpers/plexmock");
const { useServer, authed, save, list, DAVE, ERIN, CAROL } = require("./helpers/multiserver");

const srv = useServer(undefined);

test("the shipped default is shared", () => {
  // Required after the server started: config reads the environment once, at first require.
  assert.equal(require("../src/config").config.CHANNEL_MANAGERS, "shared");
});

test("an owner of two servers sees both, de-duplicated, and creates channels on each", async () => {
  const { c, auth } = await authed(srv.url, ERIN);
  assert.equal(auth.ok, true);
  assert.deepEqual(
    auth.servers.map((s) => [s.serverId, s.owned, s.canManage]),
    // Owned first, then by name: "Erin 4K" before "Erin Main"; Z's duplicate row is merged.
    [
      [SERVER_Z, true, true],
      [SERVER_X, true, true],
    ]
  );

  const onX = await save(c, SERVER_X, "Erin X", 1);
  assert.equal(onX.t, "channels", JSON.stringify(onX));
  const onZ = await save(c, SERVER_Z, "Erin Z", 2);
  assert.equal(onZ.t, "channels", JSON.stringify(onZ));

  assert.deepEqual((await list(c, SERVER_X)).channels.map((ch) => ch.name), ["Erin X"]);
  assert.deepEqual((await list(c, SERVER_Z)).channels.map((ch) => ch.name), ["Erin Z"]);
  c.close();
});

test("an owner of one server with another shared manages both", async () => {
  const { c, auth } = await authed(srv.url, DAVE);
  assert.deepEqual(
    auth.servers.map((s) => [s.serverId, s.owned, s.canManage]),
    [
      [SERVER_X, true, true],
      [SERVER_Y, false, true],
    ]
  );
  assert.equal((await save(c, SERVER_X, "Dave X", 3)).t, "channels");
  const onY = await save(c, SERVER_Y, "Dave Y", 4);
  assert.equal(onY.t, "channels", JSON.stringify(onY));
  c.close();
});

test("a shared-only user manages the shared server", async () => {
  const { c, auth } = await authed(srv.url, CAROL);
  assert.deepEqual(auth.servers.map((s) => s.canManage), [true]);
  const r = await list(c, SERVER_X);
  assert.equal(r.t, "channels");
  c.close();
});

"use strict";

/**
 * Channels on several Plex servers with CHANNEL_MANAGERS=owner: an owner of two servers still
 * manages both; a shared server is listed with canManage:false and refuses channel messages.
 */

const test = require("node:test");
const assert = require("node:assert");
const { SERVER_X, SERVER_Y, SERVER_Z } = require("./helpers/plexmock");
const { useServer, authed, save, DAVE, ERIN } = require("./helpers/multiserver");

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

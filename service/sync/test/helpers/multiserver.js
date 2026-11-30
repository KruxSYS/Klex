"use strict";

/**
 * Shared set-up for the "channels on several Plex servers" tests: a real sync server in-process with
 * plex.tv mocked, started with the given CHANNEL_MANAGERS. Each test file runs in its own process
 * (node --test), so the frozen config can differ per file.
 */

const test = require("node:test");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const { startPlexMock } = require("./plexmock");
const { connectAuthed } = require("./client");

const DAVE = "dave-token-00004";
const ERIN = "erin-token-00005";
const CAROL = "carol-token-0003";
const ALICE = "alice-token-0001";
const FRANK = "frank-token-0006";

const ITEM = (rk, min = 22) => ({ ratingKey: String(rk), type: "episode", title: `Episode ${rk}`, grandparentTitle: "A Show", parentIndex: 1, index: rk, durationMs: min * 60000 });

/** @param {"owner"|"shared"|undefined} managers undefined = the shipped default */
function useServer(managers) {
  const ctx = { url: null };
  let mock;
  let app;
  test.before(async () => {
    mock = await startPlexMock();
    const env = {
      KLEX_TEST_MODE: "1",
      PLEX_TV_BASE_URL: mock.url,
      LOG_LEVEL: "quiet",
      DATA_DIR: fs.mkdtempSync(path.join(os.tmpdir(), "klex-multi-")),
      AUTH_RATE_PER_MIN: "1000",
      CONN_RATE_PER_MIN: "1000",
      MAX_CONNS_PER_IP: "100",
    };
    if (managers) env.CHANNEL_MANAGERS = managers;
    else delete process.env.CHANNEL_MANAGERS;
    Object.assign(process.env, env);
    app = await require("../../src/index").start({ port: 0 });
    ctx.url = `ws://127.0.0.1:${app.port}`;
  });
  test.after(async () => {
    await app?.close();
    await mock?.close();
  });
  return ctx;
}

/** Auth as `token`; resolves with the client and its auth reply. */
async function authed(url, token) {
  const c = await connectAuthed(url, token);
  const auth = c.msgs.find((m) => m.t === "auth");
  return { c, auth };
}

/** channelSave on `serverId`; resolves with the `channels` reply or the `error`. */
async function save(c, serverId, name, rk, extra = []) {
  c.send({ t: "channelSave", serverId, channel: { name, group: "Test", items: [ITEM(rk), ...extra.map((x) => ITEM(x))] } });
  return c.next((m) => m.t === "error" || (m.t === "channels" && m.serverId === serverId));
}

async function list(c, serverId) {
  c.send({ t: "channelList", serverId });
  return c.next((m) => m.t === "error" || (m.t === "channels" && m.serverId === serverId));
}

module.exports = { useServer, authed, save, list, ITEM, DAVE, ERIN, CAROL, ALICE, FRANK };

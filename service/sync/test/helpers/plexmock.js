"use strict";

/**
 * A stand-in for plex.tv's /api/v2/user and /api/v2/resources, for tests and the mock stack only.
 * Fixtures are fake: three accounts, two servers, made-up ids.
 *
 *   alice  owns X                 bob  owns Y
 *   carol  has X shared with her
 *   dave   owns X, has Y shared   erin owns X and Z (Z listed twice, once by machineIdentifier only)
 *   frank  has X shared with him (a second shared user, for the channel-rights tests)
 *   (anything else: 401)
 */

const http = require("node:http");

const SERVER_X = "0000000000000000000000000000000000000a01";
const SERVER_Y = "0000000000000000000000000000000000000b02";
const SERVER_Z = "0000000000000000000000000000000000000c03";

const ACCOUNTS = {
  "alice-token-0001": { id: 1001, title: "Alice", servers: [{ id: SERVER_X, name: "Alice's Plex", owned: true }] },
  "bob-token-000002": { id: 1002, title: "Bob", servers: [{ id: SERVER_Y, name: "Bob's Plex", owned: true }] },
  "carol-token-0003": { id: 1003, title: "Carol", servers: [{ id: SERVER_X, name: "Alice's Plex", owned: false }] },
  "frank-token-0006": { id: 1006, title: "Frank", servers: [{ id: SERVER_X, name: "Alice's Plex", owned: false }] },
  "dave-token-00004": {
    id: 1004,
    servers: [
      { id: SERVER_X, name: "Dave's Plex", owned: true },
      { id: SERVER_Y, name: "Bob's Plex", owned: false },
    ],
  },
  "erin-token-00005": {
    id: 1005,
    servers: [
      { id: SERVER_X, name: "Erin Main", owned: true },
      { id: SERVER_Z, name: "Erin 4K", owned: true },
      // The same server again, as plex.tv can list a device twice; this row has only machineIdentifier.
      { id: SERVER_Z, name: "Erin 4K", owned: true, idField: "machineIdentifier" },
    ],
  },
};

function handler(accounts) {
  return (req, res) => {
    const token = req.headers["x-plex-token"];
    const acct = accounts[token];
    const url = new URL(req.url, "http://mock");
    res.setHeader("content-type", "application/json");
    if (!acct) {
      res.statusCode = 401;
      return res.end(JSON.stringify({ errors: [{ code: 1001, message: "User could not be authenticated" }] }));
    }
    if (url.pathname === "/api/v2/user") {
      return res.end(JSON.stringify({ id: acct.id, uuid: `uuid-${acct.id}`, username: `user${acct.id}`, ...(acct.title ? { title: acct.title } : {}) }));
    }
    if (url.pathname === "/api/v2/resources") {
      const list = acct.servers.map((s) => ({
        name: s.name,
        product: "Plex Media Server",
        provides: "server",
        [s.idField || "clientIdentifier"]: s.id,
        owned: s.owned,
        accessToken: "per-server-token-not-used",
        connections: [{ uri: "https://example.invalid:32400", local: false }],
      }));
      // A player device, which must be ignored.
      list.push({ name: "Phone", provides: "player,pubsub-player", clientIdentifier: "phone-1", owned: true });
      return res.end(JSON.stringify(list));
    }
    res.statusCode = 404;
    res.end("{}");
  };
}

/** @returns {Promise<{url: string, close: () => Promise<void>, hits: () => number}>} */
function startPlexMock({ port = 0, accounts = ACCOUNTS } = {}) {
  let hits = 0;
  const h = handler(accounts);
  const server = http.createServer((req, res) => {
    hits += 1;
    h(req, res);
  });
  return new Promise((resolve) =>
    server.listen(port, "127.0.0.1", () =>
      resolve({
        url: `http://127.0.0.1:${server.address().port}`,
        close: () => new Promise((r) => server.close(() => r())),
        hits: () => hits,
      })
    )
  );
}

module.exports = { startPlexMock, ACCOUNTS, SERVER_X, SERVER_Y, SERVER_Z };

// `node test/helpers/plexmock.js` runs it standalone (the compose.mock.yaml stack does this).
if (require.main === module) {
  const port = Number(process.env.PORT || 8790);
  const server = http.createServer(handler(ACCOUNTS));
  server.listen(port, "0.0.0.0", () => console.log(`[plexmock] listening on :${port}`));
}

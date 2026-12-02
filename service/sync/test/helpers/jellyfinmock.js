"use strict";

/**
 * A stand-in for Jellyfin servers' /System/Info and /Users/Me, for tests only. The sync server reaches
 * it on 127.0.0.1, which the Jellyfin check allows only with KLEX_TEST_MODE=1. Fixtures are fake.
 *
 *   {url}            server A ("Ada's Jellyfin")      {url}/b         server B ("Ben's Jellyfin")
 *   {url}/redirect   answers 302                       {url}/huge      a 100 KB reply
 *   {url}/notjf      200 without an Id                 {url}/slow      never answers
 *
 *   jf-admin-token-0001  administrator "Ada"     jf-user-token-00002  user "Ben" (not an administrator)
 *   (anything else, or a legacy X-Emby-Token header: 401)
 */

const http = require("node:http");

const ID_A = "00000000000000000000000000000a01";
const ID_B = "00000000000000000000000000000b02";

const USERS = {
  "jf-admin-token-0001": { Id: "000000000000000000000000000000a1", Name: "Ada", Policy: { IsAdministrator: true } },
  "jf-user-token-00002": { Id: "000000000000000000000000000000b2", Name: "Ben", Policy: { IsAdministrator: false } },
};

function tokenOf(req) {
  const m = /^MediaBrowser\s.*Token="([^"]+)"/.exec(req.headers.authorization || "");
  return m ? m[1] : null;
}

function startJellyfinMock() {
  const seen = []; // every request's path and Authorization header (to check what the sync server sends)
  const server = http.createServer((req, res) => {
    seen.push({ path: req.url, authorization: req.headers.authorization || null, emby: req.headers["x-emby-token"] || null });
    const json = (status, body) => {
      const text = JSON.stringify(body);
      res.writeHead(status, { "Content-Type": "application/json" });
      res.end(text);
    };
    let path = req.url.split("?")[0];
    let serverId = ID_A;
    let serverName = "Ada's Jellyfin";
    if (path.startsWith("/redirect/")) {
      res.writeHead(302, { Location: "/System/Info" });
      return res.end();
    }
    if (path.startsWith("/slow/")) return; // never answers
    if (path.startsWith("/huge/")) {
      const big = { Id: ID_A, ServerName: "x".repeat(100 * 1024) };
      return json(200, big);
    }
    if (path.startsWith("/notjf/")) return json(200, { hello: "world" });
    if (path.startsWith("/b/")) {
      path = path.slice(2);
      serverId = ID_B;
      serverName = "Ben's Jellyfin";
    }
    const user = USERS[tokenOf(req)];
    if (!user) return json(401, { error: "Unauthorized" });
    if (path === "/System/Info") return json(200, { Id: serverId, ServerName: serverName, Version: "10.11.11" });
    if (path === "/Users/Me") return json(200, { ...user, ServerId: serverId });
    return json(404, {});
  });
  return new Promise((resolve) => {
    server.listen(0, "127.0.0.1", () => {
      const { port } = server.address();
      resolve({
        url: `http://127.0.0.1:${port}`,
        port,
        seen,
        close: () =>
          new Promise((r) => {
            server.closeAllConnections?.();
            server.close(() => r());
          }),
      });
    });
  });
}

module.exports = { startJellyfinMock, ID_A, ID_B, USERS };

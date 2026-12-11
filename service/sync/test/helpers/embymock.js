"use strict";

/**
 * A stand-in for an Emby server's /emby/System/Info, /emby/Sessions?DeviceId= and /emby/Users/{id}, for
 * tests only (127.0.0.1, allowed only with KLEX_TEST_MODE=1). Fixtures are fake. The API answers only
 * under /emby and only to `X-Emby-Token`, as the real one is called by Klex.
 *
 *   {url}            server E ("Eve's Emby")           {url}/redirect   answers 302
 *   {url}/huge       a 100 KB /System/Info             {url}/slow       never answers
 *
 *   emby-admin-token-01  administrator "Eve", device dev-eve
 *   emby-user-token-002  user "Finn", device dev-finn
 *   (anything else, a revoked token, or a MediaBrowser/query token: 401)
 */

const http = require("node:http");

const EMBY_ID = "00000000000000000000000000000e05";
const USERS = {
  "emby-admin-token-01": { Id: "000000000000000000000000000000e1", Name: "Eve", Policy: { IsAdministrator: true }, device: "dev-eve" },
  "emby-user-token-002": { Id: "000000000000000000000000000000f2", Name: "Finn", Policy: { IsAdministrator: false }, device: "dev-finn" },
};

function startEmbyMock() {
  const seen = [];
  const revoked = new Set();
  const server = http.createServer((req, res) => {
    seen.push({ path: req.url, token: req.headers["x-emby-token"] || null, authorization: req.headers.authorization || null });
    const json = (status, body) => {
      res.writeHead(status, { "Content-Type": "application/json" });
      res.end(JSON.stringify(body));
    };
    const u = new URL(req.url, "http://x");
    let path = u.pathname;
    if (path.startsWith("/redirect/")) {
      res.writeHead(302, { Location: "/emby/System/Info" });
      return res.end();
    }
    if (path.startsWith("/slow/")) return;
    if (path.startsWith("/huge/")) return json(200, { Id: EMBY_ID, ServerName: "x".repeat(100 * 1024) });
    if (!path.startsWith("/emby/")) return json(404, {});
    path = path.slice(5);
    const token = req.headers["x-emby-token"];
    const user = !revoked.has(token) && USERS[token];
    if (!user) return json(401, {});
    if (path === "/System/Info") return json(200, { Id: EMBY_ID, ServerName: "Eve's Emby", Version: "4.10.3.0" });
    if (path === "/Sessions") {
      const device = u.searchParams.get("DeviceId");
      // An administrator sees every user's sessions; anyone else only their own.
      const visible = Object.values(USERS).filter((x) => user.Policy.IsAdministrator || x === user);
      return json(200, visible.filter((x) => !device || x.device === device).map((x) => ({ DeviceId: x.device, UserId: x.Id, UserName: x.Name })));
    }
    const m = /^\/Users\/([0-9a-f]{32})$/.exec(path);
    if (m) {
      const found = Object.values(USERS).find((x) => x.Id === m[1]);
      return found ? json(200, { Id: found.Id, Name: found.Name, Policy: found.Policy }) : json(404, {});
    }
    return json(404, {});
  });
  return new Promise((resolve) => {
    server.listen(0, "127.0.0.1", () => {
      const { port } = server.address();
      resolve({
        url: `http://127.0.0.1:${port}`,
        port,
        seen,
        revoke: (t) => revoked.add(t),
        close: () =>
          new Promise((r) => {
            server.closeAllConnections?.();
            server.close(() => r());
          }),
      });
    });
  });
}

module.exports = { startEmbyMock, EMBY_ID, USERS };

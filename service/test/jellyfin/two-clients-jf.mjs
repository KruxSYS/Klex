// TEST ONLY: the Jellyfin side of the watch-party check. A scripted viewer signs in to the sync server
// with a Jellyfin token, finds a room hosted on that Jellyfin server (e.g. by the TV emulator), joins it
// and follows its state for a while; a Plex peer (the mock's alice) checks it can't see that room.
//
//   node service/test/jellyfin/two-clients-jf.mjs <ws-url> <jellyfin-url> [plex-token]
//   e.g. node service/test/jellyfin/two-clients-jf.mjs ws://127.0.0.1:8766/ http://dind:8096 alice-token-0001
import WebSocket from "../../sync/node_modules/ws/wrapper.mjs";

const [wsUrl, jfUrl, plexToken] = process.argv.slice(2);
if (!wsUrl || !jfUrl) {
  console.error("usage: two-clients-jf.mjs <ws-url> <jellyfin-url> [plex-token]");
  process.exit(2);
}
const HDR = 'MediaBrowser Client="Klex rig", Device="two-clients", DeviceId="klex-rig-two-clients", Version="1.0"';
const login = await fetch(`${jfUrl}/Users/AuthenticateByName`, {
  method: "POST",
  headers: { Authorization: HDR, "Content-Type": "application/json" },
  body: JSON.stringify({ Username: process.env.JF_VIEWER_USER || "viewer", Pw: process.env.JF_VIEWER_PASSWORD || "viewer-pass-123" }),
}).then((r) => r.json());

function client(authFrame) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(wsUrl);
    const msgs = [];
    const waiters = [];
    ws.on("message", (d) => {
      const m = JSON.parse(d.toString());
      msgs.push(m);
      for (const w of [...waiters]) if (w.pred(m)) { waiters.splice(waiters.indexOf(w), 1); w.resolve(m); }
    });
    const c = {
      ws, msgs,
      send: (o) => ws.send(JSON.stringify(o)),
      wait: (pred, ms = 8000) => msgs.find(pred) ? Promise.resolve(msgs.find(pred)) :
        new Promise((res, rej) => { waiters.push({ pred, resolve: res }); setTimeout(() => rej(new Error("timeout")), ms); }),
      next: (pred, ms = 8000) => new Promise((res, rej) => { waiters.push({ pred, resolve: res }); setTimeout(() => rej(new Error("timeout")), ms); }),
    };
    ws.on("open", async () => {
      c.send(authFrame);
      resolve(c);
    });
    ws.on("error", reject);
  });
}

let failures = 0;
const check = (ok, label) => { console.log(`${ok ? "ok  " : "FAIL"} ${label}`); if (!ok) failures++; };

const viewer = await client({ t: "auth", kind: "jellyfin", url: jfUrl, token: login.AccessToken });
const auth = await viewer.wait((m) => m.t === "auth");
check(auth.ok, `Jellyfin auth ok: servers ${JSON.stringify(auth.servers?.map((s) => ({ ...s, serverId: s.serverId.slice(0, 7) + "…" })))}`);
const jfServer = auth.servers?.[0]?.serverId;

viewer.send({ t: "listHosts" });
const hosts = await viewer.next((m) => m.t === "hosts");
const room = hosts.hosts.find((h) => h.serverId === jfServer);
check(!!room, `a room on the Jellyfin server is listed (${hosts.hosts.length} room(s); host "${room?.hostName}")`);
if (!room) process.exit(1);

viewer.send({ t: "hello", role: "client", name: "Scripted viewer", key: room.key });
const welcome = await viewer.wait((m) => m.t === "welcome" && m.role === "client");
check(welcome.key === room.key, `joined room ${room.key}`);
const seen = [];
const until = Date.now() + 12000;
while (Date.now() < until) {
  const s = await viewer.next((m) => m.t === "sync", 5000).catch(() => null);
  // Report like a real follower (at the host's position, well buffered), so host pacing doesn't pause for us.
  if (s?.state) viewer.send({ t: "clientState", posMs: s.state.posMs, bufferedMs: 30000, playing: !!s.state.playing, playbackState: s.state.playing ? "playing" : "paused" });
  if (s?.state?.media) seen.push({ rk: s.state.media.ratingKey, pos: s.state.posMs, playing: s.state.playing, backend: s.state.media.backend });
}
const last = seen.at(-1);
check(seen.length > 3, `followed ${seen.length} sync ticks`);
check(!!last?.rk && /^[0-9a-f]{32}$/.test(last.rk), `host media is a Jellyfin item id (${last?.rk?.slice(0, 8)}…, backend=${last?.backend})`);
check(seen.length > 1 && seen.at(-1).pos > seen[0].pos + 5000, `position advances (${seen[0]?.pos} → ${last?.pos} ms, playing=${last?.playing})`);

if (plexToken) {
  const plex = await client({ t: "auth", token: plexToken });
  const pa = await plex.wait((m) => m.t === "auth");
  check(pa.ok, "Plex peer signs in (old-style auth)");
  plex.send({ t: "listHosts" });
  const ph = await plex.next((m) => m.t === "hosts");
  check(!ph.hosts.some((h) => h.key === room.key), "the Plex peer does not see the Jellyfin room");
  plex.send({ t: "hello", role: "client", name: "Plex peer", key: room.key });
  const e = await plex.wait((m) => m.t === "error");
  check(e.code === "NO_ACCESS", `the Plex peer can't join it (${e.code})`);
  plex.ws.close();
}
viewer.ws.close();
console.log(failures ? `\n${failures} check(s) failed` : "\nall checks passed");
process.exit(failures ? 1 : 0);

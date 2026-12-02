// TEST ONLY: exercises every Jellyfin endpoint Klex uses against the rig, with the only auth form
// that works on 10.10, 10.11 and 12.x (Authorization: MediaBrowser … Token="…"), and checks the A–Z
// count (NameLessThan). With a second argument it saves each JSON reply there (raw, unsanitised: they
// are turned into the app's fixtures by sanitize-fixtures.mjs — never commit the raw dump).
//
//   node service/test/jellyfin/probe.mjs http://dind:8096 [/tmp/jf-dump]
import { mkdirSync, writeFileSync } from "node:fs";

const BASE = (process.argv[2] || "http://dind:8096").replace(/\/+$/, "");
const DUMP = process.argv[3] || null;
const USER = process.env.JF_ADMIN_USER || "klexadmin";
const PW = process.env.JF_ADMIN_PASSWORD || "admin-pass-123";
const HDR = 'MediaBrowser Client="Klex", Device="probe", DeviceId="klex-probe-0001", Version="2.5.0"';
let token = null;
let failures = 0;

if (DUMP) mkdirSync(DUMP, { recursive: true });

async function call(method, path, body, { raw = false, auth = true } = {}) {
  const headers = { Authorization: auth && token ? `${HDR}, Token="${token}"` : HDR };
  if (body !== undefined) headers["Content-Type"] = "application/json";
  const res = await fetch(BASE + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body), redirect: "manual" });
  if (raw) return res;
  const text = await res.text();
  if (!res.ok) throw new Error(`${method} ${path} -> HTTP ${res.status} ${text.slice(0, 160)}`);
  return text ? JSON.parse(text) : null;
}

function save(name, json) {
  if (DUMP) writeFileSync(`${DUMP}/${name}.json`, JSON.stringify(json, null, 2));
}

async function check(label, fn) {
  try {
    const out = await fn();
    console.log(`ok   ${label}${out ? ` — ${out}` : ""}`);
  } catch (e) {
    failures++;
    console.log(`FAIL ${label} — ${e.message}`);
  }
}

const pub = await call("GET", "/System/Info/Public", undefined, { auth: false });
save("system-info-public", pub);
console.log(`Jellyfin ${pub.Version} "${pub.ServerName}"`);

const auth = await call("POST", "/Users/AuthenticateByName", { Username: USER, Pw: PW });
save("authenticate-by-name", auth);
token = auth.AccessToken;
const uid = auth.User.Id;

await check("legacy X-Emby-Token header (informational)", async () => {
  const r = await fetch(`${BASE}/Users/Me`, { headers: { "X-Emby-Token": token } });
  return `HTTP ${r.status}`;
});
await check("GET /Users/Me", async () => { const me = await call("GET", "/Users/Me"); save("users-me", me); return `${me.Name} admin=${me.Policy?.IsAdministrator}`; });
await check("GET /Users/Me without token is 401", async () => {
  const r = await call("GET", "/Users/Me", undefined, { raw: true, auth: false });
  if (r.status !== 401) throw new Error(`HTTP ${r.status}`);
});
await check("GET /System/Info", async () => { const i = await call("GET", "/System/Info"); return `Id ${i.Id.length} chars`; });

await check("Quick Connect flow", async () => {
  const enabled = await call("GET", "/QuickConnect/Enabled");
  if (enabled !== true) throw new Error(`enabled=${enabled}`);
  const qc = await call("POST", "/QuickConnect/Initiate", undefined, { auth: false });
  save("quickconnect-initiate", qc);
  const before = await call("GET", `/QuickConnect/Connect?secret=${encodeURIComponent(qc.Secret)}`, undefined, { auth: false });
  if (before.Authenticated) throw new Error("authenticated before approval");
  await call("POST", `/QuickConnect/Authorize?code=${encodeURIComponent(qc.Code)}&userId=${uid}`);
  const after = await call("GET", `/QuickConnect/Connect?secret=${encodeURIComponent(qc.Secret)}`, undefined, { auth: false });
  if (!after.Authenticated) throw new Error("not authenticated after approval");
  const a = await call("POST", "/Users/AuthenticateWithQuickConnect", { Secret: qc.Secret }, { auth: false });
  save("authenticate-quickconnect", a);
  // ✅ A new sign-in from the same DeviceId revokes that device's previous token: carry on with the new one.
  const old = token;
  token = a.AccessToken;
  const stale = await fetch(`${BASE}/Users/Me`, { headers: { Authorization: `${HDR}, Token="${old}"` } });
  return `old token now HTTP ${stale.status}; code ${qc.Code.length} chars, token for ${a.User.Name}`;
});

let movies, shows, views;
await check("GET /UserViews", async () => {
  views = await call("GET", `/UserViews?userId=${uid}`);
  save("user-views", views);
  movies = views.Items.find((v) => v.CollectionType === "movies");
  shows = views.Items.find((v) => v.CollectionType === "tvshows");
  return views.Items.map((v) => `${v.Name}:${v.CollectionType}`).join(", ");
});

const FIELDS = "Fields=PrimaryImageAspectRatio,SortName,Overview,Genres,DateCreated,ProductionYear,ChildCount,RecursiveItemCount,MediaSources,MediaStreams,People,Chapters,Taglines,Studios,CommunityRating,CriticRating,OfficialRating,ParentId";
await check("Items paging (StartIndex/Limit, TotalRecordCount)", async () => {
  const p1 = await call("GET", `/Items?userId=${uid}&ParentId=${movies.Id}&Recursive=true&IncludeItemTypes=Movie&SortBy=SortName&SortOrder=Ascending&StartIndex=0&Limit=20&EnableTotalRecordCount=true&${FIELDS}`);
  const p2 = await call("GET", `/Items?userId=${uid}&ParentId=${movies.Id}&Recursive=true&IncludeItemTypes=Movie&SortBy=SortName&SortOrder=Ascending&StartIndex=20&Limit=20&EnableTotalRecordCount=true`);
  save("items-movies-page", p1);
  if (p1.Items.length !== 20 || p2.StartIndex !== 20) throw new Error(`len ${p1.Items.length} start ${p2.StartIndex}`);
  return `total ${p1.TotalRecordCount}, first "${p1.Items[0].Name}", #21 "${p2.Items[0].Name}"`;
});

await check("A–Z: NameLessThan count = index of the first title of the letter", async () => {
  const all = await call("GET", `/Items?userId=${uid}&ParentId=${movies.Id}&Recursive=true&IncludeItemTypes=Movie&SortBy=SortName&SortOrder=Ascending&Fields=SortName`);
  const bad = [];
  for (const L of ["B", "M", "T", "Z"]) {
    const c = await call("GET", `/Items?userId=${uid}&ParentId=${movies.Id}&Recursive=true&IncludeItemTypes=Movie&SortBy=SortName&SortOrder=Ascending&NameLessThan=${L}&Limit=0&EnableTotalRecordCount=true`);
    const at = all.Items[c.TotalRecordCount];
    const letter = (at?.SortName || at?.Name || "").charAt(0).toUpperCase();
    if (letter !== L) bad.push(`${L}->${c.TotalRecordCount}:${at?.Name}`);
  }
  if (bad.length) throw new Error(bad.join(" "));
  return "B, M, T, Z land on their letter";
});

await check("Filters, genres, sort", async () => {
  const unplayed = await call("GET", `/Items?userId=${uid}&ParentId=${movies.Id}&Recursive=true&IncludeItemTypes=Movie&Filters=IsUnplayed&Limit=0`);
  const resumable = await call("GET", `/Items?userId=${uid}&ParentId=${movies.Id}&Recursive=true&IncludeItemTypes=Movie&Filters=IsResumable&Limit=0`);
  const genres = await call("GET", `/Genres?userId=${uid}&ParentId=${movies.Id}`);
  const added = await call("GET", `/Items?userId=${uid}&ParentId=${movies.Id}&Recursive=true&IncludeItemTypes=Movie&SortBy=DateCreated&SortOrder=Descending&Limit=1`);
  return `unplayed ${unplayed.TotalRecordCount}, resumable ${resumable.TotalRecordCount}, genres ${genres.Items.length}, newest "${added.Items[0]?.Name}"`;
});

let series, seasons, episodes, movie, mkv;
await check("Series → Seasons → Episodes", async () => {
  const s = await call("GET", `/Items?userId=${uid}&ParentId=${shows.Id}&Recursive=true&IncludeItemTypes=Series&${FIELDS}`);
  series = s.Items[0];
  save("items-series", s);
  seasons = await call("GET", `/Shows/${series.Id}/Seasons?userId=${uid}&Fields=ChildCount,RecursiveItemCount`);
  save("show-seasons", seasons);
  episodes = await call("GET", `/Shows/${series.Id}/Episodes?userId=${uid}&seasonId=${seasons.Items[0].Id}&${FIELDS}`);
  save("show-episodes", episodes);
  return `${series.Name}: ${seasons.Items.length} seasons, S1 ${episodes.Items.length} episodes`;
});

await check("Item details (movie, series, episode)", async () => {
  const list = await call("GET", `/Items?userId=${uid}&ParentId=${movies.Id}&Recursive=true&IncludeItemTypes=Movie&SearchTerm=Test%20Pattern`);
  const one = list.Items.find((i) => i.Name.startsWith("Test Pattern One"));
  const two = list.Items.find((i) => i.Name.startsWith("Test Pattern Two"));
  movie = await call("GET", `/Items/${one.Id}?userId=${uid}`);
  mkv = await call("GET", `/Items/${two.Id}?userId=${uid}`);
  save("item-movie", movie);
  save("item-movie-mkv", mkv);
  save("item-series", await call("GET", `/Items/${series.Id}?userId=${uid}`));
  save("item-episode", await call("GET", `/Items/${episodes.Items[0].Id}?userId=${uid}`));
  const streams = mkv.MediaSources[0].MediaStreams.map((m) => `${m.Index}:${m.Type}:${m.Codec}${m.IsExternal ? ":ext" : ""}`);
  return `mkv streams ${streams.join(" ")}`;
});

await check("Search", async () => {
  const r = await call("GET", `/Items?userId=${uid}&searchTerm=Test&Recursive=true&IncludeItemTypes=Movie,Series,Episode&Limit=40`);
  save("search", r);
  return `${r.Items.length} results: ${[...new Set(r.Items.map((i) => i.Type))].join(",")}`;
});
await check("Similar", async () => { const r = await call("GET", `/Items/${movie.Id}/Similar?userId=${uid}&Limit=20`); return `${r.Items.length} items`; });
await check("Latest per library", async () => { const r = await call("GET", `/Items/Latest?userId=${uid}&ParentId=${movies.Id}&Limit=20`); save("items-latest", r); return `${r.length} items`; });

await check("Played / unplayed", async () => {
  const p = await call("POST", `/UserPlayedItems/${movie.Id}?userId=${uid}`);
  const after = await call("GET", `/Items/${movie.Id}?userId=${uid}`);
  await call("DELETE", `/UserPlayedItems/${movie.Id}?userId=${uid}`);
  const back = await call("GET", `/Items/${movie.Id}?userId=${uid}`);
  if (!after.UserData.Played || back.UserData.Played) throw new Error(`played ${after.UserData.Played} -> ${back.UserData.Played}`);
  return `Played true then false (${p ? "UserData reply" : "empty reply"})`;
});

function profile(maxBitrate) {
  return {
    Name: "Klex probe",
    MaxStreamingBitrate: maxBitrate,
    DirectPlayProfiles: [{ Type: "Video", Container: "mp4,mkv", VideoCodec: "h264", AudioCodec: "aac" }],
    TranscodingProfiles: [{ Type: "Video", Container: "ts", Protocol: "hls", VideoCodec: "h264", AudioCodec: "aac", Context: "Streaming", MaxAudioChannels: "6" }],
    SubtitleProfiles: [{ Format: "srt", Method: "External" }, { Format: "vtt", Method: "External" }, { Format: "subrip", Method: "External" }, { Format: "pgssub", Method: "Encode" }],
    CodecProfiles: [],
    ContainerProfiles: [],
  };
}
let psid = null;
await check("PlaybackInfo: H.264 mp4 direct plays", async () => {
  const r = await call("POST", `/Items/${movie.Id}/PlaybackInfo?userId=${uid}`, { UserId: uid, DeviceProfile: profile(120000000), MaxStreamingBitrate: 120000000, AutoOpenLiveStream: false });
  save("playbackinfo-direct", r);
  const ms = r.MediaSources[0];
  if (!ms.SupportsDirectPlay) throw new Error("no direct play");
  const head = await call("GET", `/Videos/${movie.Id}/stream?static=true&MediaSourceId=${ms.Id}`, undefined, { raw: true });
  return `SupportsDirectPlay, static stream HTTP ${head.status} ${head.headers.get("content-type")}`;
});
await check("PlaybackInfo: HEVC mkv transcodes (HLS), token in URL", async () => {
  const r = await call("POST", `/Items/${mkv.Id}/PlaybackInfo?userId=${uid}`, { UserId: uid, DeviceProfile: profile(4000000), MaxStreamingBitrate: 4000000, AutoOpenLiveStream: false, AudioStreamIndex: 1, SubtitleStreamIndex: 2 });
  save("playbackinfo-transcode", r);
  const ms = r.MediaSources[0];
  psid = r.PlaySessionId;
  if (!ms.TranscodingUrl) throw new Error("no TranscodingUrl");
  const u = new URL(BASE + ms.TranscodingUrl);
  const keys = [...u.searchParams.keys()];
  const tokenKey = keys.find((k) => k.toLowerCase() === "api_key" || k === "ApiKey");
  // Strip the token and fetch with the header instead, as the app does.
  if (tokenKey) u.searchParams.delete(tokenKey);
  const m3u8 = await call("GET", u.pathname + u.search, undefined, { raw: true });
  const body = await m3u8.text();
  const subs = ms.MediaStreams.filter((s) => s.Type === "Subtitle").map((s) => `${s.Index}:${s.DeliveryMethod}:${s.DeliveryUrl ? "url" : "-"}`);
  return `${u.pathname}, token param "${tokenKey}", header-only master HTTP ${m3u8.status} (${body.split("\n").length} lines), subs ${subs.join(" ")}`;
});
await check("Sessions/Playing → Progress → Stopped, resume saved", async () => {
  const id = episodes.Items[1].Id;
  const ticks = 30_000 * 10_000;
  await call("POST", "/Sessions/Playing", { ItemId: id, PlaySessionId: "probe-session", PositionTicks: 0, CanSeek: true, PlayMethod: "DirectPlay" });
  await call("POST", "/Sessions/Playing/Progress", { ItemId: id, PlaySessionId: "probe-session", PositionTicks: ticks, IsPaused: true, EventName: "pause" });
  await call("POST", "/Sessions/Playing/Stopped", { ItemId: id, PlaySessionId: "probe-session", PositionTicks: ticks });
  const it = await call("GET", `/Items/${id}?userId=${uid}`);
  const resume = await call("GET", `/UserItems/Resume?userId=${uid}&MediaTypes=Video`);
  save("user-items-resume", resume);
  const nextUp = await call("GET", `/Shows/NextUp?userId=${uid}`);
  save("shows-nextup", nextUp);
  if (it.UserData.PlaybackPositionTicks !== ticks) throw new Error(`position ${it.UserData.PlaybackPositionTicks}`);
  return `PlaybackPositionTicks ${it.UserData.PlaybackPositionTicks}, resume ${resume.Items.length}, next up ${nextUp.Items.length}`;
});
await check("DELETE /Videos/ActiveEncodings", async () => {
  const r = await call("DELETE", `/Videos/ActiveEncodings?deviceId=klex-probe-0001&playSessionId=${psid}`, undefined, { raw: true });
  return `HTTP ${r.status}`;
});
await check("MediaSegments", async () => {
  const r = await call("GET", `/MediaSegments/${episodes.Items[0].Id}?includeSegmentTypes=Intro&includeSegmentTypes=Outro`);
  return `${r.Items.length} segments (stock server has no detector)`;
});
await check("Person search (PersonIds)", async () => {
  const p = await call("GET", `/Persons?userId=${uid}&Limit=5`);
  return `${p.Items.length} people known (generated media has none)`;
});
await check("Images: Primary with fillWidth (header auth, no token in URL)", async () => {
  const r = await call("GET", `/Items/${movie.Id}/Images/Primary?fillWidth=300&quality=90`, undefined, { raw: true });
  return `HTTP ${r.status} ${r.headers.get("content-type") || ""}`;
});

console.log(failures ? `\n${failures} check(s) failed` : "\nall checks passed");
process.exit(failures ? 1 : 0);

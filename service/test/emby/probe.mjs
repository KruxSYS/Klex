// TEST ONLY: checks every Emby endpoint Klex uses, the way Klex calls it (the token in the
// X-Emby-Token header only, never in a URL), against the rig. Run it for each pinned Emby version:
//
//   node service/test/emby/probe.mjs http://dind:8097            # emby/embyserver:4.10.3.0
//   node service/test/emby/probe.mjs http://dind:8095            # EMBY_IMAGE=…:4.9.5.0 EMBY_PORT=8095
//
// Prints one line per check and exits 1 when any fails. Users come from setup.mjs.
const ROOT = (process.argv[2] || process.env.EMBY_URL || "http://dind:8097").replace(/\/+$/, "");
const B = ROOT + "/emby";
const USER = process.env.EMBY_VIEWER_USER || "viewer";
const PW = process.env.EMBY_VIEWER_PASSWORD || "viewer-pass-123";
const ADMIN = process.env.EMBY_ADMIN_USER || "klexadmin";
const ADMIN_PW = process.env.EMBY_ADMIN_PASSWORD || "admin-pass-123";
const DEVICE = "klex-probe-" + Date.now().toString(36);

let failures = 0;
function check(name, ok, detail = "") {
  console.log(`${ok ? "ok  " : "FAIL"} ${name}${detail ? " — " + detail : ""}`);
  if (!ok) failures += 1;
}

let token = null;
let userId = null;
const authHeader = () => `Emby ${userId ? `UserId="${userId}", ` : ""}Client="Klex", Device="probe", DeviceId="${DEVICE}", Version="2.7.0"`;
function headers(extra = {}) {
  const h = { "X-Emby-Authorization": authHeader(), ...extra };
  if (token) h["X-Emby-Token"] = token;
  return h;
}
async function call(method, path, body, { raw = false, base = B, extra = {} } = {}) {
  if (/api_key|ApiKey/i.test(path)) throw new Error(`token in URL: ${path}`);
  const h = headers(extra);
  if (body !== undefined) h["Content-Type"] = "application/json";
  const res = await fetch(base + path, { method, headers: h, body: body === undefined ? undefined : JSON.stringify(body), redirect: "manual" });
  if (raw) return res;
  const text = await res.text();
  let json = null;
  try {
    json = text ? JSON.parse(text) : null;
  } catch {}
  return { status: res.status, json, text };
}
const ticks = (ms) => ms * 10000;
const stripToken = (url) => url.replace(/([?&])(api_key|ApiKey)=[^&]*&?/gi, "$1").replace(/[?&]$/, "");

// --- server info + sign-in -----------------------------------------------------------------------
const pub = await call("GET", "/System/Info/Public");
check("GET /System/Info/Public", pub.status === 200 && !!pub.json?.Id, `Emby ${pub.json?.Version} "${pub.json?.ServerName}"`);
const bare = await call("GET", "/System/Info/Public", undefined, { base: ROOT });
check("bare path /System/Info/Public (no /emby)", bare.status === 200, `HTTP ${bare.status}`);
const qc = await call("GET", "/QuickConnect/Enabled");
check("no Quick Connect", qc.status === 404 || qc.status === 401 || qc.json !== true, `HTTP ${qc.status}`);

const wrong = await call("POST", "/Users/AuthenticateByName", { Username: USER, Pw: "wrong" });
check("AuthenticateByName wrong password -> 401", wrong.status === 401, `HTTP ${wrong.status}`);
const login = await call("POST", "/Users/AuthenticateByName", { Username: USER, Pw: PW });
check("AuthenticateByName", login.status === 200 && !!login.json?.AccessToken, `user ${login.json?.User?.Name}, admin ${login.json?.User?.Policy?.IsAdministrator}`);
token = login.json.AccessToken;
userId = login.json.User.Id;
const serverId = login.json.ServerId;

const noTok = await fetch(`${B}/Users/${userId}/Views`);
check("no token -> 401", noTok.status === 401, `HTTP ${noTok.status}`);
const me = await call("GET", `/Users/${userId}`);
check("GET /Users/{id} (token check)", me.status === 200 && me.json?.Id === userId);
const meRoute = await call("GET", "/Users/Me");
check("/Users/Me absent (Emby)", meRoute.status !== 200 || !meRoute.json?.Id, `HTTP ${meRoute.status}`);
const sessions = await call("GET", "/Sessions");
const ownSession = (sessions.json || []).find((s) => s.DeviceId === DEVICE);
check("GET /Sessions finds this device's session with its user", ownSession?.UserId === userId, `${(sessions.json || []).length} session(s)`);
check("non-admin sees only own sessions", (sessions.json || []).every((s) => s.UserId === userId));
const sysInfo = await call("GET", "/System/Info");
check("GET /System/Info (authenticated) has Id", sysInfo.json?.Id === serverId);

// --- libraries ------------------------------------------------------------------------------------
const views = await call("GET", `/Users/${userId}/Views`);
const movies = views.json?.Items?.find((v) => v.CollectionType === "movies");
const shows = views.json?.Items?.find((v) => v.CollectionType === "tvshows");
check("GET /Users/{uid}/Views", !!movies && !!shows, (views.json?.Items || []).map((v) => `${v.Name}:${v.CollectionType}`).join(", "));

const FIELDS = "Fields=ProviderIds,Overview,Genres,DateCreated,SortName,PremiereDate,CommunityRating,CriticRating,OfficialRating,ChildCount,RecursiveItemCount,Taglines,People,Studios,MediaStreams,MediaSources,Chapters";
const page = await call("GET", `/Users/${userId}/Items?ParentId=${movies.Id}&Recursive=true&IncludeItemTypes=Movie&StartIndex=10&Limit=20&SortBy=SortName&SortOrder=Ascending&${FIELDS}&EnableTotalRecordCount=true`);
check("Items page (StartIndex/Limit/SortName)", page.json?.Items?.length === 20 && page.json.TotalRecordCount >= 54, `total ${page.json?.TotalRecordCount}`);
const first = page.json.Items[0];
check("item has ProviderIds / UserData / ImageTags", !!first.ProviderIds && !!first.UserData && !!first.ImageTags, `id ${first.Id}`);
for (const [sortBy, order] of [["DateCreated", "Descending"], ["ProductionYear,PremiereDate", "Descending"], ["CommunityRating", "Descending"]]) {
  const r = await call("GET", `/Users/${userId}/Items?ParentId=${movies.Id}&Recursive=true&IncludeItemTypes=Movie&Limit=3&SortBy=${sortBy}&SortOrder=${order}`);
  check(`sort ${sortBy} ${order}`, r.status === 200 && r.json?.Items?.length === 3);
}
for (const f of ["IsUnplayed", "IsResumable"]) {
  const r = await call("GET", `/Users/${userId}/Items?ParentId=${movies.Id}&Recursive=true&IncludeItemTypes=Movie&Limit=0&Filters=${f}`);
  check(`filter ${f}`, r.status === 200 && typeof r.json?.TotalRecordCount === "number", `count ${r.json?.TotalRecordCount}`);
}
const genres = await call("GET", `/Genres?UserId=${userId}&ParentId=${movies.Id}&SortBy=SortName`);
const g0 = genres.json?.Items?.[0];
check("GET /Genres", !!g0, (genres.json?.Items || []).map((g) => g.Name).join(", "));
const byGenre = await call("GET", `/Users/${userId}/Items?ParentId=${movies.Id}&Recursive=true&IncludeItemTypes=Movie&Limit=0&GenreIds=${g0.Id}`);
check("filter GenreIds", byGenre.json?.TotalRecordCount > 0, `count ${byGenre.json?.TotalRecordCount}`);

// A–Z: NameLessThan=<L> counts = the letter's absolute start in SortName order.
const all = await call("GET", `/Users/${userId}/Items?ParentId=${movies.Id}&Recursive=true&IncludeItemTypes=Movie&SortBy=SortName&SortOrder=Ascending&Fields=SortName`);
for (const L of ["B", "M", "T", "Z"]) {
  const r = await call("GET", `/Users/${userId}/Items?ParentId=${movies.Id}&Recursive=true&IncludeItemTypes=Movie&Limit=0&NameLessThan=${L}`);
  const expected = all.json.Items.findIndex((i) => (i.SortName || i.Name).toUpperCase() >= L);
  const want = expected < 0 ? all.json.Items.length : expected;
  check(`A–Z NameLessThan=${L}`, r.json?.TotalRecordCount === want, `count ${r.json?.TotalRecordCount}, list says ${want}`);
}

const search = await call("GET", `/Users/${userId}/Items?Recursive=true&SearchTerm=test&IncludeItemTypes=Movie,Series,Episode&Limit=40`);
check("search SearchTerm", search.json?.Items?.length > 0, (search.json?.Items || []).slice(0, 4).map((i) => `${i.Type}:${i.Name}`).join(", "));

const item = await call("GET", `/Users/${userId}/Items/${first.Id}`);
check("GET /Users/{uid}/Items/{id}", item.json?.Id === first.Id && Array.isArray(item.json?.People), `people ${item.json?.People?.length}`);
const person = item.json.People?.[0];
if (person) {
  const byPerson = await call("GET", `/Users/${userId}/Items?Recursive=true&IncludeItemTypes=Movie,Series&PersonIds=${person.Id}&Limit=5`);
  check("filter PersonIds", byPerson.json?.TotalRecordCount > 0, `${person.Name}: ${byPerson.json?.TotalRecordCount}`);
}
const similar = await call("GET", `/Items/${first.Id}/Similar?UserId=${userId}&Limit=20`);
check("GET /Items/{id}/Similar", similar.status === 200 && Array.isArray(similar.json?.Items), `${similar.json?.Items?.length} items`);

const img = await fetch(`${B}/Items/${first.Id}/Images/Primary?tag=${first.ImageTags.Primary}&maxWidth=300&maxHeight=450&quality=90`);
check("image without auth", img.status === 200 && /image/.test(img.headers.get("content-type") || ""), `HTTP ${img.status}`);

// --- shows ----------------------------------------------------------------------------------------
const series = (await call("GET", `/Users/${userId}/Items?ParentId=${shows.Id}&Recursive=true&IncludeItemTypes=Series&Limit=5`)).json.Items[0];
const seasons = await call("GET", `/Shows/${series.Id}/Seasons?UserId=${userId}`);
check("GET /Shows/{id}/Seasons", seasons.json?.Items?.length >= 2, (seasons.json?.Items || []).map((s) => s.Name).join(", "));
const s1 = seasons.json.Items.find((s) => s.IndexNumber === 1);
const eps = await call("GET", `/Shows/${series.Id}/Episodes?SeasonId=${s1.Id}&UserId=${userId}&Fields=Overview,MediaStreams,Chapters`);
check("GET /Shows/{id}/Episodes?SeasonId", eps.json?.Items?.length === 3, (eps.json?.Items || []).map((e) => `S${e.ParentIndexNumber}E${e.IndexNumber}`).join(" "));
const allEps = await call("GET", `/Shows/${series.Id}/Episodes?UserId=${userId}`);
check("GET /Shows/{id}/Episodes (all)", allEps.json?.Items?.length >= 6);

// --- playback: direct, then a 480p transcode ------------------------------------------------------
const movie = (await call("GET", `/Users/${userId}/Items?Recursive=true&IncludeItemTypes=Movie&SearchTerm=Test%20Pattern%20One`)).json.Items[0];
const profile = (maxHeight) => ({
  Name: "Klex", MaxStreamingBitrate: 120000000,
  DirectPlayProfiles: maxHeight ? [] : [{ Type: "Video", Container: "mp4,m4v,mkv", VideoCodec: "h264", AudioCodec: "aac,mp3" }],
  TranscodingProfiles: [{ Type: "Video", Container: "ts", Protocol: "hls", VideoCodec: "h264", AudioCodec: "aac", Context: "Streaming", MaxAudioChannels: "6", BreakOnNonKeyFrames: true }],
  CodecProfiles: maxHeight ? [{ Type: "Video", Codec: "h264", Conditions: [{ Condition: "LessThanEqual", Property: "Height", Value: String(maxHeight), IsRequired: true }] }] : [],
  SubtitleProfiles: [{ Format: "srt", Method: "External" }, { Format: "vtt", Method: "External" }],
});
const infoBody = (maxHeight, direct) => ({
  UserId: userId, MaxStreamingBitrate: maxHeight ? 3000000 : 120000000, StartTimeTicks: 0, IsPlayback: true, AutoOpenLiveStream: false,
  DeviceProfile: profile(maxHeight), EnableDirectPlay: direct, EnableDirectStream: direct, EnableTranscoding: true,
});
const direct = await call("POST", `/Items/${movie.Id}/PlaybackInfo`, infoBody(0, true));
const dms = direct.json?.MediaSources?.[0];
check("PlaybackInfo (direct)", dms?.SupportsDirectPlay === true && !!direct.json?.PlaySessionId, `session ${direct.json?.PlaySessionId?.slice(0, 8)}…`);
const stream = await call("GET", `/Videos/${movie.Id}/stream?static=true&MediaSourceId=${dms.Id}&PlaySessionId=${direct.json.PlaySessionId}`, undefined, { raw: true, extra: { Range: "bytes=0-1023" } });
check("static stream, token in header only", stream.status === 206 || stream.status === 200, `HTTP ${stream.status} ${stream.headers.get("content-type")}`);
await stream.arrayBuffer().catch(() => {});

const tc = await call("POST", `/Items/${movie.Id}/PlaybackInfo`, infoBody(480, false));
const tms = tc.json?.MediaSources?.[0];
check("PlaybackInfo (480p) gives an HLS TranscodingUrl", !!tms?.TranscodingUrl && tms.TranscodingSubProtocol === "hls", (tms?.TranscodingUrl || "").split("?")[0]);
check("TranscodingUrl carries api_key (Klex strips it)", /api_key=/i.test(tms?.TranscodingUrl || ""));
check("TranscodingUrl has MaxHeight=480", /MaxHeight=480/.test(tms?.TranscodingUrl || ""));
const masterUrl = new URL(B + stripToken(tms.TranscodingUrl).replace(/^\/emby/i, ""));
const master = await fetch(masterUrl, { headers: headers() });
const masterText = await master.text();
check("master.m3u8 without api_key", master.status === 200 && masterText.startsWith("#EXTM3U"), `HTTP ${master.status}`);
const childUrl = new URL(masterText.split("\n").find((l) => l && !l.startsWith("#")), masterUrl);
const child = await fetch(childUrl, { headers: headers() });
const childText = await child.text();
check("variant playlist without api_key", child.status === 200 && !/api_key/i.test(childUrl.search), childUrl.pathname);
const segUrl = new URL(childText.split("\n").find((l) => l && !l.startsWith("#")), childUrl);
let seg;
for (let i = 0; i < 30; i++) {
  seg = await fetch(segUrl, { headers: headers() });
  if (seg.status === 200) break;
  await seg.arrayBuffer().catch(() => {});
  await new Promise((r) => setTimeout(r, 1000));
}
const segBytes = (await seg.arrayBuffer()).byteLength;
check("first segment", seg.status === 200 && segBytes > 1000, `${segBytes} bytes`);

// --- reports, resume, cleanup ---------------------------------------------------------------------
const report = { ItemId: movie.Id, MediaSourceId: tms.Id, PlaySessionId: tc.json.PlaySessionId, PositionTicks: ticks(20000), CanSeek: true, PlayMethod: "Transcode", IsPaused: false };
check("POST /Sessions/Playing", (await call("POST", "/Sessions/Playing", report)).status < 300);
check("POST /Sessions/Playing/Progress", (await call("POST", "/Sessions/Playing/Progress", { ...report, PositionTicks: ticks(41000) })).status < 300);
check("POST /Sessions/Playing/Stopped", (await call("POST", "/Sessions/Playing/Stopped", { ...report, PositionTicks: ticks(41000) })).status < 300);
const enc = await call("DELETE", `/Videos/ActiveEncodings?DeviceId=${DEVICE}&PlaySessionId=${tc.json.PlaySessionId}`);
check("DELETE /Videos/ActiveEncodings", enc.status < 300, `HTTP ${enc.status}`);
const after = await call("GET", `/Users/${userId}/Items/${movie.Id}`);
const pos = Math.round((after.json?.UserData?.PlaybackPositionTicks || 0) / 10000000);
check("resume point written (41 s)", pos === 41, `${pos} s, LastPlayedDate ${after.json?.UserData?.LastPlayedDate}`);
const resume = await call("GET", `/Users/${userId}/Items/Resume?Limit=10&MediaTypes=Video&Recursive=true`);
check("GET /Users/{uid}/Items/Resume lists it", (resume.json?.Items || []).some((i) => i.Id === movie.Id));

// Start from an unwatched show, so Next Up after E1 must be E2.
for (const e of allEps.json.Items) await call("DELETE", `/Users/${userId}/PlayedItems/${e.Id}`);
const played = await call("POST", `/Users/${userId}/PlayedItems/${eps.json.Items[0].Id}`);
check("POST /Users/{uid}/PlayedItems/{id}", played.status === 200 && played.json?.Played === true);
// Emby 4.10's default Next Up stays empty for a show watched only on this account; the older
// algorithm (LegacyNextUp=true, not in the OpenAPI document) lists the next episode. Klex sends it.
const nextUp = await call("GET", `/Shows/NextUp?UserId=${userId}&Limit=10&LegacyNextUp=true`);
check("GET /Shows/NextUp?LegacyNextUp=true after watching E1", (nextUp.json?.Items || []).some((i) => i.IndexNumber === 2 && i.ParentIndexNumber === 1));
const nextUpDefault = await call("GET", `/Shows/NextUp?UserId=${userId}&Limit=10`);
console.log(`info default /Shows/NextUp lists ${nextUpDefault.json?.Items?.length ?? "?"} item(s)`);
const unplayed = await call("DELETE", `/Users/${userId}/PlayedItems/${eps.json.Items[0].Id}`);
check("DELETE /Users/{uid}/PlayedItems/{id}", unplayed.status === 200 && unplayed.json?.Played === false);
const latest = await call("GET", `/Users/${userId}/Items/Latest?ParentId=${movies.Id}&Limit=10`);
check("GET /Users/{uid}/Items/Latest (bare array)", Array.isArray(latest.json) && latest.json.length > 0);

// --- subtitles + chapters -------------------------------------------------------------------------
const ep = eps.json.Items[0];
const sub = (ep.MediaStreams || []).find((s) => s.Type === "Subtitle");
check("episode has a text subtitle stream", !!sub, sub ? `${sub.Codec} index ${sub.Index} external ${sub.IsExternal}` : "");
if (sub) {
  const msId = ep.MediaSources?.[0]?.Id || `mediasource_${ep.Id}`;
  const vtt = await call("GET", `/Videos/${ep.Id}/${msId}/Subtitles/${sub.Index}/Stream.vtt`);
  check("subtitle as vtt (no /0/)", vtt.status === 200 && vtt.text.startsWith("WEBVTT"));
  const srt = await call("GET", `/Videos/${ep.Id}/${msId}/Subtitles/${sub.Index}/Stream.srt`);
  check("subtitle as srt", srt.status === 200 && /-->/.test(srt.text));
}
check("Chapters field present", Array.isArray(ep.Chapters), `${ep.Chapters?.length ?? "no"} chapter(s), markers: ${(ep.Chapters || []).map((c) => c.MarkerType).filter((m) => m && m !== "Chapter").join(",") || "none"}`);
const segments = await call("GET", `/MediaSegments/${ep.Id}`);
check("no /MediaSegments on Emby", segments.status === 404, `HTTP ${segments.status}`);

// --- tokens ---------------------------------------------------------------------------------------
const old = token;
const again = await call("POST", "/Users/AuthenticateByName", { Username: USER, Pw: PW });
token = old;
const oldStill = await call("GET", `/Users/${userId}`);
check("new sign-in from the same DeviceId", again.status === 200, `old token now HTTP ${oldStill.status} (${oldStill.status === 200 ? "kept" : "revoked"})`);
const mb = await fetch(`${B}/Users/${userId}`, { headers: { Authorization: `MediaBrowser Client="Klex", Device="probe", DeviceId="${DEVICE}", Version="2.7.0", Token="${old}"` } });
check("Authorization: MediaBrowser Token= also accepted", mb.status === 200, `HTTP ${mb.status}`);
const out = await call("POST", "/Sessions/Logout");
check("POST /Sessions/Logout", out.status < 300, `HTTP ${out.status}`);
const dead = await call("GET", `/Users/${userId}`);
check("token rejected after logout", dead.status === 401, `HTTP ${dead.status}`);
token = again.json.AccessToken;
await call("POST", "/Sessions/Logout");

// Admin: owner flag for the sync verifier.
token = null;
userId = null;
const adm = await call("POST", "/Users/AuthenticateByName", { Username: ADMIN, Pw: ADMIN_PW });
token = adm.json?.AccessToken;
userId = adm.json?.User?.Id;
check("admin Policy.IsAdministrator", adm.json?.User?.Policy?.IsAdministrator === true);
const admSessions = await call("GET", "/Sessions");
check("admin /Sessions lists this device", (admSessions.json || []).some((s) => s.DeviceId === DEVICE && s.UserId === userId), `${(admSessions.json || []).length} session(s)`);
await call("POST", "/Sessions/Logout");

console.log(failures ? `\n${failures} check(s) failed against ${pub.json?.Version}` : `\nall checks passed against Emby ${pub.json?.Version}`);
process.exit(failures ? 1 : 0);

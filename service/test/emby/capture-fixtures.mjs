// TEST ONLY: captures the Emby replies the app's unit tests parse and writes them, sanitised, to
// app/src/test/resources/emby/. Every 32-hex run (server/user ids, tokens, PlaySessionIds) becomes a
// stable zeroed id; IPs become 192.0.2.10; the admin name becomes a fake one; long lists are trimmed.
// Emby's own item ids are small integers and are kept (links between replies hold).
//
//   node service/test/emby/capture-fixtures.mjs http://dind:8097 app/src/test/resources/emby
import { writeFileSync, mkdirSync } from "node:fs";

const ROOT = (process.argv[2] || "http://dind:8097").replace(/\/+$/, "");
const DST = process.argv[3] || "app/src/test/resources/emby";
const B = ROOT + "/emby";
mkdirSync(DST, { recursive: true });

const ids = new Map();
const fakeId = (hex) => {
  const k = hex.toLowerCase();
  if (!ids.has(k)) ids.set(k, String(ids.size + 1).padStart(32, "0"));
  return ids.get(k);
};
const scrub = (text) =>
  text
    .replace(/\b[0-9a-fA-F]{32,}\b/g, (m) => fakeId(m.slice(0, 32)))
    // Emby versions have four parts ("4.10.3.0"): not addresses.
    .replace(/(?<!"Version": ")\b(?:\d{1,3}\.){3}\d{1,3}\b/g, (m) => (m.split(".").every((p) => Number(p) <= 255) ? "192.0.2.10" : m))
    .replace(/klexadmin/g, "example-admin");

let token = null;
let userId = null;
const DEVICE = "klex-test-device";
async function call(method, path, body) {
  const h = { "X-Emby-Authorization": `Emby Client="Klex", Device="fixtures", DeviceId="${DEVICE}", Version="2.7.0"` };
  if (token) h["X-Emby-Token"] = token;
  if (body !== undefined) h["Content-Type"] = "application/json";
  const r = await fetch(B + path, { method, headers: h, body: body === undefined ? undefined : JSON.stringify(body) });
  const t = await r.text();
  if (!r.ok) throw new Error(`${method} ${path} -> ${r.status}`);
  return t ? JSON.parse(t) : null;
}
function save(name, json, trim) {
  if (trim) {
    if (Array.isArray(json)) json = json.slice(0, trim);
    else if (Array.isArray(json?.Items)) json.Items = json.Items.slice(0, trim);
  }
  if (json?.SessionInfo) json.SessionInfo = { Id: json.SessionInfo.Id, UserId: json.SessionInfo.UserId, DeviceId: DEVICE };
  writeFileSync(`${DST}/${name}.json`, scrub(JSON.stringify(json, null, 2)) + "\n");
  console.log(`wrote ${name}.json`);
}

// The app's own field lists (JellyfinParser.ITEM_FIELDS / DETAIL_FIELDS), so the fixtures are what it reads.
const ITEM_FIELDS = "PrimaryImageAspectRatio,SortName,Overview,Genres,DateCreated,ProductionYear,ChildCount,RecursiveItemCount,OfficialRating,CommunityRating,ParentId,ProviderIds";
const DETAIL_FIELDS = `${ITEM_FIELDS},People,Taglines,Studios,CriticRating,PremiereDate,MediaSources,MediaStreams,Chapters`;
const FIELDS = `Fields=${ITEM_FIELDS}`;
save("system-info-public", await call("GET", "/System/Info/Public"));
const auth = await call("POST", "/Users/AuthenticateByName", { Username: "viewer", Pw: "viewer-pass-123" });
save("authenticate-by-name", auth);
token = auth.AccessToken;
userId = auth.User.Id;
const views = await call("GET", `/Users/${userId}/Views`);
save("user-views", views);
const movies = views.Items.find((v) => v.CollectionType === "movies");
const shows = views.Items.find((v) => v.CollectionType === "tvshows");
save("items-movies-page", await call("GET", `/Users/${userId}/Items?ParentId=${movies.Id}&Recursive=true&IncludeItemTypes=Movie&StartIndex=0&Limit=4&SortBy=SortName&SortOrder=Ascending&${FIELDS}&EnableTotalRecordCount=true`));
const series = await call("GET", `/Users/${userId}/Items?ParentId=${shows.Id}&Recursive=true&IncludeItemTypes=Series&${FIELDS}`);
save("items-series", series);
const show = series.Items[0];
save("item-series", await call("GET", `/Users/${userId}/Items/${show.Id}`));
const seasons = await call("GET", `/Shows/${show.Id}/Seasons?UserId=${userId}`);
save("show-seasons", seasons);
const s1 = seasons.Items.find((s) => s.IndexNumber === 1);
const eps0 = await call("GET", `/Shows/${show.Id}/Episodes?SeasonId=${s1.Id}&UserId=${userId}`);
for (const e of eps0.Items) await call("DELETE", `/Users/${userId}/PlayedItems/${e.Id}`);
await call("POST", `/Users/${userId}/PlayedItems/${eps0.Items[0].Id}`);
const eps = await call("GET", `/Shows/${show.Id}/Episodes?SeasonId=${s1.Id}&UserId=${userId}&${FIELDS}`);
save("show-episodes", eps);
save("item-episode", await call("GET", `/Users/${userId}/Items/${eps.Items[1].Id}?Fields=${DETAIL_FIELDS}`));
const found = await call("GET", `/Users/${userId}/Items?Recursive=true&SearchTerm=Test%20Pattern&IncludeItemTypes=Movie&${FIELDS}`);
const one = found.Items.find((i) => i.Name === "Test Pattern One");
const two = found.Items.find((i) => i.Name === "Test Pattern Two");
save("item-movie", await call("GET", `/Users/${userId}/Items/${one.Id}?Fields=${DETAIL_FIELDS}`));
save("item-movie-mkv", await call("GET", `/Users/${userId}/Items/${two.Id}?Fields=${DETAIL_FIELDS}`));
save("search", await call("GET", `/Users/${userId}/Items?Recursive=true&SearchTerm=test&IncludeItemTypes=Movie,Series,Episode&Limit=40&${FIELDS}`), 6);
save("items-latest", await call("GET", `/Users/${userId}/Items/Latest?ParentId=${movies.Id}&Limit=10&${FIELDS}`), 4);
save("genres", await call("GET", `/Genres?UserId=${userId}&ParentId=${movies.Id}&SortBy=SortName`));

// Progress on the movie (E1 is watched above), so Resume / Next Up have something.
const profile = (maxHeight) => ({
  Name: "Klex", MaxStreamingBitrate: 120000000,
  DirectPlayProfiles: maxHeight ? [] : [{ Type: "Video", Container: "mp4,m4v,mkv", VideoCodec: "h264", AudioCodec: "aac,mp3" }],
  TranscodingProfiles: [{ Type: "Video", Container: "ts", Protocol: "hls", VideoCodec: "h264", AudioCodec: "aac", Context: "Streaming", MaxAudioChannels: "6", BreakOnNonKeyFrames: true }],
  CodecProfiles: maxHeight ? [{ Type: "Video", Codec: "h264", Conditions: [{ Condition: "LessThanEqual", Property: "Height", Value: String(maxHeight), IsRequired: true }] }] : [],
  SubtitleProfiles: [{ Format: "srt", Method: "External" }, { Format: "vtt", Method: "External" }],
});
const body = (h, direct) => ({ UserId: userId, MaxStreamingBitrate: h ? 3000000 : 120000000, StartTimeTicks: 0, IsPlayback: true, AutoOpenLiveStream: false, DeviceProfile: profile(h), EnableDirectPlay: direct, EnableDirectStream: direct, EnableTranscoding: true });
save("playbackinfo-direct", await call("POST", `/Items/${one.Id}/PlaybackInfo`, body(0, true)));
const tc = await call("POST", `/Items/${one.Id}/PlaybackInfo`, body(480, false));
save("playbackinfo-transcode", tc);
const rep = { ItemId: one.Id, MediaSourceId: tc.MediaSources[0].Id, PlaySessionId: tc.PlaySessionId, PositionTicks: 410000000, CanSeek: true, PlayMethod: "Transcode" };
await call("POST", "/Sessions/Playing", rep);
await call("POST", "/Sessions/Playing/Stopped", rep);
await call("DELETE", `/Videos/ActiveEncodings?DeviceId=${DEVICE}&PlaySessionId=${tc.PlaySessionId}`);
save("user-items-resume", await call("GET", `/Users/${userId}/Items/Resume?Limit=10&MediaTypes=Video&Recursive=true&${FIELDS}`));
save("shows-nextup", await call("GET", `/Shows/NextUp?UserId=${userId}&Limit=10&LegacyNextUp=true&${FIELDS}`));
await call("POST", "/Sessions/Logout");

// TEST ONLY: first-run setup of the rig's Emby. Finishes the startup wizard (admin user), adds a second
// (non-admin) user `viewer` and the Movies / Shows libraries with internet metadata off (the NFO files
// beside the media name the titles) and a short resume threshold, then waits for the scan.
// Idempotent: a server whose wizard is done only gets the libraries/users that are missing.
//
//   EMBY_URL=http://emby:8096 node setup.mjs
const URL_ = (process.env.EMBY_URL || "http://emby:8096").replace(/\/+$/, "") + "/emby";
const ADMIN = process.env.EMBY_ADMIN_USER || "klexadmin";
const ADMIN_PW = process.env.EMBY_ADMIN_PASSWORD || "admin-pass-123";
const VIEWER = process.env.EMBY_VIEWER_USER || "viewer";
const VIEWER_PW = process.env.EMBY_VIEWER_PASSWORD || "viewer-pass-123";
const EXPECT_MOVIES = Number(process.env.EMBY_EXPECT_MOVIES || 54);
const EXPECT_EPISODES = Number(process.env.EMBY_EXPECT_EPISODES || 6);

const CLIENT = 'Emby Client="Klex rig", Device="setup", DeviceId="klex-rig-setup", Version="1.0"';
let token = null;
let userId = null;

async function call(method, path, body) {
  const headers = { "X-Emby-Authorization": userId ? `${CLIENT}, UserId="${userId}"` : CLIENT };
  if (token) headers["X-Emby-Token"] = token;
  if (body !== undefined) headers["Content-Type"] = "application/json";
  const res = await fetch(URL_ + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
  const text = await res.text();
  if (!res.ok) throw new Error(`${method} ${path} -> HTTP ${res.status} ${text.slice(0, 200)}`);
  try {
    return text ? JSON.parse(text) : null;
  } catch {
    return text;
  }
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function waitUp() {
  for (let i = 0; i < 120; i++) {
    try {
      const info = await call("GET", "/System/Info/Public");
      if (info?.Id) return info;
    } catch {}
    await sleep(2000);
  }
  throw new Error("Emby did not come up");
}

function libraryOptions(type) {
  const types = type === "movies" ? ["Movie"] : ["Series", "Season", "Episode"];
  return {
    EnableRealtimeMonitor: false,
    EnableChapterImageExtraction: false,
    ExtractChapterImagesDuringLibraryScan: false,
    EnableMarkerDetection: false,
    EnableMarkerDetectionDuringLibraryScan: false,
    DownloadImagesInAdvance: false,
    SaveLocalMetadata: false,
    MetadataSavers: [],
    MinResumeDurationSeconds: 10,
    MinResumePct: 1,
    TypeOptions: types.map((t) => ({ Type: t, MetadataFetchers: [], ImageFetchers: [], MetadataFetcherOrder: [], ImageFetcherOrder: [] })),
  };
}

const info = await waitUp();
console.log(`Emby ${info.Version} (${info.ServerName})`);

// The wizard is open until /Startup/Complete; Startup/User then names the first user.
let wizardOpen = true;
try {
  await call("GET", "/Startup/Configuration");
} catch {
  wizardOpen = false;
}
if (wizardOpen) {
  try {
    await call("POST", "/Startup/Configuration", { UICulture: "en-US", MetadataCountryCode: "US", PreferredMetadataLanguage: "en" });
    await call("GET", "/Startup/User");
    await call("POST", "/Startup/User", { Name: ADMIN, Password: ADMIN_PW });
    await call("POST", "/Startup/Complete");
    console.log("startup wizard finished");
  } catch (e) {
    console.log(`startup wizard skipped: ${e.message}`);
  }
}

const auth = await call("POST", "/Users/AuthenticateByName", { Username: ADMIN, Pw: ADMIN_PW });
token = auth.AccessToken;
userId = auth.User.Id;

const sys = await call("GET", "/System/Configuration");
if (sys.ServerName !== "Klex Test Emby") {
  sys.ServerName = "Klex Test Emby";
  await call("POST", "/System/Configuration", sys);
  console.log("server renamed");
}

const users = await call("GET", "/Users/Query");
const list = users?.Items || users || [];
if (!list.some((u) => u.Name === VIEWER)) {
  const u = await call("POST", "/Users/New", { Name: VIEWER });
  await call("POST", `/Users/${u.Id}/Password`, { Id: u.Id, NewPw: VIEWER_PW, ResetPassword: false });
  console.log(`user ${VIEWER} added`);
}

const folders = await call("GET", "/Library/VirtualFolders/Query").catch(() => call("GET", "/Library/VirtualFolders"));
const existing = folders?.Items || folders || [];
for (const [name, type, path] of [["Movies", "movies", "/media/movies"], ["Shows", "tvshows", "/media/shows"]]) {
  if (existing.some((f) => f.Name === name)) continue;
  await call("POST", "/Library/VirtualFolders", { Name: name, CollectionType: type, RefreshLibrary: true, Paths: [path], LibraryOptions: libraryOptions(type) });
  console.log(`library ${name} added`);
}

for (let i = 0; i < 150; i++) {
  const movies = await call("GET", `/Users/${userId}/Items?Recursive=true&IncludeItemTypes=Movie&Limit=0`);
  const eps = await call("GET", `/Users/${userId}/Items?Recursive=true&IncludeItemTypes=Episode&Limit=0`);
  if (movies.TotalRecordCount >= EXPECT_MOVIES && eps.TotalRecordCount >= EXPECT_EPISODES) {
    console.log(`scan done: ${movies.TotalRecordCount} movies, ${eps.TotalRecordCount} episodes`);
    process.exit(0);
  }
  if (i % 10 === 0) console.log(`scanning: ${movies.TotalRecordCount} movies, ${eps.TotalRecordCount} episodes`);
  if (i === 30) await call("POST", "/Library/Refresh");
  await sleep(2000);
}
throw new Error("library scan did not finish");

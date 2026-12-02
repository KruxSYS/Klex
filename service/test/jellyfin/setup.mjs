// TEST ONLY: first-run setup of the rig's Jellyfin. Finishes the startup wizard (admin user), turns
// Quick Connect on, adds a second (non-admin) user and the Movies / Shows libraries with every internet
// metadata fetcher off (so test titles never pick up real films' data), then waits for the scan.
// Idempotent: a server whose wizard is done only gets the libraries/users that are missing.
//
//   JF_URL=http://jellyfin:8096 node setup.mjs
const URL_ = (process.env.JF_URL || "http://jellyfin:8096").replace(/\/+$/, "");
const ADMIN = process.env.JF_ADMIN_USER || "klexadmin";
const ADMIN_PW = process.env.JF_ADMIN_PASSWORD || "admin-pass-123";
const VIEWER = process.env.JF_VIEWER_USER || "viewer";
const VIEWER_PW = process.env.JF_VIEWER_PASSWORD || "viewer-pass-123";
const EXPECT_MOVIES = Number(process.env.JF_EXPECT_MOVIES || 54);
const EXPECT_EPISODES = Number(process.env.JF_EXPECT_EPISODES || 6);

const CLIENT = 'MediaBrowser Client="Klex rig", Device="setup", DeviceId="klex-rig-setup", Version="1.0"';
let token = null;

async function call(method, path, body) {
  const headers = { Authorization: token ? `${CLIENT}, Token="${token}"` : CLIENT };
  if (body !== undefined) headers["Content-Type"] = "application/json";
  const res = await fetch(URL_ + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
  const text = await res.text();
  if (!res.ok) throw new Error(`${method} ${path} -> HTTP ${res.status} ${text.slice(0, 200)}`);
  return text ? JSON.parse(text) : null;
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
  throw new Error("Jellyfin did not come up");
}

function libraryOptions(type) {
  const types = type === "movies" ? ["Movie"] : ["Series", "Season", "Episode"];
  return {
    EnableRealtimeMonitor: false,
    EnableChapterImageExtraction: false,
    ExtractChapterImagesDuringLibraryScan: false,
    EnableTrickplayImageExtraction: false,
    ExtractTrickplayImagesDuringLibraryScan: false,
    EnableInternetProviders: false,
    SaveLocalMetadata: false,
    MetadataSavers: [],
    TypeOptions: types.map((t) => ({ Type: t, MetadataFetchers: [], ImageFetchers: [], MetadataFetcherOrder: [], ImageFetcherOrder: [] })),
  };
}

const info = await waitUp();
console.log(`Jellyfin ${info.Version} (${info.ServerName}), wizard done: ${info.StartupWizardCompleted}`);

if (!info.StartupWizardCompleted) {
  await call("POST", "/Startup/Configuration", { UICulture: "en-US", MetadataCountryCode: "US", PreferredMetadataLanguage: "en" });
  await call("GET", "/Startup/User");
  await call("POST", "/Startup/User", { Name: ADMIN, Password: ADMIN_PW });
  await call("POST", "/Startup/RemoteAccess", { EnableRemoteAccess: true, EnableAutomaticPortMapping: false });
  await call("POST", "/Startup/Complete");
  console.log("startup wizard finished");
}

const auth = await call("POST", "/Users/AuthenticateByName", { Username: ADMIN, Pw: ADMIN_PW });
token = auth.AccessToken;

const sys = await call("GET", "/System/Configuration");
// The rig's clips are 4-90 s long; Jellyfin's default MinResumeDurationSeconds (300) would never keep
// a resume position for them.
if (!sys.QuickConnectAvailable || sys.ServerName !== "Klex Test Jellyfin" || sys.MinResumeDurationSeconds !== 10) {
  sys.QuickConnectAvailable = true;
  sys.ServerName = "Klex Test Jellyfin";
  sys.MinResumeDurationSeconds = 10;
  await call("POST", "/System/Configuration", sys);
  console.log("Quick Connect enabled, short resume threshold");
}

const users = await call("GET", "/Users");
if (!users.some((u) => u.Name === VIEWER)) {
  await call("POST", "/Users/New", { Name: VIEWER, Password: VIEWER_PW });
  console.log(`user ${VIEWER} added`);
}

const folders = await call("GET", "/Library/VirtualFolders");
for (const [name, type, path] of [["Movies", "movies", "/media/movies"], ["Shows", "tvshows", "/media/shows"]]) {
  if (folders.some((f) => f.Name === name)) continue;
  const q = new URLSearchParams({ name, collectionType: type, refreshLibrary: "true" });
  q.append("paths", path);
  await call("POST", `/Library/VirtualFolders?${q}`, { LibraryOptions: libraryOptions(type) });
  console.log(`library ${name} added`);
}

const me = await call("GET", "/Users/Me");
for (let i = 0; i < 150; i++) {
  const movies = await call("GET", `/Items?userId=${me.Id}&Recursive=true&IncludeItemTypes=Movie&Limit=0`);
  const eps = await call("GET", `/Items?userId=${me.Id}&Recursive=true&IncludeItemTypes=Episode&Limit=0`);
  if (movies.TotalRecordCount >= EXPECT_MOVIES && eps.TotalRecordCount >= EXPECT_EPISODES) {
    console.log(`scan done: ${movies.TotalRecordCount} movies, ${eps.TotalRecordCount} episodes`);
    process.exit(0);
  }
  if (i % 10 === 0) console.log(`scanning: ${movies.TotalRecordCount} movies, ${eps.TotalRecordCount} episodes`);
  if (i === 30) await call("POST", "/Library/Refresh");
  await sleep(2000);
}
throw new Error("library scan did not finish");

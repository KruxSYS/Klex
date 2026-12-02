// TEST ONLY: approve a Quick Connect code as the rig's admin, as a user would in Jellyfin's web UI.
//   node service/test/jellyfin/qc-approve.mjs http://dind:8096 123456
const [base = "http://dind:8096", code] = process.argv.slice(2);
if (!code) {
  console.error("usage: qc-approve.mjs <url> <code>");
  process.exit(2);
}
const BASE = base.replace(/\/+$/, "");
// A DeviceId of its own, so approving doesn't sign out anything else the admin is signed in to.
const HDR = 'MediaBrowser Client="Klex rig", Device="qc-approve", DeviceId="klex-rig-qc-approve", Version="1.0"';
const auth = await fetch(`${BASE}/Users/AuthenticateByName`, {
  method: "POST",
  headers: { Authorization: HDR, "Content-Type": "application/json" },
  body: JSON.stringify({ Username: process.env.JF_ADMIN_USER || "klexadmin", Pw: process.env.JF_ADMIN_PASSWORD || "admin-pass-123" }),
}).then((r) => r.json());
const res = await fetch(`${BASE}/QuickConnect/Authorize?code=${encodeURIComponent(code)}&userId=${auth.User.Id}`, {
  method: "POST",
  headers: { Authorization: `${HDR}, Token="${auth.AccessToken}"` },
});
console.log(res.ok ? `approved ${code} for ${auth.User.Name}` : `HTTP ${res.status}: ${await res.text()}`);
process.exit(res.ok ? 0 : 1);

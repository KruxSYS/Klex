//! The in-app updater for Windows (Android `update/`, adapted): the feed
//! (`latest-windows.json`), its URL rules, when to check and offer, and the installer check —
//! size → SHA-256 → ed25519 signature over the installer bytes with the public key built into
//! the app (`pubkey.bin`; the private key never leaves the publisher's machine), then a newer
//! version than the one installed. The first failure wins and is named.

use base64::Engine as _;
use ed25519_dalek::{Signature, Verifier, VerifyingKey};
use serde_json::Value;
use sha2::{Digest, Sha256};

/// The public half of the update signing key (raw 32 bytes, made by `windows/keys.sh`).
pub const PUBLIC_KEY: &[u8; 32] = include_bytes!("pubkey.bin");

/// The key installers are checked with. TEST ONLY: a build with `KLEX_TEST_UPDATE_PUBKEY_HEX`
/// (64 hex chars) trusts that key instead, for updater checks with a throwaway key; published
/// builds never set it.
pub fn public_key() -> [u8; 32] {
    if let Some(h) = option_env!("KLEX_TEST_UPDATE_PUBKEY_HEX")
        && h.len() == 64
    {
        let mut k = [0u8; 32];
        for (i, b) in k.iter_mut().enumerate() {
            *b = u8::from_str_radix(&h[i * 2..i * 2 + 2], 16).unwrap_or(0);
        }
        return k;
    }
    *PUBLIC_KEY
}

pub const DEFAULT_FEED_URL: &str = "https://klex.kruxsys.com/downloads/windows/latest-windows.json";
pub const NOTES_MAX: usize = 500;
pub const CHECK_INTERVAL_MS: i64 = 24 * 60 * 60 * 1000;
pub const RETRY_AFTER_FAILURE_MS: i64 = 60 * 60 * 1000;

/// The feed this build reads: `KRUXSYS_UPDATE_URL` at build time overrides the default (`none` =
/// no updater), and an overridden feed may be plain http (test feeds), as on Android.
pub fn feed_url() -> Option<(String, bool)> {
    match option_env!("KRUXSYS_UPDATE_URL").map(str::trim) {
        Some(v) if v.eq_ignore_ascii_case("none") => None,
        Some(v) if !v.is_empty() => Some((v.to_string(), true)),
        _ => Some((DEFAULT_FEED_URL.into(), false)),
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UpdateInfo {
    pub version: String,
    /// Absolute installer URL (resolved against the feed).
    pub url: String,
    pub size_bytes: u64,
    pub sha256: String,
    /// base64 ed25519 signature of the installer bytes.
    pub signature: String,
    /// Lowest Windows build it runs on (e.g. 17763 = Windows 10 1809), when the feed says.
    pub min_windows_build: Option<u32>,
    pub notes: Option<String>,
    pub published_at: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Availability {
    Available,
    UpToDate,
    /// Newer, but this Windows is too old for it.
    Unsupported,
}

fn s(j: &Value, k: &str) -> Option<String> {
    j.get(k)
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|v| !v.is_empty())
        .map(str::to_string)
}

/// Parses `latest-windows.json`. Missing version / url / size / sha256 / signature is an error.
pub fn parse_feed(text: &str, feed_url: &str, allow_cleartext: bool) -> Result<UpdateInfo, String> {
    let j: Value =
        serde_json::from_str(text).map_err(|_| "The update feed isn't valid JSON.".to_string())?;
    let version = s(&j, "version")
        .filter(|v| parse_version(v).is_some())
        .ok_or("The update feed has no version.")?;
    let raw = s(&j, "url").ok_or("The update feed has no download address.")?;
    let url = resolve(feed_url, &raw, allow_cleartext)
        .ok_or("The update's download address isn't allowed.")?;
    let size_bytes = j
        .get("sizeBytes")
        .and_then(Value::as_u64)
        .filter(|n| *n > 0)
        .ok_or("The update feed has no size.")?;
    let sha256 = s(&j, "sha256")
        .map(|h| h.to_lowercase())
        .filter(|h| h.len() == 64 && h.chars().all(|c| c.is_ascii_hexdigit()))
        .ok_or("The update feed has no SHA-256.")?;
    let signature = s(&j, "signature").ok_or("The update feed has no signature.")?;
    let min_windows_build = j.get("minWindows").and_then(|v| {
        v.as_u64()
            .map(|n| n as u32)
            .or_else(|| v.as_str().and_then(|t| t.rsplit('.').next()?.parse().ok()))
    });
    Ok(UpdateInfo {
        version,
        url,
        size_bytes,
        sha256,
        signature,
        min_windows_build,
        notes: s(&j, "notes").map(|n| cap_notes(&n)),
        published_at: s(&j, "publishedAt"),
    })
}

pub fn cap_notes(n: &str) -> String {
    if n.chars().count() <= NOTES_MAX {
        n.to_string()
    } else {
        format!("{}…", n.chars().take(NOTES_MAX - 1).collect::<String>())
    }
}

/// `1.2.3` (and `1.2.3-test`, a pre-release that sorts before `1.2.3`).
pub fn parse_version(v: &str) -> Option<(u64, u64, u64, bool)> {
    let (core, pre) = match v.split_once('-') {
        Some((c, p)) => (c, !p.is_empty()),
        None => (v, false),
    };
    let mut it = core.split('.').map(|p| p.parse::<u64>().ok());
    let t = (
        it.next()??,
        it.next().unwrap_or(Some(0))?,
        it.next().unwrap_or(Some(0))?,
    );
    if it.next().is_some() {
        return None;
    }
    Some((t.0, t.1, t.2, !pre))
}

/// `a` is newer than `b` (unparseable never is).
pub fn is_newer(a: &str, b: &str) -> bool {
    matches!((parse_version(a), parse_version(b)), (Some(x), Some(y)) if x > y)
}

pub fn availability(
    info: &UpdateInfo,
    installed: &str,
    windows_build: Option<u32>,
) -> Availability {
    if !is_newer(&info.version, installed) {
        return Availability::UpToDate;
    }
    match (info.min_windows_build, windows_build) {
        (Some(min), Some(have)) if have < min => Availability::Unsupported,
        _ => Availability::Available,
    }
}

/// `raw` (absolute, or relative to the feed) as an allowed URL: https only unless the feed was
/// overridden at build time, never with credentials.
pub fn resolve(feed_url: &str, raw: &str, allow_cleartext: bool) -> Option<String> {
    let base = url::Url::parse(feed_url).ok()?;
    let u = base.join(raw).ok()?;
    let ok_scheme = u.scheme() == "https" || (allow_cleartext && u.scheme() == "http");
    (ok_scheme && u.username().is_empty() && u.password().is_none() && u.host_str().is_some())
        .then(|| u.to_string())
}

// ------------------------------------------------------------------ policy

/// The automatic check: at most once a day after a success, an hour after a failure; a clock
/// that went backwards counts as due.
pub fn should_auto_check(enabled: bool, now: i64, last_check: i64, last_attempt: i64) -> bool {
    if !enabled {
        return false;
    }
    if last_attempt > 0 && now >= last_attempt && now - last_attempt < RETRY_AFTER_FAILURE_MS {
        return false;
    }
    if last_check <= 0 || now < last_check {
        return true;
    }
    now - last_check >= CHECK_INTERVAL_MS
}

/// "Skip this version" silences only the automatic check.
pub fn should_offer(version: &str, skipped: Option<&str>, manual: bool) -> bool {
    manual || skipped != Some(version)
}

/// Never over a playing title or in a watch party.
pub fn can_offer_now(player_visible: bool, in_room: bool) -> bool {
    !player_visible && !in_room
}

// ------------------------------------------------------------------ the installer check

/// Size → SHA-256 → ed25519 over the bytes with `public_key`. The first failure, in words.
pub fn verify(bytes: &[u8], info: &UpdateInfo, public_key: &[u8; 32]) -> Result<(), String> {
    if bytes.len() as u64 != info.size_bytes {
        return Err(format!(
            "The download is the wrong size ({} of {} bytes).",
            bytes.len(),
            info.size_bytes
        ));
    }
    let hash = hex(&Sha256::digest(bytes));
    if hash != info.sha256 {
        return Err("The download doesn't match its SHA-256.".into());
    }
    let sig = base64::engine::general_purpose::STANDARD
        .decode(info.signature.trim())
        .ok()
        .and_then(|b| Signature::from_slice(&b).ok())
        .ok_or("The update's signature is missing or damaged.")?;
    let key =
        VerifyingKey::from_bytes(public_key).map_err(|_| "The built-in update key is damaged.")?;
    key.verify(bytes, &sig)
        .map_err(|_| "The update isn't signed by KruxSYS.".to_string())
}

pub fn hex(b: &[u8]) -> String {
    b.iter().map(|x| format!("{x:02x}")).collect()
}

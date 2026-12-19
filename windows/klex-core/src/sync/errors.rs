//! The sync server's codes and connection failures in plain words (port of `SyncErrors` and
//! `SyncUrl`). `fallback` is the server's own message, used for codes without wording here.

pub const JELLYFIN_UNREACHABLE: &str = "Watch together needs your Jellyfin server to be reachable from the Klex sync server, or a self-hosted sync server on your network.";

/// `jellyfin`: the room's server is Jellyfin/Emby, so sign-in and access problems name Jellyfin.
pub fn message(code: &str, fallback: Option<&str>, jellyfin: bool) -> String {
    if jellyfin {
        jellyfin_message(code, fallback)
    } else {
        plex_message(code, fallback)
    }
}

fn jellyfin_message(code: &str, fallback: Option<&str>) -> String {
    match code {
        "AUTH_REQUIRED" => "Sign in to Jellyfin to use watch parties.".into(),
        "AUTH_FAILED" => fallback
            .filter(|f| f.to_lowercase().contains("turned off"))
            .map(str::to_string)
            .unwrap_or_else(|| "Jellyfin didn't accept your sign-in for watch parties. Sign out and in again in Settings.".into()),
        "AUTH_UNAVAILABLE" => JELLYFIN_UNREACHABLE.into(),
        "NO_ACCESS" => "You don't have access to that room's Jellyfin server.".into(),
        "SERVER_MISMATCH" => "This room belongs to another Jellyfin server. Stop hosting and host again.".into(),
        _ => plex_message(code, fallback),
    }
}

fn plex_message(code: &str, fallback: Option<&str>) -> String {
    let fb = fallback.filter(|f| !f.trim().is_empty());
    match code {
        "AUTH_REQUIRED" => "Sign in to Plex to use watch parties.".into(),
        "AUTH_FAILED" => "Plex didn't accept your sign-in for watch parties. Sign out and in again in Settings.".into(),
        "AUTH_UNAVAILABLE" => "Can't check your Plex access right now. Try again in a minute.".into(),
        "NO_ACCESS" => "You don't have access to that room's Plex server.".into(),
        "SERVER_MISMATCH" => "This room belongs to another Plex server. Stop hosting and host again.".into(),
        "NO_ROOM" => "That room doesn't exist any more.".into(),
        "ROOM_FULL" => "That room is full.".into(),
        "ROOM_CLOSED" | "ROOM_GONE" => "The room was closed.".into(),
        "HOST_DISCONNECTED" => "The host left. The room is closed.".into(),
        "TOO_MANY_ROOMS" => fb.map(str::to_string).unwrap_or_else(|| "The sync server is full right now. Try again later.".into()),
        "TOO_MANY_CONNECTIONS" => "Too many connections from your network. Try again later.".into(),
        "RATE_LIMITED" => "Too much at once. Wait a moment.".into(),
        "UNREACHABLE" => "Can't reach the sync server. Check Settings › Watch party › Sync server, then try again.".into(),
        _ => fb.map(str::to_string).unwrap_or_else(|| code.to_string()),
    }
}

/// A refused `channel*` message in plain words. The sync server's own message is already worded
/// for people (it names the limit or the server), so it wins; these are for when it has none.
pub fn channel_message(code: &str, fallback: Option<&str>, max: Option<i64>) -> String {
    if let Some(fb) = fallback.map(str::trim).filter(|f| !f.is_empty()) {
        return fb.to_string();
    }
    match code {
        "NOT_MANAGER" => "Only the server owner can add channels on that Plex server.".into(),
        "NOT_CHANNEL_OWNER" => "Only the channel's creator or the server owner can do that.".into(),
        "LIMIT_REACHED" => match max {
            Some(m) => {
                format!("This Plex server already has the most live channels it may have ({m}).")
            }
            None => "A live channel limit was reached.".into(),
        },
        "BAD_CHANNEL" => "The sync server didn't accept this channel.".into(),
        "NO_CHANNEL" => "That live channel isn't available.".into(),
        "STALE_CONTROL" => "The channel had already moved on. Try again.".into(),
        _ => code.to_string(),
    }
}

/// Why a connection failed, by kind (the Rust side of Kotlin's exception classes).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Failure {
    /// The handshake got an HTTP status instead of 101.
    Http(u16),
    Dns,
    Tls(String),
    Refused,
    Timeout,
    Other(String),
}

pub fn describe_failure(f: &Failure, url: &str) -> String {
    let host = host_of(url);
    match f {
        Failure::Http(code) => {
            let what = match code {
                403 => " (refused)",
                404 => " (not a sync server at this address)",
                426 => " (upgrade required)",
                429 => " (too many connections)",
                502..=504 => " (the server behind the proxy is down)",
                _ => "",
            };
            format!("HTTP {code}{what} from {host}")
        }
        Failure::Dns => format!("Can't find {host} (DNS lookup failed)"),
        Failure::Tls(m) => format!("TLS error with {host}: {m}"),
        Failure::Refused => format!("Connection to {host} refused or unreachable"),
        Failure::Timeout => format!("Timed out reaching {host}"),
        Failure::Other(m) if !m.trim().is_empty() => m.clone(),
        Failure::Other(_) => "connection failed".into(),
    }
}

/// A close frame's code and reason (4001–4003 end a room, 4008 = no auth in time, 4009 = rate limited).
pub fn describe_close(code: u16, reason: Option<&str>) -> String {
    match reason.map(str::trim).filter(|r| !r.is_empty()) {
        Some(r) => format!("closed {code} {r}"),
        None => format!("closed {code}"),
    }
}

/// The Sync screen's "can't connect" line.
pub fn unreachable(url: &str, reason: Option<&str>) -> String {
    let why = reason
        .map(str::trim)
        .filter(|r| !r.is_empty())
        .map(|r| format!(": {r}"))
        .unwrap_or_default();
    format!(
        "Can't reach the sync server ({url}){why}. Check Settings › Watch party › Sync server, then try again."
    )
}

fn host_of(url: &str) -> String {
    let after = url.split_once("://").map(|(_, r)| r).unwrap_or(url);
    let h = after
        .split('/')
        .next()
        .unwrap_or("")
        .split('?')
        .next()
        .unwrap_or("");
    if h.is_empty() {
        url.to_lowercase()
    } else {
        h.to_lowercase()
    }
}

// ------------------- SyncUrl -------------------

/// The default sync server (Android `BuildConfig.SYNC_SERVER_URL`).
pub const DEFAULT_SYNC_URL: &str = "wss://klex.kruxsys.com";

/// A typed address as a WebSocket URL: trimmed, `wss://` added without a scheme, http(s) → ws(s),
/// trailing slashes removed. "" stays "" (no server). None when it isn't usable.
pub fn normalise_url(raw: Option<&str>) -> Option<String> {
    let s = raw.unwrap_or("").trim();
    if s.is_empty() {
        return Some(String::new());
    }
    if s.chars().any(char::is_whitespace) {
        return None;
    }
    let mut s = match s.find("://") {
        None => format!("wss://{s}"),
        Some(i) => {
            let scheme = match s[..i].to_lowercase().as_str() {
                "ws" | "http" => "ws",
                "wss" | "https" => "wss",
                _ => return None,
            };
            format!("{scheme}{}", &s[i..])
        }
    };
    let after = &s[s.find("://").unwrap() + 3..];
    let host = after
        .split('/')
        .next()
        .unwrap_or("")
        .split('?')
        .next()
        .unwrap_or("")
        .split(':')
        .next()
        .unwrap_or("");
    if host.is_empty() || host.starts_with('.') || host.ends_with('.') {
        return None;
    }
    while s.ends_with('/') {
        s.pop();
    }
    Some(s)
}

/// Blank or a retired server: give way to the default.
pub fn is_stale_url(stored: Option<&str>) -> bool {
    let s = stored.unwrap_or("").trim();
    if s.is_empty() {
        return true;
    }
    let after = s.split_once("://").map(|(_, r)| r).unwrap_or(s);
    let host = after
        .split('/')
        .next()
        .unwrap_or("")
        .split('?')
        .next()
        .unwrap_or("")
        .split(':')
        .next()
        .unwrap_or("");
    let host = host.trim_end_matches('.').to_lowercase();
    host == "plexsync.209.wf" || host == "krex.kruxsys.com"
}

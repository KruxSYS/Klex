//! Message shapes for the Klex watch-party server (port of Android `SyncProtocol`).
//!
//! The wire contract is `service/sync/src/ws/protocol.js` and the "Wire contract" in
//! `service/sync/README.md`; the web player must be able to read everything sent from here. The
//! outgoing frames are byte-for-byte what Android 2.7.1 sends (see `frame.rs`, golden tests).

use serde_json::Value;

use super::frame::{Obj, Val};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum SyncMode {
    #[default]
    None,
    Host,
    Client,
}

/// A room from the `hosts` list.
#[derive(Debug, Clone, PartialEq)]
pub struct HostRow {
    pub key: String,
    pub host_name: String,
    pub client_count: i64,
    pub server_name: Option<String>,
    pub media_title: Option<String>,
    pub media_type: Option<String>,
    pub playing: bool,
    /// A server-run live channel (AutoHost) rather than someone's room.
    pub is_channel: bool,
    /// Time left in what's playing when the list was sent, if the server knows the length.
    pub remaining_ms: Option<i64>,
    pub channel_group: Option<String>,
    pub channel_order: i64,
    /// The server (Plex machineIdentifier, `jf:<id>`, `emby:<id>`) the room belongs to.
    pub server_id: Option<String>,
}

impl HostRow {
    /// A row with only the fields the tests care about.
    pub fn simple(key: &str, server_id: Option<&str>, is_channel: bool) -> Self {
        HostRow {
            key: key.into(),
            host_name: key.into(),
            client_count: 0,
            server_name: None,
            media_title: None,
            media_type: None,
            playing: false,
            is_channel,
            remaining_ms: None,
            channel_group: None,
            channel_order: i32::MAX as i64,
            server_id: server_id.map(Into::into),
        }
    }
}

/// A server the sync server verified our access to (the `auth` reply).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AuthServer {
    pub server_id: String,
    pub server_name: String,
    pub owned: bool,
    pub can_manage: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AuthResult {
    pub ok: bool,
    pub servers: Vec<AuthServer>,
}

/// A peer from the `clients` snapshot.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PeerRow {
    pub id: String,
    pub name: String,
    /// "host" or "client"
    pub role: String,
    pub pos_ms: i64,
    pub buffered_ms: i64,
    pub playback_state: String,
    pub playing: bool,
}

/// One signed-in source as the sync server checks it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Cred {
    pub kind: String,
    pub token: String,
    pub url: Option<String>,
    pub user_id: Option<String>,
    pub device_id: Option<String>,
}

impl Cred {
    pub fn plex(token: &str) -> Self {
        Cred {
            kind: "plex".into(),
            token: token.into(),
            url: None,
            user_id: None,
            device_id: None,
        }
    }
    pub fn jellyfin(token: &str, url: &str) -> Self {
        Cred {
            kind: "jellyfin".into(),
            token: token.into(),
            url: Some(url.into()),
            user_id: None,
            device_id: None,
        }
    }
    pub fn emby(token: &str, url: &str, user_id: &str, device_id: &str) -> Self {
        Cred {
            kind: "emby".into(),
            token: token.into(),
            url: Some(url.into()),
            user_id: Some(user_id.into()),
            device_id: Some(device_id.into()),
        }
    }
    fn to_obj(&self) -> Obj {
        Obj::new()
            .put("kind", &self.kind)
            .put("token", &self.token)
            .put_opt("url", self.url.as_ref())
            .put_opt("userId", self.user_id.as_ref())
            .put_opt("deviceId", self.device_id.as_ref())
    }
}

/// What the host is playing, for the `media` payload (webui `buildHostMediaPayload`).
#[derive(Debug, Clone, PartialEq, Default)]
pub struct MediaInfo {
    pub rating_key: String,
    pub kind: Option<String>,
    pub grandparent_title: Option<String>,
    pub parent_title: Option<String>,
    pub parent_index: Option<i64>,
    pub index: Option<i64>,
    pub year: Option<i64>,
    pub guid: Option<String>,
    pub duration_ms: Option<i64>,
}

/// Which backend a host's item comes from.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MediaBackend {
    Plex,
    Jellyfin,
    Emby,
}

/// The server a host state names (`source`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SourceRef {
    pub server_id: String,
    pub server_name: String,
}

pub const TAG: &str = "PlexSyncWS";

/// The server closes these rooms itself, so a client ends its session rather than retrying.
pub const CLIENT_ROOM_END_CODES: &[&str] = &[
    "ROOM_CLOSED",
    "HOST_DISCONNECTED",
    "ROOM_GONE",
    "NO_ROOM",
    "ROOM_FULL",
    "NOT_JOINED",
    "NO_ACCESS",
];

/// The server refused the session outright.
pub const SESSION_REFUSED_CODES: &[&str] = &[
    "TOO_MANY_ROOMS",
    "TOO_MANY_CONNECTIONS",
    "AUTH_REQUIRED",
    "AUTH_FAILED",
    "NO_ACCESS",
    "SERVER_MISMATCH",
];

/// Codes about our sign-in, shown on the Sync screen rather than as a toast while browsing.
pub const AUTH_CODES: &[&str] = &["AUTH_REQUIRED", "AUTH_FAILED", "AUTH_UNAVAILABLE"];

/// Most sign-ins one `auth` frame may carry (the sync server's limit).
pub const MAX_CREDS: usize = 6;

/// Close codes the server uses when it ends a room or refuses a connection: retrying can't help.
pub fn is_terminal_close_code(code: u16) -> bool {
    (4001..=4003).contains(&code)
}

// ------------------- outgoing -------------------

pub fn auth(token: &str) -> Obj {
    Obj::new().put("t", "auth").put("token", token)
}

pub fn auth_jellyfin(url: &str, token: &str) -> Obj {
    Obj::new()
        .put("t", "auth")
        .put("kind", "jellyfin")
        .put("url", url)
        .put("token", token)
}

pub fn auth_emby(url: &str, token: &str, user_id: &str, device_id: &str) -> Obj {
    Obj::new()
        .put("t", "auth")
        .put("kind", "emby")
        .put("url", url)
        .put("token", token)
        .put("userId", user_id)
        .put("deviceId", device_id)
}

/// The first frame of a connection. One source: exactly the pre-2.7 frame; several:
/// `{t:auth, creds:[…]}`, Plex first, at most [`MAX_CREDS`]. None with no source.
pub fn auth_for(creds: &[Cred]) -> Option<Obj> {
    let mut list: Vec<&Cred> = creds.iter().collect();
    // Stable sort, as Kotlin's sortedBy.
    list.sort_by_key(|c| if c.kind == "plex" { 0 } else { 1 });
    list.truncate(MAX_CREDS);
    match list.as_slice() {
        [] => None,
        [c] => Some(match c.kind.as_str() {
            "jellyfin" => auth_jellyfin(c.url.as_deref().unwrap_or(""), &c.token),
            "emby" => auth_emby(
                c.url.as_deref().unwrap_or(""),
                &c.token,
                c.user_id.as_deref().unwrap_or(""),
                c.device_id.as_deref().unwrap_or(""),
            ),
            _ => auth(&c.token),
        }),
        many => Some(Obj::new().put("t", "auth").put(
            "creds",
            Val::Arr(many.iter().map(|c| Val::Obj(c.to_obj())).collect()),
        )),
    }
}

pub fn hello_host(name: &str, server_id: Option<&str>) -> Obj {
    let o = Obj::new()
        .put("t", "hello")
        .put("role", "host")
        .put("name", name);
    match server_id {
        Some(id) if !id.trim().is_empty() => o.put("serverId", id),
        _ => o,
    }
}

pub fn hello_client(key: &str, name: &str) -> Obj {
    Obj::new()
        .put("t", "hello")
        .put("role", "client")
        .put("key", key)
        .put("name", name)
}

pub fn list_hosts() -> Obj {
    Obj::new().put("t", "listHosts")
}

pub fn ping(now_ms: i64) -> Obj {
    Obj::new().put("t", "ping").put("ts", now_ms)
}

pub fn notify(text: &str) -> Obj {
    // ttlMs must be a number: the server clamps a string to its 1500 ms minimum.
    Obj::new()
        .put("t", "notify")
        .put("level", "info")
        .put("ttlMs", 6000)
        .put("text", text)
}

/// `base_v` is the last stateV seen (negative = none); the server rejects a stale control.
/// Actions: play / pause / seek / stop, and `skip` in a live channel (as the web player sends).
pub fn control(action: &str, pos_ms: Option<i64>, base_v: i64) -> Obj {
    let o = Obj::new()
        .put("t", "control")
        .put("action", action)
        .put_opt("posMs", pos_ms);
    if base_v >= 0 {
        o.put("baseV", base_v)
    } else {
        o
    }
}

/// `playback_state` uses the web viewer's words: playing / paused / buffering / ended.
pub fn client_state(pos_ms: i64, buffered_ms: i64, playing: bool, playback_state: &str) -> Obj {
    Obj::new()
        .put("t", "clientState")
        .put("posMs", pos_ms)
        .put("bufferedMs", buffered_ms)
        .put("playing", playing)
        .put("playbackState", playback_state)
}

/// The host's `media` payload; [`Val::Null`] without an item. `meta` is used only when it is
/// the same item.
pub fn host_media(
    rating_key: Option<&str>,
    kind: Option<&str>,
    title: Option<&str>,
    meta: Option<&MediaInfo>,
    backend: MediaBackend,
) -> Val {
    let Some(rk) = rating_key.filter(|s| !s.trim().is_empty()) else {
        return Val::Null;
    };
    let m = meta.filter(|m| m.rating_key == rk);
    let o = Obj::new()
        .put("id", rk)
        .put("ratingKey", rk)
        .put("key", rk)
        .put(
            "type",
            kind.map(str::to_string)
                .or_else(|| m.and_then(|m| m.kind.clone())),
        )
        .put("title", title)
        .put(
            "grandparentTitle",
            m.and_then(|m| m.grandparent_title.clone()),
        )
        .put("parentTitle", m.and_then(|m| m.parent_title.clone()))
        .put("parentIndex", m.and_then(|m| m.parent_index))
        .put("index", m.and_then(|m| m.index))
        .put("year", m.and_then(|m| m.year))
        .put("guid", m.and_then(|m| m.guid.clone()))
        .put("durationMs", m.and_then(|m| m.duration_ms));
    Val::Obj(match backend {
        MediaBackend::Jellyfin => o.put("backend", "jellyfin"),
        MediaBackend::Emby => o.put("backend", "emby"),
        // Kept for older Android clients, which look here first.
        MediaBackend::Plex => o.put("plex", Obj::new().put("ratingKey", rk)),
    })
}

fn source(server: Option<&SourceRef>) -> Val {
    match server {
        None => Val::Null,
        Some(s) => Val::Obj(
            Obj::new()
                .put("serverId", &s.server_id)
                .put("serverName", &s.server_name),
        ),
    }
}

pub fn host_state(server: &SourceRef, media: Val, playing: bool, pos_ms: i64, dur_ms: i64) -> Obj {
    let o = Obj::new()
        .put("t", "state")
        .put("source", source(Some(server)))
        .put("media", media)
        .put("playing", playing)
        .put("posMs", pos_ms)
        .put("rate", 1.0);
    if dur_ms > 0 {
        o.put("durMs", dur_ms)
    } else {
        o
    }
}

/// "Nothing playing", as the web host sends on stop.
pub fn host_stopped(server: Option<&SourceRef>) -> Obj {
    Obj::new()
        .put("t", "state")
        .put("source", source(server))
        .put("media", Val::Null)
        .put("playing", false)
        .put("posMs", 0)
        .put("rate", 1.0)
        .put("durMs", Val::Null)
}

// ------------------- incoming -------------------

/// org.json `str()`: null, missing and blank are absent; numbers and booleans as their text.
pub fn jstr(v: &Value, key: &str) -> Option<String> {
    match v.get(key)? {
        Value::String(s) if !s.trim().is_empty() => Some(s.clone()),
        Value::Number(n) => Some(n.to_string()),
        Value::Bool(b) => Some(b.to_string()),
        _ => None,
    }
}

/// org.json `optLong`: numbers (truncated) and numeric strings; else the fallback.
pub fn jlong(v: &Value, key: &str, fallback: i64) -> i64 {
    match v.get(key) {
        Some(Value::Number(n)) => n
            .as_i64()
            .or_else(|| n.as_f64().map(|f| f as i64))
            .unwrap_or(fallback),
        Some(Value::String(s)) => s
            .trim()
            .parse::<f64>()
            .map(|f| f as i64)
            .unwrap_or(fallback),
        _ => fallback,
    }
}

/// org.json `optBoolean`: true/false or their text.
pub fn jbool(v: &Value, key: &str, fallback: bool) -> bool {
    match v.get(key) {
        Some(Value::Bool(b)) => *b,
        Some(Value::String(s)) if s.eq_ignore_ascii_case("true") => true,
        Some(Value::String(s)) if s.eq_ignore_ascii_case("false") => false,
        _ => fallback,
    }
}

fn jobj<'a>(v: &'a Value, key: &str) -> Option<&'a Value> {
    v.get(key).filter(|o| o.is_object())
}

/// The host's item from a state. Shapes on the wire: media.plex.ratingKey (older Android),
/// media.ratingKey (web, current apps), state.ratingKey, media.id as a bare number or "plex:<rk>".
///
/// The id comes from another device and goes into requests to our own server, with our token, so only a
/// plain id is taken: "../sections/all/refresh?x=" would call something else there. (The sync server
/// drops such ids too, but the address of that server is a setting.)
pub fn extract_rating_key(state: &Value) -> Option<String> {
    raw_rating_key(state).filter(|id| {
        (1..=64).contains(&id.len())
            && id
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    })
}

fn raw_rating_key(state: &Value) -> Option<String> {
    let media = jobj(state, "media");
    if let Some(rk) = media
        .and_then(|m| jobj(m, "plex"))
        .and_then(|p| jstr(p, "ratingKey"))
    {
        return Some(rk);
    }
    if let Some(rk) = media.and_then(|m| jstr(m, "ratingKey")) {
        return Some(rk);
    }
    if let Some(rk) = jstr(state, "ratingKey") {
        return Some(rk);
    }
    let id = jstr(media?, "id")?;
    let id = id.strip_prefix("plex:").unwrap_or(&id).trim().to_string();
    (!id.is_empty() && id.chars().all(|c| c.is_ascii_digit())).then_some(id)
}

pub fn extract_type(state: &Value) -> Option<String> {
    jobj(state, "media")
        .and_then(|m| jstr(m, "type"))
        .or_else(|| jstr(state, "type"))
}

/// The server a host state names (`source.serverId`).
pub fn extract_server_id(state: &Value) -> Option<String> {
    jobj(state, "source").and_then(|s| jstr(s, "serverId"))
}

pub fn parse_hosts(msg: &Value) -> Vec<HostRow> {
    let server_time = jlong(msg, "serverTime", 0);
    let Some(arr) = msg.get("hosts").and_then(Value::as_array) else {
        return Vec::new();
    };
    arr.iter()
        .filter(|o| o.is_object())
        .filter_map(|o| {
            // key is null when the server hides room keys; such a room can't be joined.
            let key = jstr(o, "key")?;
            let source = jobj(o, "source");
            let media = jobj(o, "media");
            let playing = jbool(o, "playing", false);
            let channel = jobj(o, "channel");
            // Only AutoHost sends media.duration.
            let duration = media.map(|m| jlong(m, "duration", 0)).filter(|d| *d > 0);
            let remaining = duration.map(|d| {
                let since = if playing && server_time > 0 {
                    (server_time - jlong(o, "updatedAt", server_time)).max(0)
                } else {
                    0
                };
                (d - jlong(o, "posMs", 0) - since).max(0)
            });
            Some(HostRow {
                key,
                host_name: jstr(o, "hostName").unwrap_or_else(|| "Host".into()),
                client_count: jlong(o, "clientCount", 0),
                server_name: source.and_then(|s| jstr(s, "serverName")),
                media_title: media.and_then(|m| jstr(m, "title")),
                media_type: media.and_then(|m| jstr(m, "type")),
                playing,
                is_channel: jbool(o, "isAutoHost", false),
                remaining_ms: remaining,
                channel_group: channel.and_then(|c| jstr(c, "group")),
                channel_order: channel
                    .map(|c| jlong(c, "order", i32::MAX as i64))
                    .unwrap_or(i32::MAX as i64),
                server_id: jstr(o, "serverId").or_else(|| source.and_then(|s| jstr(s, "serverId"))),
            })
        })
        .collect()
}

/// The rooms and channels of one server; nothing without a current server; rows without a
/// server id (an older, unscoped sync server) are kept only when no row has one.
pub fn hosts_for_server(rows: &[HostRow], server_id: Option<&str>) -> Vec<HostRow> {
    let Some(id) = server_id.filter(|s| !s.trim().is_empty()) else {
        return Vec::new();
    };
    if rows.iter().all(|r| r.server_id.is_none()) {
        return rows.to_vec();
    }
    rows.iter()
        .filter(|r| r.server_id.as_deref() == Some(id))
        .cloned()
        .collect()
}

/// The rooms on any of `server_ids`, in that order; no channels on `jf:` / `emby:` servers.
pub fn hosts_for_servers(rows: &[HostRow], server_ids: &[&str]) -> Vec<HostRow> {
    let mut ids: Vec<&str> = Vec::new();
    for id in server_ids.iter().filter(|s| !s.trim().is_empty()) {
        if !ids.contains(id) {
            ids.push(id);
        }
    }
    if ids.is_empty() {
        return Vec::new();
    }
    if rows.iter().all(|r| r.server_id.is_none()) {
        return rows.to_vec();
    }
    ids.iter()
        .flat_map(|id| {
            rows.iter()
                .filter(move |r| {
                    r.server_id.as_deref() == Some(*id)
                        && !(r.is_channel && is_media_browser_scope(Some(id)))
                })
                .cloned()
        })
        .collect()
}

/// A Jellyfin (`jf:`) or Emby (`emby:`) server id: no channels, Jellyfin-style wording.
pub fn is_media_browser_scope(server_id: Option<&str>) -> bool {
    server_id.is_some_and(|s| s.starts_with("jf:") || s.starts_with("emby:"))
}

pub fn parse_auth(msg: &Value) -> AuthResult {
    let servers = msg
        .get("servers")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter(|o| o.is_object())
                .filter_map(|o| {
                    Some(AuthServer {
                        server_id: jstr(o, "serverId")?,
                        server_name: jstr(o, "serverName").unwrap_or_else(|| "Plex server".into()),
                        owned: jbool(o, "owned", false),
                        can_manage: jbool(o, "canManage", false),
                    })
                })
                .collect()
        })
        .unwrap_or_default();
    AuthResult {
        ok: jbool(msg, "ok", false),
        servers,
    }
}

pub fn parse_peers(msg: &Value) -> Vec<PeerRow> {
    let Some(arr) = msg.get("peers").and_then(Value::as_array) else {
        return Vec::new();
    };
    arr.iter()
        .filter(|o| o.is_object())
        .filter_map(|o| {
            let id = jstr(o, "id")?;
            let role = jstr(o, "role").unwrap_or_else(|| "client".into());
            Some(PeerRow {
                id,
                name: jstr(o, "name").unwrap_or_else(|| {
                    if role == "host" {
                        "Host".into()
                    } else {
                        "Client".into()
                    }
                }),
                pos_ms: jlong(o, "posMs", 0).max(0),
                buffered_ms: jlong(o, "bufferedMs", 0).max(0),
                playback_state: jstr(o, "playbackState").unwrap_or_else(|| "unknown".into()),
                playing: jbool(o, "playing", false),
                role,
            })
        })
        .collect()
}

/// `welcome.channel` (a client that joined a live channel's room).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChannelInfo {
    pub id: String,
    pub name: String,
    pub can_control: bool,
    pub paused: bool,
}

pub fn parse_welcome_channel(msg: &Value) -> Option<ChannelInfo> {
    let c = jobj(msg, "channel")?;
    Some(ChannelInfo {
        id: jstr(c, "id").unwrap_or_default(),
        name: jstr(c, "name").unwrap_or_else(|| "Live channel".into()),
        can_control: jbool(c, "canControl", false),
        paused: jbool(c, "paused", false),
    })
}

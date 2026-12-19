//! Live channel management (the web player's `channels.js` manager): the `channel*` frames, the
//! `channels` reply, `auth.limits`, and [`ChannelState`], the part of a [`super::room::Room`] that
//! keeps what the sync server said about channels.
//!
//! Wire contract: `service/sync/README.md` › Wire contract. Channels are Plex-only; a channel
//! belongs to its creator, and only the creator or the server's owner may edit, delete or control
//! it (`canAdmin`); any manager may create and reorder. No frame here ever carries a token: the
//! sync server gets only item metadata.

use std::collections::HashMap;

use serde_json::Value;

use super::frame::{Obj, Val};
use super::protocol::{AuthServer, is_media_browser_scope, jbool, jlong, jstr, parse_auth};

/// What a channel plays from, kept on the server for editing.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChannelSource {
    /// show | season | movie | collection | playlist
    pub kind: String,
    pub rating_key: String,
    pub title: String,
}

impl ChannelSource {
    pub fn new(kind: &str, rating_key: &str, title: &str) -> Self {
        ChannelSource {
            kind: kind.into(),
            rating_key: rating_key.into(),
            title: title.into(),
        }
    }

    /// "Whole show", "Season", "Movie", "Collection", "Playlist".
    pub fn kind_label(&self) -> &str {
        kind_label(&self.kind)
    }

    fn to_obj(&self) -> Obj {
        Obj::new()
            .put("kind", &self.kind)
            .put("ratingKey", &self.rating_key)
            .put("title", &self.title)
    }
}

pub fn kind_label(kind: &str) -> &str {
    match kind {
        "show" => "Whole show",
        "season" => "Season",
        "movie" => "Movie",
        "collection" => "Collection",
        "playlist" => "Playlist",
        other => other,
    }
}

/// One playable item of a channel (a movie or an episode).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChannelItem {
    pub rating_key: String,
    /// movie | episode
    pub kind: String,
    pub title: String,
    pub grandparent_title: Option<String>,
    pub parent_title: Option<String>,
    pub parent_index: Option<i64>,
    pub index: Option<i64>,
    pub year: Option<i64>,
    pub guid: Option<String>,
    pub duration_ms: i64,
}

impl ChannelItem {
    /// The web player's item shape, nulls included, in its key order.
    fn to_obj(&self) -> Obj {
        Obj::new()
            .put("ratingKey", &self.rating_key)
            .put("type", &self.kind)
            .put("title", &self.title)
            .put("grandparentTitle", self.grandparent_title.clone())
            .put("parentTitle", self.parent_title.clone())
            .put("parentIndex", self.parent_index)
            .put("index", self.index)
            .put("year", self.year)
            .put("guid", self.guid.clone())
            .put("durationMs", self.duration_ms)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum ChannelMode {
    #[default]
    InOrder,
    Shuffle,
}

impl ChannelMode {
    pub fn wire(self) -> &'static str {
        match self {
            ChannelMode::InOrder => "inOrder",
            ChannelMode::Shuffle => "shuffle",
        }
    }
    pub fn from_wire(s: Option<&str>) -> Self {
        if s == Some("shuffle") {
            ChannelMode::Shuffle
        } else {
            ChannelMode::InOrder
        }
    }
    pub fn label(self) -> &'static str {
        match self {
            ChannelMode::InOrder => "In order",
            ChannelMode::Shuffle => "Shuffle",
        }
    }
}

/// What a channel is playing now (`channels[].now`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChannelNow {
    pub rating_key: Option<String>,
    pub title: String,
    pub grandparent_title: Option<String>,
    pub parent_index: Option<i64>,
    pub index: Option<i64>,
    pub kind: Option<String>,
    pub offset_ms: i64,
    pub duration_ms: i64,
}

impl ChannelNow {
    /// "Show · Title" or "Title".
    pub fn label(&self) -> String {
        match &self.grandparent_title {
            Some(g) => format!("{g} · {}", self.title),
            None => self.title.clone(),
        }
    }
}

/// A channel from the `channels` reply, with the v2 fields computed for this connection.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChannelRow {
    pub id: String,
    pub name: String,
    pub group: String,
    pub order: i64,
    pub mode: ChannelMode,
    pub room_key: Option<String>,
    pub sources: Vec<ChannelSource>,
    pub item_count: i64,
    pub total_ms: i64,
    pub now: Option<ChannelNow>,
    pub paused: bool,
    pub mine: bool,
    pub can_admin: bool,
    pub creator_name: Option<String>,
    pub viewers: i64,
}

/// `auth.limits` (the web player's defaults when a server doesn't send them).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ChannelLimits {
    pub channels_per_server: i64,
    pub items_per_channel: i64,
    pub servers_per_account: i64,
}

impl Default for ChannelLimits {
    fn default() -> Self {
        ChannelLimits {
            channels_per_server: 5,
            items_per_channel: 500,
            servers_per_account: 3,
        }
    }
}

// ------------------- outgoing -------------------

pub fn channel_list(server_id: &str) -> Obj {
    Obj::new()
        .put("t", "channelList")
        .put("serverId", server_id)
}

/// Create (no `id`) or update a channel. `items` come from [`crate::plex::channel_lib`]'s
/// expansion; nothing here can carry a token.
pub fn channel_save(
    server_id: &str,
    id: Option<&str>,
    name: &str,
    group: &str,
    mode: ChannelMode,
    sources: &[ChannelSource],
    items: &[ChannelItem],
) -> Obj {
    let channel = Obj::new()
        .put_opt("id", id.filter(|s| !s.trim().is_empty()))
        .put("name", name)
        .put("group", group)
        .put("mode", mode.wire())
        .put(
            "sources",
            Val::Arr(sources.iter().map(|s| Val::Obj(s.to_obj())).collect()),
        )
        .put(
            "items",
            Val::Arr(items.iter().map(|i| Val::Obj(i.to_obj())).collect()),
        );
    Obj::new()
        .put("t", "channelSave")
        .put("serverId", server_id)
        .put("channel", channel)
}

pub fn channel_delete(server_id: &str, id: &str) -> Obj {
    Obj::new()
        .put("t", "channelDelete")
        .put("serverId", server_id)
        .put("id", id)
}

/// Every channel id of the server, in the new order.
pub fn channel_reorder(server_id: &str, ids: &[String]) -> Obj {
    Obj::new()
        .put("t", "channelReorder")
        .put("serverId", server_id)
        .put(
            "ids",
            Val::Arr(ids.iter().map(|i| Val::Str(i.clone())).collect()),
        )
}

/// pause | play | skip, by the creator or the server owner. `rating_key` = what was on when the
/// user pressed it (the server answers STALE_CONTROL when that moved on).
pub fn channel_control(server_id: &str, id: &str, action: &str, rating_key: Option<&str>) -> Obj {
    Obj::new()
        .put("t", "channelControl")
        .put("serverId", server_id)
        .put("id", id)
        .put("action", action)
        .put_opt("ratingKey", rating_key)
}

/// Two channels swapped: the full id list for `channelReorder`, None when `i`/`i+d` is outside.
pub fn reorder_ids(rows: &[ChannelRow], i: usize, up: bool) -> Option<Vec<String>> {
    let j = if up { i.checked_sub(1)? } else { i + 1 };
    if i >= rows.len() || j >= rows.len() {
        return None;
    }
    let mut ids: Vec<String> = rows.iter().map(|c| c.id.clone()).collect();
    ids.swap(i, j);
    Some(ids)
}

// ------------------- incoming -------------------

fn jopt_long(v: &Value, key: &str) -> Option<i64> {
    match v.get(key) {
        Some(Value::Number(_)) | Some(Value::String(_)) => {
            let n = jlong(v, key, i64::MIN);
            (n != i64::MIN).then_some(n)
        }
        _ => None,
    }
}

fn parse_source(o: &Value) -> Option<ChannelSource> {
    Some(ChannelSource {
        kind: jstr(o, "kind")?,
        rating_key: jstr(o, "ratingKey")?,
        title: jstr(o, "title").unwrap_or_default(),
    })
}

fn parse_now(o: &Value) -> Option<ChannelNow> {
    if !o.is_object() {
        return None;
    }
    Some(ChannelNow {
        rating_key: jstr(o, "ratingKey"),
        title: jstr(o, "title").unwrap_or_else(|| "Untitled".into()),
        grandparent_title: jstr(o, "grandparentTitle"),
        parent_index: jopt_long(o, "parentIndex"),
        index: jopt_long(o, "index"),
        kind: jstr(o, "type"),
        offset_ms: jlong(o, "offsetMs", 0).max(0),
        duration_ms: jlong(o, "durationMs", 0).max(0),
    })
}

fn parse_row(o: &Value) -> Option<ChannelRow> {
    let items = o.get("items").and_then(Value::as_array);
    Some(ChannelRow {
        id: jstr(o, "id")?,
        name: jstr(o, "name").unwrap_or_else(|| "Live channel".into()),
        group: jstr(o, "group").unwrap_or_default(),
        order: jlong(o, "order", i32::MAX as i64),
        mode: ChannelMode::from_wire(jstr(o, "mode").as_deref()),
        room_key: jstr(o, "roomKey"),
        sources: o
            .get("sources")
            .and_then(Value::as_array)
            .map(|a| a.iter().filter_map(parse_source).collect())
            .unwrap_or_default(),
        item_count: jopt_long(o, "itemCount")
            .unwrap_or_else(|| items.map(|a| a.len() as i64).unwrap_or(0)),
        total_ms: jopt_long(o, "totalMs").unwrap_or_else(|| {
            items
                .map(|a| a.iter().map(|i| jlong(i, "durationMs", 0).max(0)).sum())
                .unwrap_or(0)
        }),
        now: o.get("now").and_then(parse_now),
        paused: jbool(o, "paused", false),
        mine: jbool(o, "mine", false),
        can_admin: jbool(o, "canAdmin", false),
        creator_name: jstr(o, "creatorName"),
        viewers: jlong(o, "viewers", 0).max(0),
    })
}

/// The `channels` reply: its server and rows, in the server's order. None without a serverId.
pub fn parse_channels(msg: &Value) -> Option<(String, Vec<ChannelRow>)> {
    let server = jstr(msg, "serverId")?;
    let rows = msg
        .get("channels")
        .and_then(Value::as_array)
        .map(|a| {
            a.iter()
                .filter(|o| o.is_object())
                .filter_map(parse_row)
                .collect()
        })
        .unwrap_or_default();
    Some((server, rows))
}

/// `auth.limits`; the defaults for anything missing.
pub fn parse_limits(msg: &Value) -> ChannelLimits {
    let d = ChannelLimits::default();
    match msg.get("limits").filter(|l| l.is_object()) {
        None => d,
        Some(l) => ChannelLimits {
            channels_per_server: jlong(l, "channelsPerServer", d.channels_per_server).max(0),
            items_per_channel: jlong(l, "itemsPerChannel", d.items_per_channel).max(1),
            servers_per_account: jlong(l, "serversPerAccount", d.servers_per_account).max(0),
        },
    }
}

/// "Created by you" / "Created by Carol" / "Created by another user".
pub fn creator_label(c: &ChannelRow) -> String {
    if c.mine {
        "Created by you".into()
    } else {
        match &c.creator_name {
            Some(n) => format!("Created by {n}"),
            None => "Created by another user".into(),
        }
    }
}

/// A loop's length as the web player words it: "45 min", "3 h 5 min", "4 days".
pub fn fmt_duration(ms: i64) -> String {
    let m = (ms.max(0) as f64 / 60000.0).round() as i64;
    if m < 60 {
        return format!("{m} min");
    }
    let h = m / 60;
    if h >= 48 {
        format!("{} days", (h as f64 / 24.0).round() as i64)
    } else {
        format!("{h} h {} min", m % 60)
    }
}

/// The codes a `channel*` message may be refused with. None of them ends a room.
pub const CHANNEL_CODES: &[&str] = &[
    "NOT_MANAGER",
    "NOT_CHANNEL_OWNER",
    "LIMIT_REACHED",
    "BAD_CHANNEL",
    "NO_CHANNEL",
];

/// A refusal from the sync server, already in plain words.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChannelError {
    pub code: String,
    pub text: String,
}

/// What the sync server said about channels on this connection.
#[derive(Debug, Clone, Default)]
pub struct ChannelState {
    /// Every server the sync server verified (Plex and Jellyfin/Emby), in its order.
    pub servers: Vec<AuthServer>,
    pub limits: ChannelLimits,
    /// The last `channels` list per server.
    pub lists: HashMap<String, Vec<ChannelRow>>,
    /// The last refusal (cleared by the next `channels` reply).
    pub error: Option<ChannelError>,
    /// Bumped on every `channels` reply and every channel refusal, so a screen can tell its
    /// request was answered.
    pub rev: u64,
    /// A `channelControl` of ours is waiting for its answer (STALE_CONTROL re-asks for the list).
    pub control_pending: Option<String>,
}

impl ChannelState {
    pub fn clear(&mut self) {
        *self = ChannelState::default();
    }

    /// The `auth` reply: servers and limits.
    pub fn on_auth(&mut self, msg: &Value) {
        let a = parse_auth(msg);
        if a.ok {
            self.servers = a.servers;
            self.limits = parse_limits(msg);
        }
    }

    /// The `channels` reply.
    pub fn on_channels(&mut self, msg: &Value) -> bool {
        let Some((server, rows)) = parse_channels(msg) else {
            return false;
        };
        self.lists.insert(server, rows);
        self.error = None;
        self.control_pending = None;
        self.rev += 1;
        true
    }

    /// A channel refusal. True when it was one (the caller must not toast or end anything);
    /// `Some(server)` in the second place when the list should be asked for again.
    pub fn on_error(
        &mut self,
        code: &str,
        message: Option<&str>,
        max: Option<i64>,
    ) -> (bool, Option<String>) {
        if code == "STALE_CONTROL" {
            // A stale in-room control is ignored as before; ours from the manager re-lists.
            return match self.control_pending.take() {
                Some(server) => {
                    self.rev += 1;
                    (true, Some(server))
                }
                None => (false, None),
            };
        }
        if !CHANNEL_CODES.contains(&code) {
            return (false, None);
        }
        self.error = Some(ChannelError {
            code: code.into(),
            text: super::errors::channel_message(code, message, max),
        });
        self.rev += 1;
        // Someone else's channel moved on or went away: show the fresh list.
        let relist = if code == "NOT_CHANNEL_OWNER" {
            self.control_pending.take()
        } else {
            self.control_pending = None;
            None
        };
        (true, relist)
    }

    /// Plex servers we may make channels on.
    pub fn manageable(&self) -> Vec<&AuthServer> {
        self.servers
            .iter()
            .filter(|s| s.can_manage && !is_media_browser_scope(Some(&s.server_id)))
            .collect()
    }

    /// Every verified Plex server (the manager's picker lists the others greyed out).
    pub fn plex_servers(&self) -> Vec<&AuthServer> {
        self.servers
            .iter()
            .filter(|s| !is_media_browser_scope(Some(&s.server_id)))
            .collect()
    }

    pub fn can_manage(&self, server_id: &str) -> bool {
        self.manageable().iter().any(|s| s.server_id == server_id)
    }

    pub fn list(&self, server_id: &str) -> &[ChannelRow] {
        self.lists.get(server_id).map(Vec::as_slice).unwrap_or(&[])
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn item(rk: &str, dur: i64) -> ChannelItem {
        ChannelItem {
            rating_key: rk.into(),
            kind: "episode".into(),
            title: "Pilot".into(),
            grandparent_title: Some("Show".into()),
            parent_title: None,
            parent_index: Some(1),
            index: Some(2),
            year: None,
            guid: Some("plex://episode/abc".into()),
            duration_ms: dur,
        }
    }

    #[test]
    fn save_without_id_creates_and_carries_no_token() {
        let f = channel_save(
            "srv",
            None,
            "Cartoons",
            "Kids",
            ChannelMode::Shuffle,
            &[ChannelSource::new("show", "10", "Show")],
            &[item("11", 1_200_000)],
        )
        .to_string();
        assert_eq!(
            f,
            r#"{"t":"channelSave","serverId":"srv","channel":{"name":"Cartoons","group":"Kids","mode":"shuffle","sources":[{"kind":"show","ratingKey":"10","title":"Show"}],"items":[{"ratingKey":"11","type":"episode","title":"Pilot","grandparentTitle":"Show","parentTitle":null,"parentIndex":1,"index":2,"year":null,"guid":"plex:\/\/episode\/abc","durationMs":1200000}]}}"#
        );
        assert!(!f.to_lowercase().contains("token"));
    }

    #[test]
    fn save_with_id_updates() {
        let f = channel_save("srv", Some("abc"), "N", "", ChannelMode::InOrder, &[], &[]);
        let v: Value = serde_json::from_str(&f.to_string()).unwrap();
        assert_eq!(v["channel"]["id"], "abc");
        assert_eq!(v["channel"]["mode"], "inOrder");
        // A blank id is a create.
        let f = channel_save("srv", Some(" "), "N", "", ChannelMode::InOrder, &[], &[]);
        assert!(!f.to_string().contains("\"id\""));
    }

    #[test]
    fn other_frames() {
        assert_eq!(
            channel_list("s").to_string(),
            r#"{"t":"channelList","serverId":"s"}"#
        );
        assert_eq!(
            channel_delete("s", "i").to_string(),
            r#"{"t":"channelDelete","serverId":"s","id":"i"}"#
        );
        assert_eq!(
            channel_reorder("s", &["b".into(), "a".into()]).to_string(),
            r#"{"t":"channelReorder","serverId":"s","ids":["b","a"]}"#
        );
        assert_eq!(
            channel_control("s", "i", "skip", Some("42")).to_string(),
            r#"{"t":"channelControl","serverId":"s","id":"i","action":"skip","ratingKey":"42"}"#
        );
        assert_eq!(
            channel_control("s", "i", "pause", None).to_string(),
            r#"{"t":"channelControl","serverId":"s","id":"i","action":"pause"}"#
        );
    }

    fn rows(n: usize) -> Vec<ChannelRow> {
        let msg = json!({"t":"channels","serverId":"s","channels":
            (0..n).map(|i| json!({"id": format!("c{i}"), "name": format!("C{i}")})).collect::<Vec<_>>()});
        parse_channels(&msg).unwrap().1
    }

    #[test]
    fn reorder_swaps_neighbours_and_sends_every_id() {
        let r = rows(3);
        assert_eq!(reorder_ids(&r, 1, true).unwrap(), ["c1", "c0", "c2"]);
        assert_eq!(reorder_ids(&r, 1, false).unwrap(), ["c0", "c2", "c1"]);
        assert!(reorder_ids(&r, 0, true).is_none());
        assert!(reorder_ids(&r, 2, false).is_none());
    }

    #[test]
    fn parses_the_channels_reply() {
        let msg = json!({
            "t": "channels", "serverId": "srvX",
            "channels": [
                {"id": "a", "name": "Movies", "group": "Films", "order": 0, "mode": "shuffle",
                 "roomKey": "ABCD-EFGH", "sources": [{"kind": "movie", "ratingKey": "5", "title": "M"}, {"kind": "x"}],
                 "itemCount": 12, "totalMs": 3_600_000, "epochMs": 1, "viewers": 2,
                 "now": {"ratingKey": "5", "title": "M", "type": "movie", "offsetMs": 1000, "durationMs": 5000},
                 "paused": true, "mine": false, "canAdmin": true, "creatorName": "Carol"},
                {"id": "b", "items": [{"durationMs": 60000}, {"durationMs": 30000}]},
                {"name": "no id"}
            ]
        });
        let (s, r) = parse_channels(&msg).unwrap();
        assert_eq!(s, "srvX");
        assert_eq!(r.len(), 2);
        let a = &r[0];
        assert_eq!(a.mode, ChannelMode::Shuffle);
        assert_eq!(a.sources.len(), 1);
        assert_eq!(a.item_count, 12);
        assert!(a.paused && a.can_admin && !a.mine);
        assert_eq!(a.room_key.as_deref(), Some("ABCD-EFGH"));
        assert_eq!(a.now.as_ref().unwrap().label(), "M");
        assert_eq!(creator_label(a), "Created by Carol");
        let b = &r[1];
        assert_eq!(b.item_count, 2);
        assert_eq!(b.total_ms, 90_000);
        assert_eq!(b.mode, ChannelMode::InOrder);
        assert_eq!(b.name, "Live channel");
        assert_eq!(creator_label(b), "Created by another user");
        assert!(parse_channels(&json!({"t": "channels"})).is_none());
    }

    #[test]
    fn limits_and_defaults() {
        let l = parse_limits(
            &json!({"limits": {"channelsPerServer": 8, "itemsPerChannel": 300, "serversPerAccount": 2}}),
        );
        assert_eq!(
            (
                l.channels_per_server,
                l.items_per_channel,
                l.servers_per_account
            ),
            (8, 300, 2)
        );
        assert_eq!(parse_limits(&json!({"ok": true})), ChannelLimits::default());
        assert_eq!(
            parse_limits(&json!({"limits": {"channelsPerServer": 2}})).items_per_channel,
            500
        );
    }

    #[test]
    fn durations_like_the_web_player() {
        assert_eq!(fmt_duration(45 * 60_000), "45 min");
        assert_eq!(fmt_duration(185 * 60_000), "3 h 5 min");
        assert_eq!(fmt_duration(100 * 3_600_000), "4 days");
        assert_eq!(fmt_duration(0), "0 min");
    }

    #[test]
    fn state_keeps_servers_limits_lists_and_errors() {
        let mut st = ChannelState::default();
        st.on_auth(&json!({"t":"auth","ok":true,
            "servers":[{"serverId":"X","serverName":"Alice's Plex","owned":true,"canManage":true},
                       {"serverId":"Y","serverName":"Bob's","owned":false,"canManage":false},
                       {"serverId":"jf:1","serverName":"JF","owned":false,"canManage":true}],
            "limits":{"channelsPerServer":5,"itemsPerChannel":400}}));
        assert_eq!(st.limits.items_per_channel, 400);
        assert_eq!(st.manageable().len(), 1);
        assert_eq!(st.plex_servers().len(), 2);
        assert!(st.can_manage("X") && !st.can_manage("Y") && !st.can_manage("jf:1"));

        assert!(st.on_channels(&json!({"t":"channels","serverId":"X","channels":[{"id":"a"}]})));
        assert_eq!(st.list("X").len(), 1);
        assert_eq!(st.rev, 1);

        let (handled, relist) = st.on_error(
            "LIMIT_REACHED",
            Some("A Plex server can have up to 5 channels."),
            Some(5),
        );
        assert!(handled && relist.is_none());
        assert_eq!(
            st.error.as_ref().unwrap().text,
            "A Plex server can have up to 5 channels."
        );
        assert_eq!(st.rev, 2);

        // Not ours: rooms keep their own handling.
        assert_eq!(st.on_error("NO_ACCESS", None, None), (false, None));
        assert_eq!(st.on_error("STALE_CONTROL", None, None), (false, None));
        st.control_pending = Some("X".into());
        assert_eq!(
            st.on_error("STALE_CONTROL", None, None),
            (true, Some("X".into()))
        );
        st.control_pending = Some("X".into());
        assert_eq!(
            st.on_error("NOT_CHANNEL_OWNER", None, None),
            (true, Some("X".into()))
        );

        // The next list clears the error.
        st.on_channels(&json!({"t":"channels","serverId":"X","channels":[]}));
        assert!(st.error.is_none());
        // A refused auth keeps what we had.
        st.on_auth(&json!({"t":"auth","ok":false}));
        assert_eq!(st.servers.len(), 3);
    }
}

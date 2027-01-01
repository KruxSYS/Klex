//! Ports of the Android sync unit tests (DriftPolicyTest, HostPacingTest, ServerClockTest,
//! SyncFailureTest, SyncPlexOnlyTest, SyncProtocolTest, SyncScopingTest,
//! SyncUrlTest), case for case, plus golden frames: every outgoing message type byte for byte as
//! Android 2.7.1 writes it (libcore org.json: insertion order, `\/`, whole doubles as integers).

use klex_core::sync::errors::{self, Failure};
use klex_core::sync::logic::{RECONNECT_BASE_MS, RECONNECT_MAX_MS};
use klex_core::sync::*;
use serde_json::{Value, json};

fn v(s: &str) -> Value {
    serde_json::from_str(s).unwrap()
}

// ------------------------------------------------------------------ golden frames

#[test]
fn golden_auth_frames() {
    assert_eq!(auth("tok").to_string(), r#"{"t":"auth","token":"tok"}"#);
}

#[test]
fn golden_room_frames() {
    assert_eq!(
        hello_host("Living room", Some("abc")).to_string(),
        r#"{"t":"hello","role":"host","name":"Living room","serverId":"abc"}"#
    );
    assert_eq!(
        hello_host("PC", None).to_string(),
        r#"{"t":"hello","role":"host","name":"PC"}"#
    );
    assert_eq!(
        hello_client("ABCD-EFGH", "PC").to_string(),
        r#"{"t":"hello","role":"client","key":"ABCD-EFGH","name":"PC"}"#
    );
    assert_eq!(list_hosts().to_string(), r#"{"t":"listHosts"}"#);
    assert_eq!(
        ping(1_700_000_000_000).to_string(),
        r#"{"t":"ping","ts":1700000000000}"#
    );
    assert_eq!(
        notify("hi / there").to_string(),
        r#"{"t":"notify","level":"info","ttlMs":6000,"text":"hi \/ there"}"#
    );
    assert_eq!(
        control("seek", Some(12_000), 7).to_string(),
        r#"{"t":"control","action":"seek","posMs":12000,"baseV":7}"#
    );
    assert_eq!(
        control("play", None, -1).to_string(),
        r#"{"t":"control","action":"play"}"#
    );
    // Live channel skip: what the web player sends (ws.js sendControl("skip")).
    assert_eq!(
        control("skip", None, 3).to_string(),
        r#"{"t":"control","action":"skip","baseV":3}"#
    );
    assert_eq!(
        client_state(1000, 5000, true, "playing").to_string(),
        r#"{"t":"clientState","posMs":1000,"bufferedMs":5000,"playing":true,"playbackState":"playing"}"#
    );
}

#[test]
fn golden_host_state_frames() {
    let server = SourceRef {
        server_id: "srv".into(),
        server_name: "Home".into(),
    };
    let meta = MediaInfo {
        rating_key: "42".into(),
        kind: Some("episode".into()),
        grandparent_title: Some("Show".into()),
        parent_title: Some("Season 1".into()),
        parent_index: Some(1),
        index: Some(1),
        year: Some(2020),
        guid: Some("plex://episode/abc".into()),
        duration_ms: Some(1_800_000),
    };
    let media = host_media(Some("42"), Some("episode"), Some("Pilot"), Some(&meta));
    assert_eq!(
        host_state(&server, media, true, 12_345, 1_800_000).to_string(),
        concat!(
            r#"{"t":"state","source":{"serverId":"srv","serverName":"Home"},"#,
            r#""media":{"id":"42","ratingKey":"42","key":"42","type":"episode","title":"Pilot","#,
            r#""grandparentTitle":"Show","parentTitle":"Season 1","parentIndex":1,"index":1,"year":2020,"#,
            r#""guid":"plex:\/\/episode\/abc","durationMs":1800000,"plex":{"ratingKey":"42"}},"#,
            r#""playing":true,"posMs":12345,"rate":1,"durMs":1800000}"#
        )
    );
    // No meta for this item, unknown duration.
    let media = host_media(Some("43"), Some("movie"), Some("Film"), Some(&meta));
    assert_eq!(
        host_state(&server, media, false, 0, -9).to_string(),
        concat!(
            r#"{"t":"state","source":{"serverId":"srv","serverName":"Home"},"#,
            r#""media":{"id":"43","ratingKey":"43","key":"43","type":"movie","title":"Film","#,
            r#""grandparentTitle":null,"parentTitle":null,"parentIndex":null,"index":null,"year":null,"#,
            r#""guid":null,"durationMs":null,"plex":{"ratingKey":"43"}},"playing":false,"posMs":0,"rate":1}"#
        )
    );
    assert_eq!(
        host_stopped(Some(&server)).to_string(),
        r#"{"t":"state","source":{"serverId":"srv","serverName":"Home"},"media":null,"playing":false,"posMs":0,"rate":1,"durMs":null}"#
    );
    assert_eq!(
        host_stopped(None).to_string(),
        r#"{"t":"state","source":null,"media":null,"playing":false,"posMs":0,"rate":1,"durMs":null}"#
    );
    assert_eq!(host_media(None, None, None, None), Val::Null);
}

// ------------------------------------------------------------------ constants pinned

#[test]
fn constants_match_android_and_the_web_player() {
    assert_eq!(drift::NUDGE_MAX, 0.08);
    assert_eq!(drift::DRIFT_SEEK_MS, 1200);
    assert_eq!(drift::DRIFT_NUDGE_MS, 300);
    assert_eq!(drift::SEEK_COOLDOWN_MS, 1500);
    assert_eq!(pacing::MAX_HOST_LEAD_MS, 8000);
    assert_eq!(pacing::RESUME_LEAD_MS, 3000);
    assert_eq!(pacing::MIN_CLIENT_BUFFER_MS, 4000);
    assert_eq!((RECONNECT_BASE_MS, RECONNECT_MAX_MS), (1000, 30_000));
    let delays: Vec<u64> = (0..8).map(reconnect_delay_ms).collect();
    assert_eq!(
        delays,
        [1000, 2000, 4000, 8000, 16_000, 30_000, 30_000, 30_000]
    );
    assert_eq!(drift::clamp_speed(1.5), 1.08);
    assert_eq!(drift::clamp_speed(0.5), 0.92);
    assert!(is_terminal_close_code(4001) && is_terminal_close_code(4003));
    assert!(!is_terminal_close_code(4008) && !is_terminal_close_code(1006));
}

// ------------------------------------------------------------------ DriftPolicyTest

const NOW: i64 = 100_000;
const LONG_AGO: i64 = 0;

#[test]
fn drift_small_holds() {
    assert_eq!(
        drift::decide(10_200, 10_000, true, NOW, LONG_AGO),
        drift::Decision::Hold
    );
    assert_eq!(
        drift::decide(9_801, 10_000, true, NOW, LONG_AGO),
        drift::Decision::Hold
    );
}

#[test]
fn drift_from_nudge_threshold_changes_rate() {
    let drift::Decision::Rate(ahead) = drift::decide(10_300, 10_000, true, NOW, LONG_AGO) else {
        panic!()
    };
    assert!((ahead - (1.0 + 0.08 * 300.0 / 1200.0)).abs() < 1e-4);
    let drift::Decision::Rate(behind) = drift::decide(9_400, 10_000, true, NOW, LONG_AGO) else {
        panic!()
    };
    assert!((behind - (1.0 - 0.08 * 600.0 / 1200.0)).abs() < 1e-4);
}

#[test]
fn drift_no_rate_nudge_while_paused() {
    assert_eq!(
        drift::decide(10_800, 10_000, false, NOW, LONG_AGO),
        drift::Decision::Hold
    );
}

#[test]
fn drift_large_seeks_to_target() {
    assert_eq!(
        drift::decide(11_200, 10_000, true, NOW, LONG_AGO),
        drift::Decision::Seek(11_200)
    );
    assert_eq!(
        drift::decide(5_000, 10_000, false, NOW, LONG_AGO),
        drift::Decision::Seek(5_000)
    );
}

#[test]
fn drift_seek_cooldown_falls_back_to_full_rate_nudge() {
    let drift::Decision::Rate(s) = drift::decide(13_000, 10_000, true, NOW, NOW - 1_000) else {
        panic!()
    };
    assert!((s - 1.08).abs() < 1e-4);
    assert_eq!(
        drift::decide(13_000, 10_000, true, NOW, NOW - 1_501),
        drift::Decision::Seek(13_000)
    );
}

// ------------------------------------------------------------------ HostPacingTest

fn client(pos_ms: i64, buffered_ms: Option<i64>, state: &str) -> PeerRow {
    PeerRow {
        id: format!("c{pos_ms}"),
        name: "TV".into(),
        role: "client".into(),
        pos_ms,
        buffered_ms: buffered_ms.unwrap_or(pos_ms + 30_000),
        playback_state: state.into(),
        playing: state == "playing",
    }
}

#[test]
fn pacing_pauses_when_worst_client_far_behind_and_buffering() {
    assert_eq!(
        pacing::decide(true, false, 60_000, &[client(50_000, None, "buffering")]),
        pacing::Action::Pause
    );
}

#[test]
fn pacing_pauses_when_far_behind_and_under_buffered() {
    assert_eq!(
        pacing::decide(
            true,
            false,
            60_000,
            &[client(50_000, Some(52_000), "playing")]
        ),
        pacing::Action::Pause
    );
}

#[test]
fn pacing_does_not_pause_for_healthy_client_or_small_lead() {
    assert_eq!(
        pacing::decide(true, false, 60_000, &[client(50_000, None, "playing")]),
        pacing::Action::None
    );
    assert_eq!(
        pacing::decide(true, false, 60_000, &[client(53_000, None, "buffering")]),
        pacing::Action::None
    );
}

#[test]
fn pacing_resumes_once_lead_under_three_seconds() {
    assert_eq!(
        pacing::decide(false, true, 60_000, &[client(56_000, None, "playing")]),
        pacing::Action::None
    );
    assert_eq!(
        pacing::decide(false, true, 60_000, &[client(57_500, None, "playing")]),
        pacing::Action::Resume
    );
}

#[test]
fn pacing_does_not_resume_while_any_client_buffers() {
    let list = [
        client(59_000, None, "playing"),
        client(59_500, None, "buffering"),
    ];
    assert_eq!(
        pacing::decide(false, true, 60_000, &list),
        pacing::Action::None
    );
}

#[test]
fn pacing_resumes_when_roster_empties_during_catchup() {
    assert_eq!(
        pacing::decide(false, true, 60_000, &[]),
        pacing::Action::Resume
    );
}

#[test]
fn pacing_idle_host_does_nothing() {
    assert_eq!(
        pacing::decide(false, false, 60_000, &[client(0, None, "buffering")]),
        pacing::Action::None
    );
    assert_eq!(
        pacing::decide(true, false, 60_000, &[]),
        pacing::Action::None
    );
}

// ------------------------------------------------------------------ ServerClockTest

struct Clock {
    now: i64,
    c: ServerClock,
}

impl Clock {
    fn new() -> Self {
        Clock {
            now: 1_000_000,
            c: ServerClock::default(),
        }
    }
    /// Ping sent at `sent_at`, answered by a server `skew` ahead, received `rtt` later.
    fn sample(&mut self, sent_at: i64, rtt: i64, skew: i64) {
        self.now = sent_at + rtt;
        self.c
            .add_sample(self.now, sent_at, sent_at + rtt / 2 + skew);
    }
    fn project(&self, pos: i64, playing: bool) -> i64 {
        self.c.project_host_pos(self.now, pos, playing)
    }
}

#[test]
fn clock_offset_and_rtt_from_symmetric_path() {
    let mut k = Clock::new();
    k.sample(1_000_000, 100, 2_000);
    assert_eq!((k.c.offset_ms, k.c.rtt_ms), (2_000, 100));
}

#[test]
fn clock_low_rtt_half_wins_over_a_queued_packet() {
    let mut k = Clock::new();
    k.sample(1_000_000, 40, 500);
    k.sample(1_001_000, 40, 500);
    k.sample(1_002_000, 40, 500);
    k.sample(1_003_000, 2_000, 1_500);
    assert_eq!((k.c.offset_ms, k.c.rtt_ms), (500, 40));
}

#[test]
fn clock_paused_position_is_not_projected() {
    let mut k = Clock::new();
    k.c.last_host_clock = 5;
    assert_eq!(k.project(10_000, false), 10_000);
}

#[test]
fn clock_projects_by_age_on_server_clock() {
    let mut k = Clock::new();
    k.sample(1_000_000, 100, 3_000);
    k.now = 1_010_000;
    k.c.last_host_clock = k.now + 3_000 - 400;
    assert_eq!(k.project(20_000, true), 20_400);
}

#[test]
fn clock_age_is_clamped_to_five_seconds() {
    let mut k = Clock::new();
    k.sample(1_000_000, 100, 0);
    k.now = 1_100_000;
    k.c.last_host_clock = k.now - 60_000;
    assert_eq!(k.project(20_000, true), 25_000);
    k.c.last_host_clock = k.now + 60_000;
    assert_eq!(k.project(20_000, true), 20_000);
}

#[test]
fn clock_before_first_pong_uses_half_rtt_not_the_unknown_offset() {
    let mut k = Clock::new();
    k.now = 2_000_000;
    k.c.last_host_clock = k.now - 4_000;
    assert_eq!(k.project(20_000, true), 20_000);
}

#[test]
fn clock_reset_forgets_samples() {
    let mut k = Clock::new();
    k.sample(1_000_000, 100, 3_000);
    k.c.reset();
    assert_eq!((k.c.offset_ms, k.c.rtt_ms, k.c.last_host_clock), (0, 0, 0));
}

// ------------------------------------------------------------------ SyncFailureTest

const URL: &str = "wss://klex.example.com";

#[test]
fn failure_dns_names_the_host() {
    assert_eq!(
        errors::describe_failure(&Failure::Dns, URL),
        "Can't find klex.example.com (DNS lookup failed)"
    );
}

#[test]
fn failure_handshake_status_wins() {
    assert_eq!(
        errors::describe_failure(&Failure::Http(403), URL),
        "HTTP 403 (refused) from klex.example.com"
    );
    assert_eq!(
        errors::describe_failure(&Failure::Http(502), URL),
        "HTTP 502 (the server behind the proxy is down) from klex.example.com"
    );
    assert_eq!(
        errors::describe_failure(&Failure::Http(400), URL),
        "HTTP 400 from klex.example.com"
    );
}

#[test]
fn failure_network_errors_by_kind() {
    assert!(
        errors::describe_failure(&Failure::Tls("bad cert".into()), URL)
            .starts_with("TLS error with klex.example.com: bad cert")
    );
    assert_eq!(
        errors::describe_failure(&Failure::Refused, URL),
        "Connection to klex.example.com refused or unreachable"
    );
    assert_eq!(
        errors::describe_failure(&Failure::Timeout, URL),
        "Timed out reaching klex.example.com"
    );
    assert_eq!(
        errors::describe_failure(&Failure::Other("boom".into()), URL),
        "boom"
    );
    assert_eq!(
        errors::describe_failure(&Failure::Refused, "ws://10.0.0.2:9010/ws"),
        "Connection to 10.0.0.2:9010 refused or unreachable"
    );
}

#[test]
fn failure_closes_and_the_screen_line() {
    assert_eq!(
        errors::describe_close(4008, Some("AUTH_TIMEOUT")),
        "closed 4008 AUTH_TIMEOUT"
    );
    assert_eq!(errors::describe_close(1006, Some(" ")), "closed 1006");
    assert_eq!(
        errors::unreachable(URL, Some("Can't find klex.example.com (DNS lookup failed)")),
        "Can't reach the sync server (wss://klex.example.com): Can't find klex.example.com (DNS lookup failed). \
         Check Settings › Watch party › Sync server, then try again."
    );
    assert!(
        errors::unreachable(URL, None)
            .starts_with("Can't reach the sync server (wss://klex.example.com). ")
    );
}

// ------------------------------------------------------------------ SyncPlexOnlyTest

/// Watch parties are for Plex (January 2027): the sync code knows no other kind of server, so nothing
/// about one can reach the sync server.
#[test]
fn only_plex_is_sent_to_the_sync_server() {
    let dir = concat!(env!("CARGO_MANIFEST_DIR"), "/src/sync");
    for f in std::fs::read_dir(dir).unwrap() {
        let path = f.unwrap().path();
        let code: String = std::fs::read_to_string(&path)
            .unwrap()
            .lines()
            .filter(|l| !l.trim_start().starts_with("//"))
            .collect::<Vec<_>>()
            .join("\n")
            .to_lowercase();
        for word in ["jellyfin", "emby", "media_browser"] {
            assert!(!code.contains(word), "{word} in {}", path.display());
        }
    }
}

// ------------------------------------------------------------------ SyncProtocolTest

#[test]
fn extract_rating_key_all_wire_shapes() {
    assert_eq!(
        extract_rating_key(&v(r#"{"media":{"plex":{"ratingKey":"11"}}}"#)).as_deref(),
        Some("11")
    );
    assert_eq!(
        extract_rating_key(&v(r#"{"media":{"ratingKey":12}}"#)).as_deref(),
        Some("12")
    );
    assert_eq!(
        extract_rating_key(&v(r#"{"ratingKey":"13","media":{}}"#)).as_deref(),
        Some("13")
    );
    assert_eq!(
        extract_rating_key(&v(r#"{"media":{"id":14}}"#)).as_deref(),
        Some("14")
    );
    assert_eq!(
        extract_rating_key(&v(r#"{"media":{"id":"plex:15"}}"#)).as_deref(),
        Some("15")
    );
}

#[test]
fn extract_rating_key_non_numeric_or_null_is_absent() {
    assert_eq!(
        extract_rating_key(&v(r#"{"media":{"id":"some-title"}}"#)),
        None
    );
    assert_eq!(extract_rating_key(&v(r#"{"media":null}"#)), None);
    assert_eq!(
        extract_rating_key(&v(r#"{"media":{"ratingKey":null}}"#)),
        None
    );
}

#[test]
fn parse_peers_reads_rows() {
    let rows = parse_peers(&v(r#"{"peers":[
        {"id":"a","name":"Living room","role":"host","posMs":1000,"bufferedMs":5000,"playbackState":"playing","playing":true},
        {"id":"b","name":"Phone","role":"client","posMs":-5,"playbackState":"buffering"}
    ]}"#));
    assert_eq!(rows.len(), 2);
    assert_eq!(rows[0].name, "Living room");
    assert_eq!(rows[0].role, "host");
    assert_eq!(rows[1].pos_ms, 0);
    assert_eq!(rows[1].playback_state, "buffering");
}

#[test]
fn parse_peers_null_fields_use_fallbacks() {
    let rows = parse_peers(&v(r#"{"peers":[
        {"id":"a","name":null,"role":"host"},
        {"id":"b","name":null,"role":null,"playbackState":null},
        {"id":null,"name":"ghost"}
    ]}"#));
    assert_eq!(rows.len(), 2);
    assert_eq!(rows[0].name, "Host");
    assert_eq!(rows[1].name, "Client");
    assert_eq!(rows[1].role, "client");
    assert_eq!(rows[1].playback_state, "unknown");
}

#[test]
fn parse_hosts_skips_keyless_rooms_and_computes_remaining() {
    let rows = parse_hosts(&v(r#"{"serverTime":10000,"hosts":[
        {"key":null,"hostName":"hidden"},
        {"key":"ABCD","hostName":"Movies","isAutoHost":true,"playing":true,"posMs":1000,"updatedAt":8000,
         "media":{"title":"Film","duration":60000},"channel":{"group":"Movies","order":2}}
    ]}"#));
    assert_eq!(rows.len(), 1);
    assert_eq!(rows[0].key, "ABCD");
    assert_eq!(rows[0].remaining_ms, Some(60_000 - 1000 - 2000));
    assert_eq!(rows[0].channel_order, 2);
    assert!(rows[0].is_channel);
    assert_eq!(rows[0].channel_group.as_deref(), Some("Movies"));
}

// ------------------------------------------------------------------ SyncScopingTest

const SX: &str = "0000000000000000000000000000000000000a01";
const SY: &str = "0000000000000000000000000000000000000b02";

#[test]
fn scoping_auth_carries_the_token() {
    let m = v(&auth("token-abc").to_string());
    assert_eq!(m["t"], "auth");
    assert_eq!(m["token"], "token-abc");
}

#[test]
fn scoping_hello_host_names_its_server_or_leaves_it_out() {
    let t = hello_host("TV", Some(SX));
    assert_eq!(t.str("t"), Some("hello"));
    assert_eq!(t.str("role"), Some("host"));
    assert_eq!(t.str("name"), Some("TV"));
    assert_eq!(t.str("serverId"), Some(SX));
    assert!(!hello_host("TV", None).has("serverId"));
    assert!(!hello_host("TV", Some("")).has("serverId"));
}

#[test]
fn scoping_parse_hosts_reads_server_id_from_the_row_or_its_source() {
    let rows = parse_hosts(&v(&format!(
        r#"{{"t":"hosts","hosts":[
        {{"key":"AAAA-BBBB","hostName":"Living room","serverId":"{SX}","source":{{"serverId":"{SX}","serverName":"Home"}}}},
        {{"key":"CCCC-DDDD","hostName":"Old","source":{{"serverId":"{SY}"}}}},
        {{"key":"EEEE-FFFF","hostName":"Older","source":null}}
    ],"servers":[{{"serverId":"{SX}","serverName":"Home","rooms":1,"channels":0}}]}}"#
    )));
    assert_eq!(rows[0].server_id.as_deref(), Some(SX));
    assert_eq!(rows[1].server_id.as_deref(), Some(SY));
    assert_eq!(rows[2].server_id, None);
}

#[test]
fn scoping_hosts_for_server_keeps_only_the_current_servers_rooms_and_channels() {
    let rows = vec![
        HostRow::simple("A", Some(SX), false),
        HostRow::simple("B", Some(SX), true),
        HostRow::simple("C", Some(SY), false),
    ];
    let keys = |r: Vec<HostRow>| r.into_iter().map(|r| r.key).collect::<Vec<_>>();
    assert_eq!(keys(hosts_for_server(&rows, Some(SX))), ["A", "B"]);
    assert_eq!(keys(hosts_for_server(&rows, Some(SY))), ["C"]);
    assert!(hosts_for_server(&rows, None).is_empty());
}

#[test]
fn scoping_an_older_unscoped_server_lists_everything() {
    let rows = vec![
        HostRow::simple("A", None, false),
        HostRow::simple("B", None, false),
    ];
    assert_eq!(hosts_for_server(&rows, Some(SX)).len(), 2);
}

#[test]
fn scoping_parse_auth_reads_the_verified_servers() {
    let ok = parse_auth(&v(&format!(
        r#"{{"t":"auth","ok":true,"servers":[
        {{"serverId":"{SX}","serverName":"Home","owned":true,"canManage":true}},
        {{"serverId":"{SY}","serverName":"Friend","owned":false,"canManage":false}},
        {{"serverName":"no id"}}
    ],"limits":{{"channelsPerServer":5}}}}"#
    )));
    assert!(ok.ok);
    assert_eq!(ok.servers.len(), 2);
    assert_eq!(
        ok.servers[0],
        AuthServer {
            server_id: SX.into(),
            server_name: "Home".into(),
            owned: true,
            can_manage: true
        }
    );
    assert!(!ok.servers[1].owned);
    let refused = parse_auth(&v(r#"{"t":"auth","ok":false,"servers":[]}"#));
    assert!(!refused.ok);
    assert!(refused.servers.is_empty());
}

#[test]
fn scoping_error_codes_end_or_refuse_the_session_as_they_should() {
    assert!(CLIENT_ROOM_END_CODES.contains(&"NO_ACCESS"));
    assert!(SESSION_REFUSED_CODES.contains(&"AUTH_FAILED"));
    assert!(SESSION_REFUSED_CODES.contains(&"SERVER_MISMATCH"));
    assert!(AUTH_CODES.contains(&"AUTH_UNAVAILABLE"));
    assert!(!SESSION_REFUSED_CODES.contains(&"AUTH_UNAVAILABLE"));
}

#[test]
fn scoping_sync_errors_are_plain_words() {
    assert_eq!(
        errors::message("NO_ACCESS", None),
        "You don't have access to that room's Plex server."
    );
    assert!(errors::message("AUTH_REQUIRED", None).starts_with("Sign in to Plex"));
    assert!(errors::message("AUTH_FAILED", None).contains("Plex"));
    assert!(errors::message("AUTH_UNAVAILABLE", None).contains("right now"));
    assert!(errors::message("UNREACHABLE", None).starts_with("Can't reach the sync server"));
    assert_eq!(
        errors::message("WEIRD", Some("Something odd")),
        "Something odd"
    );
    assert_eq!(errors::message("WEIRD", Some("")), "WEIRD");
}

// ------------------------------------------------------------------ SyncUrlTest

#[test]
fn url_addresses_become_websocket_urls() {
    let n = |s| errors::normalise_url(Some(s));
    assert_eq!(
        n("sync.example.com").as_deref(),
        Some("wss://sync.example.com")
    );
    assert_eq!(
        n(" wss://sync.example.com/ ").as_deref(),
        Some("wss://sync.example.com")
    );
    assert_eq!(
        n("http://203.0.113.5:8080").as_deref(),
        Some("ws://203.0.113.5:8080")
    );
    assert_eq!(
        n("HTTPS://sync.example.com/ws/").as_deref(),
        Some("wss://sync.example.com/ws")
    );
}

#[test]
fn url_empty_means_no_server() {
    assert_eq!(errors::normalise_url(Some("")).as_deref(), Some(""));
    assert_eq!(errors::normalise_url(Some("   ")).as_deref(), Some(""));
    assert_eq!(errors::normalise_url(None).as_deref(), Some(""));
}

#[test]
fn url_junk_is_rejected() {
    assert_eq!(errors::normalise_url(Some("ftp://sync.example.com")), None);
    assert_eq!(errors::normalise_url(Some("wss://")), None);
    assert_eq!(errors::normalise_url(Some("my server")), None);
}

#[test]
fn url_blank_and_retired_addresses_are_stale() {
    for s in [
        None,
        Some(""),
        Some("   "),
        Some("wss://plexsync.209.wf"),
        Some("WSS://PlexSync.209.wf:443/ws"),
        Some("plexsync.209.wf"),
        Some("wss://krex.kruxsys.com"),
        Some("wss://KREX.kruxsys.com/ws"),
    ] {
        assert!(errors::is_stale_url(s), "{s:?}");
    }
    for s in [
        "wss://klex.kruxsys.com",
        "ws://192.168.1.10:9010",
        "wss://sync.example.com",
        "wss://plexsync.209.wf.example.com",
    ] {
        assert!(!errors::is_stale_url(Some(s)), "{s}");
    }
    assert_eq!(errors::DEFAULT_SYNC_URL, "wss://klex.kruxsys.com");
}

// ------------------------------------------------------------------ session

#[test]
fn session_keeps_fifty_chat_lines_and_resets() {
    let mut s = SyncSession::new();
    assert_eq!(s.last_state_v, -1);
    for i in 0..60 {
        s.add_chat(format!("a: {i}"));
    }
    assert_eq!(s.chat.len(), 50);
    assert_eq!(s.chat.front().map(String::as_str), Some("a: 10"));
    s.mode = SyncMode::Client;
    s.self_id = Some("me".into());
    s.reset();
    assert_eq!(s.mode, SyncMode::None);
    assert!(s.chat.is_empty());
    assert_eq!(s.self_id.as_deref(), Some("me"));
}

// ------------------------------------------------------------------ wording = Android's

/// Every fixed message (each code) is a string literal in Android's
/// SyncErrors.kt, character for character — the source is read, not copied.
#[test]
fn error_wording_is_androids_verbatim() {
    let kt = std::fs::read_to_string(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../app/src/main/java/com/kruxsys/klex/sync/SyncErrors.kt"
    ))
    .expect("Android SyncErrors.kt");
    let codes = [
        "AUTH_REQUIRED",
        "AUTH_FAILED",
        "AUTH_UNAVAILABLE",
        "NO_ACCESS",
        "SERVER_MISMATCH",
        "NO_ROOM",
        "ROOM_FULL",
        "ROOM_CLOSED",
        "ROOM_GONE",
        "HOST_DISCONNECTED",
        "TOO_MANY_ROOMS",
        "TOO_MANY_CONNECTIONS",
        "RATE_LIMITED",
        "UNREACHABLE",
    ];
    let mut checked = 0;
    for code in codes {
        let m = errors::message(code, None);
        assert!(
            kt.contains(&format!("\"{m}\"")),
            "{code}: {m:?} is not in SyncErrors.kt"
        );
        checked += 1;
    }
    // The templates around the network failures.
    for t in [
        "(DNS lookup failed)",
        "refused or unreachable",
        "Timed out reaching",
        "(the server behind the proxy is down)",
        "(not a sync server at this address)",
        "Check Settings › Watch party › Sync server, then try again.",
    ] {
        assert!(kt.contains(t), "{t}");
    }
    assert_eq!(checked, 14);
}

#[test]
fn rating_key_is_a_plain_id_or_nothing() {
    let long = "1".repeat(65);
    for bad in [
        "../sections/all/refresh?force=1&x=",
        "1/children",
        "1?x=2",
        "1#a",
        "a b",
        "%2e%2e",
        long.as_str(),
    ] {
        assert_eq!(
            extract_rating_key(&json!({"media": {"ratingKey": bad}})),
            None,
            "{bad}"
        );
        assert_eq!(
            extract_rating_key(&json!({"media": {"plex": {"ratingKey": bad}}})),
            None,
            "{bad}"
        );
        assert_eq!(
            extract_rating_key(&json!({"ratingKey": bad})),
            None,
            "{bad}"
        );
    }
    let jellyfin = "0f".repeat(16);
    assert_eq!(
        extract_rating_key(&json!({"media": {"ratingKey": jellyfin}})),
        Some(jellyfin.clone())
    );
    assert_eq!(
        extract_rating_key(&json!({"media": {"ratingKey": "951"}})),
        Some("951".into())
    );
}

//! Port of Android's TautulliParserTest (fixtures in app/src/test/resources/tautulli).

use klex_core::tautulli::*;

fn fx(name: &str) -> String {
    std::fs::read_to_string(format!(
        "{}/../../app/src/test/resources/tautulli/{name}",
        env!("CARGO_MANIFEST_DIR")
    ))
    .unwrap()
}

#[test]
fn activity_reads_raw_fields_and_string_numbers() {
    let data = unwrap(200, &fx("get_activity.json")).unwrap().unwrap();
    let a = parse_direct_activity(&data, 1_000);
    assert_eq!(
        (
            a.stream_count,
            a.direct_play,
            a.transcode,
            a.total_bandwidth_kbps
        ),
        (2, 1, 1, 24300)
    );
    let s = &a.sessions[0];
    assert_eq!(s.user, "Alex");
    assert_eq!(s.user_id, Some(1000001));
    assert_eq!(s.machine_id.as_deref(), Some("test-client-machine-id"));
    assert_eq!(s.rating_key.as_deref(), Some("5001"));
    assert_eq!(s.grandparent_rating_key.as_deref(), Some("4999"));
    assert_eq!((s.season, s.episode), (Some(1), Some(1)));
    assert_eq!(
        (s.view_offset_ms, s.duration_ms),
        (754_000, Some(2_580_000))
    );
    assert_eq!(s.resolution.as_deref(), Some("1080p"));
    assert_eq!(s.bandwidth_kbps, Some(8300));
    assert!(!s.live);
    assert!(s.is_playing());
    assert_eq!(s.received_at, 1_000);
    assert_eq!(s.position_at(3_000), 756_000);
    let m = &a.sessions[1];
    assert_eq!(m.user, "sam");
    assert_eq!(m.user_id, Some(1000002));
    assert_eq!(m.duration_ms, Some(6_000_000));
    assert!(m.live);
    assert_eq!(m.resolution.as_deref(), Some("720"));
    assert_eq!(m.state.as_deref(), Some("paused"));
    assert_eq!(m.position_at(999_999), m.view_offset_ms);
}

#[test]
fn history_reads_watched_status_and_date() {
    let data = unwrap(200, &fx("get_history.json")).unwrap();
    let h = parse_direct_history(data.as_ref());
    assert_eq!(h.len(), 2);
    assert_eq!(h[0].user, "Alex");
    assert_eq!(h[0].rating_key.as_deref(), Some("5002"));
    assert_eq!(h[0].episode, Some(2));
    assert_eq!(h[0].started_sec, Some(1_767_225_600));
    assert!(h[0].watched);
    assert_eq!(h[1].started_sec, Some(1_767_139_200));
    assert!(!h[1].watched);
    assert_eq!(h[1].percent_complete, Some(40));
}

#[test]
fn home_stats_keep_title_lists_with_keys_in_order() {
    let data = unwrap(200, &fx("get_home_stats.json")).unwrap();
    let stats = parse_home_stats(data.as_ref());
    assert_eq!(
        stats.iter().map(|s| s.title.as_str()).collect::<Vec<_>>(),
        ["Example Movie", "Example Show"]
    );
    let show = &stats[1];
    assert_eq!(show.list_id, "top_tv");
    assert_eq!(show.media_type.as_deref(), Some("show"));
    assert_eq!(show.rating_key.as_deref(), Some("4999"));
    assert_eq!(
        show.thumb.as_deref(),
        Some("/library/metadata/4999/thumb/1")
    );
    assert_eq!((show.plays, show.users), (Some(12), Some(2)));
    assert_eq!(stats[0].media_type.as_deref(), Some("movie"));
    assert_eq!(stats[0].users, Some(1));
}

#[test]
fn server_info_gives_id_and_name() {
    let data = unwrap(200, &fx("get_server_info.json")).unwrap();
    let (id, name) = parse_server_info(data.as_ref());
    assert_eq!(
        id.as_deref(),
        Some("0000000000000000000000000000000000000000")
    );
    assert_eq!(name.as_deref(), Some("Example Server"));
    assert_eq!(parse_server_info(None), (None, None));
}

#[test]
fn bad_key_and_non_tautulli_replies() {
    let e = unwrap(200, &fx("error_apikey.json")).unwrap_err();
    assert_eq!(
        (e.code, e.message.as_str()),
        (401, "Tautulli refused that API key.")
    );
    for body in ["<html>login</html>", "{\"other\":1}"] {
        assert!(
            unwrap(200, body)
                .unwrap_err()
                .message
                .contains("not like Tautulli"),
            "{body}"
        );
    }
    assert_eq!(
        unwrap(200, "{\"response\":{\"result\":\"success\",\"data\":null}}").unwrap(),
        None
    );
}

#[test]
fn proxy_reply_keeps_its_shape_and_errors() {
    let r = parse_proxy_reply(200, &fx("proxy_reply.json"), 5).unwrap();
    assert_eq!(
        r.server_id.as_deref(),
        Some("0000000000000000000000000000000000000000")
    );
    assert_eq!(r.server_name.as_deref(), Some("Example Server"));
    assert_eq!(r.caller_id, Some(1000001));
    let a = r.activity.unwrap();
    let s = &a.sessions[0];
    assert_eq!(a.sessions.len(), 1);
    assert_eq!(
        (s.view_offset_ms, s.season, s.bandwidth_kbps),
        (754_000, Some(1), Some(8300))
    );
    assert_eq!(r.history.unwrap()[0].user, "Sam");
    assert_eq!(r.stats.unwrap()[0].rating_key.as_deref(), Some("6001"));
    let e = parse_proxy_reply(
        403,
        "{\"ok\":false,\"error\":\"Not a user of this server\"}",
        0,
    )
    .unwrap_err();
    assert_eq!(
        (e.code, e.message.as_str()),
        (403, "Not a user of this server")
    );
    assert!(parse_proxy_reply(200, "not json", 0).is_err());
    assert_eq!(bandwidth(24300), "24.3 Mbps");
    assert_eq!(bandwidth(800), "800 kbps");
    assert_eq!(
        normalise_url("tautulli.example.com/api/v2/").as_deref(),
        Some("https://tautulli.example.com")
    );
}

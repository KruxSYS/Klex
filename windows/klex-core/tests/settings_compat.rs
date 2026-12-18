//! A `settings.json` written by Klex for Windows 1.0.0 (every value changed from its default,
//! sanitised: zeroed ids, example hosts) must load unchanged in later versions, and saving it
//! again must keep every 1.0.0 key with the same value.

use std::path::PathBuf;

use klex_core::settings::{self, Settings};

const FIXTURE: &str = include_str!("fixtures/settings-1.0.0.json");

fn temp_dir() -> PathBuf {
    let d = std::env::temp_dir().join(format!("klex-compat-{}", uuid::Uuid::new_v4()));
    std::fs::create_dir_all(&d).unwrap();
    d
}

fn load_fixture() -> (Settings, PathBuf) {
    let dir = temp_dir();
    std::fs::write(dir.join("settings.json"), FIXTURE).unwrap();
    let s = settings::load(&dir);
    assert!(
        !dir.join("settings.json.bad").exists(),
        "the 1.0.0 file was refused"
    );
    (s, dir)
}

#[test]
fn settings_1_0_0_values_load() {
    let (s, dir) = load_fixture();
    assert_eq!(s.client_identifier, "00000000-0000-4000-8000-000000000001");
    assert!(!s.auto_play_next && s.auto_skip_intro && s.auto_skip_credits && s.subtitles_on);
    assert_eq!(s.subtitle_language.as_deref(), Some("eng"));
    assert_eq!(s.audio_language.as_deref(), Some("jpn"));
    assert_eq!(s.quality_id, "t_720");
    assert!(s.audio_passthrough && !s.hdr_enabled && !s.allow_direct_play);
    assert_eq!((s.skip_back_sec, s.skip_forward_sec), (15, 60));
    assert_eq!(s.card_size, 1);
    assert_eq!(s.library_card_sizes.get("plex:1"), Some(&4));
    assert!(s.large_playback_buffer && s.hdr_video_output && s.stereo_downmix);
    assert_eq!(s.controls_hide_sec, Some(10));
    assert_eq!(s.resume_mode, "ask");
    assert_eq!(
        (s.subtitle_size, s.subtitle_style, s.subtitle_color),
        (3, 1, 2)
    );
    assert_eq!(
        (s.volume_boost_db, s.vocal_boost, s.night_dim_percent),
        (40, 2, 50)
    );
    assert_eq!(s.default_audio_delay_ms, -120);
    assert_eq!(s.subtitle_delay_ms.get("101"), Some(&250));
    assert_eq!(s.audio_delay_ms.get("101"), Some(&-80));
    assert_eq!(
        s.show_tracks.get("200").unwrap().audio_language.as_deref(),
        Some("jpn")
    );
    assert_eq!(s.room_name.as_deref(), Some("Living Room PC"));
    assert!(!s.show_room_timeline && !s.show_room_chat && s.show_stream_info);
    assert_eq!(s.sync_server_url(), "wss://sync.example.com");
    assert!(!s.secure_connections_only);
    assert_eq!(s.server_endpoints.len(), 1);
    assert_eq!((s.download_limit_gb, s.download_parallel), (25, 3));
    assert!(s.download_metered_pause);
    assert_eq!(
        s.download_root.as_deref(),
        Some("C:\\Users\\alice\\Videos\\Klex")
    );
    assert!(!s.auto_update_check);
    assert_eq!(s.skipped_update_version.as_deref(), Some("1.0.1"));
    assert_eq!(s.seerr_linked_as.as_deref(), Some("Alice"));
    assert_eq!(s.tautulli_mode.as_deref(), Some("apikey"));
    assert_eq!(s.sources.len(), 3);
    assert_eq!(s.merge_libraries, Some(false));
    assert_eq!(
        s.preferred_sources,
        vec!["jf:00000000000000000000000000000001".to_string()]
    );
    assert_eq!(s.menu_hints_left, 0);
    let _ = std::fs::remove_dir_all(dir);
}

#[test]
fn settings_1_0_0_round_trip_keeps_every_key() {
    let (s, dir) = load_fixture();
    settings::save(&dir, &s).unwrap();
    let old: serde_json::Value = serde_json::from_str(FIXTURE).unwrap();
    let new: serde_json::Value =
        serde_json::from_slice(&std::fs::read(dir.join("settings.json")).unwrap()).unwrap();
    for (k, v) in old.as_object().unwrap() {
        assert_eq!(new.get(k), Some(v), "key {k} changed on save");
    }
    // And loading the saved file gives the same settings again.
    assert_eq!(settings::load(&dir), s);
    let _ = std::fs::remove_dir_all(dir);
}

#[test]
fn settings_1_1_0_keys_default_for_a_1_0_0_file() {
    let (s, dir) = load_fixture();
    assert!(!s.reduce_motion);
    assert_eq!(s.sidebar_mode, settings::sidebar_mode::AUTO);
    assert!(s.show_remaining_time);
    // 1.0.0's controlsHideSec (10) is kept; unset now means 3 s.
    assert_eq!(s.controls_hide_sec(), 10);
    assert_eq!(
        Settings {
            controls_hide_sec: None,
            ..s.clone()
        }
        .controls_hide_sec(),
        3
    );
    // Reset keeps the appearance choices, like sign-in and connections.
    let mut r = Settings {
        reduce_motion: true,
        sidebar_mode: "collapsed".into(),
        ..s
    };
    r.reset_viewer_settings();
    assert!(r.reduce_motion);
    assert_eq!(r.sidebar_mode, "collapsed");
    let _ = std::fs::remove_dir_all(dir);
}

//! Ports of Android's DownloadUrlsTest, DownloadRecordJsonTest, DownloadNoTokenTest and
//! DownloadLogicTest (fixtures read from app/src/test/resources/downloads), plus the engine:
//! Range resume after a dropped connection, a pause and a restart, and no token at rest.

use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use klex_core::downloads::engine::Engine;
use klex_core::downloads::*;

const S: &str = "0000000000000000000000000000000000000000";

fn fixture(name: &str) -> String {
    std::fs::read_to_string(format!(
        "{}/../../app/src/test/resources/downloads/{name}",
        env!("CARGO_MANIFEST_DIR")
    ))
    .unwrap()
}

fn movie(key: &str, title: &str, size: i64, watched: bool, year: Option<i32>) -> DownloadRecord {
    DownloadRecord {
        id: id_for(S, key),
        server_id: S.into(),
        server_name: Some("Example".into()),
        rating_key: key.into(),
        kind: "movie".into(),
        title: title.into(),
        year,
        duration_ms: Some(6_000_000),
        part_id: format!("p{key}"),
        part_key: format!("/library/parts/{key}/1/file.mkv"),
        size_bytes: size,
        watched,
        ..Default::default()
    }
}

fn episode(
    key: &str,
    show: &str,
    season: Option<i32>,
    ep: Option<i32>,
    watched: bool,
) -> DownloadRecord {
    DownloadRecord {
        id: id_for(S, key),
        server_id: S.into(),
        server_name: Some("Example".into()),
        rating_key: key.into(),
        kind: "episode".into(),
        title: format!(
            "Episode {}",
            ep.map(|e| e.to_string()).unwrap_or("null".into())
        ),
        show_title: Some(show.into()),
        show_rating_key: Some(show.into()),
        season_number: season,
        episode_number: ep,
        duration_ms: Some(1_500_000),
        part_id: format!("p{key}"),
        part_key: format!("/library/parts/{key}/1/file.mkv"),
        size_bytes: 500_000_000,
        watched,
        ..Default::default()
    }
}

fn done(r: DownloadRecord) -> DownloadEntry {
    let b = r.size_bytes;
    DownloadEntry {
        record: r,
        status: DownloadStatus::Done,
        bytes_downloaded: b,
    }
}

fn entry(r: DownloadRecord, s: DownloadStatus, b: i64) -> DownloadEntry {
    DownloadEntry {
        record: r,
        status: s,
        bytes_downloaded: b,
    }
}

// ------------------------------------------------------------------ DownloadUrlsTest

#[test]
fn ids_are_file_safe() {
    assert_eq!(id_for(S, "1001"), format!("{S}-1001"));
    assert_eq!(id_for("a/b", "c:d"), "a_b-c_d");
}

#[test]
fn request_uri_has_no_host_or_token() {
    let uri = request_uri(S, "/library/parts/2001/1600000000/file.mkv");
    assert_eq!(
        uri,
        format!("klex://{S}/library/parts/2001/1600000000/file.mkv?download=1")
    );
    assert_eq!(server_id_of(&uri).as_deref(), Some(S));
    assert!(!uri.to_lowercase().contains("token"));
    assert_eq!(request_uri("s", "p?x=1"), "klex://s/p?x=1&download=1");
}

#[test]
fn resolves_to_the_current_address() {
    let uri = request_uri(S, "/library/parts/2001/1600000000/file.mkv");
    assert_eq!(
        resolve(&uri, "https://plex.example.com:32400/").as_deref(),
        Some("https://plex.example.com:32400/library/parts/2001/1600000000/file.mkv?download=1")
    );
    assert_eq!(
        resolve(&uri, "http://192.0.2.10:32400").as_deref(),
        Some("http://192.0.2.10:32400/library/parts/2001/1600000000/file.mkv?download=1")
    );
    assert_eq!(
        server_id_of("https://plex.example.com/library/parts/1/file.mkv"),
        None
    );
    assert_eq!(resolve("file:///x", "https://plex.example.com"), None);
}

#[test]
fn item_folders_and_names() {
    let root = Path::new("/data/example/downloads");
    assert_eq!(
        item_dir(root, "abc"),
        PathBuf::from("/data/example/downloads/items/abc")
    );
    assert_eq!(subtitle_file_name("3001", "SRT"), "3001.srt");
    assert_eq!(
        media_file_name("/library/parts/1/2/Some Film.MKV"),
        "media.mkv"
    );
    assert_eq!(media_file_name("/library/parts/1/2/file"), "media.mkv");
    assert_eq!(media_file_name("/library/parts/1/2/f.mp4?x=1"), "media.mp4");
}

#[test]
fn root_is_never_under_a_cache_folder() {
    let local = Path::new("/home/u/.local/share/Klex");
    let cache = PathBuf::from("/home/u/.cache/Klex");
    assert_eq!(
        choose_root(None, local, std::slice::from_ref(&cache)),
        Some(local.join("downloads"))
    );
    let chosen = Path::new("/mnt/media/Klex");
    assert_eq!(
        choose_root(Some(chosen), local, std::slice::from_ref(&cache)),
        Some(chosen.to_path_buf())
    );
    let sneaky = cache.join("dl");
    assert_eq!(
        choose_root(Some(&sneaky), local, std::slice::from_ref(&cache)),
        Some(local.join("downloads"))
    );
    assert_eq!(
        choose_root(None, &cache.join("x"), std::slice::from_ref(&cache)),
        None
    );
}

#[test]
fn inside_is_path_aware() {
    assert!(is_inside(Path::new("/a/b/c"), Path::new("/a/b")));
    assert!(is_inside(Path::new("/a/b"), Path::new("/a/b")));
    assert!(!is_inside(Path::new("/a/bc"), Path::new("/a/b")));
    assert!(is_inside(Path::new("/a/b/../b/c"), Path::new("/a/b")));
}

// ------------------------------------------------------------------ DownloadRecordJsonTest

#[test]
fn movie_fixture_reads_every_field() {
    let r = DownloadRecord::from_json_text(&fixture("record_movie.json")).unwrap();
    assert_eq!(r.id, format!("{S}-1001"));
    assert_eq!(r.server_name.as_deref(), Some("Example Server"));
    assert_eq!(r.kind, "movie");
    assert!(!r.is_episode());
    assert_eq!(r.show_key(), None);
    assert_eq!(r.year, Some(2020));
    assert_eq!(r.duration_ms, Some(6_000_000));
    assert_eq!(r.part_id, "2001");
    assert_eq!(r.size_bytes, 2_300_000_000);
    assert_eq!(r.quality.as_deref(), Some("1080p HEVC · EAC3 5.1"));
    assert_eq!(r.subtitles.len(), 1);
    assert_eq!(r.subtitles[0].file, "3001.srt");
    assert_eq!(r.subtitles[0].language_code.as_deref(), Some("eng"));
    assert_eq!(r.resume_ms, 1_234_000);
    assert_eq!(
        r.pending_report,
        Some(PendingReport {
            pos_ms: 1_234_000,
            dur_ms: Some(6_000_000),
            at_ms: 1_764_000_100_000,
            scrobble: false
        })
    );
    assert!(r.counted);
}

#[test]
fn episode_fixture_takes_defaults() {
    let r = DownloadRecord::from_json_text(&fixture("record_episode.json")).unwrap();
    assert!(r.is_episode());
    assert_eq!(r.show_title.as_deref(), Some("Example Show"));
    assert_eq!((r.season_number, r.episode_number), (Some(1), Some(2)));
    assert_eq!(r.show_key(), Some(format!("{S}/1100")));
    assert_eq!(r.server_name, None);
    assert_eq!(r.poster, None);
    assert!(r.subtitles.is_empty());
    assert_eq!(r.pending_report, None);
    assert!(r.watched);
    assert!(!r.counted);
    assert_eq!(r.resume_ms, 0);
}

#[test]
fn round_trip_is_lossless_and_versioned() {
    for name in ["record_movie.json", "record_episode.json"] {
        let r = DownloadRecord::from_json_text(&fixture(name)).unwrap();
        let again =
            DownloadRecord::from_json(&serde_json::from_str(&r.to_json().to_string()).unwrap())
                .unwrap();
        assert_eq!(r, again);
        assert_eq!(r.to_json()["v"], 1);
    }
}

#[test]
fn missing_required_fields_or_bad_text_give_none() {
    assert!(DownloadRecord::from_json_text(r#"{"id":"x","serverId":"s"}"#).is_none());
    assert!(DownloadRecord::from_json_text("not json").is_none());
    assert!(
        DownloadRecord::from_json_text(
            r#"{"id":"x","serverId":"s","ratingKey":"1","partId":"2","partKey":"/p"}"#
        )
        .is_some()
    );
}

// ------------------------------------------------------------------ DownloadNoTokenTest

const TOKEN: &str = "fakeToken0000000000";

#[test]
fn request_uri_and_id_carry_no_token() {
    assert!(!contains_secret(
        &request_uri(S, "/library/parts/2001/1600000000/file.mkv"),
        Some(TOKEN)
    ));
    assert!(!contains_secret(&id_for(S, "1001"), Some(TOKEN)));
}

#[test]
fn record_json_carries_no_token() {
    for name in ["record_movie.json", "record_episode.json"] {
        let json = DownloadRecord::from_json_text(&fixture(name))
            .unwrap()
            .to_json()
            .to_string();
        assert!(!contains_secret(&json, Some(TOKEN)));
    }
}

#[test]
fn metadata_is_scrubbed() {
    let with = fixture("meta_episode.xml").replace(
        "thumb=\"/library/metadata/1102/thumb/1600000000\"",
        &format!("thumb=\"/library/metadata/1102/thumb/1600000000?X-Plex-Token={TOKEN}\" note=\"{TOKEN}\""),
    );
    assert!(contains_secret(&with, Some(TOKEN)));
    let clean = scrub(&with, Some(TOKEN));
    assert!(!contains_secret(&clean, Some(TOKEN)));
    assert!(clean.contains("thumb=\"/library/metadata/1102/thumb/1600000000\""));
}

#[test]
fn scrub_removes_encoded_and_mid_query_parameters() {
    assert_eq!(
        scrub("/a?x=1&amp;X-Plex-Token=abc&y=2 /b?X-Plex-Token=def", None),
        "/a?x=1&y=2 /b"
    );
}

// ------------------------------------------------------------------ DownloadLogicTest

#[test]
fn sizes() {
    for (b, s) in [
        (0, "0 B"),
        (999, "999 B"),
        (1000, "1.0 KB"),
        (512_000, "512 KB"),
        (4_200_000, "4.2 MB"),
        (23_400_000_000, "23.4 GB"),
        (112_000_000_000, "112 GB"),
        (999_990_000, "1.0 GB"),
        (1_500_000_000_000, "1.5 TB"),
        (-5, "0 B"),
    ] {
        assert_eq!(size(b), s, "{b}");
    }
    assert_eq!(speed(3_100_000), "3.1 MB/s");
    assert_eq!(percent(42.9), "42%");
    assert_eq!(percent(99.9), "99%");
    assert_eq!(percent(100.0), "100%");
}

#[test]
fn titles_and_quality() {
    assert_eq!(
        display_title(&episode("1", "Example Show", Some(1), Some(2), false)),
        "Example Show · S01E02 · Episode 2"
    );
    assert_eq!(
        display_title(&episode("1", "Example Show", None, Some(7), false)),
        "Example Show · E07 · Episode 7"
    );
    assert_eq!(
        display_title(&movie("1", "Example Movie", 1, false, Some(2020))),
        "Example Movie (2020)"
    );
    assert_eq!(
        display_title(&movie("1", "Example Movie", 1, false, None)),
        "Example Movie"
    );
    assert_eq!(
        quality_summary(Some("1080"), Some("hevc"), Some("eac3"), Some(6), None).as_deref(),
        Some("1080p HEVC · EAC3 5.1")
    );
    assert_eq!(
        quality_summary(
            Some("4k"),
            Some("hevc"),
            Some("truehd"),
            Some(8),
            Some("Dolby Vision")
        )
        .as_deref(),
        Some("4K HEVC · TRUEHD 7.1 · Dolby Vision")
    );
    assert_eq!(
        quality_summary(Some("sd"), Some("h264"), Some("aac"), Some(2), None).as_deref(),
        Some("SD H.264 · AAC Stereo")
    );
    assert_eq!(quality_summary(None, None, None, None, None), None);
}

#[test]
fn state_labels() {
    let dl = |p, b| DownloadStatus::Downloading {
        percent: p,
        bytes_per_sec: b,
    };
    assert_eq!(status_line(&DownloadStatus::Queued), "Queued");
    assert_eq!(
        status_line(&dl(Some(42.0), Some(3_100_000))),
        "Downloading 42% · 3.1 MB/s"
    );
    assert_eq!(status_line(&dl(None, None)), "Downloading");
    assert_eq!(
        status_line(&DownloadStatus::Paused(Some(10.5))),
        "Paused 10%"
    );
    assert_eq!(
        status_line(&DownloadStatus::Failed("Server unavailable".into())),
        "Failed: Server unavailable"
    );
    assert_eq!(status_line(&DownloadStatus::Done), "Downloaded");
    assert_eq!(button_label(None), "Download");
    assert_eq!(button_label(Some(&dl(Some(42.0), None))), "Downloading 42%");
    assert_eq!(button_label(Some(&DownloadStatus::Done)), "Downloaded ✓");
    assert_eq!(
        button_label(Some(&DownloadStatus::Waiting(WAIT_UNMETERED.into()))),
        "Queued"
    );
    assert_eq!(badge(None), None);
    assert_eq!(badge(Some(&dl(Some(42.0), None))).as_deref(), Some("↓ 42%"));
}

#[test]
fn maps_engine_states() {
    use EngineState as E;
    assert_eq!(
        status_of(Some(E::Done), Some(100.0), None, None, None),
        DownloadStatus::Done
    );
    assert_eq!(
        status_of(Some(E::Queued), None, None, None, None),
        DownloadStatus::Queued
    );
    assert_eq!(
        status_of(Some(E::Downloading), Some(42.0), None, Some(1000), None),
        DownloadStatus::Downloading {
            percent: Some(42.0),
            bytes_per_sec: Some(1000)
        }
    );
    assert_eq!(
        status_of(Some(E::Paused), Some(10.0), None, None, None),
        DownloadStatus::Paused(Some(10.0))
    );
    assert_eq!(
        status_of(
            Some(E::Failed),
            None,
            None,
            None,
            Some("Server unavailable")
        ),
        DownloadStatus::Failed("Server unavailable".into())
    );
    assert_eq!(
        status_of(Some(E::Failed), None, None, None, None),
        DownloadStatus::Failed("Download failed".into())
    );
    assert_eq!(
        status_of(Some(E::Removing), None, None, None, None),
        DownloadStatus::Removing
    );
    assert!(matches!(
        status_of(None, None, None, None, None),
        DownloadStatus::Failed(_)
    ));
    assert_eq!(
        status_of(
            Some(E::Queued),
            Some(30.0),
            Some(WAIT_UNMETERED),
            None,
            None
        ),
        DownloadStatus::Waiting(WAIT_UNMETERED.into())
    );
    // A finished download isn't "waiting", whatever the network.
    assert_eq!(
        status_of(Some(E::Done), None, Some(WAIT_NETWORK), None, None),
        DownloadStatus::Done
    );
    assert!(DownloadStatus::Paused(Some(1.0)).is_unfinished());
    assert!(!DownloadStatus::Paused(Some(1.0)).is_active());
    assert!(!DownloadStatus::Done.is_unfinished());
    assert!(!DownloadStatus::Failed("x".into()).is_unfinished());
    assert!(DownloadStatus::Queued.is_active());
}

#[test]
fn error_words() {
    assert_eq!(http_reason(401), SIGN_IN);
    assert_eq!(http_reason(404), "The file is no longer on the server");
    assert_eq!(http_reason(503), "Server error (HTTP 503)");
    assert_eq!(
        io_reason("os error 28: No space left on device"),
        "Not enough space on this device"
    );
    assert_eq!(
        io_reason("error trying to connect: dns error"),
        "Server unavailable"
    );
}

#[test]
fn stats_aggregate() {
    let entries = vec![
        done(movie("1", "A", 2_000_000_000, true, None)),
        entry(
            movie("2", "B", 1_000_000_000, false, None),
            DownloadStatus::Downloading {
                percent: Some(50.0),
                bytes_per_sec: None,
            },
            500_000_000,
        ),
        done(episode("3", "Show One", Some(1), Some(1), true)),
        entry(
            episode("4", "Show One", Some(1), Some(2), false),
            DownloadStatus::Queued,
            0,
        ),
        entry(
            episode("5", "Show Two", Some(2), Some(1), false),
            DownloadStatus::Failed("x".into()),
            100,
        ),
        entry(
            episode("6", "Show Two", Some(2), Some(2), false),
            DownloadStatus::Paused(Some(10.0)),
            50_000_000,
        ),
        entry(
            episode("7", "Show Two", Some(2), Some(3), false),
            DownloadStatus::Waiting("w".into()),
            0,
        ),
    ];
    let s = DownloadStats::of(&entries, 9_000_000_000);
    assert_eq!((s.movies, s.episodes, s.shows), (2, 5, 2));
    assert_eq!(s.total_bytes, 3_000_000_000 + 5 * 500_000_000);
    assert_eq!(
        s.on_disk_bytes,
        2_000_000_000 + 500_000_000 + 500_000_000 + 100 + 50_000_000
    );
    assert_eq!(
        (s.completed, s.downloading, s.queued, s.paused, s.failed),
        (2, 1, 2, 1, 1)
    );
    assert_eq!(
        (s.watched, s.unwatched, s.lifetime_bytes),
        (2, 5, 9_000_000_000)
    );
    let e = DownloadStats::of(&[], 0);
    assert_eq!(e.movies + e.episodes + e.shows + e.completed, 0);
    let a = episode("1", "Show", Some(1), Some(1), false);
    let b = DownloadRecord {
        id: "other-1".into(),
        server_id: "1111".into(),
        ..a.clone()
    };
    assert_eq!(DownloadStats::of(&[done(a), done(b)], 0).shows, 2);
}

#[test]
fn grouping_movies_then_shows_seasons_episodes() {
    let entries = vec![
        done(episode("10", "Zeta Show", Some(2), Some(1), false)),
        done(movie("1", "The Beta", 1_000_000_000, false, None)),
        done(episode("11", "Alpha Show", Some(1), Some(3), false)),
        done(episode("12", "Alpha Show", Some(1), Some(1), false)),
        done(movie("2", "Alpha", 1_000_000_000, false, None)),
        done(episode("13", "Alpha Show", None, Some(5), false)),
        done(episode("14", "Zeta Show", Some(1), Some(9), false)),
    ];
    let r = rows(&entries);
    let shape: Vec<String> = r
        .iter()
        .map(|x| match x {
            DownloadRow::Heading(t) => format!("H:{t}"),
            DownloadRow::Show {
                title, episodes, ..
            } => format!("S:{title}:{episodes}"),
            DownloadRow::Season { number, .. } => format!("N:{}", season_label(*number)),
            DownloadRow::Item(e) => format!("I:{}", e.record.rating_key),
        })
        .collect();
    assert_eq!(
        shape,
        [
            "H:Movies",
            "I:2",
            "I:1",
            "H:TV shows",
            "S:Alpha Show:3",
            "N:Season 1",
            "I:12",
            "I:11",
            "N:Other episodes",
            "I:13",
            "S:Zeta Show:2",
            "N:Season 1",
            "I:14",
            "N:Season 2",
            "I:10"
        ]
    );
    let alpha = r.iter().find_map(|x| {
        if let DownloadRow::Show { seasons, bytes, .. } = x {
            Some((seasons.clone(), *bytes))
        } else {
            None
        }
    });
    assert_eq!(alpha, Some((vec![Some(1), None], 1_500_000_000)));
    assert!(rows(&[]).is_empty());
    let only = rows(&[done(movie("1", "A", 1, false, None))]);
    assert_eq!(only.len(), 2);
    assert_eq!(only[0], DownloadRow::Heading("Movies".into()));
    let keys = rows(&[
        done(episode("1", "S", Some(1), Some(1), false)),
        done(episode("2", "T", Some(1), Some(1), false)),
        done(movie("3", "M", 1, false, None)),
    ]);
    let set: std::collections::HashSet<String> = keys.iter().map(|x| x.key()).collect();
    assert_eq!(set.len(), keys.len());
}

#[test]
fn selection_for_bulk_deletes() {
    let entries = vec![
        done(movie("1", "A", 2_000_000_000, true, None)),
        entry(
            movie("2", "B", 1_000_000_000, true, None),
            DownloadStatus::Downloading {
                percent: Some(50.0),
                bytes_per_sec: None,
            },
            400_000_000,
        ),
        done(movie("3", "C", 1_000_000_000, false, None)),
        done(episode("4", "Show", Some(1), Some(1), true)),
        done(episode("5", "Show", Some(1), Some(2), false)),
        done(episode("6", "Show", Some(2), Some(1), false)),
    ];
    let picked = select_watched(&entries);
    assert_eq!(
        picked
            .iter()
            .map(|e| e.record.rating_key.as_str())
            .collect::<Vec<_>>(),
        ["1", "2", "4"]
    );
    assert_eq!(
        bytes_freed(&picked),
        2_000_000_000 + 400_000_000 + 500_000_000
    );
    assert_eq!(
        confirm_title("3 watched downloads", &picked),
        "Delete 3 watched downloads? Frees 2.9 GB"
    );
    let key = format!("{S}/Show");
    assert_eq!(select_show(&entries, &key).len(), 3);
    assert_eq!(select_season(&entries, &key, Some(1)).len(), 2);
    assert_eq!(
        bytes_freed(&select_season(&entries, &key, Some(1))),
        1_000_000_000
    );
    assert!(select_season(&entries, &key, Some(3)).is_empty());
}

#[test]
fn storage_limit() {
    assert_eq!(
        check_limit(10 * GB, 100 * GB, 0, 0, 50 * GB),
        LimitCheck::Ok
    );
    let r = check_limit(3 * GB, 23 * GB, 5 * GB, 25, 500 * GB);
    assert_eq!(
        r,
        LimitCheck::OverLimit {
            limit_bytes: 25 * GB,
            would_use_bytes: 26 * GB
        }
    );
    assert_eq!(
        limit_message(r).as_deref(),
        Some(
            "Over your 25.0 GB download limit (this would use 26.0 GB). Raise it in Settings › Downloads or delete some."
        )
    );
    assert_eq!(
        check_limit(2 * GB, 23 * GB, 5 * GB, 25, 500 * GB),
        LimitCheck::Ok
    );
    let r = check_limit(2 * GB, 0, 1_600_000_000, 0, 4 * GB);
    assert!(matches!(r, LimitCheck::NoSpace { .. }));
    assert_eq!(
        limit_message(r).as_deref(),
        Some("Not enough free space on this device (needs 3.6 GB, 4.0 GB free).")
    );
    assert_eq!(
        check_limit(2 * GB, 0, 1_000_000_000, 0, 4 * GB),
        LimitCheck::Ok
    );
    assert_eq!(limit_label(0), "No limit");
    assert_eq!(limit_label(25), "25 GB");
    assert_eq!(limit_message(LimitCheck::Ok), None);
}

#[test]
fn offline_progress() {
    assert!(!is_watched(899_999, Some(1_000_000)));
    assert!(is_watched(900_000, Some(1_000_000)));
    assert!(!is_watched(900_000, None));
    assert!(!is_watched(900_000, Some(0)));
    let watched = PendingReport {
        pos_ms: 950_000,
        dur_ms: Some(1_000_000),
        at_ms: 100,
        scrobble: true,
    };
    let later = PendingReport {
        pos_ms: 10_000,
        dur_ms: Some(1_000_000),
        at_ms: 200,
        scrobble: false,
    };
    let merged = PendingReport {
        scrobble: true,
        ..later
    };
    assert_eq!(merge_reports(Some(watched), later), merged);
    assert_eq!(merge_reports(Some(later), watched), merged);
    assert_eq!(merge_reports(None, later), later);
    let r = movie("1", "A", 1, false, None);
    let partly = after_play(&r, 1_000_000, Some(6_000_000), 10, true);
    assert_eq!(partly.resume_ms, 1_000_000);
    assert!(!partly.watched);
    assert_eq!(
        partly.pending_report,
        Some(PendingReport {
            pos_ms: 1_000_000,
            dur_ms: Some(6_000_000),
            at_ms: 10,
            scrobble: false
        })
    );
    let finished = after_play(&partly, 5_500_000, Some(6_000_000), 20, true);
    assert_eq!(finished.resume_ms, 0);
    assert!(finished.watched);
    assert_eq!(
        finished.pending_report,
        Some(PendingReport {
            pos_ms: 5_500_000,
            dur_ms: Some(6_000_000),
            at_ms: 20,
            scrobble: true
        })
    );
    let online = after_play(&r, 1_000_000, None, 10, false);
    assert_eq!(online.pending_report, None);
    assert!((progress(&online).unwrap() - 1_000_000.0 / 6_000_000.0).abs() < 1e-4);
    assert_eq!(progress(&r), None);
}

// ------------------------------------------------------------------ the engine

/// (request line, Range, X-Plex-Token) of every request.
type RequestLog = Arc<Mutex<Vec<(String, Option<String>, Option<String>)>>>;

/// A file server with Range support. `drop_after`: the first full-body response is cut after
/// that many bytes (a dropped connection). Every request line + Range + token header is logged.
struct TestServer {
    addr: String,
    log: RequestLog,
}

async fn serve(body: Vec<u8>, drop_after: Option<usize>, status: u16, slow: bool) -> TestServer {
    serve_capped(body, drop_after, status, slow, None).await
}

/// `cap`: each reply carries at most that many bytes, as a 206 with Content-Range (as the mock PMS).
async fn serve_capped(
    body: Vec<u8>,
    drop_after: Option<usize>,
    status: u16,
    slow: bool,
    cap: Option<usize>,
) -> TestServer {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let l = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = format!("http://{}", l.local_addr().unwrap());
    let log = Arc::new(Mutex::new(Vec::new()));
    let (body, log2) = (Arc::new(body), log.clone());
    let dropped = Arc::new(std::sync::atomic::AtomicBool::new(false));
    tokio::spawn(async move {
        loop {
            let Ok((mut s, _)) = l.accept().await else {
                return;
            };
            let (body, log, dropped) = (body.clone(), log2.clone(), dropped.clone());
            tokio::spawn(async move {
                let mut buf = vec![0u8; 8192];
                let mut req = Vec::new();
                while !req.windows(4).any(|w| w == b"\r\n\r\n") {
                    let n = s.read(&mut buf).await.unwrap_or(0);
                    if n == 0 {
                        return;
                    }
                    req.extend_from_slice(&buf[..n]);
                }
                let text = String::from_utf8_lossy(&req).to_string();
                let line = text.lines().next().unwrap_or("").to_string();
                let header = |name: &str| {
                    text.lines()
                        .find(|l| {
                            l.to_lowercase()
                                .starts_with(&format!("{}:", name.to_lowercase()))
                        })
                        .map(|l| l.split_once(':').unwrap().1.trim().to_string())
                };
                let range = header("Range");
                log.lock()
                    .unwrap()
                    .push((line, range.clone(), header("X-Plex-Token")));
                if status != 200 {
                    let _ = s.write_all(format!("HTTP/1.1 {status} X\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").as_bytes()).await;
                    return;
                }
                let from = range
                    .and_then(|r| {
                        r.strip_prefix("bytes=")
                            .and_then(|r| r.trim_end_matches('-').parse::<usize>().ok())
                    })
                    .unwrap_or(0);
                let end = cap
                    .map(|c| (from + c).min(body.len()))
                    .unwrap_or(body.len());
                let part = &body[from..end];
                let head = if from > 0 || end < body.len() {
                    format!(
                        "HTTP/1.1 206 Partial Content\r\nContent-Length: {}\r\nContent-Range: bytes {from}-{}/{}\r\nConnection: close\r\n\r\n",
                        part.len(),
                        end - 1,
                        body.len()
                    )
                } else {
                    format!(
                        "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        part.len()
                    )
                };
                let _ = s.write_all(head.as_bytes()).await;
                let cut = match drop_after {
                    Some(n)
                        if from == 0
                            && !dropped.swap(true, std::sync::atomic::Ordering::SeqCst) =>
                    {
                        n.min(part.len())
                    }
                    _ => part.len(),
                };
                for c in part[..cut].chunks(16 * 1024) {
                    if s.write_all(c).await.is_err() {
                        return;
                    }
                    if slow {
                        tokio::time::sleep(Duration::from_millis(20)).await;
                    }
                }
                let _ = s.shutdown().await;
            });
        }
    });
    TestServer { addr, log }
}

fn test_body(n: usize) -> Vec<u8> {
    (0..n).map(|i| (i * 7 % 251) as u8).collect()
}

fn engine(rt: &tokio::runtime::Handle, root: &Path, base: &str) -> Engine {
    klex_core::http::install_crypto();
    let base = base.to_string();
    Engine::open(
        rt,
        root.to_path_buf(),
        reqwest::Client::new(),
        Arc::new(move |sid: &str| (sid == S).then(|| (base.clone(), TOKEN.to_string()))),
        2,
        Arc::new(|| {}),
    )
}

fn temp_root(name: &str) -> PathBuf {
    let p = std::env::temp_dir().join(format!("klex-dl-test-{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&p);
    std::fs::create_dir_all(&p).unwrap();
    p
}

async fn until(
    e: &Engine,
    id: &str,
    f: impl Fn(&DownloadStatus) -> bool,
    secs: u64,
) -> DownloadStatus {
    for _ in 0..secs * 20 {
        if let Some(s) = e.status(id)
            && f(&s)
        {
            return s;
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    e.status(id).unwrap_or(DownloadStatus::Removing)
}

fn rec(size: i64) -> DownloadRecord {
    DownloadRecord {
        size_bytes: size,
        part_key: "/library/parts/2001/1600000000/file.mp4".into(),
        ..movie("1001", "Example", size, false, None)
    }
}

/// All text an item folder holds (record, state, metadata).
fn folder_text(dir: &Path) -> String {
    std::fs::read_dir(dir)
        .unwrap()
        .flatten()
        .filter(|f| !f.file_name().to_string_lossy().starts_with("media"))
        .map(|f| std::fs::read_to_string(f.path()).unwrap_or_default())
        .collect()
}

#[tokio::test(flavor = "multi_thread")]
async fn downloads_with_the_token_only_in_a_header_and_none_at_rest() {
    let body = test_body(300_000);
    let srv = serve(body.clone(), None, 200, false).await;
    let root = temp_root("plain");
    let e = engine(&tokio::runtime::Handle::current(), &root, &srv.addr);
    let meta =
        format!("<MediaContainer><Video thumb=\"/t?X-Plex-Token={TOKEN}\"/></MediaContainer>");
    e.add(rec(body.len() as i64), Some(&meta), Some(TOKEN))
        .unwrap();
    let id = id_for(S, "1001");
    assert_eq!(
        until(&e, &id, |s| *s == DownloadStatus::Done, 10).await,
        DownloadStatus::Done
    );
    let path = e.media_path(&id).unwrap();
    assert_eq!(path.file_name().unwrap(), "media.mp4");
    assert_eq!(std::fs::read(&path).unwrap(), body);
    let log = srv.log.lock().unwrap().clone();
    assert_eq!(log.len(), 1);
    assert!(
        log[0]
            .0
            .starts_with("GET /library/parts/2001/1600000000/file.mp4?download=1 "),
        "{}",
        log[0].0
    );
    assert!(!log[0].0.contains(TOKEN), "token in the URL");
    assert_eq!(log[0].2.as_deref(), Some(TOKEN), "token header");
    assert!(
        !contains_secret(&folder_text(&item_dir(&root, &id)), Some(TOKEN)),
        "token at rest"
    );
    let _ = std::fs::remove_dir_all(root);
}

#[tokio::test(flavor = "multi_thread")]
async fn a_dropped_connection_resumes_with_range() {
    let body = test_body(400_000);
    let srv = serve(body.clone(), Some(150_000), 200, false).await;
    let root = temp_root("drop");
    let e = engine(&tokio::runtime::Handle::current(), &root, &srv.addr);
    e.add(rec(body.len() as i64), None, None).unwrap();
    let id = id_for(S, "1001");
    assert_eq!(
        until(&e, &id, |s| *s == DownloadStatus::Done, 15).await,
        DownloadStatus::Done
    );
    assert_eq!(std::fs::read(e.media_path(&id).unwrap()).unwrap(), body);
    let log = srv.log.lock().unwrap().clone();
    assert_eq!(log.len(), 2, "{log:?}");
    assert_eq!(log[0].1, None);
    assert_eq!(log[1].1.as_deref(), Some("bytes=150000-"));
    let _ = std::fs::remove_dir_all(root);
}

#[tokio::test(flavor = "multi_thread")]
async fn pause_then_a_restart_resumes_from_the_part_file() {
    let body = test_body(2_000_000);
    let srv = serve(body.clone(), None, 200, true).await;
    let root = temp_root("restart");
    let id = id_for(S, "1001");
    {
        let e = engine(&tokio::runtime::Handle::current(), &root, &srv.addr);
        e.add(rec(body.len() as i64), None, None).unwrap();
        until(
            &e,
            &id,
            |s| matches!(s, DownloadStatus::Downloading { percent: Some(p), .. } if *p > 10.0),
            10,
        )
        .await;
        e.pause(&id);
        assert!(matches!(
            until(&e, &id, |s| matches!(s, DownloadStatus::Paused(_)), 5).await,
            DownloadStatus::Paused(_)
        ));
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
    // "Restart": a new engine over the same folder sees the paused download and its bytes.
    let e = engine(&tokio::runtime::Handle::current(), &root, &srv.addr);
    let entry = e.entries().into_iter().find(|x| x.record.id == id).unwrap();
    assert!(
        matches!(entry.status, DownloadStatus::Paused(_)),
        "{:?}",
        entry.status
    );
    let have = entry.bytes_downloaded;
    assert!(have > 0 && have < body.len() as i64);
    e.resume(&id);
    assert_eq!(
        until(&e, &id, |s| *s == DownloadStatus::Done, 30).await,
        DownloadStatus::Done
    );
    assert_eq!(std::fs::read(e.media_path(&id).unwrap()).unwrap(), body);
    let log = srv.log.lock().unwrap().clone();
    let last = log.last().unwrap();
    let from: i64 = last
        .1
        .as_deref()
        .unwrap()
        .trim_start_matches("bytes=")
        .trim_end_matches('-')
        .parse()
        .unwrap();
    assert!(
        from >= have - 1 && from > 0,
        "resumed from {from}, had {have}"
    );
    let _ = std::fs::remove_dir_all(root);
}

#[tokio::test(flavor = "multi_thread")]
async fn a_refused_token_fails_in_words_and_an_unknown_server_too() {
    let srv = serve(vec![], None, 401, false).await;
    let root = temp_root("401");
    let e = engine(&tokio::runtime::Handle::current(), &root, &srv.addr);
    e.add(rec(10), None, None).unwrap();
    let id = id_for(S, "1001");
    assert_eq!(
        until(&e, &id, |s| matches!(s, DownloadStatus::Failed(_)), 10).await,
        DownloadStatus::Failed(SIGN_IN.into())
    );
    let other = DownloadRecord {
        id: "x-1".into(),
        server_id: "unknown".into(),
        ..rec(10)
    };
    e.add(other, None, None).unwrap();
    assert_eq!(
        until(&e, "x-1", |s| matches!(s, DownloadStatus::Failed(_)), 10).await,
        DownloadStatus::Failed(SIGN_IN.into())
    );
    // The reason is kept for the Downloads screen across a restart.
    let e2 = engine(&tokio::runtime::Handle::current(), &root, &srv.addr);
    assert_eq!(e2.status(&id), Some(DownloadStatus::Failed(SIGN_IN.into())));
    e2.delete(&id);
    assert!(!item_dir(&root, &id).exists());
    let _ = std::fs::remove_dir_all(root);
}

#[tokio::test(flavor = "multi_thread")]
async fn a_server_that_answers_in_pieces_is_followed_to_the_end() {
    let body = test_body(1_000_000);
    let srv = serve_capped(body.clone(), None, 200, false, Some(300_000)).await;
    let root = temp_root("pieces");
    let e = engine(&tokio::runtime::Handle::current(), &root, &srv.addr);
    e.add(rec(body.len() as i64), None, None).unwrap();
    let id = id_for(S, "1001");
    assert_eq!(
        until(&e, &id, |s| *s == DownloadStatus::Done, 15).await,
        DownloadStatus::Done
    );
    assert_eq!(std::fs::read(e.media_path(&id).unwrap()).unwrap(), body);
    let ranges: Vec<Option<String>> = srv
        .log
        .lock()
        .unwrap()
        .iter()
        .map(|l| l.1.clone())
        .collect();
    assert_eq!(
        ranges,
        [
            None,
            Some("bytes=300000-".into()),
            Some("bytes=600000-".into()),
            Some("bytes=900000-".into())
        ]
    );
    let _ = std::fs::remove_dir_all(root);
}

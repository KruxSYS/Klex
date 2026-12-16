//! Ports of JellyfinParserTest / EmbyParserTest / the PlaybackInfo cases, on the fixtures in
//! app/src/test/resources/{jellyfin,emby} (captured from the rigs, sanitised).

mod common;

use klex_core::mb::MbDialect;
use klex_core::mb::auth::{parse_server_info, parse_sign_in};
use klex_core::mb::parse;
use klex_core::mb::playback::{Decision, choose};
use klex_core::model::{STREAM_AUDIO, STREAM_SUBTITLE};
use serde_json::Value;

fn jf(name: &str) -> Value {
    serde_json::from_str(&common::fixture(&format!("jellyfin/{name}.json"))).unwrap()
}
fn emby(name: &str) -> Value {
    serde_json::from_str(&common::fixture(&format!("emby/{name}.json"))).unwrap()
}

#[test]
fn movie_card() {
    let m = parse::item(&jf("item-movie")).unwrap();
    assert_eq!(m.kind, "movie");
    assert_eq!(m.title, "Test Pattern One");
    assert_eq!(m.title_sort.as_deref(), Some("test pattern one"));
    assert_eq!(m.year, Some(2021));
    assert_eq!(m.duration_ms, Some(90_000));
    assert!((m.rating.unwrap() - 7.4).abs() < 0.001);
    assert_eq!(m.content_rating.as_deref(), Some("PG"));
    assert!(m.thumb.as_deref().unwrap().contains(":Primary:"));
    assert!(m.art.as_deref().unwrap().contains(":Backdrop:"));
    assert!(!m.is_watched());
    assert!(m.progress().is_none());
    assert!(m.added_at.is_some());
}

#[test]
fn series_card_counts_episodes_not_seasons() {
    let s = parse::item(&jf("item-series")).unwrap();
    assert_eq!(s.kind, "show");
    assert_eq!(s.leaf_count, Some(6));
    assert_eq!(s.viewed_leaf_count, Some(0));
    assert_eq!(s.unwatched_count(), Some(6));
}

#[test]
fn episode_card_links_to_its_season_and_show() {
    let e = parse::item(&jf("item-episode")).unwrap();
    let seasons = parse::seasons(&jf("show-seasons"));
    let series = parse::item(&jf("item-series")).unwrap();
    assert_eq!(e.kind, "episode");
    assert_eq!(e.grandparent_title.as_deref(), Some("Test Show"));
    assert_eq!((e.parent_index, e.index), (Some(1), Some(1)));
    assert_eq!(
        e.parent_rating_key.as_deref(),
        Some(seasons[0].rating_key.as_str())
    );
    assert_eq!(
        e.grandparent_rating_key.as_deref(),
        Some(series.rating_key.as_str())
    );
    assert!(
        e.grandparent_thumb
            .as_deref()
            .unwrap()
            .starts_with(&format!("jf:{}:Primary:", series.rating_key))
    );
}

#[test]
fn resume_items_carry_their_position() {
    let items = parse::items(&jf("user-items-resume"));
    assert_eq!(items.len(), 1);
    assert_eq!(items[0].view_offset_ms, 30_000);
    assert!((items[0].progress().unwrap() - 0.5).abs() < 0.01);
}

#[test]
fn seasons_episodes_pages_and_views() {
    let seasons = parse::seasons(&jf("show-seasons"));
    assert_eq!(
        seasons.iter().map(|s| s.index).collect::<Vec<_>>(),
        [Some(1), Some(2)]
    );
    assert_eq!(seasons[0].leaf_count, Some(3));
    let eps = parse::episodes(&jf("show-episodes"));
    assert_eq!(
        eps.iter().map(|e| e.episode_index).collect::<Vec<_>>(),
        [Some(1), Some(2), Some(3)]
    );
    assert_eq!(eps[0].duration_ms, Some(60_021));
    let page = jf("items-movies-page");
    assert_eq!(parse::total(&page), 54);
    assert_eq!(parse::items(&page)[0].title, "Alpha Signal 1");
    let latest = jf("items-latest");
    assert!(latest.is_array());
    assert_eq!(parse::total(&latest), 4);
    assert_eq!(parse::items(&latest)[0].title, "Zulu Signal 2");
    assert_eq!(
        parse::items(&jf("search"))
            .iter()
            .map(|i| i.kind.as_str())
            .collect::<Vec<_>>(),
        ["movie", "movie", "show"]
    );
    let views: Vec<(String, String)> = parse::sections(&jf("user-views"))
        .into_iter()
        .map(|s| (s.title, s.kind))
        .collect();
    assert_eq!(
        views,
        [
            ("Movies".to_string(), "movie".to_string()),
            ("Shows".to_string(), "show".to_string())
        ]
    );
}

#[test]
fn movie_details() {
    let d = parse::details(&jf("item-movie")).unwrap();
    assert_eq!(
        d.tagline.as_deref(),
        Some("Generated for the Klex test rig")
    );
    assert_eq!(d.genres, ["Documentary", "Test"]);
    assert_eq!(
        d.roles.iter().map(|p| p.name.as_str()).collect::<Vec<_>>(),
        ["Sam Placeholder", "Alex Fixture"]
    );
    assert_eq!(d.roles[0].role.as_deref(), Some("Lead"));
    assert_eq!(
        d.directors
            .iter()
            .map(|p| p.name.as_str())
            .collect::<Vec<_>>(),
        ["Dana Example"]
    );
    assert_eq!(d.video_resolution.as_deref(), Some("720"));
    assert!(d.hdr_format.is_none());
    assert_eq!(d.audio_codec.as_deref(), Some("aac"));
    assert_eq!(d.audio_channels, Some(2));
    assert_eq!(d.subtitle_languages, ["English"]);
    assert_eq!(
        d.ratings
            .iter()
            .map(|r| r.kind.as_str())
            .collect::<Vec<_>>(),
        ["critic", "audience"]
    );
    assert!((d.ratings[0].value - 8.1).abs() < 0.001);
    let s = parse::details(&jf("item-series")).unwrap();
    assert!(s.is_show());
    assert_eq!(s.child_count, Some(2));
    assert_eq!(s.leaf_count, Some(6));
}

#[test]
fn playback_meta_of_an_mp4_with_an_external_subtitle() {
    let m = parse::playback_meta(
        &jf("item-movie"),
        Some(&jf("media-segments")),
        MbDialect::Jellyfin,
    )
    .unwrap();
    assert_eq!(m.media_container.as_deref(), Some("mp4"));
    assert_eq!(m.video_codec.as_deref(), Some("h264"));
    assert_eq!(m.audio_codec.as_deref(), Some("aac"));
    assert_eq!(
        m.part_key.as_deref(),
        Some(format!("/Videos/{}/stream", m.rating_key).as_str())
    );
    assert_eq!(m.part_id.as_deref(), Some(m.rating_key.as_str()));
    assert_eq!(m.source_width, Some(1280));
    assert!(m.hdr_format().is_none());
    let audio = m
        .streams
        .iter()
        .find(|s| s.stream_type == STREAM_AUDIO)
        .unwrap();
    assert_eq!(
        (audio.id.as_str(), audio.stream_index, audio.selected),
        ("2", Some(2), true)
    );
    let sub = m
        .streams
        .iter()
        .find(|s| s.stream_type == STREAM_SUBTITLE)
        .unwrap();
    assert_eq!(sub.id, "0");
    assert!(
        sub.stream_index.is_none(),
        "an external file isn't a track inside the video"
    );
    assert!(
        sub.key
            .as_deref()
            .unwrap()
            .ends_with("/Subtitles/0/0/Stream.srt")
    );
}

#[test]
fn jellyfin_playback_info_and_sign_in() {
    let item = parse::item(&jf("item-movie")).unwrap();
    assert!(matches!(
        choose(
            &jf("playbackinfo-direct"),
            &item.rating_key,
            true,
            MbDialect::Jellyfin
        ),
        Decision::Direct { .. }
    ));
    match choose(
        &jf("playbackinfo-transcode"),
        &item.rating_key,
        false,
        MbDialect::Jellyfin,
    ) {
        Decision::Transcode { path, .. } => {
            let l = path.to_lowercase();
            assert!(!l.contains("api_key=") && !l.contains("apikey="), "{path}");
        }
        d => panic!("{d:?}"),
    }
    let si = parse_sign_in(&jf("authenticate-by-name")).unwrap();
    assert!(!si.token.is_empty() && !si.user_id.is_empty());
    assert!(parse_sign_in(&jf("authenticate-quickconnect")).is_ok());
    assert!(
        !parse_server_info(&jf("system-info-public"))
            .unwrap()
            .version
            .is_empty()
    );
}

#[test]
fn emby_replies_parse_with_the_same_code() {
    let info = parse_server_info(&emby("system-info-public")).unwrap();
    assert!(
        klex_core::mb::core::version_problem(
            MbDialect::Emby,
            &info.version,
            info.product.as_deref()
        )
        .is_none(),
        "{info:?}"
    );
    assert!(parse_sign_in(&emby("authenticate-by-name")).is_ok());
    assert_eq!(parse::sections(&emby("user-views")).len(), 2);
    let m = parse::item(&emby("item-movie")).unwrap();
    assert_eq!(m.kind, "movie");
    let meta = parse::playback_meta(&emby("item-movie"), None, MbDialect::Emby).unwrap();
    if let Some(sub) = meta.streams.iter().find(|s| s.key.is_some()) {
        assert!(
            !sub.key.as_deref().unwrap().contains("/0/Stream."),
            "Emby subtitles have no /0/"
        );
    }
    assert!(!parse::items(&emby("shows-nextup")).is_empty());
    assert!(
        !parse::items(&emby("user-items-resume")).is_empty()
            || parse::total(&emby("user-items-resume")) == 0
    );
    match choose(
        &emby("playbackinfo-transcode"),
        &m.rating_key,
        false,
        MbDialect::Emby,
    ) {
        Decision::Transcode { path, .. } => assert!(!path.to_lowercase().contains("api_key=")),
        d => panic!("{d:?}"),
    }
}

//! Live channel expansion (the web player's `expandSources`) and the editor's library reads,
//! against a local mock Plex server with sanitised fixtures (`tests/fixtures/channels`).

mod support;

use std::sync::{Arc, Mutex};

use klex_core::http::Http;
use klex_core::plex::api::PlexApi;
use klex_core::plex::channel_lib::{ExpandProblem, check_items};
use klex_core::sync::channels::{ChannelMode, ChannelSource, channel_save};
use support::{Mock, Req};

const TOKEN: &str = "server-token-0000";

fn fixture(name: &str) -> String {
    std::fs::read_to_string(format!(
        "{}/tests/fixtures/channels/{name}",
        env!("CARGO_MANIFEST_DIR")
    ))
    .unwrap()
}

fn param(target: &str, name: &str) -> Option<usize> {
    target
        .split(['?', '&'])
        .find_map(|kv| kv.strip_prefix(&format!("{name}=")))
        .and_then(|v| v.parse().ok())
}

/// Show 100: 230 leaves (5 specials, then seasons 1–3), served newest first in pages.
fn all_leaves(target: &str) -> String {
    let start = param(target, "X-Plex-Container-Start").unwrap_or(0);
    let size = param(target, "X-Plex-Container-Size").unwrap_or(230);
    let mut body = String::new();
    for i in (0..230usize).rev().skip(start).take(size) {
        let (season, index) = if i < 5 {
            (0, i + 1)
        } else {
            (1 + (i - 5) / 75, (i - 5) % 75 + 1)
        };
        body.push_str(&format!(
            r#"<Video ratingKey="{}" type="episode" title="Episode {index}" grandparentTitle="Example Show" parentTitle="Season {season}" parentIndex="{season}" index="{index}" duration="1500000" guid="plex://episode/{:024}"/>"#,
            1000 + i,
            i
        ));
    }
    format!(
        r#"<MediaContainer size="{}" totalSize="230">{body}</MediaContainer>"#,
        size.min(230 - start.min(230))
    )
}

fn route(r: &Req) -> (u16, String) {
    let path = r.target.split('?').next().unwrap_or("");
    match path {
        "/library/metadata/100/allLeaves" => (200, all_leaves(&r.target)),
        "/library/metadata/200/children" => (200, fixture("season.xml")),
        "/library/metadata/500" => (200, fixture("movie.xml")),
        "/library/collections/900/children" => (200, fixture("collection.xml")),
        "/playlists/700/items" => (200, fixture("playlist.xml")),
        "/library/search" => (200, fixture("search.xml")),
        "/playlists" => (200, fixture("playlists.xml")),
        _ => (404, String::new()),
    }
}

fn api() -> PlexApi {
    PlexApi::new(Http::new().unwrap(), "account-token", "client-0000")
}

fn sources() -> Vec<ChannelSource> {
    vec![
        ChannelSource::new("show", "100", "Example Show"),
        ChannelSource::new("season", "200", "Example Show · Season 2"),
        ChannelSource::new("movie", "500", "Example Film (2001)"),
        ChannelSource::new("collection", "900", "Example Collection"),
        ChannelSource::new("playlist", "700", "Example Playlist"),
    ]
}

#[tokio::test]
async fn expands_every_kind_with_the_web_players_rules() {
    let mock = Mock::start(Arc::new(route)).await;
    let progress = Arc::new(Mutex::new(Vec::<String>::new()));
    let p2 = progress.clone();
    let items = api()
        .expand_channel_sources(&mock.base, TOKEN, &sources(), 500, move |s| {
            p2.lock().unwrap().push(s.to_string())
        })
        .await
        .unwrap();

    // 225 episodes (specials dropped), 2 of season 2 (one has no running time), the movie, the
    // collection's other movie; everything else is a duplicate, a clip or a track.
    assert_eq!(items.len(), 225 + 2 + 1 + 1);
    let first: Vec<(Option<i64>, Option<i64>)> = items
        .iter()
        .take(3)
        .map(|i| (i.parent_index, i.index))
        .collect();
    assert_eq!(
        first,
        [(Some(1), Some(1)), (Some(1), Some(2)), (Some(1), Some(3))]
    );
    assert_eq!(items[224].parent_index, Some(3));
    assert!(items.iter().all(|i| i.parent_index != Some(0)));
    let tail: Vec<&str> = items[225..].iter().map(|i| i.rating_key.as_str()).collect();
    assert_eq!(tail, ["201", "203", "500", "600"]);
    assert!(
        items
            .iter()
            .all(|i| i.kind == "episode" || i.kind == "movie")
    );
    assert_eq!(
        items[227].guid.as_deref(),
        Some("plex://movie/000000000000000000000500")
    );

    // Paged by 200: two allLeaves pages for the show and two more for the collection's show.
    let reqs = mock.requests();
    let leaves: Vec<&Req> = reqs
        .iter()
        .filter(|r| r.target.contains("/allLeaves"))
        .collect();
    assert_eq!(leaves.len(), 4);
    assert!(
        leaves
            .iter()
            .all(|r| r.target.contains("X-Plex-Container-Size=200"))
    );

    assert_eq!(progress.lock().unwrap()[0], "Reading Example Show…");
    let (ok, total) = check_items(items.clone(), 500).unwrap();
    assert_eq!(ok.len(), 229);
    assert_eq!(total, 227 * 1_500_000 + 7_380_000 + 6_000_000);

    // The token travels only to the Plex server, never into what the sync server gets.
    let frame = channel_save(
        "srv",
        None,
        "Example",
        "",
        ChannelMode::InOrder,
        &sources(),
        &items,
    )
    .to_string();
    assert!(!frame.contains(TOKEN) && !frame.contains("account-token"));
    assert!(
        reqs.iter()
            .all(|r| r.headers.get("x-plex-token").map(String::as_str) == Some(TOKEN))
    );
}

#[tokio::test]
async fn stops_reading_once_past_the_cap() {
    let mock = Mock::start(Arc::new(route)).await;
    let items = api()
        .expand_channel_sources(
            &mock.base,
            TOKEN,
            &[
                ChannelSource::new("show", "100", "Example Show"),
                ChannelSource::new("movie", "500", "Example Film"),
            ],
            100,
            |_| {},
        )
        .await
        .unwrap();
    assert!(items.len() > 100);
    let reqs = mock.requests();
    assert_eq!(
        reqs.iter()
            .filter(|r| r.target.contains("/allLeaves"))
            .count(),
        1
    );
    assert!(
        !reqs
            .iter()
            .any(|r| r.target.starts_with("/library/metadata/500"))
    );
    assert_eq!(
        check_items(items, 100).unwrap_err(),
        ExpandProblem::OverCap(100)
    );
}

#[tokio::test]
async fn nothing_playable_is_an_error_not_a_save() {
    let mock = Mock::start(Arc::new(route)).await;
    let items = api()
        .expand_channel_sources(
            &mock.base,
            TOKEN,
            &[ChannelSource::new("playlist", "404", "Gone")],
            500,
            |_| {},
        )
        .await;
    assert!(items.is_err(), "a missing playlist is a read error");
    assert_eq!(check_items(vec![], 500).unwrap_err(), ExpandProblem::Empty);
}

#[tokio::test]
async fn search_and_playlists_offer_the_right_picks() {
    let mock = Mock::start(Arc::new(route)).await;
    let a = api();
    let picks = a
        .channel_search(&mock.base, TOKEN, "example", None)
        .await
        .unwrap();
    let kinds: Vec<(&str, &str)> = picks
        .iter()
        .map(|p| (p.source.kind.as_str(), p.source.rating_key.as_str()))
        .collect();
    // Episodes left out, the repeated movie once.
    assert_eq!(
        kinds,
        [("show", "100"), ("season", "200"), ("movie", "500")]
    );
    assert!(picks[0].has_seasons);
    assert_eq!(picks[1].source.title, "Example Show · Season 2");
    assert_eq!(picks[2].source.title, "Example Film (2001)");

    let pl = a.channel_playlists(&mock.base, TOKEN).await.unwrap();
    assert_eq!(pl.len(), 1);
    assert_eq!(pl[0].source.kind, "playlist");
    assert_eq!(pl[0].detail, "Playlist · 4 items");
    assert!(
        mock.requests()
            .iter()
            .any(|r| r.target.starts_with("/playlists?playlistType=video"))
    );
}

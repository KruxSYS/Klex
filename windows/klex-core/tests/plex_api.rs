//! PlexApi and PIN sign-in against a local mock server (fixtures from app/src/test/resources).

mod common;
mod support;

use std::sync::Arc;

use klex_core::http::Http;
use klex_core::model::{Backend, LibraryQuery, PlexServer};
use klex_core::plex::api::PlexApi;
use klex_core::plex::connections::ConnectionPolicy;
use klex_core::plex::pin::{Pin, PlexAuth, TokenCheck};
use support::{Mock, Req, dead_base};

fn api(plex_tv: &str) -> PlexApi {
    PlexApi::new(Http::new().unwrap(), "account-token", "client-0000").with_plex_tv(plex_tv)
}

fn server(base: &str, candidates: Vec<String>) -> PlexServer {
    PlexServer {
        name: "Home".into(),
        client_identifier: "srv".into(),
        base_url: base.into(),
        candidates,
        access_token: "server-token".into(),
        connections: vec![],
        kind: Backend::Plex,
        owned: true,
    }
}

#[tokio::test]
async fn servers_race_to_the_reachable_connection_and_name_blocked_ones() {
    let dead = dead_base().await;
    // The server's own address is the mock itself (its /identity answers).
    let srv = Mock::start(Arc::new(|r: &Req| match r.target.as_str() {
        "/identity" => (200, "<MediaContainer/>".into()),
        _ => (404, String::new()),
    }))
    .await;
    let (live, dead2) = (srv.base.clone(), dead.clone());
    let tv = Mock::start(Arc::new(move |r: &Req| {
        assert_eq!(r.headers.get("x-plex-token").map(String::as_str), Some("account-token"));
        let xml = format!(
            r#"<MediaContainer>
            <Device name="Home" clientIdentifier="srv" provides="server" owned="1" accessToken="server-token">
              <Connection uri="{dead2}" address="10.0.0.9" port="1" local="1"/>
              <Connection uri="{live}" address="127.0.0.1" port="2" local="1"/>
            </Device>
            <Device name="Phone" clientIdentifier="p" provides="player"/>
            <Device name="Old NAS" clientIdentifier="nas" provides="server"><Connection uri="http://192.0.2.1:32400" local="1"/></Device>
            </MediaContainer>"#
        );
        (200, xml)
    }))
    .await;

    // Secure only: both servers have only http → nothing usable, both named.
    let list = api(&tv.base)
        .fetch_servers(&ConnectionPolicy::default())
        .await
        .unwrap();
    assert!(list.servers.is_empty());
    assert_eq!(list.blocked, ["Home", "Old NAS"]);

    // http allowed: the live address wins the race, with the per-server token.
    let open = ConnectionPolicy {
        secure_only: false,
        ..Default::default()
    };
    let list = api(&tv.base).fetch_servers(&open).await.unwrap();
    let home = list.servers.iter().find(|s| s.name == "Home").unwrap();
    assert_eq!(home.base_url, srv.base);
    assert_eq!(home.access_token, "server-token");
    assert!(home.owned);
    assert_eq!(home.candidates.len(), 2);
    let probe = srv
        .requests()
        .into_iter()
        .find(|r| r.target == "/identity")
        .unwrap();
    assert_eq!(
        probe.headers.get("x-plex-token").map(String::as_str),
        Some("server-token")
    );
}

#[tokio::test]
async fn sections_fall_back_to_a_working_candidate() {
    let dead = dead_base().await;
    let srv = Mock::start(Arc::new(|r: &Req| match r.target.as_str() {
        "/library/sections" => (
            200,
            r#"<MediaContainer><Directory key="1" title="Movies" type="movie"/><Directory key="2" title="Music" type="artist"/><Directory key="3" title="TV Shows" type="show"/></MediaContainer>"#.into(),
        ),
        _ => (404, String::new()),
    }))
    .await;
    let s = server(&dead, vec![dead.clone(), srv.base.clone()]);
    let (won, sections) = api(&srv.base)
        .fetch_sections_with_fallback(&s)
        .await
        .unwrap();
    assert_eq!(won.base_url, srv.base);
    assert_eq!(
        sections
            .iter()
            .map(|s| s.title.as_str())
            .collect::<Vec<_>>(),
        ["Movies", "TV Shows"]
    );
    let req = &srv.requests()[0];
    assert_eq!(
        req.headers.get("x-plex-token").map(String::as_str),
        Some("server-token")
    );
    assert_eq!(
        req.headers
            .get("x-plex-client-identifier")
            .map(String::as_str),
        Some("client-0000")
    );
    assert_eq!(
        req.headers.get("x-plex-product").map(String::as_str),
        Some("Klex")
    );

    let none = server(&dead, vec![dead.clone()]);
    assert!(
        api(&srv.base)
            .fetch_sections_with_fallback(&none)
            .await
            .unwrap_err()
            .is_network()
    );
}

#[tokio::test]
async fn search_falls_back_to_the_legacy_endpoint_and_keeps_searchable_types() {
    let srv = Mock::start(Arc::new(|r: &Req| {
        if r.target.starts_with("/library/search") {
            (404, String::new())
        } else if r.target.starts_with("/search?query=star%20wars") || r.target.starts_with("/search?query=star+wars") {
            (
                200,
                r#"<MediaContainer><Video ratingKey="1" type="movie" title="A"/><Directory ratingKey="2" type="artist" title="B"/><Video ratingKey="1" type="movie" title="A"/><Video ratingKey="3" type="episode" title="C"/></MediaContainer>"#.into(),
            )
        } else {
            (500, String::new())
        }
    }))
    .await;
    let items = api(&srv.base)
        .search(&srv.base, "t", " star wars ", 10)
        .await
        .unwrap();
    assert_eq!(
        items
            .iter()
            .map(|i| i.rating_key.as_str())
            .collect::<Vec<_>>(),
        ["1", "3"]
    );
    assert!(
        api(&srv.base)
            .search(&srv.base, "t", "  ", 10)
            .await
            .unwrap()
            .is_empty()
    );
}

#[tokio::test]
async fn letter_jump_over_real_paging() {
    // 300 titles: 50 '#', then 50 each of A, B, D, M, S.
    let titles: Vec<String> = (0..50)
        .map(|i| format!("{i}"))
        .chain(
            ["A", "B", "D", "M", "S"]
                .iter()
                .flat_map(|l| (0..50).map(move |i| format!("{l} {i:02}"))),
        )
        .collect();
    let all = titles.clone();
    let srv = Mock::start(Arc::new(move |r: &Req| {
        let q: std::collections::HashMap<String, String> =
            url::Url::parse(&format!("http://x{}", r.target))
                .unwrap()
                .query_pairs()
                .map(|(k, v)| (k.into_owned(), v.into_owned()))
                .collect();
        assert_eq!(q.get("sort").map(String::as_str), Some("titleSort:asc"));
        assert_eq!(q.get("includeCollections").map(String::as_str), Some("0"));
        let start: usize = q["X-Plex-Container-Start"].parse().unwrap();
        let size: usize = q["X-Plex-Container-Size"].parse().unwrap();
        let items: String = all
            .iter()
            .enumerate()
            .skip(start)
            .take(size)
            .map(|(i, t)| format!(r#"<Video ratingKey="{i}" title="{t}" titleSort="{t}"/>"#))
            .collect();
        (
            200,
            format!(
                r#"<MediaContainer totalSize="{}">{items}</MediaContainer>"#,
                all.len()
            ),
        )
    }))
    .await;
    let a = api(&srv.base);
    let q = LibraryQuery::default();
    assert_eq!(
        a.find_start_for_letter(&srv.base, "t", "1", "D", 40, &q)
            .await
            .unwrap(),
        150
    );
    assert_eq!(
        a.find_start_for_letter(&srv.base, "t", "1", "C", 40, &q)
            .await
            .unwrap(),
        150
    );
    assert_eq!(
        a.find_start_for_letter(&srv.base, "t", "1", "#", 40, &q)
            .await
            .unwrap(),
        0
    );
    assert_eq!(
        a.find_start_for_letter(&srv.base, "t", "1", "Z", 40, &q)
            .await
            .unwrap(),
        299
    );
    let page = a
        .fetch_section_items_paged(&srv.base, "t", "1", 100, 20, &q)
        .await
        .unwrap();
    assert_eq!(page.total, 300);
    assert_eq!(page.items[0].title, "B 00");
}

#[tokio::test]
async fn details_and_playback_meta_from_fixtures() {
    let main = common::fixture("details/movie_main.xml");
    let meta = common::fixture("playback/p7_truehd_atmos.xml");
    let srv = Mock::start(Arc::new(move |r: &Req| {
        if r.target == "/library/metadata/40378" {
            (200, main.clone())
        } else if r.target == "/library/metadata/9001?includeMarkers=1&includeChapters=1" {
            (200, meta.clone())
        } else if r
            .target
            .starts_with("/:/scrobble?key=9001&identifier=com.plexapp.plugins.library")
        {
            (200, String::new())
        } else if r.method == "PUT"
            && r.target == "/library/parts/77?allParts=1&audioStreamID=9302&subtitleStreamID=0"
        {
            (200, String::new())
        } else {
            (404, String::new())
        }
    }))
    .await;
    let a = api(&srv.base);
    let d = a.fetch_details(&srv.base, "t", "40378").await.unwrap();
    assert_eq!(d.title, "Trolls");
    let m = a.fetch_playback_meta(&srv.base, "t", "9001").await.unwrap();
    assert_eq!(m.dovi_profile, Some(7));
    a.set_watched(&srv.base, "t", "9001", true).await.unwrap();
    a.set_part_streams(&srv.base, "t", "77", Some("9302"), Some("0"))
        .await
        .unwrap();
    let err = a
        .fetch_details(&srv.base, "secret-token", "1")
        .await
        .unwrap_err();
    assert_eq!(err.http_status(), Some(404));
    assert!(!err.to_string().contains("secret-token"));
}

#[tokio::test]
async fn pin_sign_in() {
    let tv = Mock::start(Arc::new(|r: &Req| {
        assert_eq!(
            r.headers
                .get("x-plex-client-identifier")
                .map(String::as_str),
            Some("client-0000")
        );
        assert_eq!(
            r.headers.get("x-plex-product").map(String::as_str),
            Some("Klex")
        );
        match (r.method.as_str(), r.target.as_str()) {
            ("POST", "/api/v2/pins?strong=true") => {
                (201, r#"{"id":11,"code":"longstrongcode"}"#.into())
            }
            ("POST", "/api/v2/pins?strong=false") => (201, r#"{"id":12,"code":"AB12"}"#.into()),
            ("GET", "/api/v2/pins/11?code=longstrongcode") => {
                (200, r#"{"id":11,"authToken":null}"#.into())
            }
            ("GET", "/api/v2/pins/12?code=AB12") => {
                (200, r#"{"id":12,"authToken":"tok-123"}"#.into())
            }
            ("GET", "/api/v2/user") => match r.headers.get("x-plex-token").map(String::as_str) {
                Some("tok-123") => (200, "{}".into()),
                Some("bad") => (401, String::new()),
                _ => (503, String::new()),
            },
            _ => (404, String::new()),
        }
    }))
    .await;
    let auth = PlexAuth::new(Http::new().unwrap(), "client-0000", "Test PC").with_base(&tv.base);
    let strong = auth.create_pin(true).await.unwrap();
    let short = auth.create_pin(false).await.unwrap();
    assert_eq!(
        short,
        Pin {
            id: 12,
            code: "AB12".into()
        }
    );
    assert_eq!(auth.check_pin(&strong).await, None);
    assert_eq!(auth.check_pin(&short).await.as_deref(), Some("tok-123"));
    assert_eq!(
        auth.check_pin(&Pin {
            id: 99,
            code: "x".into()
        })
        .await,
        None
    );
    assert!(auth.auth_url(&strong.code).contains("code=longstrongcode"));
    assert_eq!(auth.validate_token("tok-123").await, TokenCheck::Valid);
    assert_eq!(auth.validate_token("bad").await, TokenCheck::Rejected);
    assert_eq!(auth.validate_token("other").await, TokenCheck::Unknown);
    let dead = PlexAuth::new(Http::new().unwrap(), "c", "d").with_base(&dead_base().await);
    assert_eq!(dead.validate_token("tok").await, TokenCheck::Unknown);
}

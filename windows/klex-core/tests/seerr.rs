//! Port of Android's SeerrFormatTest (fixtures in app/src/test/resources/seerr) and the link
//! check for the three sign-in modes against a local fake Seerr (`/auth/me` before saving).

use klex_core::seerr::*;
use serde_json::{Value, json};

fn fx(name: &str) -> Value {
    serde_json::from_str(
        &std::fs::read_to_string(format!(
            "{}/../../app/src/test/resources/seerr/{name}",
            env!("CARGO_MANIFEST_DIR")
        ))
        .unwrap(),
    )
    .unwrap()
}

#[test]
fn caption_and_meta_line() {
    assert_eq!(
        caption(Some(2023), true, Some(7.44)),
        "2023 · Movie · ★ 7.4"
    );
    assert_eq!(caption(None, false, Some(0.0)), "Series");
    assert_eq!(
        meta_line(Some(2023), true, Some(126), None, Some(7.4), Some("R")),
        "2023 · 2h 6m · ★ 7.4 · R"
    );
    assert_eq!(
        meta_line(
            Some(2021),
            false,
            Some(45),
            Some(3),
            Some(0.0),
            Some("TV-MA")
        ),
        "2021 · 3 Seasons · TV-MA"
    );
    assert_eq!(
        meta_line(Some(2020), false, None, Some(1), None, None),
        "2020 · 1 Season"
    );
}

#[test]
fn runtimes_and_seasons() {
    assert_eq!(runtime(Some(45)).as_deref(), Some("45m"));
    assert_eq!(runtime(Some(120)).as_deref(), Some("2h"));
    assert_eq!(runtime(Some(126)).as_deref(), Some("2h 6m"));
    assert_eq!(runtime(Some(0)), None);
    assert_eq!(runtime(None), None);
    assert_eq!(seasons_text(0), None);
    assert_eq!(seasons_text(1).as_deref(), Some("1 Season"));
}

#[test]
fn certifications() {
    assert_eq!(certification(&fx("movie.json"), true).as_deref(), Some("R"));
    let no_us = json!({"releases":{"results":[{"iso_3166_1":"FR","release_dates":[{"certification":""}]},{"iso_3166_1":"GB","release_dates":[{"certification":"12A"}]}]}});
    assert_eq!(certification(&no_us, true).as_deref(), Some("12A"));
    assert_eq!(certification(&json!({}), true), None);
    assert_eq!(
        certification(&fx("tv.json"), false).as_deref(),
        Some("TV-MA")
    );
}

#[test]
fn cast_directors_trailer() {
    let c = cast(&fx("movie.json"), CAST_MAX);
    assert_eq!(
        c.iter().map(|p| p.name.as_str()).collect::<Vec<_>>(),
        ["Lead Actor", "Second Billed"]
    );
    assert_eq!(c[0].role.as_deref(), Some("Hero"));
    assert_eq!(c[0].profile_path.as_deref(), Some("/a.jpg"));
    assert_eq!(cast(&fx("movie.json"), 1).len(), 1);
    assert_eq!(directors(&fx("movie.json"), true), ["Some Director"]);
    assert_eq!(directors(&fx("tv.json"), false), ["Show Creator"]);
    assert_eq!(
        trailer_url(&fx("movie.json")).as_deref(),
        Some("https://www.youtube.com/watch?v=trailerKey_1-a")
    );
    assert_eq!(trailer_url(&fx("tv.json")), None);
    assert_eq!(trailer_url(&json!({})), None);
}

#[test]
fn ratings_from_both_shapes() {
    let c = ratings(Some(&fx("ratingscombined.json"))).unwrap();
    assert_eq!((c.rt_critics, c.rt_audience), (Some(93), Some(88)));
    assert!((c.imdb.unwrap() - 7.8).abs() < 1e-3);
    assert_eq!(
        ratings_line(Some(&c)).as_deref(),
        Some("Rotten Tomatoes 93% · Audience 88% · IMDb 7.8")
    );
    let rt = ratings(Some(&fx("ratings_rt.json"))).unwrap();
    assert_eq!(
        (rt.rt_critics, rt.rt_audience, rt.imdb),
        (Some(0), Some(75), None)
    );
    assert_eq!(ratings(Some(&json!({}))), None);
    assert_eq!(ratings_line(None), None);
}

#[test]
fn credit_lines_and_year() {
    let c = cast(&fx("movie.json"), CAST_MAX);
    assert_eq!(
        credit_lines(
            &["Drama".into(), "History".into()],
            &["Some Director".into()],
            true,
            &c
        ),
        [
            "Genres: Drama, History",
            "Director: Some Director",
            "Starring: Lead Actor, Second Billed"
        ]
    );
    assert!(credit_lines(&[], &[], true, &[]).is_empty());
    assert_eq!(
        credit_lines(&[], &["Show Creator".into()], false, &[]),
        ["Created by: Show Creator"]
    );
    assert_eq!(year(Some("2023-07-21")), Some(2023));
    assert_eq!(year(Some("")), None);
    assert_eq!(year(None), None);
}

#[test]
fn urls_and_titles() {
    assert_eq!(
        normalise_url("seerr.example.com/api/v1/").as_deref(),
        Some("https://seerr.example.com")
    );
    assert_eq!(
        normalise_url("http://10.0.0.5:5055/").as_deref(),
        Some("http://10.0.0.5:5055")
    );
    assert_eq!(normalise_url("ftp://x"), None);
    assert_eq!(normalise_url("https://"), None);
    let t = parse_title(&json!({"id":7,"mediaType":"tv","name":"Show","firstAirDate":"2021-09-01","voteAverage":0,"mediaInfo":{"status":5,"ratingKey":"201"}})).unwrap();
    assert_eq!(
        (
            t.title.as_str(),
            t.year,
            t.vote_average,
            t.badge(),
            t.rating_key.as_deref()
        ),
        ("Show", Some(2021), None, Some("Available"), Some("201"))
    );
    assert_eq!(parse_title(&json!({"id":1,"mediaType":"person"})), None);
}

/// A fake Seerr: API key "goodkey", local accepts a@b.c / pw, Plex accepts token "ptok".
async fn fake() -> String {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let l = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = format!("http://{}", l.local_addr().unwrap());
    tokio::spawn(async move {
        loop {
            let Ok((mut s, _)) = l.accept().await else {
                return;
            };
            tokio::spawn(async move {
                let mut buf = vec![0u8; 16384];
                let mut req = Vec::new();
                loop {
                    let n = s.read(&mut buf).await.unwrap_or(0);
                    if n == 0 {
                        return;
                    }
                    req.extend_from_slice(&buf[..n]);
                    let t = String::from_utf8_lossy(&req);
                    if let Some(h) = t.find("\r\n\r\n") {
                        let len = t
                            .lines()
                            .find_map(|l| {
                                l.to_lowercase()
                                    .strip_prefix("content-length:")
                                    .map(|v| v.trim().parse::<usize>().unwrap_or(0))
                            })
                            .unwrap_or(0);
                        if req.len() >= h + 4 + len {
                            break;
                        }
                    }
                }
                let t = String::from_utf8_lossy(&req).to_string();
                let line = t.lines().next().unwrap_or("").to_string();
                let authed = t.contains("X-Api-Key: goodkey")
                    || t.to_lowercase().contains("x-api-key: goodkey")
                    || t.contains("connect.sid=ok");
                let (code, cookie, body) = if line.starts_with("POST /api/v1/auth/plex") {
                    if t.contains("\"ptok\"") {
                        (200, true, "{}")
                    } else {
                        (403, false, "{}")
                    }
                } else if line.starts_with("POST /api/v1/auth/local") {
                    if t.contains("\"a@b.c\"") && t.contains("\"pw\"") {
                        (200, true, "{}")
                    } else {
                        (401, false, "{}")
                    }
                } else if line.starts_with("GET /api/v1/auth/me") && authed {
                    (
                        200,
                        false,
                        r#"{"id":1,"displayName":"Alice","permissions":2}"#,
                    )
                } else {
                    (401, false, "{}")
                };
                let extra = if cookie {
                    "Set-Cookie: connect.sid=ok; Path=/; HttpOnly\r\n"
                } else {
                    ""
                };
                let _ = s.write_all(format!("HTTP/1.1 {code} X\r\n{extra}Content-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}", body.len()).as_bytes()).await;
            });
        }
    });
    addr
}

#[tokio::test]
async fn every_mode_is_checked_with_auth_me_before_saving() {
    klex_core::http::install_crypto();
    let url = fake().await;
    let http = reqwest::Client::new();
    let k = SeerrClient::link(http.clone(), &url, SeerrAuth::ApiKey, "", "", "goodkey", "")
        .await
        .unwrap();
    assert_eq!(
        (k.user.display_name.as_str(), k.secret.as_str()),
        ("Alice", "goodkey")
    );
    let e = SeerrClient::link(http.clone(), &url, SeerrAuth::ApiKey, "", "", "bad", "")
        .await
        .unwrap_err();
    assert!(e.to_string().contains("didn't accept that API key"), "{e}");
    let l = SeerrClient::link(http.clone(), &url, SeerrAuth::Local, "a@b.c", "pw", "", "")
        .await
        .unwrap();
    assert_eq!(l.secret, "connect.sid=ok");
    assert!(!l.secret.contains("pw"), "the password is never kept");
    let e = SeerrClient::link(http.clone(), &url, SeerrAuth::Local, "a@b.c", "no", "", "")
        .await
        .unwrap_err();
    assert!(e.to_string().contains("email and password"), "{e}");
    let p = SeerrClient::link(http.clone(), &url, SeerrAuth::Plex, "", "", "", "ptok")
        .await
        .unwrap();
    assert_eq!(p.user.id, 1);
    let e = SeerrClient::link(http, &url, SeerrAuth::Plex, "", "", "", "other")
        .await
        .unwrap_err();
    assert!(e.to_string().contains("isn't a Seerr user"), "{e}");
}

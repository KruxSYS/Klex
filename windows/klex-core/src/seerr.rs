//! Seerr (Overseerr/Jellyseerr) for Discover (Android `seerr/`): the text helpers (SeerrFormat),
//! title parsing, and a client with the three sign-in modes — Plex (quiet `POST /auth/plex` with
//! the active Plex token), local (email + password, used once, never stored) and API key. Every
//! mode is checked with `/auth/me` before anything is saved. Secrets (API key, session cookie)
//! live in the credential store; only the URL, mode and "linked as" name go in settings.

use serde_json::{Value, json};

use crate::error::{KlexError, Result};

pub const SECRET_API_KEY: &str = "seerr.apikey";
pub const SECRET_SESSION: &str = "seerr.session";

// ------------------------------------------------------------------ models

pub mod media_status {
    pub const UNKNOWN: i64 = 1;
    pub const PENDING: i64 = 2;
    pub const PROCESSING: i64 = 3;
    pub const PARTIALLY_AVAILABLE: i64 = 4;
    pub const AVAILABLE: i64 = 5;
}

#[derive(Debug, Clone, PartialEq)]
pub struct SeerrTitle {
    pub tmdb_id: i64,
    /// "movie" / "tv"
    pub media_type: String,
    pub title: String,
    pub year: Option<i32>,
    pub poster_path: Option<String>,
    pub backdrop_path: Option<String>,
    pub overview: Option<String>,
    pub vote_average: Option<f64>,
    pub status: i64,
    pub rating_key: Option<String>,
}

impl SeerrTitle {
    pub fn is_movie(&self) -> bool {
        self.media_type == "movie"
    }
    /// The card badge: Available / Partly available / Requested / Processing.
    pub fn badge(&self) -> Option<&'static str> {
        match self.status {
            media_status::AVAILABLE => Some("Available"),
            media_status::PARTIALLY_AVAILABLE => Some("Partly available"),
            media_status::PENDING => Some("Requested"),
            media_status::PROCESSING => Some("Processing"),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SeerrUser {
    pub id: i64,
    pub display_name: String,
    pub permissions: i64,
}

#[derive(Debug, Clone, PartialEq)]
pub struct SeerrPerson {
    pub id: i64,
    pub name: String,
    pub role: Option<String>,
    pub profile_path: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Default)]
pub struct SeerrRatings {
    pub rt_critics: Option<i64>,
    pub rt_audience: Option<i64>,
    pub imdb: Option<f64>,
}

impl SeerrRatings {
    pub fn is_empty(&self) -> bool {
        self.rt_critics.is_none() && self.rt_audience.is_none() && self.imdb.is_none()
    }
}

pub fn poster_url(path: Option<&str>) -> Option<String> {
    path.map(|p| format!("https://image.tmdb.org/t/p/w300_and_h450_face{p}"))
}
pub fn backdrop_url(path: Option<&str>) -> Option<String> {
    path.map(|p| format!("https://image.tmdb.org/t/p/w1280{p}"))
}

fn s(j: &Value, k: &str) -> Option<String> {
    match j.get(k)? {
        Value::String(v) if !v.trim().is_empty() => Some(v.clone()),
        Value::Number(n) => Some(n.to_string()),
        _ => None,
    }
}
fn arr(j: Option<&Value>) -> Vec<&Value> {
    j.and_then(Value::as_array)
        .map(|a| a.iter().filter(|v| v.is_object()).collect())
        .unwrap_or_default()
}

pub fn parse_title(j: &Value) -> Option<SeerrTitle> {
    let t = s(j, "mediaType").filter(|t| t == "movie" || t == "tv")?;
    let movie = t == "movie";
    let info = j.get("mediaInfo").filter(|v| v.is_object());
    let date = if movie {
        s(j, "releaseDate")
    } else {
        s(j, "firstAirDate")
    };
    Some(SeerrTitle {
        tmdb_id: j.get("id").and_then(Value::as_i64).filter(|i| *i > 0)?,
        title: (if movie { s(j, "title") } else { s(j, "name") })
            .or_else(|| s(j, "originalTitle"))
            .or_else(|| s(j, "originalName"))
            .unwrap_or_else(|| "Untitled".into()),
        year: year(date.as_deref()),
        poster_path: s(j, "posterPath"),
        backdrop_path: s(j, "backdropPath"),
        overview: s(j, "overview"),
        vote_average: j
            .get("voteAverage")
            .and_then(Value::as_f64)
            .filter(|v| *v > 0.0),
        status: info
            .and_then(|i| i.get("status"))
            .and_then(Value::as_i64)
            .unwrap_or(media_status::UNKNOWN),
        rating_key: info.and_then(|i| s(i, "ratingKey")),
        media_type: t,
    })
}

pub fn parse_user(j: &Value) -> SeerrUser {
    SeerrUser {
        id: j.get("id").and_then(Value::as_i64).unwrap_or(0),
        display_name: s(j, "displayName")
            .or_else(|| s(j, "plexUsername"))
            .or_else(|| s(j, "username"))
            .unwrap_or_else(|| "You".into()),
        permissions: j.get("permissions").and_then(Value::as_i64).unwrap_or(0),
    }
}

// ------------------------------------------------------------------ SeerrFormat

pub const CAST_MAX: usize = 20;

/// "2023 · Movie · ★ 7.4".
pub fn caption(year: Option<i32>, is_movie: bool, vote: Option<f64>) -> String {
    [
        year.map(|y| y.to_string()),
        Some(if is_movie { "Movie" } else { "Series" }.to_string()),
        stars(vote),
    ]
    .into_iter()
    .flatten()
    .collect::<Vec<_>>()
    .join(" · ")
}

/// "2023 · 2h 6m · ★ 7.4 · PG-13" / "2021 · 3 Seasons · ★ 8.1 · TV-MA".
pub fn meta_line(
    year: Option<i32>,
    is_movie: bool,
    runtime_min: Option<i32>,
    seasons: Option<i32>,
    vote: Option<f64>,
    cert: Option<&str>,
) -> String {
    [
        year.map(|y| y.to_string()),
        if is_movie {
            runtime(runtime_min)
        } else {
            seasons.and_then(seasons_text)
        },
        stars(vote),
        cert.map(str::to_string),
    ]
    .into_iter()
    .flatten()
    .collect::<Vec<_>>()
    .join(" · ")
}

pub fn stars(vote: Option<f64>) -> Option<String> {
    vote.filter(|v| *v > 0.0).map(|v| format!("★ {v:.1}"))
}

pub fn runtime(minutes: Option<i32>) -> Option<String> {
    let m = minutes.filter(|m| *m > 0)?;
    Some(if m < 60 {
        format!("{m}m")
    } else if m % 60 == 0 {
        format!("{}h", m / 60)
    } else {
        format!("{}h {}m", m / 60, m % 60)
    })
}

pub fn seasons_text(n: i32) -> Option<String> {
    match n {
        n if n <= 0 => None,
        1 => Some("1 Season".into()),
        n => Some(format!("{n} Seasons")),
    }
}

pub fn ratings_line(r: Option<&SeerrRatings>) -> Option<String> {
    let r = r.filter(|r| !r.is_empty())?;
    Some(
        [
            r.rt_critics.map(|v| format!("Rotten Tomatoes {v}%")),
            r.rt_audience.map(|v| format!("Audience {v}%")),
            r.imdb.map(|v| format!("IMDb {v:.1}")),
        ]
        .into_iter()
        .flatten()
        .collect::<Vec<_>>()
        .join(" · "),
    )
}

pub fn credit_lines(
    genres: &[String],
    directors: &[String],
    is_movie: bool,
    cast: &[SeerrPerson],
) -> Vec<String> {
    let join = |v: Vec<String>| (!v.is_empty()).then(|| v.join(", "));
    [
        join(genres.iter().take(4).cloned().collect()).map(|g| format!("Genres: {g}")),
        join(directors.iter().take(3).cloned().collect()).map(|d| {
            format!(
                "{}{d}",
                if is_movie {
                    "Director: "
                } else {
                    "Created by: "
                }
            )
        }),
        join(cast.iter().take(4).map(|c| c.name.clone()).collect())
            .map(|c| format!("Starring: {c}")),
    ]
    .into_iter()
    .flatten()
    .collect()
}

pub fn year(date: Option<&str>) -> Option<i32> {
    date.filter(|d| d.len() >= 4)
        .and_then(|d| d[..4].parse().ok())
}

/// The age rating: US first, else the first country with one.
pub fn certification(j: &Value, is_movie: bool) -> Option<String> {
    if is_movie {
        let results = arr(j.get("releases").and_then(|r| r.get("results")));
        let cert_of = |c: &Value| -> Option<String> {
            let dates = arr(c.get("release_dates"));
            dates
                .iter()
                .filter(|d| d.get("type").and_then(Value::as_i64) == Some(3))
                .chain(dates.iter())
                .find_map(|d| s(d, "certification"))
        };
        return results
            .iter()
            .find(|c| s(c, "iso_3166_1").as_deref() == Some("US"))
            .and_then(|c| cert_of(c))
            .or_else(|| results.iter().find_map(|c| cert_of(c)));
    }
    let results = arr(j.get("contentRatings").and_then(|r| r.get("results")));
    results
        .iter()
        .find(|c| s(c, "iso_3166_1").as_deref() == Some("US"))
        .and_then(|c| s(c, "rating"))
        .or_else(|| results.iter().find_map(|c| s(c, "rating")))
}

/// Billed cast in billing order, unique, at most `max`.
pub fn cast(j: &Value, max: usize) -> Vec<SeerrPerson> {
    let mut c = arr(j.get("credits").and_then(|c| c.get("cast")));
    c.sort_by_key(|x| x.get("order").and_then(Value::as_i64).unwrap_or(i64::MAX));
    let mut out: Vec<SeerrPerson> = Vec::new();
    for x in c {
        let Some(name) = s(x, "name") else { continue };
        let id = x.get("id").and_then(Value::as_i64).unwrap_or(0);
        if out.iter().any(|p| p.id == id) {
            continue;
        }
        out.push(SeerrPerson {
            id,
            name,
            role: s(x, "character"),
            profile_path: s(x, "profilePath"),
        });
    }
    out.truncate(max);
    out
}

/// A movie's directors; a series' creators.
pub fn directors(j: &Value, is_movie: bool) -> Vec<String> {
    let mut v: Vec<String> = if is_movie {
        arr(j.get("credits").and_then(|c| c.get("crew")))
            .into_iter()
            .filter(|c| s(c, "job").as_deref() == Some("Director"))
            .filter_map(|c| s(c, "name"))
            .collect()
    } else {
        arr(j.get("createdBy"))
            .into_iter()
            .filter_map(|c| s(c, "name"))
            .collect()
    };
    let mut seen = std::collections::HashSet::new();
    v.retain(|n| seen.insert(n.clone()));
    v
}

/// The first YouTube trailer (else teaser), as a watch URL; only a plain key or an https URL.
pub fn trailer_url(j: &Value) -> Option<String> {
    let v: Vec<&Value> = arr(j.get("relatedVideos"))
        .into_iter()
        .filter(|x| s(x, "site").is_some_and(|s| s.eq_ignore_ascii_case("YouTube")))
        .collect();
    let pick = v
        .iter()
        .find(|x| s(x, "type").as_deref() == Some("Trailer"))
        .or_else(|| v.iter().find(|x| s(x, "type").as_deref() == Some("Teaser")))?;
    match s(pick, "key").filter(|k| {
        k.chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
    }) {
        Some(k) => Some(format!("https://www.youtube.com/watch?v={k}")),
        None => s(pick, "url").filter(|u| u.starts_with("https://")),
    }
}

/// From `/ratingscombined` (`{rt, imdb}`) or the bare Rotten Tomatoes object of `/ratings`.
pub fn ratings(j: Option<&Value>) -> Option<SeerrRatings> {
    let j = j?;
    let rt = j.get("rt").filter(|v| v.is_object()).or_else(|| {
        (j.get("criticsScore").is_some() || j.get("audienceScore").is_some()).then_some(j)
    });
    let score = |o: Option<&Value>, k: &str| {
        o.and_then(|o| o.get(k))
            .and_then(Value::as_i64)
            .filter(|v| *v >= 0)
    };
    let r = SeerrRatings {
        rt_critics: score(rt, "criticsScore"),
        rt_audience: score(rt, "audienceScore"),
        imdb: j
            .get("imdb")
            .and_then(|i| i.get("criticsScore"))
            .and_then(Value::as_f64)
            .filter(|v| *v > 0.0),
    };
    (!r.is_empty()).then_some(r)
}

// ------------------------------------------------------------------ the client

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SeerrAuth {
    Plex,
    Local,
    ApiKey,
}

impl SeerrAuth {
    pub fn id(self) -> &'static str {
        match self {
            Self::Plex => "plex",
            Self::Local => "local",
            Self::ApiKey => "apikey",
        }
    }
    pub fn from_id(s: &str) -> Option<SeerrAuth> {
        match s {
            "plex" => Some(Self::Plex),
            "local" => Some(Self::Local),
            "apikey" => Some(Self::ApiKey),
            _ => None,
        }
    }
}

/// A typed address as a base URL: https added, http(s) only, `/api/v1` and trailing slashes off.
pub fn normalise_url(raw: &str) -> Option<String> {
    let mut s = raw.trim().to_string();
    if s.is_empty() || s.chars().any(char::is_whitespace) {
        return None;
    }
    match s.find("://") {
        None => s = format!("https://{s}"),
        Some(i) => {
            let scheme = s[..i].to_lowercase();
            if scheme != "http" && scheme != "https" {
                return None;
            }
            s = format!("{scheme}{}", &s[i..]);
        }
    }
    s = s.split(['#', '?']).next().unwrap_or("").to_string();
    let host = s
        .split("://")
        .nth(1)?
        .split('/')
        .next()?
        .split(':')
        .next()?
        .to_string();
    if host.is_empty() || host.starts_with('.') || host.ends_with('.') {
        return None;
    }
    loop {
        let before = s.len();
        while s.ends_with('/') {
            s.pop();
        }
        if s.to_lowercase().ends_with("/api/v1") {
            s.truncate(s.len() - 7);
        }
        if s.len() == before {
            break;
        }
    }
    Some(s)
}

/// What a link keeps: the secret for the credential store (API key or session cookie).
#[derive(Debug, Clone)]
pub struct SeerrLink {
    pub url: String,
    pub auth: SeerrAuth,
    pub secret: String,
    pub user: SeerrUser,
}

#[derive(Clone)]
pub struct SeerrClient {
    http: reqwest::Client,
    pub url: String,
    pub auth: SeerrAuth,
    /// API key, or the session cookie.
    secret: String,
}

fn err(code: u16, msg: &str) -> KlexError {
    KlexError::Other(format!("{msg} (HTTP {code})"))
}

fn session_cookie(resp: &reqwest::Response) -> Option<String> {
    let parts: Vec<String> = resp
        .headers()
        .get_all("set-cookie")
        .iter()
        .filter_map(|v| v.to_str().ok())
        .filter_map(|v| v.split(';').next().map(str::trim).map(str::to_string))
        .filter(|c| !c.is_empty())
        .collect();
    parts
        .iter()
        .any(|c| c.starts_with("connect.sid="))
        .then(|| parts.join("; "))
}

impl SeerrClient {
    pub fn new(http: reqwest::Client, url: &str, auth: SeerrAuth, secret: &str) -> SeerrClient {
        SeerrClient {
            http,
            url: url.trim_end_matches('/').into(),
            auth,
            secret: secret.into(),
        }
    }

    /// Signs in with `auth` and checks `/auth/me` before anything is saved. The password is
    /// used for this call only.
    pub async fn link(
        http: reqwest::Client,
        raw_url: &str,
        auth: SeerrAuth,
        email: &str,
        password: &str,
        api_key: &str,
        plex_token: &str,
    ) -> Result<SeerrLink> {
        let url = normalise_url(raw_url)
            .ok_or_else(|| KlexError::Other("That isn't a web address.".into()))?;
        let secret = match auth {
            SeerrAuth::ApiKey => {
                if api_key.trim().is_empty() {
                    return Err(KlexError::Other(
                        "Enter the API key (Seerr › Settings › General).".into(),
                    ));
                }
                api_key.trim().to_string()
            }
            SeerrAuth::Plex | SeerrAuth::Local => {
                let (path, body) = if auth == SeerrAuth::Plex {
                    ("/api/v1/auth/plex", json!({"authToken": plex_token}))
                } else {
                    (
                        "/api/v1/auth/local",
                        json!({"email": email.trim(), "password": password}),
                    )
                };
                let resp = http
                    .post(format!("{url}{path}"))
                    .header("Accept", "application/json")
                    .json(&body)
                    .send()
                    .await?;
                let code = resp.status().as_u16();
                match code {
                    403 if auth == SeerrAuth::Plex => {
                        return Err(KlexError::Other("This Plex account isn't a Seerr user. Ask the Seerr admin to import it.".into()));
                    }
                    401 | 403 => {
                        return Err(KlexError::Other("Seerr didn't accept that email and password (or local sign-in is turned off).".into()));
                    }
                    404 => {
                        return Err(KlexError::Other(
                            "That address answered, but not like Seerr. Check the URL.".into(),
                        ));
                    }
                    c if !(200..300).contains(&c) => return Err(err(c, "Seerr sign-in failed")),
                    _ => {}
                }
                session_cookie(&resp)
                    .ok_or_else(|| KlexError::Other("Seerr didn't start a session".into()))?
            }
        };
        let client = SeerrClient::new(http, &url, auth, &secret);
        let user = client.me().await.map_err(|e| match e.http_status() {
            Some(401 | 403) if auth == SeerrAuth::ApiKey => {
                KlexError::Other("Seerr didn't accept that API key.".into())
            }
            _ => e,
        })?;
        Ok(SeerrLink {
            url,
            auth,
            secret,
            user,
        })
    }

    async fn get(&self, path: &str) -> Result<Value> {
        let mut r = self
            .http
            .get(format!("{}/api/v1{path}", self.url))
            .header("Accept", "application/json");
        r = match self.auth {
            SeerrAuth::ApiKey => r.header("X-Api-Key", &self.secret),
            _ => r.header("Cookie", &self.secret),
        };
        let resp = r.send().await?;
        let code = resp.status().as_u16();
        if !(200..300).contains(&code) {
            return Err(KlexError::status(code, path));
        }
        Ok(resp.json().await?)
    }

    pub async fn me(&self) -> Result<SeerrUser> {
        Ok(parse_user(&self.get("/auth/me").await?))
    }

    /// `trending`, `movies`, `tv`, `movies/upcoming`, `tv/upcoming`.
    pub async fn discover(&self, list: &str, page: i32) -> Result<Vec<SeerrTitle>> {
        let j = self.get(&format!("/discover/{list}?page={page}")).await?;
        Ok(arr(j.get("results"))
            .into_iter()
            .filter_map(parse_title)
            .collect())
    }

    pub async fn details(&self, media_type: &str, tmdb_id: i64) -> Result<Value> {
        self.get(&format!(
            "/{}/{tmdb_id}",
            if media_type == "movie" { "movie" } else { "tv" }
        ))
        .await
    }

    pub async fn ratings(&self, media_type: &str, tmdb_id: i64) -> Option<SeerrRatings> {
        let base = format!(
            "/{}/{tmdb_id}",
            if media_type == "movie" { "movie" } else { "tv" }
        );
        if media_type == "movie"
            && let Ok(j) = self.get(&format!("{base}/ratingscombined")).await
        {
            return ratings(Some(&j));
        }
        ratings(self.get(&format!("{base}/ratings")).await.ok().as_ref())
    }

    /// Request a title (a series: every season).
    pub async fn request(&self, t: &SeerrTitle) -> Result<()> {
        let mut body = json!({"mediaType": t.media_type, "mediaId": t.tmdb_id});
        if !t.is_movie() {
            body["seasons"] = json!("all");
        }
        let mut r = self
            .http
            .post(format!("{}/api/v1/request", self.url))
            .json(&body);
        r = match self.auth {
            SeerrAuth::ApiKey => r.header("X-Api-Key", &self.secret),
            _ => r.header("Cookie", &self.secret),
        };
        let code = r.send().await?.status().as_u16();
        if !(200..300).contains(&code) {
            return Err(err(code, "Seerr refused the request"));
        }
        Ok(())
    }
}

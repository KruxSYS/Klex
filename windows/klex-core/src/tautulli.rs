//! Tautulli for Activity (Android `tautulli/`): the reply parser (direct `/api/v2` and the Klex
//! status proxy, `server/tautulli-status.php`), and a client for both modes. Direct mode keeps
//! the API key in the credential store; proxy mode sends only the viewer's Plex token.

use serde_json::Value;

pub const SECRET_API_KEY: &str = "tautulli.apikey";
pub const MODE_API_KEY: &str = "apikey";
pub const MODE_PROXY: &str = "proxy";
pub const TITLE_LISTS: [&str; 2] = ["top_movies", "top_tv"];

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TautulliError {
    pub code: u16,
    pub message: String,
}

impl std::fmt::Display for TautulliError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}

fn terr(code: u16, m: &str) -> TautulliError {
    TautulliError {
        code,
        message: m.into(),
    }
}

const NOT_TAUTULLI: &str = "That address answered, but not like Tautulli. Check the URL.";

#[derive(Debug, Clone, PartialEq)]
pub struct TautulliSession {
    pub session_id: Option<String>,
    pub user_id: Option<i64>,
    pub user: String,
    pub machine_id: Option<String>,
    pub state: Option<String>,
    pub media_type: Option<String>,
    pub rating_key: Option<String>,
    pub grandparent_rating_key: Option<String>,
    pub title: Option<String>,
    pub grandparent_title: Option<String>,
    pub season: Option<i32>,
    pub episode: Option<i32>,
    pub year: Option<i32>,
    pub thumb: Option<String>,
    pub art: Option<String>,
    pub live: bool,
    pub view_offset_ms: i64,
    pub duration_ms: Option<i64>,
    pub player: Option<String>,
    pub transcode_decision: Option<String>,
    pub resolution: Option<String>,
    pub bandwidth_kbps: Option<i32>,
    /// When the reply arrived (ms, any clock): playing sessions move on from there.
    pub received_at: i64,
}

impl TautulliSession {
    pub fn is_playing(&self) -> bool {
        self.state.as_deref() == Some("playing")
    }
    /// Where it is now: the reported offset plus the time since the reply while playing.
    pub fn position_at(&self, now: i64) -> i64 {
        let moved = if self.is_playing() {
            (now - self.received_at).max(0)
        } else {
            0
        };
        let p = self.view_offset_ms + moved;
        self.duration_ms.map(|d| p.min(d)).unwrap_or(p)
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct TautulliPlay {
    pub user_id: Option<i64>,
    pub user: String,
    pub media_type: Option<String>,
    pub rating_key: Option<String>,
    pub title: Option<String>,
    pub grandparent_title: Option<String>,
    pub season: Option<i32>,
    pub episode: Option<i32>,
    pub started_sec: Option<i64>,
    pub percent_complete: Option<i32>,
    pub watched: bool,
}

#[derive(Debug, Clone, PartialEq, Default)]
pub struct TautulliActivity {
    pub stream_count: i32,
    pub direct_play: i32,
    pub direct_stream: i32,
    pub transcode: i32,
    pub total_bandwidth_kbps: i32,
    pub sessions: Vec<TautulliSession>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct TautulliStat {
    pub list_id: String,
    pub title: String,
    pub rating_key: Option<String>,
    pub media_type: Option<String>,
    pub year: Option<i32>,
    pub thumb: Option<String>,
    pub plays: Option<i32>,
    pub users: Option<i32>,
}

#[derive(Debug, Clone, PartialEq, Default)]
pub struct TautulliReply {
    pub server_id: Option<String>,
    pub server_name: Option<String>,
    pub caller_id: Option<i64>,
    pub activity: Option<TautulliActivity>,
    pub history: Option<Vec<TautulliPlay>>,
    pub stats: Option<Vec<TautulliStat>>,
}

// Lenient JSON: Tautulli sends many numbers as strings.
fn s(j: &Value, k: &str) -> Option<String> {
    match j.get(k)? {
        Value::String(v) if !v.trim().is_empty() => Some(v.clone()),
        Value::Number(n) => Some(n.to_string()),
        Value::Bool(b) => Some(b.to_string()),
        _ => None,
    }
}
fn d(j: &Value, k: &str) -> Option<f64> {
    match j.get(k)? {
        Value::Number(n) => n.as_f64(),
        Value::String(v) => v.trim().parse().ok(),
        _ => None,
    }
}
fn l(j: &Value, k: &str) -> Option<i64> {
    d(j, k).map(|v| v as i64)
}
fn i(j: &Value, k: &str) -> Option<i32> {
    d(j, k).map(|v| v as i32)
}
fn b(j: &Value, k: &str) -> bool {
    match j.get(k) {
        Some(Value::Bool(v)) => *v,
        Some(Value::Number(n)) => n.as_f64().unwrap_or(0.0) != 0.0,
        Some(Value::String(v)) => v == "1" || v.eq_ignore_ascii_case("true"),
        _ => false,
    }
}
fn objs(j: Option<&Value>) -> Vec<&Value> {
    j.and_then(Value::as_array)
        .map(|a| a.iter().filter(|v| v.is_object()).collect())
        .unwrap_or_default()
}

/// `{"response":{"result":"success","data":…}}` → data; a wrong key reads as 401 in plain words.
pub fn unwrap(http_code: u16, body: &str) -> Result<Option<Value>, TautulliError> {
    let root: Value = serde_json::from_str(body)
        .map_err(|_| {
            terr(
                http_code,
                if (200..300).contains(&http_code) {
                    NOT_TAUTULLI
                } else {
                    ""
                },
            )
        })
        .map_err(|mut e| {
            if e.message.is_empty() {
                e.message = format!("Tautulli error (HTTP {http_code})");
            }
            e
        })?;
    let resp = root
        .get("response")
        .filter(|r| r.is_object())
        .ok_or_else(|| terr(http_code, NOT_TAUTULLI))?;
    if s(resp, "result").as_deref() != Some("success") {
        let msg =
            s(resp, "message").unwrap_or_else(|| format!("Tautulli error (HTTP {http_code})"));
        let code = if msg.to_lowercase().contains("apikey") {
            401
        } else {
            http_code
        };
        return Err(terr(
            code,
            if code == 401 {
                "Tautulli refused that API key."
            } else {
                &msg
            },
        ));
    }
    Ok(resp.get("data").filter(|d| !d.is_null()).cloned())
}

pub fn parse_server_info(data: Option<&Value>) -> (Option<String>, Option<String>) {
    match data {
        None => (None, None),
        Some(d) => (
            s(d, "pms_identifier").or_else(|| s(d, "machine_identifier")),
            s(d, "pms_name").or_else(|| s(d, "name")),
        ),
    }
}

pub fn parse_direct_activity(data: &Value, received: i64) -> TautulliActivity {
    let sessions: Vec<TautulliSession> = objs(data.get("sessions"))
        .into_iter()
        .map(|x| TautulliSession {
            session_id: s(x, "session_id").or_else(|| s(x, "session_key")),
            user_id: l(x, "user_id"),
            user: s(x, "friendly_name")
                .or_else(|| s(x, "user"))
                .or_else(|| s(x, "username"))
                .unwrap_or_else(|| "Someone".into()),
            machine_id: s(x, "machine_id"),
            state: s(x, "state"),
            media_type: s(x, "media_type"),
            rating_key: s(x, "rating_key"),
            grandparent_rating_key: s(x, "grandparent_rating_key"),
            title: s(x, "title"),
            grandparent_title: s(x, "grandparent_title"),
            season: i(x, "parent_media_index"),
            episode: i(x, "media_index"),
            year: i(x, "year"),
            thumb: s(x, "thumb"),
            art: s(x, "art"),
            live: b(x, "live"),
            view_offset_ms: l(x, "view_offset").unwrap_or(0),
            duration_ms: l(x, "duration").or_else(|| l(x, "stream_duration")),
            player: s(x, "player"),
            transcode_decision: s(x, "transcode_decision"),
            resolution: s(x, "stream_video_full_resolution")
                .or_else(|| s(x, "stream_video_resolution")),
            bandwidth_kbps: i(x, "bandwidth"),
            received_at: received,
        })
        .collect();
    TautulliActivity {
        stream_count: i(data, "stream_count").unwrap_or(sessions.len() as i32),
        direct_play: i(data, "stream_count_direct_play").unwrap_or(0),
        direct_stream: i(data, "stream_count_direct_stream").unwrap_or(0),
        transcode: i(data, "stream_count_transcode").unwrap_or(0),
        total_bandwidth_kbps: i(data, "total_bandwidth").unwrap_or(0),
        sessions,
    }
}

pub fn parse_direct_history(data: Option<&Value>) -> Vec<TautulliPlay> {
    objs(data.and_then(|d| d.get("data")))
        .into_iter()
        .map(|r| TautulliPlay {
            user_id: l(r, "user_id"),
            user: s(r, "friendly_name")
                .or_else(|| s(r, "user"))
                .unwrap_or_else(|| "Someone".into()),
            media_type: s(r, "media_type"),
            rating_key: s(r, "rating_key"),
            title: s(r, "title"),
            grandparent_title: s(r, "grandparent_title"),
            season: i(r, "parent_media_index"),
            episode: i(r, "media_index"),
            started_sec: l(r, "started").or_else(|| l(r, "date")),
            percent_complete: i(r, "percent_complete"),
            watched: d(r, "watched_status").unwrap_or(0.0) >= 1.0,
        })
        .collect()
}

pub fn parse_home_stats(lists: Option<&Value>) -> Vec<TautulliStat> {
    let all = objs(lists);
    TITLE_LISTS
        .iter()
        .flat_map(|id| {
            let list = all
                .iter()
                .find(|x| s(x, "stat_id").or_else(|| s(x, "id")).as_deref() == Some(id));
            objs(list.and_then(|x| x.get("rows")))
                .into_iter()
                .filter_map(|r| {
                    let title = s(r, "title")?;
                    let key = s(r, "rating_key").or_else(|| s(r, "grandparent_rating_key"))?;
                    Some(TautulliStat {
                        list_id: id.to_string(),
                        title,
                        rating_key: Some(key),
                        media_type: Some(if id.ends_with("_tv") {
                            "show".into()
                        } else {
                            s(r, "media_type").unwrap_or_else(|| "movie".into())
                        }),
                        year: i(r, "year"),
                        thumb: s(r, "thumb").or_else(|| s(r, "grandparent_thumb")),
                        plays: i(r, "total_plays"),
                        users: i(r, "users_watched"),
                    })
                })
                .collect::<Vec<_>>()
        })
        .collect()
}

pub fn parse_proxy_reply(
    http_code: u16,
    body: &str,
    received: i64,
) -> Result<TautulliReply, TautulliError> {
    let json: Option<Value> = serde_json::from_str(body).ok();
    let ok = json.as_ref().map(|j| b(j, "ok")).unwrap_or(false);
    if !(200..300).contains(&http_code) || !ok {
        let msg = json
            .as_ref()
            .and_then(|j| s(j, "error"))
            .unwrap_or_else(|| {
                if json.is_none() && (200..300).contains(&http_code) {
                    "That address answered, but not like the Tautulli proxy. Check the URL.".into()
                } else {
                    format!("HTTP {http_code}")
                }
            });
        return Err(terr(http_code, &msg));
    }
    let j = json.unwrap();
    let server = j.get("server");
    Ok(TautulliReply {
        server_id: server.and_then(|x| s(x, "machine_identifier")),
        server_name: server.and_then(|x| s(x, "name")),
        caller_id: j.get("caller").and_then(|c| l(c, "id")),
        activity: j
            .get("activity")
            .filter(|a| a.is_object())
            .map(|a| proxy_activity(a, received)),
        history: j.get("history").filter(|h| h.is_array()).map(|h| {
            objs(Some(h))
                .into_iter()
                .map(|r| TautulliPlay {
                    user_id: l(r, "user_id"),
                    user: s(r, "user").unwrap_or_else(|| "Someone".into()),
                    media_type: s(r, "media_type"),
                    rating_key: s(r, "rating_key"),
                    title: s(r, "title"),
                    grandparent_title: s(r, "grandparent_title"),
                    season: i(r, "season"),
                    episode: i(r, "episode"),
                    started_sec: l(r, "started"),
                    percent_complete: i(r, "percent_complete"),
                    watched: b(r, "watched"),
                })
                .collect()
        }),
        stats: j
            .get("stats")
            .and_then(|st| st.get("lists"))
            .filter(|l| l.is_array())
            .map(|l| parse_home_stats(Some(l))),
    })
}

fn proxy_activity(a: &Value, received: i64) -> TautulliActivity {
    let sessions: Vec<TautulliSession> = objs(a.get("sessions"))
        .into_iter()
        .map(|x| TautulliSession {
            session_id: s(x, "session_id"),
            user_id: l(x, "user_id"),
            user: s(x, "user")
                .or_else(|| s(x, "username"))
                .unwrap_or_else(|| "Someone".into()),
            machine_id: s(x, "machine_id"),
            state: s(x, "state"),
            media_type: s(x, "media_type"),
            rating_key: s(x, "rating_key"),
            grandparent_rating_key: s(x, "grandparent_rating_key"),
            title: s(x, "title"),
            grandparent_title: s(x, "grandparent_title"),
            season: i(x, "season"),
            episode: i(x, "episode"),
            year: i(x, "year"),
            thumb: s(x, "thumb"),
            art: s(x, "art"),
            live: b(x, "live"),
            view_offset_ms: l(x, "view_offset_ms").unwrap_or(0),
            duration_ms: l(x, "duration_ms"),
            player: s(x, "player"),
            transcode_decision: s(x, "transcode_decision"),
            resolution: s(x, "stream_video_resolution"),
            bandwidth_kbps: i(x, "bandwidth_kbps"),
            received_at: received,
        })
        .collect();
    TautulliActivity {
        stream_count: i(a, "stream_count").unwrap_or(sessions.len() as i32),
        direct_play: i(a, "direct_play").unwrap_or(0),
        direct_stream: i(a, "direct_stream").unwrap_or(0),
        transcode: i(a, "transcode").unwrap_or(0),
        total_bandwidth_kbps: i(a, "total_bandwidth_kbps").unwrap_or(0),
        sessions,
    }
}

/// "24.3 Mbps" / "800 kbps".
pub fn bandwidth(kbps: i32) -> String {
    if kbps >= 1000 {
        format!("{:.1} Mbps", kbps as f64 / 1000.0)
    } else {
        format!("{kbps} kbps")
    }
}

// ------------------------------------------------------------------ the client

#[derive(Clone)]
pub struct TautulliClient {
    http: reqwest::Client,
    pub url: String,
    pub proxy: bool,
    api_key: String,
}

impl TautulliClient {
    pub fn new(http: reqwest::Client, url: &str, proxy: bool, api_key: &str) -> TautulliClient {
        TautulliClient {
            http,
            url: url.trim_end_matches('/').into(),
            proxy,
            api_key: api_key.into(),
        }
    }

    async fn cmd(&self, cmd: &str, extra: &str) -> Result<Option<Value>, TautulliError> {
        let url = format!(
            "{}/api/v2?apikey={}&cmd={cmd}{extra}",
            self.url,
            url::form_urlencoded::byte_serialize(self.api_key.as_bytes()).collect::<String>()
        );
        let resp = self
            .http
            .get(&url)
            .header("Accept", "application/json")
            .send()
            .await
            .map_err(|e| terr(0, &format!("Can't reach Tautulli: {e}")))?;
        let code = resp.status().as_u16();
        let body = resp.text().await.unwrap_or_default();
        unwrap(code, &body)
    }

    /// Everything Activity shows, in one reply shape for both modes.
    pub async fn fetch(&self, plex_token: &str, now: i64) -> Result<TautulliReply, TautulliError> {
        if self.proxy {
            let resp = self
                .http
                .get(&self.url)
                .header("X-Plex-Token", plex_token)
                .header("Accept", "application/json")
                .send()
                .await
                .map_err(|e| terr(0, &format!("Can't reach the proxy: {e}")))?;
            let code = resp.status().as_u16();
            return parse_proxy_reply(code, &resp.text().await.unwrap_or_default(), now);
        }
        let (server_id, server_name) =
            parse_server_info(self.cmd("get_server_info", "").await?.as_ref());
        let activity = self
            .cmd("get_activity", "")
            .await?
            .map(|d| parse_direct_activity(&d, now));
        let history = self.cmd("get_history", "&length=25").await.ok().flatten();
        let stats = self
            .cmd("get_home_stats", "&time_range=30&stats_count=10")
            .await
            .ok()
            .flatten();
        Ok(TautulliReply {
            server_id,
            server_name,
            caller_id: None,
            activity,
            history: Some(parse_direct_history(history.as_ref())),
            stats: Some(parse_home_stats(stats.as_ref())),
        })
    }

    /// Checks the link: saved only when Tautulli (or the proxy) names its Plex server.
    pub async fn check(&self, plex_token: &str) -> Result<String, TautulliError> {
        let r = self.fetch(plex_token, 0).await?;
        match (r.server_id, r.server_name) {
            (Some(_), Some(name)) => Ok(name),
            (Some(id), None) => Ok(id),
            _ => Err(terr(
                0,
                "Tautulli answered without a Plex server. Check its settings.",
            )),
        }
    }
}

/// A typed Tautulli address: https added, trailing slashes and `/api/v2` off (as Seerr's).
pub fn normalise_url(raw: &str) -> Option<String> {
    let s = crate::seerr::normalise_url(raw)?;
    Some(s.strip_suffix("/api/v2").map(str::to_string).unwrap_or(s))
}

//! `items/<id>/record.json` (Android `DownloadRecord`, same field names and version, so a record
//! is readable by either app). Never holds a token or a server address.

use serde::{Deserialize, Serialize};
use serde_json::{Map, Value, json};

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SubtitleFile {
    pub stream_id: String,
    pub language: Option<String>,
    pub language_code: Option<String>,
    pub codec: Option<String>,
    pub title: Option<String>,
    pub file: String,
}

/// Progress made while offline, sent to Plex on the next contact with its server.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct PendingReport {
    pub pos_ms: i64,
    pub dur_ms: Option<i64>,
    pub at_ms: i64,
    /// Played to the watched fraction: Plex gets a scrobble.
    pub scrobble: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct DownloadRecord {
    pub id: String,
    pub server_id: String,
    pub server_name: Option<String>,
    pub rating_key: String,
    /// "movie" or "episode".
    pub kind: String,
    pub title: String,
    pub show_title: Option<String>,
    pub show_rating_key: Option<String>,
    pub season_rating_key: Option<String>,
    pub season_number: Option<i32>,
    pub episode_number: Option<i32>,
    pub year: Option<i32>,
    pub duration_ms: Option<i64>,
    pub part_id: String,
    /// Plex's part path (no host, no token).
    pub part_key: String,
    pub size_bytes: i64,
    pub quality: Option<String>,
    pub poster: Option<String>,
    pub subtitles: Vec<SubtitleFile>,
    pub added_at: i64,
    pub resume_ms: i64,
    pub watched: bool,
    pub pending_report: Option<PendingReport>,
    /// Its size has been added to the lifetime "downloaded to date" counter.
    pub counted: bool,
    pub failure: Option<String>,
}

pub const RECORD_VERSION: i64 = 1;

fn s(o: &Map<String, Value>, k: &str) -> Option<String> {
    match o.get(k)? {
        Value::String(v) if !v.is_empty() => Some(v.clone()),
        Value::Number(n) => Some(n.to_string()),
        _ => None,
    }
}
fn i(o: &Map<String, Value>, k: &str) -> Option<i64> {
    match o.get(k)? {
        Value::Number(n) => n.as_i64().or_else(|| n.as_f64().map(|f| f as i64)),
        Value::String(v) => v.parse().ok(),
        _ => None,
    }
}
fn b(o: &Map<String, Value>, k: &str) -> bool {
    matches!(o.get(k), Some(Value::Bool(true)))
}

impl DownloadRecord {
    pub fn is_episode(&self) -> bool {
        self.kind == "episode"
    }

    /// Groups a show's episodes; the server is part of it, so one show on two servers stays apart.
    pub fn show_key(&self) -> Option<String> {
        self.is_episode().then(|| {
            format!(
                "{}/{}",
                self.server_id,
                self.show_rating_key
                    .clone()
                    .or_else(|| self.show_title.clone())
                    .unwrap_or_default()
            )
        })
    }

    pub fn to_json(&self) -> Value {
        let mut o = Map::new();
        let mut put = |k: &str, v: Value| {
            if !v.is_null() {
                o.insert(k.into(), v);
            }
        };
        put("v", json!(RECORD_VERSION));
        put("id", json!(self.id));
        put("serverId", json!(self.server_id));
        put("serverName", json!(self.server_name));
        put("ratingKey", json!(self.rating_key));
        put("type", json!(self.kind));
        put("title", json!(self.title));
        put("showTitle", json!(self.show_title));
        put("showRatingKey", json!(self.show_rating_key));
        put("seasonRatingKey", json!(self.season_rating_key));
        put("seasonNumber", json!(self.season_number));
        put("episodeNumber", json!(self.episode_number));
        put("year", json!(self.year));
        put("durationMs", json!(self.duration_ms));
        put("partId", json!(self.part_id));
        put("partKey", json!(self.part_key));
        put("sizeBytes", json!(self.size_bytes));
        put("quality", json!(self.quality));
        put("poster", json!(self.poster));
        put(
            "subtitles",
            serde_json::to_value(&self.subtitles).unwrap_or(json!([])),
        );
        put("addedAt", json!(self.added_at));
        put("resumeMs", json!(self.resume_ms));
        put("watched", json!(self.watched));
        if let Some(p) = &self.pending_report {
            let mut r = Map::new();
            r.insert("posMs".into(), json!(p.pos_ms));
            if let Some(d) = p.dur_ms {
                r.insert("durMs".into(), json!(d));
            }
            r.insert("atMs".into(), json!(p.at_ms));
            r.insert("scrobble".into(), json!(p.scrobble));
            put("pendingReport", Value::Object(r));
        }
        put("counted", json!(self.counted));
        put("failure", json!(self.failure));
        Value::Object(o)
    }

    /// Unknown fields are ignored, missing optional ones take their defaults; None if unusable.
    pub fn from_json(v: &Value) -> Option<DownloadRecord> {
        let o = v.as_object()?;
        let subs = o
            .get("subtitles")
            .and_then(Value::as_array)
            .map(|a| {
                a.iter()
                    .filter_map(|x| {
                        let x = x.as_object()?;
                        Some(SubtitleFile {
                            stream_id: s(x, "streamId")?,
                            language: s(x, "language"),
                            language_code: s(x, "languageCode"),
                            codec: s(x, "codec"),
                            title: s(x, "title"),
                            file: s(x, "file")?,
                        })
                    })
                    .collect()
            })
            .unwrap_or_default();
        let pending = o
            .get("pendingReport")
            .and_then(Value::as_object)
            .map(|p| PendingReport {
                pos_ms: i(p, "posMs").unwrap_or(0),
                dur_ms: i(p, "durMs"),
                at_ms: i(p, "atMs").unwrap_or(0),
                scrobble: b(p, "scrobble"),
            });
        Some(DownloadRecord {
            id: s(o, "id")?,
            server_id: s(o, "serverId")?,
            server_name: s(o, "serverName"),
            rating_key: s(o, "ratingKey")?,
            kind: s(o, "type").unwrap_or_else(|| "movie".into()),
            title: s(o, "title").unwrap_or_else(|| "(untitled)".into()),
            show_title: s(o, "showTitle"),
            show_rating_key: s(o, "showRatingKey"),
            season_rating_key: s(o, "seasonRatingKey"),
            season_number: i(o, "seasonNumber").map(|x| x as i32),
            episode_number: i(o, "episodeNumber").map(|x| x as i32),
            year: i(o, "year").map(|x| x as i32),
            duration_ms: i(o, "durationMs"),
            part_id: s(o, "partId")?,
            part_key: s(o, "partKey")?,
            size_bytes: i(o, "sizeBytes").unwrap_or(0),
            quality: s(o, "quality"),
            poster: s(o, "poster"),
            subtitles: subs,
            added_at: i(o, "addedAt").unwrap_or(0),
            resume_ms: i(o, "resumeMs").unwrap_or(0),
            watched: b(o, "watched"),
            pending_report: pending,
            counted: b(o, "counted"),
            failure: s(o, "failure"),
        })
    }

    pub fn from_json_text(t: &str) -> Option<DownloadRecord> {
        serde_json::from_str::<Value>(t)
            .ok()
            .as_ref()
            .and_then(Self::from_json)
    }
}

// ------------------------------------------------------------------ OfflineProgress

pub const WATCHED_FRACTION: f64 = 0.9;

pub fn is_watched(pos_ms: i64, dur_ms: Option<i64>) -> bool {
    dur_ms.is_some_and(|d| d > 0 && pos_ms as f64 >= d as f64 * WATCHED_FRACTION)
}

/// Two reports for one title: the newer position wins; once watched it stays a scrobble.
pub fn merge_reports(old: Option<PendingReport>, new: PendingReport) -> PendingReport {
    match old {
        None => new,
        Some(old) => {
            let newer = if new.at_ms >= old.at_ms { new } else { old };
            PendingReport {
                scrobble: old.scrobble || new.scrobble,
                ..newer
            }
        }
    }
}

/// `r` after playing its local copy to `pos_ms`; `queue_report` (played offline) adds or merges
/// the report Plex gets on the next contact.
pub fn after_play(
    r: &DownloadRecord,
    pos_ms: i64,
    dur_ms: Option<i64>,
    now_ms: i64,
    queue_report: bool,
) -> DownloadRecord {
    let dur = dur_ms.filter(|d| *d > 0).or(r.duration_ms);
    let watched_now = is_watched(pos_ms, dur);
    let pending = if queue_report {
        Some(merge_reports(
            r.pending_report,
            PendingReport {
                pos_ms,
                dur_ms: dur,
                at_ms: now_ms,
                scrobble: watched_now,
            },
        ))
    } else {
        r.pending_report
    };
    DownloadRecord {
        resume_ms: if watched_now { 0 } else { pos_ms.max(0) },
        watched: r.watched || watched_now,
        pending_report: pending,
        ..r.clone()
    }
}

/// Resume bar fraction, or None when there's nothing to resume.
pub fn progress(r: &DownloadRecord) -> Option<f32> {
    let dur = r.duration_ms.filter(|d| *d > 0)?;
    (r.resume_ms > 0).then(|| (r.resume_ms as f32 / dur as f32).clamp(0.0, 1.0))
}

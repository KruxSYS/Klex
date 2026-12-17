//! Downloads for offline viewing (port of Android `downloads/`): the record kept per download,
//! the `klex://` stand-in URIs (no host, no token at rest), the folder rules, wording, the
//! Downloads screen's grouping / statistics / bulk deletes, the storage limit and the offline
//! progress that is sent to Plex later. The engine (`engine.rs`) replaces Media3's
//! DownloadManager: plain files with HTTP Range resume.

pub mod engine;
pub mod format;
pub mod lists;
pub mod record;

pub use format::*;
pub use lists::*;
pub use record::*;

use std::path::{Component, Path, PathBuf};

// ------------------------------------------------------------------ DownloadUrls

pub const SCHEME: &str = "klex";
const PREFIX: &str = "klex://";
pub const ITEMS_DIR: &str = "items";
pub const RECORD_FILE: &str = "record.json";
pub const STATE_FILE: &str = "state.json";
pub const META_FILE: &str = "meta.xml";
pub const POSTER_FILE: &str = "poster.jpg";
pub const SUBS_DIR: &str = "subs";
/// The media file while it downloads; renamed to `media.<ext>` when done.
pub const PART_FILE: &str = "media.part";

fn safe(s: &str) -> String {
    s.chars()
        .map(|c| {
            if c.is_alphanumeric() || c == '.' || c == '_' {
                c
            } else {
                '_'
            }
        })
        .collect()
}

/// A file- and URI-safe id for `rating_key` on `server_id` (the item folder's name).
pub fn id_for(server_id: &str, rating_key: &str) -> String {
    format!("{}-{}", safe(server_id), safe(rating_key))
}

/// The stand-in URI for the original file of `part_key` on `server_id`.
pub fn request_uri(server_id: &str, part_key: &str) -> String {
    let path = if part_key.starts_with('/') {
        part_key.to_string()
    } else {
        format!("/{part_key}")
    };
    let sep = if path.contains('?') { '&' } else { '?' };
    format!("{PREFIX}{}{path}{sep}download=1", safe(server_id))
}

/// The server id a stand-in URI names.
pub fn server_id_of(uri: &str) -> Option<String> {
    let rest = uri.strip_prefix(PREFIX)?;
    let id = rest.split('/').next().unwrap_or("");
    (!id.is_empty()).then(|| id.to_string())
}

/// `uri` (a stand-in) on the server reached at `base_url`.
pub fn resolve(uri: &str, base_url: &str) -> Option<String> {
    let id = server_id_of(uri)?;
    let path = &uri[PREFIX.len() + id.len()..];
    Some(format!("{}{path}", base_url.trim_end_matches('/')))
}

pub fn item_dir(root: &Path, id: &str) -> PathBuf {
    root.join(ITEMS_DIR).join(id)
}

/// A subtitle file's name in `subs/`.
pub fn subtitle_file_name(stream_id: &str, extension: &str) -> String {
    format!("{}.{}", safe(stream_id), extension.to_lowercase())
}

/// The finished media file's name: `media.<ext>` from Plex's part path (mkv when unknown).
pub fn media_file_name(part_key: &str) -> String {
    let path = part_key.split('?').next().unwrap_or("");
    let last = path.rsplit('/').next().unwrap_or("");
    let ext = last
        .rsplit_once('.')
        .map(|(_, e)| e.to_lowercase())
        .filter(|e| !e.is_empty() && e.len() <= 5 && e.chars().all(|c| c.is_ascii_alphanumeric()))
        .unwrap_or_else(|| "mkv".into());
    format!("media.{ext}")
}

// ------------------------------------------------------------------ DownloadPaths

pub const DIR_NAME: &str = "downloads";

/// `<local data>/downloads` unless a folder was chosen; never inside a cache folder (Clear cache
/// empties those and must not take downloads with it).
pub fn choose_root(
    chosen: Option<&Path>,
    local_data: &Path,
    cache_dirs: &[PathBuf],
) -> Option<PathBuf> {
    let candidates = chosen
        .map(Path::to_path_buf)
        .into_iter()
        .chain([local_data.join(DIR_NAME)]);
    candidates
        .into_iter()
        .find(|c| cache_dirs.iter().all(|cache| !is_inside(c, cache)))
}

/// `child` is `parent` or below it (path-aware; `..` resolved lexically).
pub fn is_inside(child: &Path, parent: &Path) -> bool {
    let (c, p) = (normalise(child), normalise(parent));
    c.starts_with(&p)
}

fn normalise(p: &Path) -> PathBuf {
    let mut out = PathBuf::new();
    for c in p.components() {
        match c {
            Component::ParentDir => {
                out.pop();
            }
            Component::CurDir => {}
            other => out.push(other.as_os_str()),
        }
    }
    out
}

// ------------------------------------------------------------------ DownloadSecrets

fn token_param() -> &'static regex_lite::Regex {
    static R: std::sync::OnceLock<regex_lite::Regex> = std::sync::OnceLock::new();
    R.get_or_init(|| regex_lite::Regex::new(r#"(?i)([?&]|&amp;)X-Plex-Token=[^&"'\s<>]*"#).unwrap())
}

/// `text` without any `X-Plex-Token=` parameter or occurrence of `token`.
pub fn scrub(text: &str, token: Option<&str>) -> String {
    let mut out = token_param().replace_all(text, "").into_owned();
    if let Some(t) = token.filter(|t| !t.trim().is_empty()) {
        out = out.replace(t, "");
    }
    out
}

pub fn contains_secret(text: &str, token: Option<&str>) -> bool {
    token_param().is_match(text) || token.is_some_and(|t| !t.trim().is_empty() && text.contains(t))
}

// ------------------------------------------------------------------ DownloadErrors

pub const SIGN_IN: &str = "Sign in again or server unavailable";

/// A failed download's reason from an HTTP status.
pub fn http_reason(code: u16) -> String {
    match code {
        401 | 403 => SIGN_IN.into(),
        404 | 410 => "The file is no longer on the server".into(),
        500..=599 => format!("Server error (HTTP {code})"),
        _ => format!("HTTP {code} from the server"),
    }
}

/// A transport or disk error in words.
pub fn io_reason(e: &str) -> String {
    let l = e.to_lowercase();
    if l.contains("enospc")
        || l.contains("no space left")
        || l.contains("not enough space")
        || l.contains("disk full")
    {
        "Not enough space on this device".into()
    } else if l.contains("dns")
        || l.contains("connect")
        || l.contains("refused")
        || l.contains("lookup")
    {
        "Server unavailable".into()
    } else if l.contains("timed out") || l.contains("timeout") {
        "Network timed out".into()
    } else {
        "Network or storage error".into()
    }
}

// ------------------------------------------------------------------ starting a download

use crate::model::PlexPlaybackMeta;

/// The record for the original file of `meta` (a movie or an episode) on `server_id`.
pub fn record_from_meta(
    server_id: &str,
    server_name: Option<&str>,
    meta: &PlexPlaybackMeta,
    now_ms: i64,
) -> Option<DownloadRecord> {
    let part_key = meta.part_key.clone()?;
    let kind = if meta.kind == "episode" {
        "episode"
    } else {
        "movie"
    };
    Some(DownloadRecord {
        id: id_for(server_id, &meta.rating_key),
        server_id: server_id.into(),
        server_name: server_name.map(Into::into),
        rating_key: meta.rating_key.clone(),
        kind: kind.into(),
        title: meta.title.clone(),
        show_title: meta.grandparent_title.clone().filter(|_| kind == "episode"),
        show_rating_key: meta
            .grandparent_rating_key
            .clone()
            .filter(|_| kind == "episode"),
        season_rating_key: meta.parent_rating_key.clone().filter(|_| kind == "episode"),
        season_number: meta.parent_index.filter(|_| kind == "episode"),
        episode_number: meta.index.filter(|_| kind == "episode"),
        year: meta.year,
        duration_ms: meta.duration_ms,
        part_id: meta.part_id.clone().unwrap_or_default(),
        part_key,
        size_bytes: meta.part_size.unwrap_or(0),
        quality: quality_summary(
            meta.video_resolution.as_deref(),
            meta.video_codec.as_deref(),
            meta.audio_codec.as_deref(),
            meta.audio_channels,
            meta.hdr_format(),
        ),
        added_at: now_ms,
        ..Default::default()
    })
}

/// Why the original file may not play offline on this PC (None = it will). mpv decodes nearly
/// everything, so only a missing file or a title that needs the server's conversion counts.
pub fn offline_warning(meta: &PlexPlaybackMeta) -> Option<String> {
    if meta.part_key.is_none() {
        return Some("This title has no file to download.".into());
    }
    let q = crate::playback::quality::by_id(Some(crate::playback::quality::ORIGINAL));
    match crate::playback::direct_play::decide(meta, q, true, true) {
        crate::playback::direct_play::PlayPath::Direct { .. } => None,
        crate::playback::direct_play::PlayPath::Convert { reason, .. } => Some(format!(
            "This file may not play offline on this PC ({reason})."
        )),
    }
}

/// Text subtitles kept beside a download: (stream id, server path, file extension).
pub fn sidecars(meta: &PlexPlaybackMeta) -> Vec<(crate::model::PlexStream, String, &'static str)> {
    meta.streams
        .iter()
        .filter(|s| s.stream_type == 3)
        .filter_map(|s| {
            let key = s.key.clone()?;
            let ext = match s.codec.as_deref().map(str::to_lowercase).as_deref() {
                Some("srt" | "subrip") => "srt",
                Some("vtt" | "webvtt") => "vtt",
                _ => return None,
            };
            Some((s.clone(), key, ext))
        })
        .collect()
}

/// Downloads with progress still to tell their server (`ProgressSync`).
pub fn pending(entries: &[DownloadEntry]) -> Vec<DownloadRecord> {
    entries
        .iter()
        .filter(|e| e.record.pending_report.is_some())
        .map(|e| e.record.clone())
        .collect()
}

//! The library models shared by every source (port of `PlexModels.kt`, `PlexDetails.kt`).
//! Jellyfin and Emby are mapped into the same shapes, as on Android.

use std::collections::BTreeMap;

use serde::{Deserialize, Serialize};

/// Which kind of media server an item or source belongs to.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum Backend {
    #[default]
    Plex,
    Jellyfin,
    Emby,
}

/// One of a Plex server's addresses (`<Connection>` in plex.tv's resources): on the LAN
/// (`local`), on the internet, or through Plex Relay (`relay`, bandwidth-limited).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PlexConnection {
    pub uri: String,
    pub address: String,
    pub port: Option<i32>,
    pub local: bool,
    pub relay: bool,
    pub ipv6: bool,
}

impl PlexConnection {
    pub fn secure(&self) -> bool {
        self.uri.len() >= 8 && self.uri[..8].eq_ignore_ascii_case("https://")
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct PlexServer {
    pub name: String,
    /// Plex machineIdentifier, `jf:<ServerId>` or `emby:<ServerId>`. Rooms are scoped by the Plex one.
    pub client_identifier: String,
    pub base_url: String,
    /// Addresses to try, best first (`PlexConnections::candidates` under the policy in use).
    pub candidates: Vec<String>,
    /// The per-server token (plex.tv resources), or the Jellyfin/Emby token.
    pub access_token: String,
    pub connections: Vec<PlexConnection>,
    pub kind: Backend,
    /// Plex: the signed-in account owns the server.
    pub owned: bool,
}

impl PlexServer {
    pub fn is_plex(&self) -> bool {
        self.kind == Backend::Plex
    }
    pub fn is_jellyfin(&self) -> bool {
        self.kind == Backend::Jellyfin
    }
    pub fn is_emby(&self) -> bool {
        self.kind == Backend::Emby
    }
    /// Jellyfin or Emby (played through PlaybackInfo).
    pub fn is_media_browser(&self) -> bool {
        matches!(self.kind, Backend::Jellyfin | Backend::Emby)
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PlexSection {
    pub key: String,
    pub title: String,
    /// movie / show / artist / photo …
    pub kind: String,
    /// The server it belongs to (section keys repeat across servers).
    pub server_id: Option<String>,
}

/// A card: movie, show, season or episode.
#[derive(Debug, Clone, PartialEq, Default)]
pub struct PlexItem {
    pub rating_key: String,
    pub title: String,
    pub kind: String,
    pub title_sort: Option<String>,
    pub year: Option<i32>,
    pub thumb: Option<String>,
    pub art: Option<String>,
    pub summary: Option<String>,
    pub duration_ms: Option<i64>,
    pub view_offset_ms: i64,
    pub view_count: i32,
    pub leaf_count: Option<i32>,
    pub viewed_leaf_count: Option<i32>,
    pub grandparent_title: Option<String>,
    pub grandparent_thumb: Option<String>,
    pub parent_index: Option<i32>,
    pub index: Option<i32>,
    pub parent_rating_key: Option<String>,
    pub grandparent_rating_key: Option<String>,
    pub added_at: Option<i64>,
    pub content_rating: Option<String>,
    pub rating: Option<f64>,
    /// Replaces the card's second line (Activity: who's watching).
    pub caption: Option<String>,
    /// Absolute artwork for titles not on a media server (Seerr's TMDB posters).
    pub image_url: Option<String>,
    pub badge: Option<String>,
    pub badge_color: Option<BadgeColor>,
    /// The server the item came from; `None` = the current one.
    pub server_id: Option<String>,
    /// Provider ids for merging: "imdb" → "tt…", "tmdb" → "603", "tvdb" → "…".
    pub guids: BTreeMap<String, String>,
    /// Epoch seconds of the last watch.
    pub last_viewed_at: Option<i64>,
    /// A merged item's copies on other servers.
    pub copies: Vec<PlexItem>,
}

/// Card badge colours (the KruxSYS status tokens).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BadgeColor {
    Green,
    Blue,
    Amber,
    Coral,
}

impl PlexItem {
    pub fn new(rating_key: &str, title: &str, kind: &str) -> Self {
        PlexItem {
            rating_key: rating_key.into(),
            title: title.into(),
            kind: kind.into(),
            ..Default::default()
        }
    }

    pub fn is_watched(&self) -> bool {
        match self.leaf_count {
            Some(leaves) if leaves > 0 => self.viewed_leaf_count.is_some_and(|v| v >= leaves),
            _ => self.view_count > 0 && self.view_offset_ms <= 0,
        }
    }

    /// Resume progress 0..1 for a partly watched movie/episode.
    pub fn progress(&self) -> Option<f32> {
        let dur = self.duration_ms?;
        if dur <= 0 || self.view_offset_ms <= 0 {
            return None;
        }
        Some((self.view_offset_ms as f32 / dur as f32).clamp(0.0, 1.0))
    }

    /// Unwatched episodes left in a show/season.
    pub fn unwatched_count(&self) -> Option<i32> {
        let left = self.leaf_count? - self.viewed_leaf_count?;
        (left > 0).then_some(left)
    }
}

/// A row from /hubs (Continue Watching, Recently Added, …).
#[derive(Debug, Clone, PartialEq)]
pub struct PlexHub {
    pub identifier: String,
    pub key: Option<String>,
    pub title: String,
    pub kind: String,
    pub more: bool,
    pub items: Vec<PlexItem>,
}

/// Keeps the titles that have been watched or started (a last-viewed time), newest first.
pub fn recently_played(mut items: Vec<PlexItem>) -> Vec<PlexItem> {
    items.retain(|i| i.last_viewed_at.unwrap_or(0) > 0);
    items.sort_by_key(|i| std::cmp::Reverse(i.last_viewed_at.unwrap_or(0)));
    items
}

/// The "recently added" hub among a library's hubs (Plex `movie.recentlyadded` /
/// `tv.recentlyadded`, Jellyfin/Emby `jf.recentlyadded.<id>`), if it has items.
pub fn recently_added_hub(hubs: &[PlexHub]) -> Option<&PlexHub> {
    hubs.iter()
        .find(|h| h.identifier.to_lowercase().contains("recentlyadded") && !h.items.is_empty())
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PlexGenre {
    pub id: String,
    pub title: String,
}

pub const STREAM_AUDIO: i32 = 2;
pub const STREAM_SUBTITLE: i32 = 3;

/// An audio or subtitle stream of the playing part.
#[derive(Debug, Clone, PartialEq, Default)]
pub struct PlexStream {
    pub id: String,
    pub stream_type: i32,
    pub language: Option<String>,
    pub language_code: Option<String>,
    pub title: Option<String>,
    pub codec: Option<String>,
    pub selected: bool,
    pub is_default: bool,
    pub forced: bool,
    pub channels: Option<i32>,
    /// A subtitle the server serves as a file (external, or extracted text).
    pub key: Option<String>,
    /// Position in the file; `None` for external subtitle files.
    pub stream_index: Option<i32>,
    pub atmos: bool,
}

impl PlexStream {
    pub fn label(&self) -> String {
        self.title
            .clone()
            .or_else(|| self.language.clone())
            .unwrap_or_else(|| format!("Track {}", self.id))
    }
    /// What a remembered language preference is stored as.
    pub fn language_key(&self) -> Option<&str> {
        self.language_code.as_deref().or(self.language.as_deref())
    }
    pub fn matches_language(&self, key: &str) -> bool {
        let eq = |v: &Option<String>| v.as_deref().is_some_and(|v| v.eq_ignore_ascii_case(key));
        eq(&self.language_code) || eq(&self.language)
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct PlexChapter {
    pub index: i32,
    pub title: Option<String>,
    pub start_ms: i64,
    pub end_ms: Option<i64>,
}

/// An intro/credits marker.
#[derive(Debug, Clone, PartialEq)]
pub struct PlexMarker {
    /// "intro" / "credits"
    pub kind: String,
    pub start_ms: i64,
    pub end_ms: i64,
    /// Credits that run to the end, as opposed to a mid-show tag.
    pub is_final: bool,
}

/// Sort and filters for a library grid.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LibraryQuery {
    pub sort: String,
    pub unwatched: bool,
    pub in_progress: bool,
    pub genre_id: Option<String>,
}

impl Default for LibraryQuery {
    fn default() -> Self {
        LibraryQuery {
            sort: Self::SORT_TITLE.into(),
            unwatched: false,
            in_progress: false,
            genre_id: None,
        }
    }
}

impl LibraryQuery {
    pub const SORT_TITLE: &'static str = "titleSort:asc";
    pub const SORT_ADDED: &'static str = "addedAt:desc";
    pub const SORT_YEAR: &'static str = "year:desc";
    pub const SORT_RATING: &'static str = "rating:desc";
    /// Most recently watched first (a library's Recently Played row; not offered as a sort).
    pub const SORT_VIEWED: &'static str = "lastViewedAt:desc";

    pub fn is_title_sort(&self) -> bool {
        self.sort == Self::SORT_TITLE
    }

    pub fn to_query_string(&self) -> String {
        let enc = |s: &str| url::form_urlencoded::byte_serialize(s.as_bytes()).collect::<String>();
        let mut s = format!("sort={}", enc(&self.sort));
        if self.unwatched {
            s.push_str("&unwatched=1");
        }
        if self.in_progress {
            s.push_str("&inProgress=1");
        }
        if let Some(g) = &self.genre_id {
            s.push_str("&genre=");
            s.push_str(&enc(g));
        }
        s
    }
}

/// What playback needs about one item (`/library/metadata/{key}?includeMarkers=1&includeChapters=1`).
#[derive(Debug, Clone, PartialEq, Default)]
pub struct PlexPlaybackMeta {
    pub rating_key: String,
    pub kind: String,
    pub title: String,
    pub duration_ms: Option<i64>,
    pub media_container: Option<String>,
    pub video_codec: Option<String>,
    pub audio_codec: Option<String>,
    pub part_key: Option<String>,
    pub part_id: Option<String>,
    pub view_offset_ms: Option<i64>,
    pub viewed_before: Option<bool>,
    pub parent_rating_key: Option<String>,
    pub grandparent_rating_key: Option<String>,
    pub grandparent_title: Option<String>,
    pub parent_index: Option<i32>,
    pub index: Option<i32>,
    pub series_title: Option<String>,
    pub parent_title: Option<String>,
    pub year: Option<i32>,
    pub guid: Option<String>,
    pub summary: Option<String>,
    pub thumb: Option<String>,
    pub art: Option<String>,
    pub grandparent_thumb: Option<String>,
    pub content_rating: Option<String>,
    pub rating: Option<f64>,
    pub video_resolution: Option<String>,
    pub source_width: Option<i32>,
    pub source_height: Option<i32>,
    pub source_bitrate_kbps: Option<i32>,
    pub dovi_profile: Option<i32>,
    pub dovi_bl_compat_id: Option<i32>,
    pub dovi_el_present: Option<bool>,
    pub dovi_rpu_present: Option<bool>,
    pub video_color_trc: Option<String>,
    pub video_bit_depth: Option<i32>,
    pub markers: Vec<PlexMarker>,
    pub streams: Vec<PlexStream>,
    pub chapters: Vec<PlexChapter>,
    pub has_preview_thumbs: bool,
    pub part_size: Option<i64>,
    pub audio_channels: Option<i32>,
}

impl PlexPlaybackMeta {
    /// "Dolby Vision" / "HDR10" / "HLG", or `None` for SDR.
    pub fn hdr_format(&self) -> Option<&'static str> {
        hdr_format(self.dovi_profile, self.video_color_trc.as_deref())
    }
    pub fn is_hdr(&self) -> bool {
        self.hdr_format().is_some()
    }
}

pub(crate) fn hdr_format(
    dovi_profile: Option<i32>,
    color_trc: Option<&str>,
) -> Option<&'static str> {
    if dovi_profile.is_some() {
        Some("Dolby Vision")
    } else if color_trc.is_some_and(|t| t.eq_ignore_ascii_case("smpte2084")) {
        Some("HDR10")
    } else if color_trc.is_some_and(|t| t.eq_ignore_ascii_case("arib-std-b67")) {
        Some("HLG")
    } else {
        None
    }
}

/// A cast or crew member. `id` is the tag id used by `?actor=`.
#[derive(Debug, Clone, PartialEq)]
pub struct PlexPerson {
    pub id: Option<String>,
    pub name: String,
    pub role: Option<String>,
    pub thumb: Option<String>,
}

/// One rating source: `image` is Plex's source URI (`rottentomatoes://image.rating.ripe`).
#[derive(Debug, Clone, PartialEq)]
pub struct PlexRating {
    pub image: Option<String>,
    pub value: f64,
    /// critic / audience
    pub kind: String,
}

#[derive(Debug, Clone, PartialEq)]
pub struct PlexExtra {
    pub item: PlexItem,
    pub extra_type: Option<i32>,
    pub subtype: Option<String>,
    pub part_key: Option<String>,
}

impl PlexExtra {
    pub fn is_trailer(&self) -> bool {
        self.extra_type == Some(1)
            || self
                .subtype
                .as_deref()
                .is_some_and(|s| s.eq_ignore_ascii_case("trailer"))
    }
    /// Plex Pass online extras (`/services/iva/...`).
    pub fn is_online(&self) -> bool {
        self.part_key
            .as_deref()
            .is_some_and(|k| k.starts_with("/services/"))
    }
}

/// Everything the Details page shows.
#[derive(Debug, Clone, PartialEq, Default)]
pub struct PlexDetails {
    pub rating_key: String,
    pub kind: String,
    pub title: String,
    pub year: Option<i32>,
    pub originally_available_at: Option<String>,
    pub duration_ms: Option<i64>,
    pub content_rating: Option<String>,
    pub studio: Option<String>,
    pub tagline: Option<String>,
    pub summary: Option<String>,
    pub thumb: Option<String>,
    pub art: Option<String>,
    pub library_section_id: Option<String>,
    pub ratings: Vec<PlexRating>,
    pub user_rating: Option<f64>,
    pub view_count: i32,
    pub view_offset_ms: i64,
    pub leaf_count: Option<i32>,
    pub viewed_leaf_count: Option<i32>,
    pub child_count: Option<i32>,
    pub genres: Vec<String>,
    pub directors: Vec<PlexPerson>,
    pub writers: Vec<PlexPerson>,
    pub roles: Vec<PlexPerson>,
    pub video_resolution: Option<String>,
    pub hdr_format: Option<String>,
    pub audio_codec: Option<String>,
    pub audio_channels: Option<i32>,
    pub audio_atmos: bool,
    pub audio_languages: Vec<String>,
    pub subtitle_languages: Vec<String>,
    pub extras: Vec<PlexExtra>,
    pub related: Vec<PlexHub>,
}

impl PlexDetails {
    pub fn is_show(&self) -> bool {
        self.kind == "show"
    }
    pub fn is_watched(&self) -> bool {
        match self.leaf_count {
            Some(leaves) if leaves > 0 => self.viewed_leaf_count.is_some_and(|v| v >= leaves),
            _ => self.view_count > 0 && self.view_offset_ms <= 0,
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct PlexSeason {
    pub rating_key: String,
    pub title: String,
    pub index: Option<i32>,
    pub thumb: Option<String>,
    pub leaf_count: Option<i32>,
    pub viewed_leaf_count: Option<i32>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct PlexEpisode {
    pub rating_key: String,
    pub title: String,
    pub season_index: Option<i32>,
    pub episode_index: Option<i32>,
    pub thumb: Option<String>,
    pub is_watched: bool,
    pub duration_ms: Option<i64>,
    pub view_offset_ms: i64,
    pub summary: Option<String>,
    /// Epoch seconds: a merged show shows the newest copy's state.
    pub last_viewed_at: Option<i64>,
}

impl PlexEpisode {
    pub fn progress(&self) -> Option<f32> {
        let dur = self.duration_ms?;
        if dur <= 0 || self.view_offset_ms <= 0 {
            return None;
        }
        Some((self.view_offset_ms as f32 / dur as f32).clamp(0.0, 1.0))
    }
}

/// One page of a list: `total` is the server's total size.
#[derive(Debug, Clone, PartialEq)]
pub struct Page<T> {
    pub total: usize,
    pub items: Vec<T>,
}

#[cfg(test)]
mod library_rows_tests {
    use super::*;

    fn item(key: &str, viewed: Option<i64>) -> PlexItem {
        PlexItem {
            rating_key: key.into(),
            last_viewed_at: viewed,
            ..PlexItem::default()
        }
    }

    #[test]
    fn recently_played_keeps_viewed_newest_first() {
        let v = recently_played(vec![
            item("a", Some(10)),
            item("b", None),
            item("c", Some(30)),
            item("d", Some(0)),
        ]);
        let keys: Vec<_> = v.iter().map(|i| i.rating_key.as_str()).collect();
        assert_eq!(keys, ["c", "a"]);
    }

    #[test]
    fn recently_added_hub_by_identifier() {
        let hub = |id: &str, n: usize| PlexHub {
            identifier: id.into(),
            key: None,
            title: id.into(),
            kind: "movie".into(),
            more: false,
            items: (0..n).map(|i| item(&i.to_string(), None)).collect(),
        };
        let hubs = vec![
            hub("movie.inprogress", 2),
            hub("movie.recentlyadded", 0),
            hub("tv.recentlyadded", 3),
        ];
        assert_eq!(
            recently_added_hub(&hubs).unwrap().identifier,
            "tv.recentlyadded"
        );
        assert_eq!(
            recently_added_hub(&[hub("jf.recentlyadded.7", 1)])
                .unwrap()
                .identifier,
            "jf.recentlyadded.7"
        );
        assert!(recently_added_hub(&[hub("movie.inprogress", 1)]).is_none());
    }
}

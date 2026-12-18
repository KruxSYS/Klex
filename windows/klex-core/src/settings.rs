//! The viewer's settings (port of `AppPrefs`): `%APPDATA%\Klex\settings.json` on Windows,
//! `$XDG_CONFIG_HOME/klex/settings.json` on Linux. `KLEX_CONFIG_DIR` overrides the folder (tests,
//! the mock rig). Tokens and API keys are **never** here: they live in the [`crate::secrets`]
//! store. Defaults are Android's.

use std::collections::BTreeMap;
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};

use crate::plex::connections::ConnectionPolicy;

pub const DEFAULT_SYNC_SERVER_URL: &str = "wss://klex.kruxsys.com";

/// The sync server a build starts with: `KRUXSYS_SYNC_URL` at build time overrides the default
/// (as Android's Gradle property; `none` = no default), else klex.kruxsys.com.
pub fn build_sync_url() -> String {
    match option_env!("KRUXSYS_SYNC_URL") {
        Some(v) if v.trim().eq_ignore_ascii_case("none") => String::new(),
        Some(v) if !v.trim().is_empty() => v.trim().to_string(),
        _ => DEFAULT_SYNC_SERVER_URL.into(),
    }
}

/// Settings › Partly watched.
pub mod resume_mode {
    /// Continue Watching resumes; a partly watched episode asks.
    pub const DEFAULT: &str = "default";
    pub const ASK: &str = "ask";
    pub const RESUME: &str = "resume";
    pub const START: &str = "start";
}

/// A show's remembered tracks (language keys as `PlexStream::language_key`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ShowTracks {
    pub audio_language: Option<String>,
    pub subtitles_on: bool,
    pub subtitle_language: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Settings {
    /// `X-Plex-Client-Identifier` and the Jellyfin/Emby DeviceId (a UUID, not a secret).
    pub client_identifier: String,
    /// Plex Home: who is watching (the token itself is in the secret store).
    pub home_user_id: Option<String>,
    pub home_user_title: Option<String>,
    pub last_server_id: Option<String>,

    pub auto_play_next: bool,
    pub auto_skip_intro: bool,
    pub auto_skip_credits: bool,
    pub subtitles_on: bool,
    pub subtitle_language: Option<String>,
    pub audio_language: Option<String>,
    pub quality_id: String,
    pub audio_passthrough: bool,
    pub skip_back_sec: i32,
    pub skip_forward_sec: i32,
    pub card_size: i32,
    pub library_card_sizes: BTreeMap<String, i32>,
    pub hdr_enabled: bool,
    pub image_cache_mb: i32,
    pub large_playback_buffer: bool,
    /// `None` = never set (Android's touch default differs; on a PC it is 5 s).
    pub controls_hide_sec: Option<i32>,
    pub allow_screensaver: bool,
    pub allow_direct_play: bool,
    /// Windows: mpv in its own window with the controls in an overlay (HDR passthrough).
    /// Experimental and off by default: on the test VM the overlay didn't composite cleanly
    /// (see .pipeline/windows-plan.md › HDR); the software output is used otherwise.
    pub hdr_video_output: bool,
    pub resume_mode: String,
    pub subtitle_size: i32,
    pub subtitle_style: i32,
    pub subtitle_color: i32,
    pub picture_fit: i32,
    pub volume_boost_db: i32,
    pub vocal_boost: i32,
    pub stereo_downmix: bool,
    pub night_dim_percent: i32,
    pub default_audio_delay_ms: i32,
    pub subtitle_delay_ms: BTreeMap<String, i32>,
    pub audio_delay_ms: BTreeMap<String, i32>,
    pub show_tracks: BTreeMap<String, ShowTracks>,

    pub room_name: Option<String>,
    pub show_room_timeline: bool,
    pub show_room_chat: bool,
    pub show_stream_info: bool,
    /// `None` = the default (`wss://klex.kruxsys.com`); `Some("")` = none set.
    pub sync_server_url: Option<String>,

    /// Settings › Server connection (kept by Reset).
    pub secure_connections_only: bool,
    pub server_endpoints: BTreeMap<String, String>,

    pub download_limit_gb: i32,
    pub download_metered_pause: bool,
    pub download_parallel: i32,
    pub download_root: Option<String>,
    pub downloaded_bytes_total: i64,

    pub auto_update_check: bool,
    pub last_update_check_ms: i64,
    pub skipped_update_version: Option<String>,
    pub update_from_version: Option<String>,

    pub seerr_url: Option<String>,
    pub seerr_auth: Option<String>,
    pub seerr_linked_as: Option<String>,
    pub tautulli_url: Option<String>,
    pub tautulli_mode: Option<String>,
    pub tautulli_linked_as: Option<String>,

    /// Signed-in sources (no tokens: those are in the OS credential store).
    pub sources: Vec<crate::sources::Source>,
    pub merge_libraries: Option<bool>,
    pub preferred_sources: Vec<String>,
    pub menu_hints_left: i32,

    /// 1.1.0, Settings › Appearance: slides and scales become instant, fades shorter.
    pub reduce_motion: bool,
    /// 1.1.0, Settings › Appearance › Sidebar: [`sidebar_mode`] `auto` / `expanded` / `collapsed`.
    pub sidebar_mode: String,
    /// 1.1.0, the player's time on the right: remaining (true, as 1.0.0 showed) or the duration.
    pub show_remaining_time: bool,
}

/// Settings › Appearance › Sidebar.
pub mod sidebar_mode {
    /// Expanded in windows 1280 pt or wider, icons only below.
    pub const AUTO: &str = "auto";
    pub const EXPANDED: &str = "expanded";
    pub const COLLAPSED: &str = "collapsed";
}

impl Default for Settings {
    fn default() -> Self {
        Settings {
            client_identifier: uuid::Uuid::new_v4().to_string(),
            home_user_id: None,
            home_user_title: None,
            last_server_id: None,
            auto_play_next: true,
            auto_skip_intro: false,
            auto_skip_credits: false,
            subtitles_on: false,
            subtitle_language: None,
            audio_language: None,
            quality_id: "auto".into(),
            audio_passthrough: false,
            skip_back_sec: 10,
            skip_forward_sec: 30,
            card_size: 3,
            library_card_sizes: BTreeMap::new(),
            hdr_enabled: true,
            image_cache_mb: 250,
            large_playback_buffer: false,
            controls_hide_sec: None,
            allow_screensaver: false,
            allow_direct_play: true,
            hdr_video_output: false,
            resume_mode: resume_mode::DEFAULT.into(),
            subtitle_size: 1,
            subtitle_style: 0,
            subtitle_color: 0,
            picture_fit: 0,
            volume_boost_db: 0,
            vocal_boost: 0,
            stereo_downmix: false,
            night_dim_percent: 0,
            default_audio_delay_ms: 0,
            subtitle_delay_ms: BTreeMap::new(),
            audio_delay_ms: BTreeMap::new(),
            show_tracks: BTreeMap::new(),
            room_name: None,
            show_room_timeline: true,
            show_room_chat: true,
            show_stream_info: false,
            sync_server_url: None,
            secure_connections_only: true,
            server_endpoints: BTreeMap::new(),
            download_limit_gb: 0,
            download_metered_pause: false,
            download_parallel: 1,
            download_root: None,
            downloaded_bytes_total: 0,
            auto_update_check: true,
            last_update_check_ms: 0,
            skipped_update_version: None,
            update_from_version: None,
            seerr_url: None,
            seerr_auth: None,
            seerr_linked_as: None,
            tautulli_url: None,
            tautulli_mode: None,
            tautulli_linked_as: None,
            sources: Vec::new(),
            merge_libraries: None,
            preferred_sources: Vec::new(),
            menu_hints_left: 3,
            reduce_motion: false,
            sidebar_mode: sidebar_mode::AUTO.into(),
            show_remaining_time: true,
        }
    }
}

impl Settings {
    pub fn connection_policy(&self) -> ConnectionPolicy {
        ConnectionPolicy {
            secure_only: self.secure_connections_only,
            pins: self.server_endpoints.clone(),
        }
    }

    pub fn sync_server_url(&self) -> String {
        self.sync_server_url.clone().unwrap_or_else(build_sync_url)
    }

    /// Seconds without input before the player's controls fade (never set = 3 s, as Android's
    /// touch default; 1.0.0 had no setting for it).
    pub fn controls_hide_sec(&self) -> i32 {
        self.controls_hide_sec.unwrap_or(3)
    }

    pub fn audio_delay_ms(&self, rating_key: &str) -> i32 {
        self.audio_delay_ms
            .get(rating_key)
            .copied()
            .unwrap_or(self.default_audio_delay_ms)
    }

    pub fn subtitle_delay_ms(&self, rating_key: &str) -> i32 {
        self.subtitle_delay_ms.get(rating_key).copied().unwrap_or(0)
    }

    /// Settings › Reset: viewer settings back to defaults; sign-in, server, connection choices,
    /// the download folder and the lifetime download total are kept.
    pub fn reset_viewer_settings(&mut self) {
        let keep = self.clone();
        *self = Settings {
            client_identifier: keep.client_identifier,
            home_user_id: keep.home_user_id,
            home_user_title: keep.home_user_title,
            last_server_id: keep.last_server_id,
            secure_connections_only: keep.secure_connections_only,
            server_endpoints: keep.server_endpoints,
            download_root: keep.download_root,
            downloaded_bytes_total: keep.downloaded_bytes_total,
            seerr_url: keep.seerr_url,
            seerr_auth: keep.seerr_auth,
            seerr_linked_as: keep.seerr_linked_as,
            tautulli_url: keep.tautulli_url,
            tautulli_mode: keep.tautulli_mode,
            tautulli_linked_as: keep.tautulli_linked_as,
            sync_server_url: keep.sync_server_url,
            sources: keep.sources,
            merge_libraries: keep.merge_libraries,
            preferred_sources: keep.preferred_sources,
            update_from_version: keep.update_from_version,
            menu_hints_left: keep.menu_hints_left,
            reduce_motion: keep.reduce_motion,
            sidebar_mode: keep.sidebar_mode,
            ..Settings::default()
        };
    }
}

/// `%APPDATA%\Klex` / `~/.config/klex`, or `KLEX_CONFIG_DIR`.
pub fn config_dir() -> PathBuf {
    if let Some(d) = std::env::var_os("KLEX_CONFIG_DIR") {
        return PathBuf::from(d);
    }
    // ✅ Windows: %APPDATA%\\Klex itself (ProjectDirs adds a "config" folder there); Linux:
    // ~/.config/klex.
    if cfg!(windows) {
        return directories::BaseDirs::new()
            .map(|b| b.config_dir().join("Klex"))
            .unwrap_or_else(|| PathBuf::from("klex-config"));
    }
    directories::ProjectDirs::from("", "", "Klex")
        .map(|p| p.config_dir().to_path_buf())
        .unwrap_or_else(|| PathBuf::from("klex-config"))
}

/// `%LOCALAPPDATA%\Klex` / `~/.local/share/klex` (cache, downloads, updates, logs), or
/// `KLEX_DATA_DIR`.
pub fn data_dir() -> PathBuf {
    if let Some(d) = std::env::var_os("KLEX_DATA_DIR") {
        return PathBuf::from(d);
    }
    // ✅ Windows: %LOCALAPPDATA%\\Klex itself (ProjectDirs adds a "data" folder there), so
    // downloads and updates are %LOCALAPPDATA%\\Klex\\downloads and …\\updates; Linux:
    // ~/.local/share/klex.
    if cfg!(windows) {
        return directories::BaseDirs::new()
            .map(|b| b.data_local_dir().join("Klex"))
            .unwrap_or_else(|| PathBuf::from("klex-data"));
    }
    directories::ProjectDirs::from("", "", "Klex")
        .map(|p| p.data_local_dir().to_path_buf())
        .unwrap_or_else(|| PathBuf::from("klex-data"))
}

/// Loads `settings.json` from `dir`; a missing or unreadable file gives the defaults (the bad
/// file is kept as `settings.json.bad`).
pub fn load(dir: &Path) -> Settings {
    let path = dir.join("settings.json");
    match std::fs::read_to_string(&path) {
        Ok(text) => match serde_json::from_str(&text) {
            Ok(s) => s,
            Err(_) => {
                let _ = std::fs::rename(&path, dir.join("settings.json.bad"));
                Settings::default()
            }
        },
        Err(_) => Settings::default(),
    }
}

/// Writes `settings.json` atomically (tmp + rename).
pub fn save(dir: &Path, s: &Settings) -> std::io::Result<()> {
    std::fs::create_dir_all(dir)?;
    let tmp = dir.join("settings.json.tmp");
    std::fs::write(
        &tmp,
        serde_json::to_vec_pretty(s).map_err(std::io::Error::other)?,
    )?;
    std::fs::rename(tmp, dir.join("settings.json"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn defaults_match_android() {
        let s = Settings::default();
        assert!(
            s.auto_play_next && s.hdr_enabled && s.allow_direct_play && s.secure_connections_only
        );
        assert!(!s.subtitles_on && !s.audio_passthrough && !s.auto_skip_intro);
        assert_eq!((s.skip_back_sec, s.skip_forward_sec), (10, 30));
        assert_eq!(s.quality_id, "auto");
        assert_eq!(s.card_size, 3);
        assert_eq!(s.controls_hide_sec(), 3);
        assert!(!s.reduce_motion && s.show_remaining_time);
        assert_eq!(s.sidebar_mode, sidebar_mode::AUTO);
        assert_eq!(s.sync_server_url(), "wss://klex.kruxsys.com");
        assert_eq!(s.download_parallel, 1);
        assert_eq!(s.client_identifier.len(), 36);
    }

    #[test]
    fn round_trip_and_partial_files() {
        let dir = std::env::temp_dir().join(format!("klex-settings-{}", uuid::Uuid::new_v4()));
        let mut s = Settings {
            quality_id: "t_1080".into(),
            ..Default::default()
        };
        s.server_endpoints
            .insert("srv".into(), "https://a.plex.direct:32400".into());
        save(&dir, &s).unwrap();
        assert_eq!(load(&dir), s);
        // An older file without newer keys still loads, with defaults for the rest.
        std::fs::write(dir.join("settings.json"), r#"{"qualityId":"t_720"}"#).unwrap();
        let l = load(&dir);
        assert_eq!(l.quality_id, "t_720");
        assert!(l.auto_play_next);
        std::fs::write(dir.join("settings.json"), "not json").unwrap();
        assert_eq!(load(&dir).quality_id, "auto");
        assert!(dir.join("settings.json.bad").exists());
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn reset_keeps_sign_in_and_connections() {
        let mut s = Settings {
            quality_id: "t_480".into(),
            secure_connections_only: false,
            last_server_id: Some("srv".into()),
            ..Default::default()
        };
        let id = s.client_identifier.clone();
        s.reset_viewer_settings();
        assert_eq!(s.quality_id, "auto");
        assert!(!s.secure_connections_only);
        assert_eq!(s.last_server_id.as_deref(), Some("srv"));
        assert_eq!(s.client_identifier, id);
    }
}

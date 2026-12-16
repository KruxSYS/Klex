//! Jellyfin and Emby ("MediaBrowser"): one client with a dialect, mapped into the Plex models
//! (ports of `jellyfin/*` and `emby/*`). Jellyfin requests are byte-for-byte Android's.

pub mod api;
pub mod auth;
pub mod core;
pub mod parse;
pub mod playback;
pub mod query;

pub use self::core::MbDialect;

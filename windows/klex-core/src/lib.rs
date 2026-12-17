//! Klex for Windows: every piece of logic that isn't UI (API clients, models, merging, sync,
//! downloads, the updater). Pure functions are unit-tested on Linux; fixtures are shared with
//! the Android app (`app/src/test/resources`).

pub mod details_format;
pub mod downloads;
pub mod error;
pub mod http;
pub mod letter_search;
pub mod library_scroll;
pub mod mb;
pub mod merge;
pub mod model;
pub mod playback;
pub mod plex;
pub mod redact;
pub mod secrets;
pub mod seerr;
pub mod settings;
pub mod sources;
pub mod sync;
pub mod tautulli;
pub mod update;
pub mod xml;

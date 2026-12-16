//! Klex for Windows: every piece of logic that isn't UI (API clients, models, merging, sync,
//! downloads, the updater). Pure functions are unit-tested on Linux; fixtures are shared with
//! the Android app (`app/src/test/resources`).

pub mod model;
pub mod playback;
pub mod plex;
pub mod xml;

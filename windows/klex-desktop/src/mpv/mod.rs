//! libmpv, loaded at run time (`libmpv-2.dll` beside klex.exe on Windows, `libmpv.so.2` on Linux).
//!
//! Loaded rather than linked so that the build needs no mpv headers or import library, and a
//! missing or broken DLL becomes a message in the app instead of a loader error before `main`.

pub mod ffi;
mod handle;
pub mod sw;

pub use ffi::{LoadError, MpvLib};
pub use handle::{EndReason, Event, Format, Mpv, MpvError, PropValue};

//! Raw libmpv client API (2.x) and render API, resolved with `libloading`.
//! Layouts and constants follow `client.h` / `render.h` / `render_gl.h` of the pinned build
//! (`mpv.lock`, client API 2.7). Only the calls Klex uses are resolved.

use std::ffi::{c_char, c_int, c_ulong, c_void};
use std::path::{Path, PathBuf};
use std::sync::Arc;

pub type Handle = c_void;
pub type RenderContext = c_void;

pub const FORMAT_NONE: c_int = 0;
pub const FORMAT_STRING: c_int = 1;
pub const FORMAT_FLAG: c_int = 3;
pub const FORMAT_INT64: c_int = 4;
pub const FORMAT_DOUBLE: c_int = 5;

pub const EVENT_NONE: c_int = 0;
pub const EVENT_SHUTDOWN: c_int = 1;
pub const EVENT_LOG_MESSAGE: c_int = 2;
pub const EVENT_COMMAND_REPLY: c_int = 5;
pub const EVENT_START_FILE: c_int = 6;
pub const EVENT_END_FILE: c_int = 7;
pub const EVENT_FILE_LOADED: c_int = 8;
pub const EVENT_VIDEO_RECONFIG: c_int = 17;
pub const EVENT_AUDIO_RECONFIG: c_int = 18;
pub const EVENT_SEEK: c_int = 20;
pub const EVENT_PLAYBACK_RESTART: c_int = 21;
pub const EVENT_PROPERTY_CHANGE: c_int = 22;

pub const RENDER_PARAM_INVALID: c_int = 0;
pub const RENDER_PARAM_API_TYPE: c_int = 1;
pub const RENDER_PARAM_OPENGL_INIT_PARAMS: c_int = 2;
pub const RENDER_PARAM_OPENGL_FBO: c_int = 3;
pub const RENDER_PARAM_FLIP_Y: c_int = 4;
pub const RENDER_PARAM_ADVANCED_CONTROL: c_int = 10;
pub const RENDER_PARAM_SW_SIZE: c_int = 17;
pub const RENDER_PARAM_SW_FORMAT: c_int = 18;
pub const RENDER_PARAM_SW_STRIDE: c_int = 19;
pub const RENDER_PARAM_SW_POINTER: c_int = 20;
/// `mpv_render_context_update()`: a new frame should be rendered.
pub const RENDER_UPDATE_FRAME: u64 = 1;

#[repr(C)]
pub struct RawEvent {
    pub event_id: c_int,
    pub error: c_int,
    pub reply_userdata: u64,
    pub data: *mut c_void,
}

#[repr(C)]
pub struct RawEventProperty {
    pub name: *const c_char,
    pub format: c_int,
    pub data: *mut c_void,
}

#[repr(C)]
pub struct RawLogMessage {
    pub prefix: *const c_char,
    pub level: *const c_char,
    pub text: *const c_char,
    pub log_level: c_int,
}

#[repr(C)]
pub struct RawEndFile {
    pub reason: c_int,
    pub error: c_int,
    pub playlist_entry_id: i64,
    pub playlist_insert_id: i64,
    pub playlist_insert_num_entries: c_int,
}

#[repr(C)]
pub struct RenderParam {
    pub kind: c_int,
    pub data: *mut c_void,
}

#[repr(C)]
pub struct OpenGlInitParams {
    pub get_proc_address: Option<unsafe extern "C" fn(*mut c_void, *const c_char) -> *mut c_void>,
    pub get_proc_address_ctx: *mut c_void,
}

#[repr(C)]
pub struct OpenGlFbo {
    pub fbo: c_int,
    pub w: c_int,
    pub h: c_int,
    pub internal_format: c_int,
}

/// The resolved functions. Copied out of the library, which [`MpvLib`] keeps loaded.
#[allow(clippy::type_complexity)]
pub struct Fns {
    pub client_api_version: unsafe extern "C" fn() -> c_ulong,
    pub error_string: unsafe extern "C" fn(c_int) -> *const c_char,
    pub free: unsafe extern "C" fn(*mut c_void),
    pub create: unsafe extern "C" fn() -> *mut Handle,
    pub initialize: unsafe extern "C" fn(*mut Handle) -> c_int,
    pub terminate_destroy: unsafe extern "C" fn(*mut Handle),
    pub set_option_string: unsafe extern "C" fn(*mut Handle, *const c_char, *const c_char) -> c_int,
    pub command: unsafe extern "C" fn(*mut Handle, *mut *const c_char) -> c_int,
    pub command_async: unsafe extern "C" fn(*mut Handle, u64, *mut *const c_char) -> c_int,
    pub set_property: unsafe extern "C" fn(*mut Handle, *const c_char, c_int, *mut c_void) -> c_int,
    pub set_property_string:
        unsafe extern "C" fn(*mut Handle, *const c_char, *const c_char) -> c_int,
    pub get_property: unsafe extern "C" fn(*mut Handle, *const c_char, c_int, *mut c_void) -> c_int,
    pub get_property_string: unsafe extern "C" fn(*mut Handle, *const c_char) -> *mut c_char,
    pub observe_property: unsafe extern "C" fn(*mut Handle, u64, *const c_char, c_int) -> c_int,
    pub request_log_messages: unsafe extern "C" fn(*mut Handle, *const c_char) -> c_int,
    pub wait_event: unsafe extern "C" fn(*mut Handle, f64) -> *mut RawEvent,
    pub wakeup: unsafe extern "C" fn(*mut Handle),
    pub set_wakeup_callback:
        unsafe extern "C" fn(*mut Handle, Option<unsafe extern "C" fn(*mut c_void)>, *mut c_void),
    pub render_context_create:
        unsafe extern "C" fn(*mut *mut RenderContext, *mut Handle, *mut RenderParam) -> c_int,
    pub render_context_render: unsafe extern "C" fn(*mut RenderContext, *mut RenderParam) -> c_int,
    pub render_context_set_update_callback: unsafe extern "C" fn(
        *mut RenderContext,
        Option<unsafe extern "C" fn(*mut c_void)>,
        *mut c_void,
    ),
    pub render_context_update: unsafe extern "C" fn(*mut RenderContext) -> u64,
    pub render_context_report_swap: unsafe extern "C" fn(*mut RenderContext),
    pub render_context_free: unsafe extern "C" fn(*mut RenderContext),
}

/// A loaded libmpv.
pub struct MpvLib {
    pub fns: Fns,
    pub path: PathBuf,
    _lib: libloading::Library,
}

#[derive(Debug, thiserror::Error)]
pub enum LoadError {
    #[error("libmpv wasn't found (looked for {0})")]
    NotFound(String),
    #[error("{path} can't be loaded: {reason}")]
    Broken { path: String, reason: String },
    #[error("{path} is libmpv client API {major}.{minor}; Klex needs 2.x")]
    WrongVersion {
        path: String,
        major: u64,
        minor: u64,
    },
}

/// The library names tried, in order: `KLEX_LIBMPV` (a full path), the folder of the running
/// executable, then the system's search path.
pub fn candidates() -> Vec<PathBuf> {
    let names: &[&str] = if cfg!(windows) {
        &["libmpv-2.dll", "mpv-2.dll"]
    } else if cfg!(target_os = "macos") {
        &["libmpv.2.dylib", "libmpv.dylib"]
    } else {
        &["libmpv.so.2", "libmpv.so"]
    };
    let mut out = Vec::new();
    if let Some(p) = std::env::var_os("KLEX_LIBMPV") {
        out.push(PathBuf::from(p));
    }
    if let Some(dir) = std::env::current_exe()
        .ok()
        .and_then(|e| e.parent().map(Path::to_path_buf))
    {
        out.extend(names.iter().map(|n| dir.join(n)));
    }
    out.extend(names.iter().map(PathBuf::from));
    out
}

impl MpvLib {
    /// Loads the first candidate that exists and is libmpv 2.x.
    pub fn load() -> Result<Arc<MpvLib>, LoadError> {
        let list = candidates();
        let mut last_broken = None;
        for path in &list {
            // A bare name goes through the system search; a path must exist.
            if path.components().count() > 1 && !path.exists() {
                continue;
            }
            match Self::load_from(path) {
                Ok(lib) => return Ok(lib),
                Err(e @ LoadError::WrongVersion { .. }) => return Err(e),
                Err(e) => last_broken = Some(e),
            }
        }
        Err(match last_broken {
            Some(LoadError::Broken { path, reason })
                if Path::new(&path).components().count() > 1 =>
            {
                LoadError::Broken { path, reason }
            }
            _ => LoadError::NotFound(
                list.iter()
                    .map(|p| p.display().to_string())
                    .collect::<Vec<_>>()
                    .join(", "),
            ),
        })
    }

    pub fn load_from(path: &Path) -> Result<Arc<MpvLib>, LoadError> {
        let shown = path.display().to_string();
        let broken = |reason: String| LoadError::Broken {
            path: shown.clone(),
            reason,
        };
        // SAFETY: loading libmpv runs its initialisers, which have no preconditions.
        let lib = unsafe { libloading::Library::new(path) }.map_err(|e| broken(e.to_string()))?;
        macro_rules! sym {
            ($name:literal) => {
                // SAFETY: the type on the left matches the prototype in client.h / render.h.
                *unsafe { lib.get(concat!($name, "\0").as_bytes()) }
                    .map_err(|e| broken(format!("{}: {e}", $name)))?
            };
        }
        let fns = Fns {
            client_api_version: sym!("mpv_client_api_version"),
            error_string: sym!("mpv_error_string"),
            free: sym!("mpv_free"),
            create: sym!("mpv_create"),
            initialize: sym!("mpv_initialize"),
            terminate_destroy: sym!("mpv_terminate_destroy"),
            set_option_string: sym!("mpv_set_option_string"),
            command: sym!("mpv_command"),
            command_async: sym!("mpv_command_async"),
            set_property: sym!("mpv_set_property"),
            set_property_string: sym!("mpv_set_property_string"),
            get_property: sym!("mpv_get_property"),
            get_property_string: sym!("mpv_get_property_string"),
            observe_property: sym!("mpv_observe_property"),
            request_log_messages: sym!("mpv_request_log_messages"),
            wait_event: sym!("mpv_wait_event"),
            wakeup: sym!("mpv_wakeup"),
            set_wakeup_callback: sym!("mpv_set_wakeup_callback"),
            render_context_create: sym!("mpv_render_context_create"),
            render_context_render: sym!("mpv_render_context_render"),
            render_context_set_update_callback: sym!("mpv_render_context_set_update_callback"),
            render_context_update: sym!("mpv_render_context_update"),
            render_context_report_swap: sym!("mpv_render_context_report_swap"),
            render_context_free: sym!("mpv_render_context_free"),
        };
        let v = api_version_raw(&fns);
        let (major, minor) = (v >> 16, v & 0xffff);
        if major != 2 {
            return Err(LoadError::WrongVersion {
                path: shown,
                major,
                minor,
            });
        }
        Ok(Arc::new(MpvLib {
            fns,
            path: path.to_path_buf(),
            _lib: lib,
        }))
    }

    /// The client API version as "major.minor".
    pub fn api_version(&self) -> String {
        let v = api_version_raw(&self.fns);
        format!("{}.{}", v >> 16, v & 0xffff)
    }
}

/// `mpv_client_api_version()` as u64: `c_ulong` is 64-bit on Linux but 32-bit on Windows, so the
/// conversion is needed on one target and a no-op on the other.
#[allow(clippy::useless_conversion)]
fn api_version_raw(fns: &Fns) -> u64 {
    // SAFETY: no arguments, returns a plain integer.
    u64::from(unsafe { (fns.client_api_version)() })
}

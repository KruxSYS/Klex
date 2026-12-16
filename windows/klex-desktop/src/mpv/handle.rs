//! A safe wrapper over one `mpv_handle`.

use std::ffi::{CStr, CString, c_char, c_int, c_void};
use std::sync::Arc;

use super::ffi::{self, MpvLib};

#[derive(Debug, Clone, thiserror::Error)]
#[error("mpv {call}: {message} ({code})")]
pub struct MpvError {
    pub call: String,
    pub code: i32,
    pub message: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Format {
    None,
    String,
    Flag,
    Int64,
    Double,
}

impl Format {
    fn raw(self) -> c_int {
        match self {
            Format::None => ffi::FORMAT_NONE,
            Format::String => ffi::FORMAT_STRING,
            Format::Flag => ffi::FORMAT_FLAG,
            Format::Int64 => ffi::FORMAT_INT64,
            Format::Double => ffi::FORMAT_DOUBLE,
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub enum PropValue {
    None,
    String(String),
    Flag(bool),
    Int64(i64),
    Double(f64),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EndReason {
    Eof,
    Stop,
    Quit,
    Error,
    Redirect,
    Other(i32),
}

#[derive(Debug, Clone, PartialEq)]
pub enum Event {
    None,
    Shutdown,
    Log {
        prefix: String,
        level: String,
        text: String,
    },
    CommandReply {
        id: u64,
        error: i32,
    },
    StartFile,
    EndFile {
        reason: EndReason,
        error: i32,
    },
    FileLoaded,
    VideoReconfig,
    AudioReconfig,
    Seek,
    PlaybackRestart,
    Property {
        id: u64,
        name: String,
        value: PropValue,
    },
    Other(i32),
}

/// One mpv instance. libmpv's client API is thread-safe, so the handle may be shared.
pub struct Mpv {
    lib: Arc<MpvLib>,
    h: *mut ffi::Handle,
}

// SAFETY: every libmpv client API function may be called from any thread (client.h, "Thread
// safety"); the pointer is only freed in Drop.
unsafe impl Send for Mpv {}
// SAFETY: as above.
unsafe impl Sync for Mpv {}

fn cstr(s: &str) -> CString {
    CString::new(s.replace('\0', "")).expect("no NUL left")
}

/// # Safety
/// `p` must be null or a NUL-terminated string that stays valid for the call.
unsafe fn owned(p: *const c_char) -> String {
    if p.is_null() {
        String::new()
    } else {
        // SAFETY: guaranteed by the caller.
        unsafe { CStr::from_ptr(p) }.to_string_lossy().into_owned()
    }
}

impl Mpv {
    /// Creates an uninitialised handle: set options, then [`Mpv::initialize`].
    pub fn create(lib: Arc<MpvLib>) -> Result<Mpv, MpvError> {
        // SAFETY: no preconditions.
        let h = unsafe { (lib.fns.create)() };
        if h.is_null() {
            return Err(MpvError {
                call: "create".into(),
                code: -2,
                message: "out of memory".into(),
            });
        }
        Ok(Mpv { lib, h })
    }

    pub fn lib(&self) -> &Arc<MpvLib> {
        &self.lib
    }

    pub fn raw(&self) -> *mut ffi::Handle {
        self.h
    }

    fn check(&self, call: &str, code: c_int) -> Result<(), MpvError> {
        if code >= 0 {
            return Ok(());
        }
        // SAFETY: mpv_error_string returns a static string for any code.
        let message = unsafe { owned((self.lib.fns.error_string)(code)) };
        Err(MpvError {
            call: call.to_string(),
            code,
            message,
        })
    }

    pub fn set_option(&self, name: &str, value: &str) -> Result<(), MpvError> {
        let (n, v) = (cstr(name), cstr(value));
        // SAFETY: valid handle and C strings.
        let r = unsafe { (self.lib.fns.set_option_string)(self.h, n.as_ptr(), v.as_ptr()) };
        self.check(&format!("set_option {name}"), r)
    }

    pub fn initialize(&self) -> Result<(), MpvError> {
        // SAFETY: valid handle.
        let r = unsafe { (self.lib.fns.initialize)(self.h) };
        self.check("initialize", r)
    }

    fn argv(args: &[&str]) -> (Vec<CString>, Vec<*const c_char>) {
        let owned: Vec<CString> = args.iter().map(|a| cstr(a)).collect();
        let mut ptrs: Vec<*const c_char> = owned.iter().map(|c| c.as_ptr()).collect();
        ptrs.push(std::ptr::null());
        (owned, ptrs)
    }

    /// Runs a command synchronously, e.g. `["loadfile", url, "replace"]`.
    pub fn command(&self, args: &[&str]) -> Result<(), MpvError> {
        let (_keep, mut ptrs) = Self::argv(args);
        // SAFETY: NULL-terminated array of valid C strings, kept alive for the call.
        let r = unsafe { (self.lib.fns.command)(self.h, ptrs.as_mut_ptr()) };
        self.check(args.first().copied().unwrap_or("command"), r)
    }

    /// Queues a command; its result arrives as [`Event::CommandReply`] with `id`.
    pub fn command_async(&self, id: u64, args: &[&str]) -> Result<(), MpvError> {
        let (_keep, mut ptrs) = Self::argv(args);
        // SAFETY: as in `command`; mpv copies the arguments.
        let r = unsafe { (self.lib.fns.command_async)(self.h, id, ptrs.as_mut_ptr()) };
        self.check(args.first().copied().unwrap_or("command"), r)
    }

    pub fn set_property_string(&self, name: &str, value: &str) -> Result<(), MpvError> {
        let (n, v) = (cstr(name), cstr(value));
        // SAFETY: valid handle and C strings.
        let r = unsafe { (self.lib.fns.set_property_string)(self.h, n.as_ptr(), v.as_ptr()) };
        self.check(&format!("set {name}"), r)
    }

    pub fn set_flag(&self, name: &str, value: bool) -> Result<(), MpvError> {
        let n = cstr(name);
        let mut v: c_int = value.into();
        // SAFETY: FLAG takes a pointer to an int.
        let r = unsafe {
            (self.lib.fns.set_property)(
                self.h,
                n.as_ptr(),
                ffi::FORMAT_FLAG,
                (&mut v as *mut c_int).cast(),
            )
        };
        self.check(&format!("set {name}"), r)
    }

    pub fn set_f64(&self, name: &str, value: f64) -> Result<(), MpvError> {
        let n = cstr(name);
        let mut v = value;
        // SAFETY: DOUBLE takes a pointer to a double.
        let r = unsafe {
            (self.lib.fns.set_property)(
                self.h,
                n.as_ptr(),
                ffi::FORMAT_DOUBLE,
                (&mut v as *mut f64).cast(),
            )
        };
        self.check(&format!("set {name}"), r)
    }

    pub fn get_string(&self, name: &str) -> Option<String> {
        let n = cstr(name);
        // SAFETY: returns a string we must free with mpv_free, or NULL.
        let p = unsafe { (self.lib.fns.get_property_string)(self.h, n.as_ptr()) };
        if p.is_null() {
            return None;
        }
        // SAFETY: p is a valid C string until freed below.
        let s = unsafe { owned(p) };
        // SAFETY: p came from mpv.
        unsafe { (self.lib.fns.free)(p.cast()) };
        Some(s)
    }

    pub fn get_f64(&self, name: &str) -> Option<f64> {
        let n = cstr(name);
        let mut v = 0f64;
        // SAFETY: DOUBLE writes one double.
        let r = unsafe {
            (self.lib.fns.get_property)(
                self.h,
                n.as_ptr(),
                ffi::FORMAT_DOUBLE,
                (&mut v as *mut f64).cast(),
            )
        };
        (r >= 0).then_some(v)
    }

    pub fn get_i64(&self, name: &str) -> Option<i64> {
        let n = cstr(name);
        let mut v = 0i64;
        // SAFETY: INT64 writes one int64.
        let r = unsafe {
            (self.lib.fns.get_property)(
                self.h,
                n.as_ptr(),
                ffi::FORMAT_INT64,
                (&mut v as *mut i64).cast(),
            )
        };
        (r >= 0).then_some(v)
    }

    pub fn get_flag(&self, name: &str) -> Option<bool> {
        let n = cstr(name);
        let mut v: c_int = 0;
        // SAFETY: FLAG writes one int.
        let r = unsafe {
            (self.lib.fns.get_property)(
                self.h,
                n.as_ptr(),
                ffi::FORMAT_FLAG,
                (&mut v as *mut c_int).cast(),
            )
        };
        (r >= 0).then_some(v != 0)
    }

    pub fn observe(&self, id: u64, name: &str, format: Format) -> Result<(), MpvError> {
        let n = cstr(name);
        // SAFETY: valid handle and name.
        let r = unsafe { (self.lib.fns.observe_property)(self.h, id, n.as_ptr(), format.raw()) };
        self.check(&format!("observe {name}"), r)
    }

    pub fn request_log_messages(&self, level: &str) -> Result<(), MpvError> {
        let l = cstr(level);
        // SAFETY: valid handle and string.
        let r = unsafe { (self.lib.fns.request_log_messages)(self.h, l.as_ptr()) };
        self.check("request_log_messages", r)
    }

    /// Wakes a thread blocked in [`Mpv::wait_event`].
    pub fn wakeup(&self) {
        // SAFETY: valid handle.
        unsafe { (self.lib.fns.wakeup)(self.h) }
    }

    /// Calls `cb(data)` from an mpv thread whenever new events are queued. `cb` must not call mpv.
    ///
    /// # Safety
    /// `data` must stay valid until the handle is dropped or the callback replaced.
    pub unsafe fn set_wakeup_callback(
        &self,
        cb: Option<unsafe extern "C" fn(*mut c_void)>,
        data: *mut c_void,
    ) {
        // SAFETY: forwarded contract.
        unsafe { (self.lib.fns.set_wakeup_callback)(self.h, cb, data) }
    }

    /// Next event, waiting up to `timeout` seconds (0 = don't wait). Only one thread may call it.
    pub fn wait_event(&self, timeout: f64) -> Event {
        // SAFETY: the returned event stays valid until the next wait_event call on this handle;
        // everything is copied out before returning.
        unsafe {
            let e = (self.lib.fns.wait_event)(self.h, timeout);
            if e.is_null() {
                return Event::None;
            }
            let e = &*e;
            match e.event_id {
                ffi::EVENT_NONE => Event::None,
                ffi::EVENT_SHUTDOWN => Event::Shutdown,
                ffi::EVENT_LOG_MESSAGE if !e.data.is_null() => {
                    let m = &*(e.data as *const ffi::RawLogMessage);
                    Event::Log {
                        prefix: owned(m.prefix),
                        level: owned(m.level),
                        text: owned(m.text),
                    }
                }
                ffi::EVENT_COMMAND_REPLY => Event::CommandReply {
                    id: e.reply_userdata,
                    error: e.error,
                },
                ffi::EVENT_START_FILE => Event::StartFile,
                ffi::EVENT_END_FILE if !e.data.is_null() => {
                    let m = &*(e.data as *const ffi::RawEndFile);
                    let reason = match m.reason {
                        0 => EndReason::Eof,
                        2 => EndReason::Stop,
                        3 => EndReason::Quit,
                        4 => EndReason::Error,
                        5 => EndReason::Redirect,
                        n => EndReason::Other(n),
                    };
                    Event::EndFile {
                        reason,
                        error: m.error,
                    }
                }
                ffi::EVENT_FILE_LOADED => Event::FileLoaded,
                ffi::EVENT_VIDEO_RECONFIG => Event::VideoReconfig,
                ffi::EVENT_AUDIO_RECONFIG => Event::AudioReconfig,
                ffi::EVENT_SEEK => Event::Seek,
                ffi::EVENT_PLAYBACK_RESTART => Event::PlaybackRestart,
                ffi::EVENT_PROPERTY_CHANGE if !e.data.is_null() => {
                    let p = &*(e.data as *const ffi::RawEventProperty);
                    let value = if p.data.is_null() {
                        PropValue::None
                    } else {
                        match p.format {
                            ffi::FORMAT_STRING => {
                                PropValue::String(owned(*(p.data as *const *const c_char)))
                            }
                            ffi::FORMAT_FLAG => PropValue::Flag(*(p.data as *const c_int) != 0),
                            ffi::FORMAT_INT64 => PropValue::Int64(*(p.data as *const i64)),
                            ffi::FORMAT_DOUBLE => PropValue::Double(*(p.data as *const f64)),
                            _ => PropValue::None,
                        }
                    };
                    Event::Property {
                        id: e.reply_userdata,
                        name: owned(p.name),
                        value,
                    }
                }
                n => Event::Other(n),
            }
        }
    }
}

impl Drop for Mpv {
    fn drop(&mut self) {
        // SAFETY: the handle is valid and never used again.
        unsafe { (self.lib.fns.terminate_destroy)(self.h) }
    }
}

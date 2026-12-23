//! Keeps the display on and the computer awake while video plays.
//!
//! Klex draws mpv's frames itself, so mpv's own `stop-screensaver` (part of its window output)
//! never runs on the software path: without this Windows dimmed, locked or slept mid-film.
//! The request is held by the player's event thread, which runs even while Klex is minimized.

/// Holds the request while [`Awake::set`] was last given `true`; dropping it lets go.
#[derive(Default)]
pub struct Awake(Option<imp::Request>);

impl Awake {
    pub fn set(&mut self, on: bool) {
        if on == self.0.is_some() {
            return;
        }
        self.0 = if on { imp::Request::new() } else { None };
    }
}

#[cfg(windows)]
mod imp {
    use windows_sys::Win32::Foundation::{CloseHandle, HANDLE, INVALID_HANDLE_VALUE};
    use windows_sys::Win32::System::Power::{
        ES_DISPLAY_REQUIRED, ES_SYSTEM_REQUIRED, PowerCreateRequest, PowerRequestDisplayRequired,
        PowerRequestSystemRequired, PowerSetRequest, SetThreadExecutionState,
    };
    use windows_sys::Win32::System::Threading::{
        POWER_REQUEST_CONTEXT_SIMPLE_STRING, REASON_CONTEXT, REASON_CONTEXT_0,
    };

    /// A Windows power request (`powercfg /requests` lists it with its reason).
    pub struct Request(HANDLE);

    // SAFETY: a power request handle belongs to the process, not to a thread.
    unsafe impl Send for Request {}

    impl Request {
        pub fn new() -> Option<Request> {
            let mut reason: Vec<u16> = "Klex is playing a video\0".encode_utf16().collect();
            let context = REASON_CONTEXT {
                Version: 0, // POWER_REQUEST_CONTEXT_VERSION
                Flags: POWER_REQUEST_CONTEXT_SIMPLE_STRING,
                Reason: REASON_CONTEXT_0 {
                    SimpleReasonString: reason.as_mut_ptr(),
                },
            };
            // SAFETY: the context and its NUL-terminated reason outlive the call, which copies them.
            let handle = unsafe { PowerCreateRequest(&context) };
            if handle.is_null() || handle == INVALID_HANDLE_VALUE {
                return None;
            }
            let request = Request(handle);
            // SAFETY: our own open handle.
            unsafe {
                // Display: no dimming, screen off, screen saver or idle lock. System: no idle sleep.
                PowerSetRequest(handle, PowerRequestDisplayRequired);
                PowerSetRequest(handle, PowerRequestSystemRequired);
            }
            Some(request)
        }
    }

    impl Drop for Request {
        fn drop(&mut self) {
            // SAFETY: our own handle, closed once (closing it clears its requests).
            unsafe {
                // ✅ Restarts the idle timers first: nobody touches the mouse during a film, so the
                // screen would otherwise go off the moment it is paused or the next episode loads.
                SetThreadExecutionState(ES_DISPLAY_REQUIRED | ES_SYSTEM_REQUIRED);
                CloseHandle(self.0);
            }
        }
    }
}

/// Not on this platform (the Linux build is for testing).
#[cfg(not(windows))]
mod imp {
    pub struct Request;

    impl Request {
        pub fn new() -> Option<Request> {
            Some(Request)
        }
    }
}

//! Windows: the child window mpv renders into (`wid`), and making the overlay viewport an owned
//! window of the main one (it stays above Klex, not above other apps, and moves with it).

#[cfg(windows)]
mod imp {
    use windows_sys::Win32::Foundation::HWND;
    use windows_sys::Win32::System::LibraryLoader::GetModuleHandleW;
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        CreateWindowExW, DestroyWindow, FindWindowW, GWLP_HWNDPARENT, HWND_BOTTOM, SWP_NOACTIVATE,
        SWP_SHOWWINDOW, SetWindowLongPtrW, SetWindowPos, WS_CHILD, WS_CLIPSIBLINGS, WS_DISABLED,
        WS_VISIBLE,
    };

    fn wide(s: &str) -> Vec<u16> {
        s.encode_utf16().chain(std::iter::once(0)).collect()
    }

    /// The video's child window. Disabled, so mouse input over it goes to Klex, not to mpv.
    pub struct VideoWindow(HWND);

    // SAFETY: an HWND is a plain handle; it is only used from the UI thread that created it.
    unsafe impl Send for VideoWindow {}

    impl VideoWindow {
        pub fn create(parent: isize) -> Option<VideoWindow> {
            let class = wide("STATIC");
            // SAFETY: a valid parent HWND from the main window; class and name are NUL-terminated.
            let hwnd = unsafe {
                CreateWindowExW(
                    0,
                    class.as_ptr(),
                    std::ptr::null(),
                    WS_CHILD | WS_VISIBLE | WS_CLIPSIBLINGS | WS_DISABLED,
                    0,
                    0,
                    16,
                    16,
                    parent as HWND,
                    std::ptr::null_mut(),
                    GetModuleHandleW(std::ptr::null()),
                    std::ptr::null(),
                )
            };
            (!hwnd.is_null()).then_some(VideoWindow(hwnd))
        }

        pub fn id(&self) -> i64 {
            self.0 as i64
        }

        /// Moves it to `x, y, w, h` (physical pixels in the parent's client area), under the UI.
        pub fn place(&self, x: i32, y: i32, w: i32, h: i32) {
            // SAFETY: our own window handle.
            unsafe {
                SetWindowPos(
                    self.0,
                    HWND_BOTTOM,
                    x,
                    y,
                    w.max(1),
                    h.max(1),
                    SWP_NOACTIVATE | SWP_SHOWWINDOW,
                )
            };
        }
    }

    impl Drop for VideoWindow {
        fn drop(&mut self) {
            // SAFETY: destroyed once, after mpv (which renders into it) is gone.
            unsafe { DestroyWindow(self.0) };
        }
    }

    /// Makes the window titled `title` an owned window of `owner`. True when found.
    pub fn set_owner(title: &str, owner: isize) -> bool {
        let t = wide(title);
        // SAFETY: plain Win32 calls on handles we own.
        unsafe {
            let hwnd = FindWindowW(std::ptr::null(), t.as_ptr());
            if hwnd.is_null() {
                return false;
            }
            SetWindowLongPtrW(hwnd, GWLP_HWNDPARENT, owner);
            true
        }
    }
}

#[cfg(windows)]
pub use imp::{VideoWindow, set_owner};

/// Not on this platform: the software video path is used.
#[cfg(not(windows))]
pub struct VideoWindow;

#[cfg(not(windows))]
impl VideoWindow {
    pub fn create(_parent: isize) -> Option<VideoWindow> {
        None
    }
    pub fn id(&self) -> i64 {
        0
    }
    pub fn place(&self, _x: i32, _y: i32, _w: i32, _h: i32) {}
}

#[cfg(not(windows))]
impl Drop for VideoWindow {
    fn drop(&mut self) {}
}

#[cfg(not(windows))]
pub fn set_owner(_title: &str, _owner: isize) -> bool {
    false
}

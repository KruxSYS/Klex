//! mpv's software render API (`MPV_RENDER_API_TYPE_SW`): frames rendered into memory on a thread
//! of our own, handed to the UI as RGBA. Works with any egui renderer; SDR only. Used for the
//! Linux test player and the Windows "Compatibility" video output.

use std::ffi::{CString, c_int, c_void};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::JoinHandle;

use super::ffi::{self, RenderParam};
use super::handle::{Mpv, MpvError};

/// One rendered picture, RGBA (alpha 255).
pub struct Frame {
    pub width: usize,
    pub height: usize,
    pub rgba: Vec<u8>,
    pub serial: u64,
}

#[derive(Default)]
struct Signal {
    dirty: Mutex<bool>,
    cv: Condvar,
}

impl Signal {
    fn raise(&self) {
        if let Ok(mut d) = self.dirty.lock() {
            *d = true;
            self.cv.notify_all();
        }
    }
}

unsafe extern "C" fn on_update(data: *mut c_void) {
    // SAFETY: `data` is the `Signal` kept alive by `SwVideo` until the context is freed.
    let s = unsafe { &*(data as *const Signal) };
    s.raise();
}

/// Shared between the render thread and the UI.
pub struct SwShared {
    /// The newest frame (taken by the UI).
    pub frame: Mutex<Option<Frame>>,
    /// Wanted output size in pixels (the video area on screen), 0 = not shown.
    pub target: Mutex<(usize, usize)>,
    stop: AtomicBool,
    signal: Signal,
}

impl SwShared {
    /// Asks for frames of this size (the video rectangle in physical pixels).
    pub fn set_target(&self, w: usize, h: usize) {
        let mut t = self.target.lock().expect("target");
        if *t != (w, h) {
            *t = (w, h);
            drop(t);
            self.signal.raise();
        }
    }
}

pub struct SwVideo {
    pub shared: Arc<SwShared>,
    thread: Option<JoinHandle<()>>,
}

struct CtxPtr(*mut ffi::RenderContext);
// SAFETY: the render context is used by exactly one thread (the render thread) after creation.
unsafe impl Send for CtxPtr {}

impl SwVideo {
    /// Creates the render context on `mpv` (which must have `vo=libmpv`) and starts the render
    /// thread. `on_frame` is called after each new frame (e.g. `ctx.request_repaint()`).
    pub fn start(mpv: Arc<Mpv>, on_frame: impl Fn() + Send + 'static) -> Result<SwVideo, MpvError> {
        let shared = Arc::new(SwShared {
            frame: Mutex::new(None),
            target: Mutex::new((0, 0)),
            stop: AtomicBool::new(false),
            signal: Signal::default(),
        });
        let api = CString::new("sw").expect("static");
        let mut params = [
            RenderParam {
                kind: ffi::RENDER_PARAM_API_TYPE,
                data: api.as_ptr() as *mut c_void,
            },
            RenderParam {
                kind: ffi::RENDER_PARAM_INVALID,
                data: std::ptr::null_mut(),
            },
        ];
        let mut ctx: *mut ffi::RenderContext = std::ptr::null_mut();
        let fns = &mpv.lib().fns;
        // SAFETY: valid handle and a terminated parameter list.
        let r = unsafe { (fns.render_context_create)(&mut ctx, mpv.raw(), params.as_mut_ptr()) };
        if r < 0 || ctx.is_null() {
            return Err(MpvError {
                call: "render_context_create(sw)".into(),
                code: r,
                message: "software rendering unavailable".into(),
            });
        }
        // SAFETY: the Signal lives in `shared`, which outlives the context (freed on the thread
        // before it exits, and the thread holds an Arc).
        unsafe {
            (fns.render_context_set_update_callback)(
                ctx,
                Some(on_update),
                (&shared.signal as *const Signal) as *mut c_void,
            )
        };
        let s2 = shared.clone();
        let ctx = CtxPtr(ctx);
        let thread = std::thread::Builder::new()
            .name("mpv-sw-render".into())
            .spawn(move || render_loop(mpv, ctx, s2, on_frame))
            .expect("spawn render thread");
        Ok(SwVideo {
            shared,
            thread: Some(thread),
        })
    }
}

fn render_loop(mpv: Arc<Mpv>, ctx: CtxPtr, shared: Arc<SwShared>, on_frame: impl Fn()) {
    let fns = &mpv.lib().fns;
    let fmt = CString::new("rgb0").expect("static");
    let mut buf: Vec<u32> = Vec::new();
    let mut serial = 0u64;
    let mut last_size = (0, 0);
    loop {
        {
            let mut d = shared.signal.dirty.lock().expect("signal");
            while !*d && !shared.stop.load(Ordering::Acquire) {
                d = shared.signal.cv.wait(d).expect("signal");
            }
            *d = false;
        }
        if shared.stop.load(Ordering::Acquire) {
            break;
        }
        // SAFETY: the context is only used on this thread.
        let flags = unsafe { (fns.render_context_update)(ctx.0) };
        let (w, h) = *shared.target.lock().expect("target");
        if w == 0 || h == 0 {
            continue;
        }
        if flags & ffi::RENDER_UPDATE_FRAME == 0 && (w, h) == last_size {
            continue;
        }
        last_size = (w, h);
        buf.resize(w * h, 0);
        let mut size: [c_int; 2] = [w as c_int, h as c_int];
        let mut stride: usize = w * 4;
        let mut params = [
            RenderParam {
                kind: ffi::RENDER_PARAM_SW_SIZE,
                data: size.as_mut_ptr().cast(),
            },
            RenderParam {
                kind: ffi::RENDER_PARAM_SW_FORMAT,
                data: fmt.as_ptr() as *mut c_void,
            },
            RenderParam {
                kind: ffi::RENDER_PARAM_SW_STRIDE,
                data: (&mut stride as *mut usize).cast(),
            },
            RenderParam {
                kind: ffi::RENDER_PARAM_SW_POINTER,
                data: buf.as_mut_ptr().cast(),
            },
            RenderParam {
                kind: ffi::RENDER_PARAM_INVALID,
                data: std::ptr::null_mut(),
            },
        ];
        // SAFETY: buffer of w*h 4-byte pixels, 4-byte aligned, with the stride given.
        let r = unsafe { (fns.render_context_render)(ctx.0, params.as_mut_ptr()) };
        if r < 0 {
            continue;
        }
        let mut rgba = Vec::with_capacity(w * h * 4);
        for px in &buf {
            let b = px.to_ne_bytes();
            rgba.extend_from_slice(&[b[0], b[1], b[2], 255]);
        }
        serial += 1;
        *shared.frame.lock().expect("frame") = Some(Frame {
            width: w,
            height: h,
            rgba,
            serial,
        });
        on_frame();
    }
    // SAFETY: freed once, on the thread that used it, before the handle can be destroyed (the
    // thread holds an Arc<Mpv>).
    unsafe { (fns.render_context_free)(ctx.0) };
}

impl Drop for SwVideo {
    fn drop(&mut self) {
        self.shared.stop.store(true, Ordering::Release);
        self.shared.signal.raise();
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

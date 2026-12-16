//! The player: one mpv instance with the software video path, its event thread, and the egui
//! controls (time bar, play/pause, skip, stop, fullscreen). Keyboard: Space, ←/→, F, Esc.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

use egui::{
    Align2, Color32, FontId, Key, Rect, Sense, Stroke, TextureHandle, TextureOptions, pos2, vec2,
};

use crate::mpv::sw::SwVideo;
use crate::mpv::{EndReason, Event, Format, Mpv, MpvLib, PropValue};
use crate::{theme, widgets};

#[derive(Debug, Clone, Default)]
pub struct PlayState {
    pub pos_ms: i64,
    pub dur_ms: i64,
    pub paused: bool,
    pub buffering: bool,
    pub loaded: bool,
    pub ended: bool,
    pub error: Option<String>,
}

/// What the player asks of the app.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PlayerAction {
    None,
    /// Esc / Stop: close the player.
    Close,
}

pub struct Player {
    mpv: Arc<Mpv>,
    video: Option<SwVideo>,
    state: Arc<Mutex<PlayState>>,
    stop: Arc<AtomicBool>,
    events: Option<JoinHandle<()>>,
    texture: Option<TextureHandle>,
    serial: u64,
    pub title: String,
    pub subtitle: String,
    last_move: Instant,
    scrub: Option<f32>,
    skip_back_ms: i64,
    skip_fwd_ms: i64,
    pending_subs: Vec<(String, String, String, bool)>,
}

pub struct LoadRequest {
    pub url: String,
    /// HTTP headers mpv sends (the token goes here, never in the URL).
    pub headers: Vec<(String, String)>,
    pub start_ms: i64,
    pub title: String,
    pub subtitle: String,
    pub skip_back_sec: i32,
    pub skip_fwd_sec: i32,
    /// Text subtitle files (srt/vtt) the server serves: (url, title, language, selected).
    pub sidecars: Vec<(String, String, String, bool)>,
}

impl Player {
    pub fn start(
        lib: Arc<MpvLib>,
        ctx: &egui::Context,
        req: LoadRequest,
    ) -> Result<Player, String> {
        let mpv = Arc::new(Mpv::create(lib).map_err(|e| e.to_string())?);
        let headers = req
            .headers
            .iter()
            .map(|(k, v)| format!("{k}: {}", v.replace(',', "\\,")))
            .collect::<Vec<_>>()
            .join(",");
        let opts = [
            ("vo", "libmpv"),
            ("hwdec", "no"),
            ("osc", "no"),
            ("input-default-bindings", "no"),
            ("input-vo-keyboard", "no"),
            ("terminal", "no"),
            ("ytdl", "no"),
            ("keep-open", "yes"),
            ("idle", "yes"),
            ("user-agent", &klex_core::http::user_agent()),
        ];
        for (k, v) in opts {
            mpv.set_option(k, v).map_err(|e| e.to_string())?;
        }
        if !headers.is_empty() {
            mpv.set_option("http-header-fields", &headers)
                .map_err(|e| e.to_string())?;
        }
        mpv.initialize().map_err(|e| e.to_string())?;
        let c2 = ctx.clone();
        let video =
            SwVideo::start(mpv.clone(), move || c2.request_repaint()).map_err(|e| e.to_string())?;
        for (id, name, f) in [
            (1, "time-pos", Format::Double),
            (2, "duration", Format::Double),
            (3, "pause", Format::Flag),
            (4, "paused-for-cache", Format::Flag),
            (5, "eof-reached", Format::Flag),
        ] {
            mpv.observe(id, name, f).map_err(|e| e.to_string())?;
        }
        let state = Arc::new(Mutex::new(PlayState::default()));
        let stop = Arc::new(AtomicBool::new(false));
        let events = {
            let (mpv, state, stop, ctx) = (mpv.clone(), state.clone(), stop.clone(), ctx.clone());
            std::thread::Builder::new()
                .name("mpv-events".into())
                .spawn(move || event_loop(mpv, state, stop, ctx))
                .ok()
        };
        // ✅ `start` as a property, then a plain loadfile: the per-file options argument moved
        // (0.38 added an index before it), and this form works on every libmpv 2.x.
        mpv.set_property_string(
            "start",
            &format!("{:.3}", req.start_ms.max(0) as f64 / 1000.0),
        )
        .map_err(|e| e.to_string())?;
        mpv.command(&["loadfile", &req.url, "replace"])
            .map_err(|e| e.to_string())?;
        // Sidecar subtitles are added once the file is open (sub-add needs a loaded file).
        let pending_subs = req.sidecars.clone();
        Ok(Player {
            mpv,
            video: Some(video),
            state,
            stop,
            events,
            texture: None,
            serial: 0,
            title: req.title,
            subtitle: req.subtitle,
            last_move: Instant::now(),
            scrub: None,
            skip_back_ms: req.skip_back_sec as i64 * 1000,
            skip_fwd_ms: req.skip_fwd_sec as i64 * 1000,
            pending_subs,
        })
    }

    pub fn state(&self) -> PlayState {
        self.state.lock().map(|s| s.clone()).unwrap_or_default()
    }

    pub fn toggle_pause(&self) {
        let paused = self.state().paused;
        let _ = self.mpv.set_flag("pause", !paused);
    }

    pub fn seek_to(&self, ms: i64) {
        let _ = self.mpv.command(&[
            "seek",
            &format!("{:.3}", ms.max(0) as f64 / 1000.0),
            "absolute",
        ]);
    }

    pub fn seek_by(&self, ms: i64) {
        let _ = self
            .mpv
            .command(&["seek", &format!("{:.3}", ms as f64 / 1000.0), "relative"]);
    }

    /// Draws the video and the controls in `rect`. Returns what the user asked for.
    pub fn ui(&mut self, ui: &mut egui::Ui) -> PlayerAction {
        let ctx = ui.ctx().clone();
        // The player owns the keyboard: no widget keeps focus (Space/Enter would click it).
        if let Some(id) = ctx.memory(|m| m.focused()) {
            ctx.memory_mut(|m| m.surrender_focus(id));
        }
        let rect = ui.available_rect_before_wrap();
        let resp = ui.allocate_rect(rect, Sense::click());
        let ppp = ctx.pixels_per_point();
        if let Some(v) = &self.video {
            let (w, h) = (
                (rect.width() * ppp).min(1920.0) as usize,
                (rect.height() * ppp).min(1080.0) as usize,
            );
            v.shared.set_target(w & !1, h & !1);
            if let Some(frame) = v.shared.frame.lock().ok().and_then(|mut f| f.take())
                && frame.serial != self.serial
            {
                self.serial = frame.serial;
                let img = egui::ColorImage::from_rgba_unmultiplied(
                    [frame.width, frame.height],
                    &frame.rgba,
                );
                match &mut self.texture {
                    Some(t) => t.set(img, TextureOptions::LINEAR),
                    None => {
                        self.texture = Some(ctx.load_texture("video", img, TextureOptions::LINEAR))
                    }
                }
            }
        }
        let painter = ui.painter_at(rect);
        painter.rect_filled(rect, 0.0, Color32::BLACK);
        if let Some(t) = &self.texture {
            painter.image(
                t.id(),
                rect,
                Rect::from_min_max(pos2(0.0, 0.0), pos2(1.0, 1.0)),
                Color32::WHITE,
            );
        }
        let st = self.state();
        if st.loaded && !self.pending_subs.is_empty() {
            for (url, title, lang, selected) in std::mem::take(&mut self.pending_subs) {
                let flag = if selected { "select" } else { "auto" };
                let _ = self.mpv.command(&["sub-add", &url, flag, &title, &lang]);
            }
        }
        let mut action = PlayerAction::None;

        // Keyboard.
        // Home = the start; 0–9 = that tenth of the title.
        if ctx.input(|i| i.key_pressed(Key::Home)) {
            self.seek_to(0);
            self.last_move = Instant::now();
        }
        let digits = [
            Key::Num0,
            Key::Num1,
            Key::Num2,
            Key::Num3,
            Key::Num4,
            Key::Num5,
            Key::Num6,
            Key::Num7,
            Key::Num8,
            Key::Num9,
        ];
        if let Some(n) = digits.iter().position(|k| ctx.input(|i| i.key_pressed(*k))) {
            self.seek_to(self.state().dur_ms * n as i64 / 10);
            self.last_move = Instant::now();
        }
        if ctx.input(|i| i.key_pressed(Key::C)) {
            // Next subtitle track, then off.
            let _ = self.mpv.command(&["cycle", "sid"]);
        }
        let (space, left, right, esc, f) = ctx.input(|i| {
            (
                i.key_pressed(Key::Space) || i.key_pressed(Key::K),
                i.key_pressed(Key::ArrowLeft),
                i.key_pressed(Key::ArrowRight),
                i.key_pressed(Key::Escape) || i.key_pressed(Key::Backspace),
                i.key_pressed(Key::F),
            )
        });
        let fullscreen = ctx.input(|i| i.viewport().fullscreen.unwrap_or(false));
        if space {
            self.toggle_pause();
        }
        if left {
            self.seek_by(-self.skip_back_ms);
        }
        if right {
            self.seek_by(self.skip_fwd_ms);
        }
        if f || resp.double_clicked() {
            ctx.send_viewport_cmd(egui::ViewportCommand::Fullscreen(!fullscreen));
        }
        if esc {
            if fullscreen {
                ctx.send_viewport_cmd(egui::ViewportCommand::Fullscreen(false));
            } else {
                action = PlayerAction::Close;
            }
        }
        if space || left || right || ctx.input(|i| i.pointer.delta() != egui::Vec2::ZERO) {
            self.last_move = Instant::now();
        }
        // A click on the picture toggles play/pause; not one on the control bar.
        let last_pos = ctx.input(|i| i.pointer.interact_pos().or(i.pointer.hover_pos()));
        let in_bar = last_pos.is_some_and(|p| p.y > rect.max.y - 140.0)
            && self.last_move.elapsed() < Duration::from_secs(5);
        if resp.clicked() && !in_bar {
            self.toggle_pause();
        }

        if !st.loaded && st.error.is_none() {
            painter.text(
                rect.center(),
                Align2::CENTER_CENTER,
                "Loading…",
                FontId::proportional(22.0),
                theme::TEXT_SECONDARY,
            );
        }
        if let Some(e) = &st.error {
            painter.text(
                rect.center(),
                Align2::CENTER_CENTER,
                e,
                FontId::proportional(20.0),
                theme::CORAL,
            );
        } else if st.buffering && st.loaded {
            painter.text(
                rect.center(),
                Align2::CENTER_CENTER,
                "Buffering…",
                FontId::proportional(20.0),
                theme::TEXT_SECONDARY,
            );
        }

        let show = st.paused
            || !st.loaded
            || self.last_move.elapsed() < Duration::from_secs(5)
            || self.scrub.is_some()
            || st.error.is_some();
        if show {
            if self.controls(ui, rect, &st) {
                action = PlayerAction::Close;
            }
            ctx.request_repaint_after(Duration::from_millis(250));
        } else {
            ctx.set_cursor_icon(egui::CursorIcon::None);
        }
        action
    }

    /// The bottom bar; true when Stop was pressed.
    fn controls(&mut self, ui: &mut egui::Ui, rect: Rect, st: &PlayState) -> bool {
        let bar = Rect::from_min_max(pos2(rect.min.x, rect.max.y - 130.0), rect.max);
        let p = ui.painter_at(rect);
        p.rect_filled(bar, 0.0, Color32::from_black_alpha(170));
        p.text(
            pos2(rect.min.x + 32.0, rect.min.y + 24.0),
            Align2::LEFT_TOP,
            &self.title,
            FontId::proportional(26.0),
            theme::TEXT,
        );
        if !self.subtitle.is_empty() {
            p.text(
                pos2(rect.min.x + 32.0, rect.min.y + 58.0),
                Align2::LEFT_TOP,
                &self.subtitle,
                FontId::proportional(16.0),
                theme::TEXT_SECONDARY,
            );
        }
        // Time bar and buttons read the pointer directly (the picture under them is one big
        // click target). Press/drag scrubs, release seeks.
        let track = Rect::from_min_max(
            pos2(bar.min.x + 32.0, bar.min.y + 22.0),
            pos2(bar.max.x - 32.0, bar.min.y + 30.0),
        );
        let (pos, down, pressed, released, clicked) = ui.ctx().input(|i| {
            (
                i.pointer.interact_pos().or(i.pointer.hover_pos()),
                i.pointer.primary_down(),
                i.pointer.primary_pressed(),
                i.pointer.primary_released(),
                i.pointer.primary_clicked(),
            )
        });
        let dur = st.dur_ms.max(1) as f32;
        let over_track = pos.is_some_and(|p| track.expand2(vec2(0.0, 12.0)).contains(p));
        if let Some(p) = pos
            && ((pressed && over_track) || (down && self.scrub.is_some()))
        {
            self.scrub = Some(((p.x - track.min.x) / track.width()).clamp(0.0, 1.0));
        }
        let frac = self.scrub.unwrap_or(st.pos_ms as f32 / dur).clamp(0.0, 1.0);
        if released && let Some(f) = self.scrub.take() {
            self.seek_to((f * dur) as i64);
        }
        p.rect_filled(track, theme::RADIUS, Color32::from_white_alpha(60));
        p.rect_filled(
            Rect::from_min_size(track.min, vec2(track.width() * frac, track.height())),
            theme::RADIUS,
            theme::ACCENT,
        );
        p.circle_filled(
            pos2(track.min.x + track.width() * frac, track.center().y),
            9.0,
            theme::TEXT,
        );
        let pos_ms = (frac * dur) as i64;
        p.text(
            pos2(track.min.x, track.max.y + 10.0),
            Align2::LEFT_TOP,
            widgets::clock(pos_ms),
            FontId::proportional(15.0),
            theme::TEXT,
        );
        p.text(
            pos2(track.max.x, track.max.y + 10.0),
            Align2::RIGHT_TOP,
            format!("-{}", widgets::clock(st.dur_ms - pos_ms)),
            FontId::proportional(15.0),
            theme::TEXT,
        );
        // Buttons.
        let mut stop = false;
        let y = bar.min.y + 64.0;
        let mut x = bar.center().x - 170.0;
        let labels: [(&str, u8); 5] = [
            ("-10s", 0),
            (if st.paused { "Play" } else { "Pause" }, 1),
            ("+30s", 2),
            ("Full", 3),
            ("Stop", 4),
        ];
        for (label, k) in labels {
            let r = Rect::from_min_size(pos2(x, y), vec2(72.0, 44.0));
            let hot = pos.is_some_and(|p| r.contains(p));
            p.rect_filled(
                r,
                theme::RADIUS,
                if hot {
                    theme::ACCENT
                } else {
                    Color32::from_white_alpha(30)
                },
            );
            p.text(
                r.center(),
                Align2::CENTER_CENTER,
                label,
                FontId::proportional(17.0),
                if hot {
                    theme::TEXT_ON_ACCENT
                } else {
                    theme::TEXT
                },
            );
            if hot {
                p.rect_stroke(
                    r,
                    theme::RADIUS,
                    Stroke::new(2.0, theme::FOCUS),
                    egui::StrokeKind::Outside,
                );
            }
            if clicked && hot {
                match k {
                    0 => self.seek_by(-self.skip_back_ms),
                    1 => self.toggle_pause(),
                    2 => self.seek_by(self.skip_fwd_ms),
                    3 => {
                        let fs = ui.ctx().input(|i| i.viewport().fullscreen.unwrap_or(false));
                        ui.ctx()
                            .send_viewport_cmd(egui::ViewportCommand::Fullscreen(!fs));
                    }
                    _ => stop = true,
                }
                self.last_move = Instant::now();
            }
            x += 84.0;
        }
        stop
    }
}

fn event_loop(
    mpv: Arc<Mpv>,
    state: Arc<Mutex<PlayState>>,
    stop: Arc<AtomicBool>,
    ctx: egui::Context,
) {
    while !stop.load(Ordering::Acquire) {
        let ev = mpv.wait_event(0.25);
        let mut s = match state.lock() {
            Ok(s) => s,
            Err(_) => return,
        };
        match ev {
            Event::Shutdown => return,
            Event::FileLoaded => s.loaded = true,
            Event::EndFile {
                reason: EndReason::Error,
                error,
            } => {
                s.error = Some(format!("Can't play this file (mpv error {error})"));
            }
            Event::EndFile {
                reason: EndReason::Eof,
                ..
            } => s.ended = true,
            Event::Property { name, value, .. } => match (name.as_str(), value) {
                ("time-pos", PropValue::Double(v)) => s.pos_ms = (v * 1000.0) as i64,
                ("duration", PropValue::Double(v)) => s.dur_ms = (v * 1000.0) as i64,
                ("pause", PropValue::Flag(b)) => s.paused = b,
                ("paused-for-cache", PropValue::Flag(b)) => s.buffering = b,
                ("eof-reached", PropValue::Flag(b)) => s.ended = b,
                _ => {}
            },
            Event::None => continue,
            _ => {}
        }
        drop(s);
        ctx.request_repaint();
    }
}

impl Drop for Player {
    fn drop(&mut self) {
        // Video first (frees the render context), then the event thread, then mpv itself.
        self.video = None;
        self.stop.store(true, Ordering::Release);
        self.mpv.wakeup();
        if let Some(t) = self.events.take() {
            let _ = t.join();
        }
    }
}

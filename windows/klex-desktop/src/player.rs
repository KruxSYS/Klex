//! The player: one mpv instance, its event thread, and the controls drawn by egui.
//!
//! Video goes one of two ways:
//! * **Window** (Windows default): mpv renders into a child window (`wid`) with `vo=gpu-next`,
//!   `gpu-context=d3d11` and `target-colorspace-hint=yes`, so HDR titles reach an HDR display as
//!   HDR. egui can't draw over that window, so the controls live in a borderless, transparent,
//!   owned overlay viewport placed exactly over the video.
//! * **Software** (Linux, and Settings › Video output › Compatibility): mpv's software render API
//!   draws frames into an egui texture and the controls are painted on top. SDR only.
//!
//! Keyboard: Space/K play-pause, ←/→ skip, ↑/↓ volume, M mute, F fullscreen, C subtitles,
//! A audio, S skip a marker, N next, O settings, Home start, 0–9 a tenth, Esc back.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

use egui::{
    Align2, Color32, FontId, Key, Rect, RichText, Stroke, TextureHandle, TextureOptions, pos2, vec2,
};
use klex_core::model::{PlexChapter, PlexMarker};
use klex_core::playback::markers::{self, Bif, SkipPrompt};
use klex_core::playback::quality;

use crate::mpv::sw::SwVideo;
use crate::mpv::{EndReason, Event, Format, Mpv, MpvLib, PropValue};
use crate::wid::VideoWindow;
use crate::{theme, widgets};

/// The viewer's player settings (saved by the app when they change).
#[derive(Debug, Clone, PartialEq)]
pub struct PlayerPrefs {
    pub subtitle_size: i32,
    pub subtitle_style: i32,
    pub subtitle_color: i32,
    pub subtitle_delay_ms: i32,
    pub audio_delay_ms: i32,
    pub volume: i32,
    pub vocal_boost: i32,
    pub stereo_downmix: bool,
    pub night_dim_percent: i32,
    pub audio_passthrough: bool,
    pub hdr_enabled: bool,
    pub quality_id: String,
    pub auto_skip_intro: bool,
    pub auto_skip_credits: bool,
    pub auto_play_next: bool,
    pub skip_back_sec: i32,
    pub skip_forward_sec: i32,
    /// Settings › Video output › Compatibility (the software path on Windows).
    pub compatibility_video: bool,
}

pub const SUBTITLE_SIZES: [(&str, f64); 5] = [
    ("Small", 0.75),
    ("Medium", 1.0),
    ("Large", 1.25),
    ("Extra large", 1.5),
    ("Huge", 1.8),
];
pub const SUBTITLE_STYLES: [&str; 3] = ["Outline", "Box", "Shadow"];
pub const SUBTITLE_COLORS: [(&str, &str); 3] = [
    ("White", "#FFFFFFFF"),
    ("Yellow", "#FFFFE14D"),
    ("Cyan", "#FF22D3EE"),
];
pub const VOCAL: [&str; 3] = ["Off", "Low", "High"];
pub const NIGHT: [i32; 4] = [0, 30, 50, 70];

/// Where mpv draws.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum VideoMode {
    Software,
    /// The main window's HWND (Windows).
    Window(isize),
}

pub struct LoadRequest {
    pub url: String,
    /// HTTP headers mpv sends (the token goes here, never in the URL).
    pub headers: Vec<(String, String)>,
    pub start_ms: i64,
    pub title: String,
    pub subtitle: String,
    /// Text subtitle files: (url, title, language, selected).
    pub sidecars: Vec<(String, String, String, bool)>,
    pub markers: Vec<PlexMarker>,
    pub chapters: Vec<PlexChapter>,
    pub prefs: PlayerPrefs,
    pub mode: VideoMode,
    /// "Direct play" / "Converted (HLS) · Quality limit" …
    pub stream_note: String,
    pub hdr_format: Option<String>,
    pub source_tier: Option<i32>,
}

#[derive(Debug, Clone, Default)]
pub struct PlayState {
    pub pos_ms: i64,
    pub dur_ms: i64,
    pub paused: bool,
    pub buffering: bool,
    pub loaded: bool,
    pub ended: bool,
    pub error: Option<String>,
    pub volume: f64,
    pub muted: bool,
}

/// A watch-party room as the player shows it (other devices on the time bar, the room panel).
#[derive(Debug, Clone, Default)]
pub struct RoomView {
    pub key: Option<String>,
    pub hosting: bool,
    /// Connected (else reconnecting).
    pub live: bool,
    /// Every other device: name, position, host?
    pub peers: Vec<(String, i64, bool)>,
    pub chat: Vec<String>,
    /// A live channel: its name and whether we may pause / play / skip it.
    pub channel: Option<(String, bool)>,
}

/// What the user did in the player that a room must hear about.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum UserEvent {
    Play(bool),
    Seek(i64),
}

/// Room panel requests.
#[derive(Debug, Clone, PartialEq)]
pub enum RoomAct {
    Chat(String),
    /// pause / play / skip a live channel.
    Channel(&'static str),
}

#[derive(Debug, Clone, PartialEq)]
pub enum PlayerAction {
    None,
    Close,
    /// Quality, HDR or passthrough changed: start the stream again at the current position.
    Restart,
    PlayNext(String),
    Prefs(PlayerPrefs),
}

#[derive(Debug, Clone)]
struct Track {
    id: i64,
    kind: String,
    label: String,
    selected: bool,
}

enum VideoOut {
    Soft {
        sw: SwVideo,
        texture: Option<TextureHandle>,
        serial: u64,
    },
    Window {
        win: VideoWindow,
        parent: isize,
        owned: bool,
    },
}

pub struct Player {
    mpv: Arc<Mpv>,
    video: Option<VideoOut>,
    state: Arc<Mutex<PlayState>>,
    stop: Arc<AtomicBool>,
    events: Option<JoinHandle<()>>,
    pub title: String,
    pub subtitle: String,
    pub prefs: PlayerPrefs,
    stream_note: String,
    hdr_format: Option<String>,
    source_tier: Option<i32>,
    markers: Vec<PlexMarker>,
    chapters: Vec<PlexChapter>,
    pending_subs: Vec<(String, String, String, bool)>,
    next: Option<(String, String)>,
    bif: Option<(Arc<Vec<u8>>, Bif)>,
    thumb: Option<(usize, TextureHandle)>,
    last_move: Instant,
    scrub: Option<f32>,
    panel: bool,
    tracks: Vec<Track>,
    tracks_at: Option<Instant>,
    auto_skip: Option<(i64, Instant)>,
    dismissed_skip: Option<i64>,
    up_next_dismissed: bool,
    subs_lifted: Option<i64>,
    /// In a room: set by the app each frame.
    pub room: Option<RoomView>,
    /// A room client: the host decides what plays (no auto-skip, no Up Next, no auto-advance).
    pub follower: bool,
    room_panel: bool,
    chat_input: String,
    user: Vec<UserEvent>,
    room_acts: Vec<RoomAct>,
}

const OVERLAY_TITLE: &str = "Klex controls";

impl Player {
    pub fn start(
        lib: Arc<MpvLib>,
        ctx: &egui::Context,
        req: LoadRequest,
    ) -> Result<Player, String> {
        let mpv = Arc::new(Mpv::create(lib).map_err(|e| e.to_string())?);
        let e = |x: crate::mpv::MpvError| x.to_string();
        let headers = req
            .headers
            .iter()
            .map(|(k, v)| format!("{k}: {}", v.replace(',', "\\,")))
            .collect::<Vec<_>>()
            .join(",");
        for (k, v) in [
            ("osc", "no"),
            ("input-default-bindings", "no"),
            ("input-vo-keyboard", "no"),
            ("input-cursor", "no"),
            ("cursor-autohide", "no"),
            ("terminal", "no"),
            ("ytdl", "no"),
            ("keep-open", "yes"),
            ("idle", "yes"),
            ("volume-max", "200"),
        ] {
            mpv.set_option(k, v).map_err(e)?;
        }
        mpv.set_option("user-agent", &klex_core::http::user_agent())
            .map_err(e)?;
        if !headers.is_empty() {
            mpv.set_option("http-header-fields", &headers).map_err(e)?;
        }
        if cfg!(windows) {
            mpv.set_option("ao", "wasapi").map_err(e)?;
        }
        if req.prefs.audio_passthrough {
            // Bitstream these to the receiver; WASAPI exclusive keeps Windows' mixer out of the way.
            mpv.set_option(
                "audio-spdif",
                &klex_core::playback::direct_play::PASSTHROUGH_CODECS.join(","),
            )
            .map_err(e)?;
            mpv.set_option("audio-exclusive", "yes").map_err(e)?;
        }
        let mut window = None;
        match req.mode {
            VideoMode::Window(parent) => {
                let win = VideoWindow::create(parent).ok_or("can't create the video window")?;
                mpv.set_option("wid", &win.id().to_string()).map_err(e)?;
                // ✅ HDR: gpu-next on its own D3D11 swapchain; with Windows HDR on, HDR10/HLG go out as HDR.
                for (k, v) in [
                    ("vo", "gpu-next"),
                    ("gpu-context", "d3d11"),
                    ("target-colorspace-hint", "yes"),
                    ("hwdec", "auto-safe"),
                ] {
                    mpv.set_option(k, v).map_err(e)?;
                }
                window = Some((win, parent));
            }
            VideoMode::Software => {
                mpv.set_option("vo", "libmpv").map_err(e)?;
                mpv.set_option("hwdec", "no").map_err(e)?;
            }
        }
        mpv.initialize().map_err(e)?;
        let video = match window {
            Some((win, parent)) => VideoOut::Window {
                win,
                parent,
                owned: false,
            },
            None => {
                let c2 = ctx.clone();
                VideoOut::Soft {
                    sw: SwVideo::start(mpv.clone(), move || c2.request_repaint()).map_err(e)?,
                    texture: None,
                    serial: 0,
                }
            }
        };
        for (id, name, f) in [
            (1, "time-pos", Format::Double),
            (2, "duration", Format::Double),
            (3, "pause", Format::Flag),
            (4, "paused-for-cache", Format::Flag),
            (5, "eof-reached", Format::Flag),
            (6, "volume", Format::Double),
            (7, "mute", Format::Flag),
        ] {
            mpv.observe(id, name, f).map_err(e)?;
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
        apply_prefs(&mpv, &req.prefs, None);
        // ✅ `start` as a property, then a plain loadfile: the per-file options argument moved in
        // mpv 0.38 (an index came before it); this works on every libmpv 2.x.
        mpv.set_property_string(
            "start",
            &format!("{:.3}", req.start_ms.max(0) as f64 / 1000.0),
        )
        .map_err(e)?;
        mpv.command(&["loadfile", &req.url, "replace"]).map_err(e)?;
        Ok(Player {
            mpv,
            video: Some(video),
            state,
            stop,
            events,
            title: req.title,
            subtitle: req.subtitle,
            prefs: req.prefs,
            stream_note: req.stream_note,
            hdr_format: req.hdr_format,
            source_tier: req.source_tier,
            markers: req.markers,
            chapters: req.chapters,
            pending_subs: req.sidecars,
            next: None,
            bif: None,
            thumb: None,
            last_move: Instant::now(),
            scrub: None,
            panel: false,
            tracks: vec![],
            tracks_at: None,
            auto_skip: None,
            dismissed_skip: None,
            up_next_dismissed: false,
            subs_lifted: None,
            room: None,
            follower: false,
            room_panel: false,
            chat_input: String::new(),
            user: Vec::new(),
            room_acts: Vec::new(),
        })
    }

    pub fn state(&self) -> PlayState {
        self.state.lock().map(|s| s.clone()).unwrap_or_default()
    }

    /// The next episode, once the app has found it: (ratingKey, "S1 E5 · Title").
    pub fn set_next(&mut self, next: Option<(String, String)>) {
        self.next = next;
    }

    /// Plex preview thumbnails for the time bar.
    pub fn set_bif(&mut self, data: Vec<u8>) {
        if let Some(b) = Bif::parse(&data) {
            self.bif = Some((Arc::new(data), b));
        }
    }

    /// The user's play / pause (a room hears about it).
    pub fn toggle_pause(&mut self) {
        let paused = !self.state().paused;
        let _ = self.mpv.set_flag("pause", paused);
        self.user.push(UserEvent::Play(!paused));
    }

    /// The user's seek (a room hears about it).
    pub fn seek_to(&mut self, ms: i64) {
        self.remote_seek(ms);
        self.user.push(UserEvent::Seek(ms.max(0)));
    }

    pub fn seek_by(&mut self, ms: i64) {
        let st = self.state();
        let to = (st.pos_ms + ms).clamp(0, st.dur_ms.max(0));
        self.seek_to(to);
    }

    /// Changes made because of the room: not reported back as the user's.
    pub fn remote_pause(&self, paused: bool) {
        let _ = self.mpv.set_flag("pause", paused);
    }

    pub fn remote_seek(&self, ms: i64) {
        let _ = self.mpv.command(&[
            "seek",
            &format!("{:.3}", ms.max(0) as f64 / 1000.0),
            "absolute",
        ]);
    }

    /// Drift correction's rate nudge.
    pub fn set_speed(&self, speed: f32) {
        let _ = self.mpv.set_f64("speed", speed as f64);
    }

    pub fn take_user_events(&mut self) -> Vec<UserEvent> {
        std::mem::take(&mut self.user)
    }

    pub fn take_room_acts(&mut self) -> Vec<RoomAct> {
        std::mem::take(&mut self.room_acts)
    }

    fn poke(&mut self) {
        self.last_move = Instant::now();
    }

    /// Draws the player in the available rect and handles its input.
    pub fn ui(&mut self, ui: &mut egui::Ui) -> PlayerAction {
        let ctx = ui.ctx().clone();
        if !self.room_panel
            && let Some(id) = ctx.memory(|m| m.focused())
        {
            ctx.memory_mut(|m| m.surrender_focus(id));
        }
        let rect = ui.available_rect_before_wrap();
        ui.allocate_rect(rect, egui::Sense::hover());
        let ppp = ctx.pixels_per_point();
        let painter = ui.painter_at(rect);
        painter.rect_filled(rect, 0.0, Color32::BLACK);
        let st = self.state();
        if st.loaded && !self.pending_subs.is_empty() {
            for (url, title, lang, selected) in std::mem::take(&mut self.pending_subs) {
                let _ = self.mpv.command(&[
                    "sub-add",
                    &url,
                    if selected { "select" } else { "auto" },
                    &title,
                    &lang,
                ]);
            }
        }
        let mut action = self.keys(&ctx);
        let mut overlay: Option<(egui::Pos2, egui::Vec2)> = None;
        match &mut self.video {
            Some(VideoOut::Soft {
                sw,
                texture,
                serial,
            }) => {
                let (w, h) = (
                    (rect.width() * ppp).min(1920.0) as usize,
                    (rect.height() * ppp).min(1080.0) as usize,
                );
                sw.shared.set_target(w & !1, h & !1);
                if let Some(frame) = sw.shared.frame.lock().ok().and_then(|mut f| f.take())
                    && frame.serial != *serial
                {
                    *serial = frame.serial;
                    let img = egui::ColorImage::from_rgba_unmultiplied(
                        [frame.width, frame.height],
                        &frame.rgba,
                    );
                    match texture {
                        Some(t) => t.set(img, TextureOptions::LINEAR),
                        None => {
                            *texture = Some(ctx.load_texture("video", img, TextureOptions::LINEAR))
                        }
                    }
                }
                if let Some(t) = texture {
                    painter.image(
                        t.id(),
                        rect,
                        Rect::from_min_max(pos2(0.0, 0.0), pos2(1.0, 1.0)),
                        Color32::WHITE,
                    );
                }
            }
            Some(VideoOut::Window { win, .. }) => {
                win.place(
                    (rect.min.x * ppp) as i32,
                    (rect.min.y * ppp) as i32,
                    (rect.width() * ppp) as i32,
                    (rect.height() * ppp) as i32,
                );
                if let Some(inner) = ctx.input(|i| i.viewport().inner_rect) {
                    overlay = Some((inner.min + rect.min.to_vec2(), rect.size()));
                }
                ctx.request_repaint_after(Duration::from_millis(100));
            }
            None => {}
        }
        match overlay {
            None => {
                let a = self.overlay(ui, rect, &st);
                if a != PlayerAction::None {
                    action = a;
                }
            }
            Some((pos, size)) => {
                let vid = egui::ViewportId::from_hash_of("klex-player-overlay");
                let builder = egui::ViewportBuilder::default()
                    .with_title(OVERLAY_TITLE)
                    .with_decorations(false)
                    .with_transparent(true)
                    .with_taskbar(false)
                    .with_resizable(false)
                    .with_position(pos)
                    .with_inner_size(size);
                let mut inner = PlayerAction::None;
                ctx.show_viewport_immediate(vid, builder, |octx, _class| {
                    egui::CentralPanel::default()
                        .frame(egui::Frame::NONE)
                        .show(octx, |oui| {
                            let r = oui.max_rect();
                            let k = self.keys(oui.ctx());
                            let a = self.overlay(oui, r, &st);
                            inner = if a != PlayerAction::None { a } else { k };
                        });
                });
                if inner != PlayerAction::None {
                    action = inner;
                }
                if let Some(VideoOut::Window { parent, owned, .. }) = &mut self.video
                    && !*owned
                {
                    *owned = crate::wid::set_owner(OVERLAY_TITLE, *parent);
                }
            }
        }
        if st.ended && self.follower {
            return action;
        }
        if st.ended {
            let next = self
                .next
                .as_ref()
                .filter(|_| self.prefs.auto_play_next)
                .map(|n| n.0.clone());
            return next
                .map(PlayerAction::PlayNext)
                .unwrap_or(PlayerAction::Close);
        }
        action
    }

    /// Keyboard (read from whichever window has focus).
    fn keys(&mut self, ctx: &egui::Context) -> PlayerAction {
        let pressed = |k: Key| ctx.input(|i| i.key_pressed(k));
        let mut action = PlayerAction::None;
        let st = self.state();
        if self.room_panel && ctx.text_edit_focused() {
            if pressed(Key::Escape) {
                ctx.memory_mut(|m| m.request_focus(egui::Id::NULL));
                self.room_panel = false;
            }
            return action;
        }
        if pressed(Key::R) && self.room.is_some() {
            self.room_panel = !self.room_panel;
        }
        let any = ctx.input(|i| {
            i.events
                .iter()
                .any(|e| matches!(e, egui::Event::Key { pressed: true, .. }))
        });
        if any {
            self.poke();
        }
        if pressed(Key::Space) || pressed(Key::K) {
            self.toggle_pause();
        }
        if pressed(Key::ArrowLeft) {
            self.seek_by(-(self.prefs.skip_back_sec as i64) * 1000);
        }
        if pressed(Key::ArrowRight) {
            self.seek_by(self.prefs.skip_forward_sec as i64 * 1000);
        }
        if pressed(Key::ArrowUp) || pressed(Key::ArrowDown) {
            let v = (st.volume + if pressed(Key::ArrowUp) { 5.0 } else { -5.0 }).clamp(0.0, 200.0);
            let _ = self.mpv.set_f64("volume", v);
            self.prefs.volume = v as i32;
            action = PlayerAction::Prefs(self.prefs.clone());
        }
        if pressed(Key::M) {
            let _ = self.mpv.set_flag("mute", !st.muted);
        }
        if pressed(Key::C) {
            let _ = self.mpv.command(&["cycle", "sid"]);
        }
        if pressed(Key::A) {
            let _ = self.mpv.command(&["cycle", "aid"]);
        }
        if pressed(Key::O) {
            self.panel = !self.panel;
        }
        if pressed(Key::S)
            && let Some(p) =
                markers::skip_prompt(st.pos_ms, st.dur_ms, &self.markers, self.next.is_some())
        {
            self.seek_to(p.target_ms);
        }
        if pressed(Key::N)
            && let Some(n) = &self.next
        {
            action = PlayerAction::PlayNext(n.0.clone());
        }
        if pressed(Key::Home) {
            self.seek_to(0);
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
        if let Some(n) = digits.iter().position(|k| pressed(*k)) {
            self.seek_to(st.dur_ms * n as i64 / 10);
        }
        let fullscreen = ctx.input(|i| i.viewport().fullscreen.unwrap_or(false));
        if pressed(Key::F) {
            toggle_fullscreen(ctx);
        }
        if pressed(Key::Escape) || pressed(Key::Backspace) {
            if self.room_panel {
                self.room_panel = false;
            } else if self.panel {
                self.panel = false;
            } else if fullscreen {
                ctx.send_viewport_cmd_to(
                    egui::ViewportId::ROOT,
                    egui::ViewportCommand::Fullscreen(false),
                );
            } else {
                action = PlayerAction::Close;
            }
        }
        action
    }

    /// Everything drawn over the video: night dim, status, Skip, Up Next, controls, settings.
    fn overlay(&mut self, ui: &mut egui::Ui, rect: Rect, st: &PlayState) -> PlayerAction {
        let ctx = ui.ctx().clone();
        let p = ui.painter_at(rect);
        let mut action = PlayerAction::None;
        if self.prefs.night_dim_percent > 0 {
            p.rect_filled(
                rect,
                0.0,
                Color32::from_black_alpha((self.prefs.night_dim_percent as f32 * 2.55) as u8),
            );
        }
        if let Some(e) = &st.error {
            p.text(
                rect.center(),
                Align2::CENTER_CENTER,
                e,
                FontId::proportional(20.0),
                theme::CORAL,
            );
        } else if !st.loaded {
            p.text(
                rect.center(),
                Align2::CENTER_CENTER,
                "Loading…",
                FontId::proportional(22.0),
                theme::TEXT_SECONDARY,
            );
        } else if st.buffering {
            p.text(
                rect.center(),
                Align2::CENTER_CENTER,
                "Buffering…",
                FontId::proportional(20.0),
                theme::TEXT_SECONDARY,
            );
        }
        let (pos, down, pressed, released, clicked, dbl, moved) = ctx.input(|i| {
            (
                i.pointer.interact_pos().or(i.pointer.hover_pos()),
                i.pointer.primary_down(),
                i.pointer.primary_pressed(),
                i.pointer.primary_released(),
                i.pointer.primary_clicked(),
                i.pointer
                    .button_double_clicked(egui::PointerButton::Primary),
                i.pointer.delta() != egui::Vec2::ZERO,
            )
        });
        if moved {
            self.poke();
        }
        let show = st.paused
            || !st.loaded
            || self.panel
            || self.room_panel
            || self.scrub.is_some()
            || st.error.is_some()
            || self.last_move.elapsed() < Duration::from_secs(5);
        // Subtitles sit above the control bar while it is up (Android updateSubtitlePosition).
        // Subtitles sit above the control bar while it is up (Android updateSubtitlePosition), and
        // above the Skip button when that shows; the open settings panel narrows the picture so
        // neither video nor subtitles run under it.
        let skip_up =
            markers::skip_prompt(st.pos_ms, st.dur_ms, &self.markers, self.next.is_some())
                .is_some();
        let clear_px = if show { 150.0 } else { 0.0 } + if skip_up { 70.0 } else { 0.0 };
        let lift = (100.0 - clear_px / rect.height().max(1.0) * 100.0).round() as i64;
        let right = if self.panel && show {
            (380.0 / rect.width().max(1.0) * 1000.0).round() as i64
        } else {
            0
        };
        if self.subs_lifted != Some(lift * 10_000 + right) {
            let _ = self.mpv.set_property_string("sub-pos", &lift.to_string());
            let _ = self.mpv.set_property_string(
                "video-margin-ratio-right",
                &format!("{:.3}", right as f64 / 1000.0),
            );
            self.subs_lifted = Some(lift * 10_000 + right);
        }
        let panel_rect = Rect::from_min_max(pos2(rect.max.x - 380.0, rect.min.y), rect.max);
        let bar = Rect::from_min_max(
            pos2(rect.min.x, rect.max.y - 130.0),
            pos2(
                if self.panel {
                    panel_rect.min.x
                } else {
                    rect.max.x
                },
                rect.max.y,
            ),
        );
        let mut consumed = false;

        // Skip Intro / Credits, with the auto-skip countdown.
        if let Some(sp) =
            markers::skip_prompt(st.pos_ms, st.dur_ms, &self.markers, self.next.is_some())
        {
            if self.dismissed_skip != Some(sp.target_ms)
                && self.skip_prompt(ui, rect, bar, &sp, pos, clicked)
            {
                consumed = true;
            }
        } else {
            self.auto_skip = None;
        }
        // Up Next.
        if let Some((key, label)) = self.next.clone()
            && st.dur_ms > 0
            && st.pos_ms >= markers::up_next_start(st.dur_ms, &self.markers)
            && !self.up_next_dismissed
            && !self.follower
        {
            let card = Rect::from_min_size(
                pos2(bar.max.x - 400.0, bar.min.y - 120.0),
                vec2(370.0, 100.0),
            );
            p.rect_filled(card, theme::RADIUS, theme::SURFACE_RAISED);
            p.rect_stroke(
                card,
                theme::RADIUS,
                Stroke::new(1.0, theme::STROKE),
                egui::StrokeKind::Inside,
            );
            let left = ((st.dur_ms - st.pos_ms) / 1000).max(0);
            p.text(
                card.min + vec2(16.0, 12.0),
                Align2::LEFT_TOP,
                format!("Up next in {left}s"),
                FontId::proportional(14.0),
                theme::MUTED,
            );
            p.text(
                card.min + vec2(16.0, 34.0),
                Align2::LEFT_TOP,
                widgets::elide(&label, 330.0, 17.0),
                FontId::proportional(17.0),
                theme::TEXT,
            );
            let play = Rect::from_min_size(card.min + vec2(16.0, 62.0), vec2(120.0, 30.0));
            let hot = pos.is_some_and(|q| play.contains(q));
            p.rect_filled(
                play,
                theme::RADIUS,
                if hot { theme::ACCENT } else { theme::TEXT },
            );
            p.text(
                play.center(),
                Align2::CENTER_CENTER,
                "Play now",
                FontId::proportional(15.0),
                theme::TEXT_ON_ACCENT,
            );
            if clicked && hot {
                action = PlayerAction::PlayNext(key);
                consumed = true;
            }
            if pos.is_some_and(|q| card.contains(q)) && clicked {
                consumed = true;
            }
        }

        if show {
            if self.panel {
                let a = self.settings_panel(ui, panel_rect, st);
                if a != PlayerAction::None {
                    action = a;
                }
                if pos.is_some_and(|q| panel_rect.contains(q)) {
                    consumed = true;
                }
            }
            if let Some(room) = self.room.clone() {
                consumed |= self.room_overlay(ui, rect, bar, st, &room, pos);
            }
            let (a, used) = self.controls(ui, rect, bar, st, pos, down, pressed, released, clicked);
            if a != PlayerAction::None {
                action = a;
            }
            consumed |= used;
            ctx.request_repaint_after(Duration::from_millis(250));
        } else {
            ctx.set_cursor_icon(egui::CursorIcon::None);
        }
        // A click on the picture toggles pause; a double-click toggles fullscreen.
        let on_picture = pos.is_some_and(|q| rect.contains(q) && !(show && q.y > bar.min.y));
        if dbl && on_picture && !consumed {
            toggle_fullscreen(&ctx);
        } else if clicked && on_picture && !consumed {
            self.toggle_pause();
        }
        action
    }

    /// True when the click was taken.
    fn skip_prompt(
        &mut self,
        ui: &egui::Ui,
        rect: Rect,
        bar: Rect,
        sp: &SkipPrompt,
        pos: Option<egui::Pos2>,
        clicked: bool,
    ) -> bool {
        let p = ui.painter_at(rect);
        let auto = if sp.credits {
            self.prefs.auto_skip_credits
        } else {
            self.prefs.auto_skip_intro
        };
        let mut label = sp.label.to_string();
        if auto && !self.follower {
            let started = *self.auto_skip.get_or_insert((sp.target_ms, Instant::now()));
            let left = markers::AUTO_SKIP_DELAY_MS - started.1.elapsed().as_millis() as i64;
            if left <= 0 {
                self.seek_to(sp.target_ms);
                self.auto_skip = None;
            } else {
                label = format!("{} in {}s", sp.label, left / 1000 + 1);
            }
        }
        let b = Rect::from_min_size(pos2(bar.max.x - 220.0, bar.min.y - 64.0), vec2(190.0, 44.0));
        let hot = pos.is_some_and(|q| b.contains(q));
        p.rect_filled(
            b,
            theme::RADIUS,
            if hot { theme::ACCENT } else { theme::TEXT },
        );
        p.text(
            b.center(),
            Align2::CENTER_CENTER,
            &label,
            FontId::proportional(17.0),
            theme::TEXT_ON_ACCENT,
        );
        if clicked && hot {
            self.seek_to(sp.target_ms);
            self.dismissed_skip = Some(sp.target_ms);
            return true;
        }
        false
    }

    /// The bottom bar. Returns the action and whether the click was used.
    #[allow(clippy::too_many_arguments)]
    fn controls(
        &mut self,
        ui: &egui::Ui,
        rect: Rect,
        bar: Rect,
        st: &PlayState,
        pos: Option<egui::Pos2>,
        down: bool,
        pressed: bool,
        released: bool,
        clicked: bool,
    ) -> (PlayerAction, bool) {
        let ctx = ui.ctx().clone();
        let p = ui.painter_at(rect);
        p.rect_filled(bar, 0.0, Color32::from_black_alpha(170));
        p.text(
            rect.min + vec2(32.0, 24.0),
            Align2::LEFT_TOP,
            &self.title,
            FontId::proportional(26.0),
            theme::TEXT,
        );
        let sub = [self.subtitle.clone(), self.stream_note.clone()]
            .into_iter()
            .filter(|s| !s.is_empty())
            .collect::<Vec<_>>()
            .join("  ·  ");
        p.text(
            rect.min + vec2(32.0, 58.0),
            Align2::LEFT_TOP,
            sub,
            FontId::proportional(15.0),
            theme::TEXT_SECONDARY,
        );
        let track = Rect::from_min_max(
            pos2(bar.min.x + 32.0, bar.min.y + 22.0),
            pos2(bar.max.x - 32.0, bar.min.y + 30.0),
        );
        let dur = st.dur_ms.max(1) as f32;
        let over = pos.is_some_and(|q| track.expand2(vec2(0.0, 12.0)).contains(q));
        let mut used = false;
        if let Some(q) = pos
            && ((pressed && over) || (down && self.scrub.is_some()))
        {
            self.scrub = Some(((q.x - track.min.x) / track.width()).clamp(0.0, 1.0));
            used = true;
        }
        let frac = self.scrub.unwrap_or(st.pos_ms as f32 / dur).clamp(0.0, 1.0);
        if released && let Some(f) = self.scrub.take() {
            self.seek_to((f * dur) as i64);
            used = true;
        }
        p.rect_filled(track, theme::RADIUS, Color32::from_white_alpha(60));
        p.rect_filled(
            Rect::from_min_size(track.min, vec2(track.width() * frac, track.height())),
            theme::RADIUS,
            theme::ACCENT,
        );
        for c in &self.chapters {
            let x = track.min.x + track.width() * (c.start_ms as f32 / dur);
            p.line_segment(
                [pos2(x, track.min.y), pos2(x, track.max.y)],
                Stroke::new(2.0, Color32::from_black_alpha(200)),
            );
        }
        for m in &self.markers {
            let r = Rect::from_min_max(
                pos2(
                    track.min.x + track.width() * (m.start_ms as f32 / dur),
                    track.max.y + 1.0,
                ),
                pos2(
                    track.min.x + track.width() * (m.end_ms as f32 / dur),
                    track.max.y + 3.0,
                ),
            );
            p.rect_filled(r, 0.0, theme::AMBER);
        }
        // Every other device in the room (Android: played = host white, clients lavender).
        if let Some(room) = &self.room {
            for (_, at, host) in &room.peers {
                let x = track.min.x + track.width() * (*at as f32 / dur).clamp(0.0, 1.0);
                let c = if *host { theme::TEXT } else { theme::ROOM_PEER };
                p.rect_filled(
                    Rect::from_center_size(pos2(x, track.center().y), vec2(4.0, 18.0)),
                    theme::RADIUS,
                    c,
                );
            }
        }
        p.circle_filled(
            pos2(track.min.x + track.width() * frac, track.center().y),
            9.0,
            theme::TEXT,
        );
        // Preview thumbnail while scrubbing or hovering the bar.
        let hover_frac = self.scrub.or_else(|| {
            pos.filter(|_| over)
                .map(|q| ((q.x - track.min.x) / track.width()).clamp(0.0, 1.0))
        });
        if let (Some(f), Some((data, bif))) = (hover_frac, &self.bif) {
            let at = (f * dur) as i64;
            let idx = match bif.times_ms.binary_search(&at) {
                Ok(i) => i,
                Err(0) => 0,
                Err(i) => i - 1,
            };
            if self.thumb.as_ref().map(|t| t.0) != Some(idx)
                && let Some(img) = bif
                    .image_for(data, at)
                    .and_then(|b| image::load_from_memory(b).ok())
            {
                let rgba = img.to_rgba8();
                let ci = egui::ColorImage::from_rgba_unmultiplied(
                    [rgba.width() as usize, rgba.height() as usize],
                    rgba.as_raw(),
                );
                self.thumb = Some((idx, ctx.load_texture("bif", ci, TextureOptions::LINEAR)));
            }
            if let Some((_, t)) = &self.thumb {
                let s = t.resolution_vec2() * (240.0 / t.resolution_vec2().x.max(1.0));
                let x = (track.min.x + track.width() * f - s.x / 2.0)
                    .clamp(rect.min.x, rect.max.x - s.x);
                let r = Rect::from_min_size(pos2(x, track.min.y - s.y - 16.0), s);
                p.image(
                    t.id(),
                    r,
                    Rect::from_min_max(pos2(0.0, 0.0), pos2(1.0, 1.0)),
                    Color32::WHITE,
                );
                p.text(
                    pos2(r.center().x, r.max.y + 2.0),
                    Align2::CENTER_TOP,
                    widgets::clock(at),
                    FontId::proportional(13.0),
                    theme::TEXT,
                );
            }
        }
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
        let mut action = PlayerAction::None;
        let labels: [(&str, u8); 8] = [
            ("-10s", 0),
            (if st.paused { "Play" } else { "Pause" }, 1),
            ("+30s", 2),
            ("Next", 5),
            ("Room", 7),
            ("Settings", 6),
            ("Full", 3),
            ("Stop", 4),
        ];
        let n = labels.len() as f32;
        let mut x = bar.center().x - (n * 92.0 - 12.0) / 2.0;
        for (label, k) in labels {
            let r = Rect::from_min_size(pos2(x, bar.min.y + 64.0), vec2(80.0, 44.0));
            x += 92.0;
            if (k == 5 && (self.next.is_none() || self.follower)) || (k == 7 && self.room.is_none())
            {
                continue;
            }
            let hot = pos.is_some_and(|q| r.contains(q));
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
                FontId::proportional(16.0),
                if hot {
                    theme::TEXT_ON_ACCENT
                } else {
                    theme::TEXT
                },
            );
            if clicked && hot {
                used = true;
                match k {
                    0 => self.seek_by(-(self.prefs.skip_back_sec as i64) * 1000),
                    1 => self.toggle_pause(),
                    2 => self.seek_by(self.prefs.skip_forward_sec as i64 * 1000),
                    3 => toggle_fullscreen(&ctx),
                    5 => {
                        action = self
                            .next
                            .as_ref()
                            .map(|n| PlayerAction::PlayNext(n.0.clone()))
                            .unwrap_or(PlayerAction::None)
                    }
                    6 => self.panel = !self.panel,
                    7 => self.room_panel = !self.room_panel,
                    _ => action = PlayerAction::Close,
                }
                self.poke();
            }
        }
        if pos.is_some_and(|q| bar.contains(q)) && clicked {
            used = true;
        }
        (action, used)
    }

    /// The room: status and other devices above the bar (Android `player_room_peers`), and with
    /// R / Room the panel with the roster, channel controls and chat. True when the click was taken.
    fn room_overlay(
        &mut self,
        ui: &mut egui::Ui,
        rect: Rect,
        bar: Rect,
        st: &PlayState,
        room: &RoomView,
        pos: Option<egui::Pos2>,
    ) -> bool {
        let p = ui.painter_at(rect);
        let drift = |at: i64| {
            let d = at - st.pos_ms;
            if d.abs() < 500 {
                "in step".to_string()
            } else if d.abs() < 60_000 {
                format!("{:+.1}s", d as f64 / 1000.0)
            } else {
                format!(
                    "{}{}",
                    if d > 0 { "+" } else { "-" },
                    widgets::clock(d.abs())
                )
            }
        };
        let mut lines: Vec<(String, Color32)> = Vec::new();
        if room.hosting {
            let key = room.key.clone().unwrap_or_default();
            lines.push(if room.live {
                (
                    format!("Live · Hosting {key} · You {}", widgets::clock(st.pos_ms)),
                    theme::GREEN,
                )
            } else {
                ("Reconnecting…".into(), theme::CORAL)
            });
        } else if let Some((name, _)) = &room.channel {
            lines.push((format!("Live · {}", widgets::plain(name)), theme::GREEN));
        } else if !room.live {
            lines.push(("Reconnecting…".into(), theme::CORAL));
        }
        for (name, at, host) in &room.peers {
            let who = if *host {
                format!("{name} (host)")
            } else {
                name.clone()
            };
            lines.push((
                format!("{who} · {} · {}", widgets::clock(*at), drift(*at)),
                if *host { theme::TEXT } else { theme::ROOM_PEER },
            ));
        }
        if !self.room_panel {
            for (i, (l, c)) in lines.iter().rev().enumerate() {
                p.text(
                    pos2(bar.min.x + 32.0, bar.min.y - 12.0 - i as f32 * 22.0),
                    Align2::LEFT_BOTTOM,
                    l,
                    FontId::proportional(15.0),
                    *c,
                );
            }
            return false;
        }
        let panel = Rect::from_min_max(
            pos2(rect.min.x, rect.min.y + 96.0),
            pos2(rect.min.x + 380.0, bar.min.y),
        );
        p.rect_filled(panel, 0.0, Color32::from_black_alpha(215));
        let mut taken = false;
        ui.scope_builder(egui::UiBuilder::new().max_rect(panel.shrink(16.0)), |ui| {
            let title = match (&room.channel, room.hosting) {
                (Some((name, _)), _) => widgets::plain(name),
                (None, true) => "Your room".into(),
                (None, false) => "Room".into(),
            };
            ui.label(egui::RichText::new(title).size(20.0).strong());
            if let Some(k) = &room.key {
                ui.label(egui::RichText::new(format!("Room code {k}")).color(theme::MUTED));
            }
            ui.add_space(6.0);
            for (l, c) in &lines {
                ui.label(egui::RichText::new(l).color(*c));
            }
            if room.peers.is_empty() && room.hosting {
                ui.label(egui::RichText::new("Nobody else is watching yet.").color(theme::MUTED));
            }
            if let Some((_, true)) = &room.channel {
                ui.add_space(6.0);
                ui.horizontal(|ui| {
                    for (label, act) in [("Pause", "pause"), ("Play", "play"), ("Skip", "skip")] {
                        if ui.button(label).clicked() {
                            self.room_acts.push(RoomAct::Channel(act));
                        }
                    }
                });
                ui.label(
                    egui::RichText::new("You can pause, play and skip this channel for everyone.")
                        .size(13.0)
                        .color(theme::MUTED),
                );
            }
            ui.add_space(10.0);
            ui.label(egui::RichText::new("Chat").strong());
            egui::ScrollArea::vertical()
                .max_height((ui.available_height() - 44.0).max(40.0))
                .stick_to_bottom(true)
                .show(ui, |ui| {
                    for c in &room.chat {
                        ui.label(c);
                    }
                });
            ui.horizontal(|ui| {
                let r = ui.add(
                    egui::TextEdit::singleline(&mut self.chat_input)
                        .hint_text("Say something")
                        .desired_width(250.0),
                );
                let enter = r.lost_focus() && ui.input(|i| i.key_pressed(Key::Enter));
                if (ui.button("Send").clicked() || enter) && !self.chat_input.trim().is_empty() {
                    self.room_acts
                        .push(RoomAct::Chat(std::mem::take(&mut self.chat_input)));
                    r.request_focus();
                }
            });
        });
        if pos.is_some_and(|q| panel.contains(q)) {
            taken = true;
        }
        taken
    }

    fn refresh_tracks(&mut self) {
        if self
            .tracks_at
            .is_some_and(|t| t.elapsed() < Duration::from_secs(1))
        {
            return;
        }
        self.tracks_at = Some(Instant::now());
        let n = self.mpv.get_i64("track-list/count").unwrap_or(0);
        self.tracks = (0..n)
            .filter_map(|i| {
                let g = |f: &str| self.mpv.get_string(&format!("track-list/{i}/{f}"));
                let kind = g("type")?;
                let id = self.mpv.get_i64(&format!("track-list/{i}/id"))?;
                let title = g("title").unwrap_or_default();
                let lang = g("lang").unwrap_or_default();
                let codec = g("codec").unwrap_or_default();
                let ch = self
                    .mpv
                    .get_i64(&format!("track-list/{i}/demux-channel-count"))
                    .map(|c| format!(" {c}ch"))
                    .unwrap_or_default();
                let label = match (title.is_empty(), lang.is_empty()) {
                    (false, _) => format!("{title} ({codec}{ch})"),
                    (true, false) => format!("{lang} ({codec}{ch})"),
                    _ => format!("Track {id} ({codec}{ch})"),
                };
                Some(Track {
                    id,
                    kind,
                    label,
                    selected: self
                        .mpv
                        .get_flag(&format!("track-list/{i}/selected"))
                        .unwrap_or(false),
                })
            })
            .collect();
    }

    /// The player settings side panel.
    fn settings_panel(&mut self, ui: &mut egui::Ui, r: Rect, st: &PlayState) -> PlayerAction {
        self.refresh_tracks();
        let mut action = PlayerAction::None;
        let before = self.prefs.clone();
        let mut restart = false;
        ui.painter().rect_filled(
            r,
            0.0,
            Color32::from_rgba_unmultiplied(0x11, 0x16, 0x20, 240),
        );
        ui.scope_builder(egui::UiBuilder::new().max_rect(r.shrink(16.0)), |ui| {
            egui::ScrollArea::vertical()
                .id_salt("player-panel")
                .show(ui, |ui| {
                    ui.label(RichText::new("Playback settings").size(22.0).strong());
                    let section = |ui: &mut egui::Ui, t: &str| {
                        ui.add_space(8.0);
                        ui.label(RichText::new(t).size(15.0).color(theme::MUTED));
                    };
                    section(ui, "Audio");
                    for t in self.tracks.clone().iter().filter(|t| t.kind == "audio") {
                        if widgets::chip(ui, &t.label, t.selected).clicked() {
                            let _ = self.mpv.set_property_string("aid", &t.id.to_string());
                            self.tracks_at = None;
                        }
                    }
                    section(ui, "Subtitles");
                    let subs: Vec<Track> = self
                        .tracks
                        .iter()
                        .filter(|t| t.kind == "sub")
                        .cloned()
                        .collect();
                    if widgets::chip(ui, "Off", !subs.iter().any(|t| t.selected)).clicked() {
                        let _ = self.mpv.set_property_string("sid", "no");
                        self.tracks_at = None;
                    }
                    for t in subs {
                        if widgets::chip(ui, &t.label, t.selected).clicked() {
                            let _ = self.mpv.set_property_string("sid", &t.id.to_string());
                            self.tracks_at = None;
                        }
                    }
                    section(ui, "Subtitle size and style");
                    ui.horizontal_wrapped(|ui| {
                        for (i, (l, _)) in SUBTITLE_SIZES.iter().enumerate() {
                            if widgets::chip(ui, l, self.prefs.subtitle_size == i as i32).clicked()
                            {
                                self.prefs.subtitle_size = i as i32;
                            }
                        }
                    });
                    ui.horizontal_wrapped(|ui| {
                        for (i, l) in SUBTITLE_STYLES.iter().enumerate() {
                            if widgets::chip(ui, l, self.prefs.subtitle_style == i as i32).clicked()
                            {
                                self.prefs.subtitle_style = i as i32;
                            }
                        }
                        for (i, (l, _)) in SUBTITLE_COLORS.iter().enumerate() {
                            if widgets::chip(ui, l, self.prefs.subtitle_color == i as i32).clicked()
                            {
                                self.prefs.subtitle_color = i as i32;
                            }
                        }
                    });
                    stepper(
                        ui,
                        "Subtitle sync",
                        &mut self.prefs.subtitle_delay_ms,
                        100,
                        10_000,
                        "ms",
                    );
                    section(ui, "Sound");
                    stepper(
                        ui,
                        "Audio sync",
                        &mut self.prefs.audio_delay_ms,
                        50,
                        500,
                        "ms",
                    );
                    let mut vol = st.volume as i32;
                    stepper(ui, "Volume", &mut vol, 5, 200, "%");
                    if vol != st.volume as i32 {
                        self.prefs.volume = vol.max(0);
                    }
                    ui.horizontal(|ui| {
                        ui.label("Vocal boost");
                        for (i, l) in VOCAL.iter().enumerate() {
                            if widgets::chip(ui, l, self.prefs.vocal_boost == i as i32).clicked() {
                                self.prefs.vocal_boost = i as i32;
                            }
                        }
                    });
                    if widgets::chip(ui, "Stereo downmix", self.prefs.stereo_downmix).clicked() {
                        self.prefs.stereo_downmix = !self.prefs.stereo_downmix;
                    }
                    if widgets::chip(
                        ui,
                        "Audio passthrough (receiver)",
                        self.prefs.audio_passthrough,
                    )
                    .clicked()
                    {
                        self.prefs.audio_passthrough = !self.prefs.audio_passthrough;
                        restart = true;
                    }
                    section(ui, "Picture");
                    ui.horizontal_wrapped(|ui| {
                        ui.label("Night mode");
                        for n in NIGHT {
                            let l = if n == 0 {
                                "Off".to_string()
                            } else {
                                format!("{n}%")
                            };
                            if widgets::chip(ui, &l, self.prefs.night_dim_percent == n).clicked() {
                                self.prefs.night_dim_percent = n;
                            }
                        }
                    });
                    if let Some(h) = &self.hdr_format
                        && widgets::chip(ui, &format!("HDR ({h})"), self.prefs.hdr_enabled)
                            .clicked()
                    {
                        self.prefs.hdr_enabled = !self.prefs.hdr_enabled;
                        restart = true;
                    }
                    if cfg!(windows)
                        && widgets::chip(
                            ui,
                            "HDR video output (experimental)",
                            !self.prefs.compatibility_video,
                        )
                        .clicked()
                    {
                        self.prefs.compatibility_video = !self.prefs.compatibility_video;
                        restart = true;
                    }
                    section(ui, "Quality");
                    ui.horizontal_wrapped(|ui| {
                        for q in quality::offered(self.source_tier) {
                            if widgets::chip(ui, q.label, self.prefs.quality_id == q.id)
                                .on_hover_text(q.note)
                                .clicked()
                                && self.prefs.quality_id != q.id
                            {
                                self.prefs.quality_id = q.id.to_string();
                                restart = true;
                            }
                        }
                    });
                    if !self.chapters.is_empty() {
                        section(ui, "Chapters");
                        for c in self.chapters.clone() {
                            let l = format!(
                                "{}  {}",
                                widgets::clock(c.start_ms),
                                c.title
                                    .clone()
                                    .unwrap_or_else(|| format!("Chapter {}", c.index))
                            );
                            if ui.add(egui::Button::new(l).fill(theme::SURFACE)).clicked() {
                                self.seek_to(c.start_ms);
                            }
                        }
                    }
                });
        });
        if self.prefs != before {
            apply_prefs(&self.mpv, &self.prefs, Some(&before));
            action = if restart {
                PlayerAction::Restart
            } else {
                PlayerAction::Prefs(self.prefs.clone())
            };
        }
        action
    }
}

fn stepper(ui: &mut egui::Ui, label: &str, v: &mut i32, step: i32, max: i32, unit: &str) {
    ui.horizontal(|ui| {
        ui.label(label);
        if widgets::chip(ui, "−", false).clicked() {
            *v = (*v - step).max(-max);
        }
        ui.label(RichText::new(format!("{v} {unit}")).strong());
        if widgets::chip(ui, "+", false).clicked() {
            *v = (*v + step).min(max);
        }
    });
}

fn toggle_fullscreen(ctx: &egui::Context) {
    let fs = ctx.input(|i| i.viewport().fullscreen.unwrap_or(false));
    // The main window goes fullscreen (the overlay follows it).
    ctx.send_viewport_cmd_to(
        egui::ViewportId::ROOT,
        egui::ViewportCommand::Fullscreen(!fs),
    );
}

/// Applies the viewer's player settings to mpv (only what changed when `before` is given).
fn apply_prefs(mpv: &Mpv, p: &PlayerPrefs, before: Option<&PlayerPrefs>) {
    let changed = |f: fn(&PlayerPrefs) -> String| before.is_none_or(|b| f(b) != f(p));
    if changed(|p| {
        format!(
            "{}{}{}",
            p.subtitle_size, p.subtitle_style, p.subtitle_color
        )
    }) {
        let scale = SUBTITLE_SIZES[p.subtitle_size.clamp(0, 4) as usize].1;
        let _ = mpv.set_property_string("sub-scale", &format!("{scale}"));
        let _ = mpv.set_property_string(
            "sub-color",
            SUBTITLE_COLORS[p.subtitle_color.clamp(0, 2) as usize].1,
        );
        let (border, back, shadow) = match p.subtitle_style {
            1 => ("0", "#C0000000", "0"),
            2 => ("1", "#00000000", "3"),
            _ => ("3", "#00000000", "0"),
        };
        let _ = mpv.set_property_string("sub-border-size", border);
        let _ = mpv.set_property_string("sub-back-color", back);
        let _ = mpv.set_property_string("sub-shadow-offset", shadow);
    }
    if changed(|p| p.subtitle_delay_ms.to_string()) {
        let _ = mpv.set_f64("sub-delay", p.subtitle_delay_ms as f64 / 1000.0);
    }
    if changed(|p| p.audio_delay_ms.to_string()) {
        let _ = mpv.set_f64("audio-delay", p.audio_delay_ms as f64 / 1000.0);
    }
    if changed(|p| p.volume.to_string()) {
        let _ = mpv.set_f64("volume", p.volume.clamp(0, 200) as f64);
    }
    if changed(|p| p.vocal_boost.to_string()) {
        // A speech-band lift (fixed filters, no compressor: it pumps).
        let af = match p.vocal_boost {
            1 => "lavfi=[equalizer=f=2200:t=q:w=1.2:g=4]",
            2 => "lavfi=[equalizer=f=2200:t=q:w=1.2:g=7,alimiter=limit=0.95]",
            _ => "",
        };
        let _ = mpv.set_property_string("af", af);
    }
    if changed(|p| p.stereo_downmix.to_string()) {
        let _ = mpv.set_property_string(
            "audio-channels",
            if p.stereo_downmix {
                "stereo"
            } else {
                "auto-safe"
            },
        );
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
        let Ok(mut s) = state.lock() else { return };
        match ev {
            Event::Shutdown => return,
            Event::FileLoaded => s.loaded = true,
            Event::EndFile {
                reason: EndReason::Error,
                error,
            } => s.error = Some(format!("Can't play this file (mpv error {error})")),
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
                ("volume", PropValue::Double(v)) => s.volume = v,
                ("mute", PropValue::Flag(b)) => s.muted = b,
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
        // The render context and the event thread go before mpv itself; the video window last.
        let win = match self.video.take() {
            Some(VideoOut::Window { win, .. }) => Some(win),
            Some(VideoOut::Soft { sw, .. }) => {
                drop(sw);
                None
            }
            None => None,
        };
        self.stop.store(true, Ordering::Release);
        self.mpv.wakeup();
        if let Some(t) = self.events.take() {
            let _ = t.join();
        }
        let _ = self.mpv.command(&["quit"]);
        drop(win);
    }
}

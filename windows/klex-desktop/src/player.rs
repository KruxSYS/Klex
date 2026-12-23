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
//! Keyboard: Space/K play-pause, ←/→ and J/L skip, ↑/↓ volume, M mute, F fullscreen, C subtitles
//! (Shift+C cycles), A audio, S skip a marker, N next, P previous, O settings, R room, ? shortcuts,
//! Home start, 0–9 a tenth, Esc back. The controls themselves are in `chrome.rs`.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

use egui::{Color32, Key, Rect, TextureHandle, TextureOptions, pos2};
use klex_core::model::{PlexChapter, PlexMarker};
use klex_core::playback::markers::{self, Bif};

pub mod chrome;

use crate::awake::Awake;
use crate::mpv::sw::SwVideo;
use crate::mpv::{EndReason, Event, Format, Mpv, MpvLib, PropValue};
use crate::wid::VideoWindow;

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
    /// Seconds without input before the controls fade.
    pub controls_hide_sec: i32,
    /// The time on the right: remaining (true) or the duration.
    pub show_remaining: bool,
    /// Other devices in a room on the time bar.
    pub show_room_timeline: bool,
    /// Settings › Picture fit: 0 Fit, 1 Zoom, 2 Stretch (saved).
    pub picture_fit: i32,
    /// The player's Aspect ratio: an index into `ASPECTS` (this title only, 0 = the file's own).
    pub aspect: usize,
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
pub const PICTURE_FITS: [(i32, &str); 3] = [(0, "Fit"), (1, "Zoom"), (2, "Stretch")];
/// (label, mpv `video-aspect-override`).
pub const ASPECTS: [(&str, &str); 6] = [
    ("Auto", "no"),
    ("16:9", "16:9"),
    ("4:3", "4:3"),
    ("1.85:1", "1.85:1"),
    ("2.35:1", "2.35:1"),
    ("21:9", "64:27"),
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
    /// How far ahead is buffered (mpv `demuxer-cache-time`), ms.
    pub cache_ms: i64,
}

impl PlayState {
    /// Something is playing (or opening, or buffering): the screen stays on. Paused, finished or
    /// failed, the computer may dim and sleep as usual.
    fn keeps_awake(&self) -> bool {
        !self.paused && !self.ended && self.error.is_none()
    }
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
    /// ⏮ / P: the previous episode.
    PlayPrev(String),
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
    /// The settings sheet (tabs) and its tab.
    sheet: bool,
    tab: chrome::Tab,
    /// The audio / subtitles quick menu (CC).
    quick: bool,
    /// The keyboard shortcuts overlay (?).
    shortcuts: bool,
    /// The centre flash: (glyph or text, is an icon, when).
    flash: Option<(String, bool, Instant)>,
    /// The previous episode, once found: (ratingKey, label).
    prev: Option<(String, String)>,
    /// The subtitle track C turns back on.
    last_sid: Option<i64>,
    vol_drag: bool,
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
            (8, "demuxer-cache-time", Format::Double),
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
            sheet: false,
            tab: chrome::Tab::Audio,
            quick: false,
            shortcuts: false,
            flash: None,
            prev: None,
            last_sid: None,
            vol_drag: false,
            tracks: vec![],
            tracks_at: None,
            auto_skip: None,
            dismissed_skip: None,
            up_next_dismissed: false,
            subs_lifted: None,
            room: None,
            follower: false,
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

    /// The previous episode (⏮), once the app has found it.
    pub fn set_prev(&mut self, prev: Option<(String, String)>) {
        self.prev = prev;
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
        self.flash(
            if paused {
                crate::ui::icons::PAUSE
            } else {
                crate::ui::icons::PLAY
            },
            true,
        );
    }

    /// The user's seek (a room hears about it).
    pub fn seek_to(&mut self, ms: i64) {
        self.remote_seek(ms);
        self.user.push(UserEvent::Seek(ms.max(0)));
    }

    pub fn seek_by(&mut self, ms: i64) {
        let secs = ms / 1000;
        self.flash(
            &if secs < 0 {
                format!("−{}", -secs)
            } else {
                format!("+{secs}")
            },
            false,
        );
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

    fn flash(&mut self, what: &str, icon: bool) {
        self.flash = Some((what.to_string(), icon, Instant::now()));
    }

    fn poke(&mut self) {
        self.last_move = Instant::now();
    }

    /// Draws the player in the available rect and handles its input.
    pub fn ui(&mut self, ui: &mut egui::Ui) -> PlayerAction {
        let ctx = ui.ctx().clone();
        if !self.sheet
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
                let (w, h) = soft_target(rect.width() * ppp, rect.height() * ppp);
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
        let shift = ctx.input(|i| i.modifiers.shift);
        let mut action = PlayerAction::None;
        let st = self.state();
        if ctx.text_edit_focused() {
            // Typing in the room chat: only Esc, which leaves the field.
            if pressed(Key::Escape) {
                ctx.memory_mut(|m| m.request_focus(egui::Id::NULL));
            }
            return action;
        }
        let any = ctx.input(|i| {
            i.events
                .iter()
                .any(|e| matches!(e, egui::Event::Key { pressed: true, .. }))
        });
        if any {
            self.poke();
        }
        if pressed(Key::Questionmark) || (shift && pressed(Key::Slash)) {
            self.shortcuts = !self.shortcuts;
        }
        if pressed(Key::R) && self.room.is_some() {
            let open = !(self.sheet && self.tab == chrome::Tab::Sync);
            self.sheet = open;
            self.tab = chrome::Tab::Sync;
        }
        if pressed(Key::Space) || pressed(Key::K) {
            self.toggle_pause();
        }
        if pressed(Key::ArrowLeft) || pressed(Key::J) {
            self.seek_by(-(self.prefs.skip_back_sec as i64) * 1000);
        }
        if pressed(Key::ArrowRight) || pressed(Key::L) {
            self.seek_by(self.prefs.skip_forward_sec as i64 * 1000);
        }
        if pressed(Key::ArrowUp) || pressed(Key::ArrowDown) {
            let v = (st.volume + if pressed(Key::ArrowUp) { 5.0 } else { -5.0 }).clamp(0.0, 200.0);
            let _ = self.mpv.set_f64("volume", v);
            self.prefs.volume = v as i32;
            self.flash(&format!("{} %", v as i32), false);
            action = PlayerAction::Prefs(self.prefs.clone());
        }
        if pressed(Key::M) {
            let _ = self.mpv.set_flag("mute", !st.muted);
            self.flash(
                if st.muted {
                    crate::ui::icons::VOLUME
                } else {
                    crate::ui::icons::MUTE
                },
                true,
            );
        }
        if pressed(Key::C) {
            if shift {
                let _ = self.mpv.command(&["cycle", "sid"]);
            } else {
                self.toggle_subtitles();
            }
            self.tracks_at = None;
        }
        if pressed(Key::A) {
            let _ = self.mpv.command(&["cycle", "aid"]);
            self.tracks_at = None;
        }
        if pressed(Key::O) {
            self.sheet = !self.sheet;
        }
        if pressed(Key::S)
            && let Some(p) =
                markers::skip_prompt(st.pos_ms, st.dur_ms, &self.markers, self.next.is_some())
        {
            self.seek_to(p.target_ms);
        }
        if pressed(Key::N)
            && !self.follower
            && let Some(n) = &self.next
        {
            action = PlayerAction::PlayNext(n.0.clone());
        }
        if pressed(Key::P)
            && !self.follower
            && let Some(n) = &self.prev
        {
            action = PlayerAction::PlayPrev(n.0.clone());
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
            if self.shortcuts {
                self.shortcuts = false;
            } else if self.quick {
                self.quick = false;
            } else if self.sheet {
                self.sheet = false;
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

    /// C: subtitles off, or back on (the last track shown, else the first).
    fn toggle_subtitles(&mut self) {
        self.refresh_tracks();
        if let Some(t) = self.tracks.iter().find(|t| t.kind == "sub" && t.selected) {
            self.last_sid = Some(t.id);
            let _ = self.mpv.set_property_string("sid", "no");
            self.flash(crate::ui::icons::CAPTIONS, true);
        } else if let Some(id) = self
            .last_sid
            .or_else(|| self.tracks.iter().find(|t| t.kind == "sub").map(|t| t.id))
        {
            let _ = self.mpv.set_property_string("sid", &id.to_string());
            self.flash(crate::ui::icons::CAPTIONS, true);
        }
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
}

/// The software path's frame size for a video area of `w`×`h` physical pixels: capped at
/// 1920×1080 worth of pixels, ✅ scaled as a whole so the frame keeps the area's shape (capping
/// each side on its own stretched the picture on ultrawide fullscreen, e.g. 3440×1440 → 1920×1080).
pub(crate) fn soft_target(w: f32, h: f32) -> (usize, usize) {
    if w < 2.0 || h < 2.0 {
        return (0, 0);
    }
    let k = (1920.0 / w).min(1080.0 / h).min(1.0);
    ((w * k) as usize, (h * k) as usize)
}

pub(crate) fn toggle_fullscreen(ctx: &egui::Context) {
    let fs = ctx.input(|i| i.viewport().fullscreen.unwrap_or(false));
    // The main window goes fullscreen (the overlay follows it).
    ctx.send_viewport_cmd_to(
        egui::ViewportId::ROOT,
        egui::ViewportCommand::Fullscreen(!fs),
    );
}

/// Applies the viewer's player settings to mpv (only what changed when `before` is given).
pub(crate) fn apply_prefs(mpv: &Mpv, p: &PlayerPrefs, before: Option<&PlayerPrefs>) {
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
    if changed(|p| p.picture_fit.to_string()) {
        // Fit: letterbox; Zoom: fill and crop (panscan); Stretch: ignore the shape.
        let (keep, panscan) = match p.picture_fit {
            1 => ("yes", 1.0),
            2 => ("no", 0.0),
            _ => ("yes", 0.0),
        };
        let _ = mpv.set_property_string("keepaspect", keep);
        let _ = mpv.set_f64("panscan", panscan);
    }
    if changed(|p| p.aspect.to_string()) {
        let a = ASPECTS[p.aspect.min(ASPECTS.len() - 1)].1;
        let _ = mpv.set_property_string("video-aspect-override", a);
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
    // Let go when this thread ends (Stop, the next item, quitting).
    let mut awake = Awake::default();
    while !stop.load(Ordering::Acquire) {
        awake.set(state.lock().is_ok_and(|s| s.keeps_awake()));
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
                ("demuxer-cache-time", PropValue::Double(v)) => s.cache_ms = (v * 1000.0) as i64,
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

#[cfg(test)]
mod tests {
    use super::{PlayState, soft_target};

    #[test]
    fn awake_only_while_playing() {
        let s = PlayState::default();
        assert!(s.keeps_awake(), "opening");
        let playing = PlayState { loaded: true, ..s };
        assert!(playing.keeps_awake());
        let with = |f: fn(&mut PlayState)| {
            let mut s = playing.clone();
            f(&mut s);
            s.keeps_awake()
        };
        assert!(with(|s| s.buffering = true));
        assert!(!with(|s| s.paused = true));
        assert!(!with(|s| s.ended = true));
        assert!(!with(|s| s.error = Some("no".into())));
    }

    #[test]
    fn soft_target_keeps_shape() {
        assert_eq!(soft_target(1280.0, 720.0), (1280, 720));
        let (w, h) = soft_target(3440.0, 1440.0);
        assert!(w <= 1920 && h <= 1080);
        assert!(((w as f32 / h as f32) - 3440.0 / 1440.0).abs() < 0.01);
        let (w, h) = soft_target(2560.0, 1080.0);
        assert!(((w as f32 / h as f32) - 2560.0 / 1080.0).abs() < 0.01);
        assert_eq!(soft_target(3840.0, 2160.0), (1920, 1080));
        assert_eq!(soft_target(0.0, 100.0), (0, 0));
    }
}

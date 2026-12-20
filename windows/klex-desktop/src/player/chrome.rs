//! Everything drawn over the video, in the main window (software video) and in the HDR overlay
//! viewport alike: scrims, the top bar, the scrubber (buffered range, chapters, markers, room
//! peers, BIF preview + time on hover), icon controls, volume, the CC quick menu, the tabbed
//! settings sheet (Audio · Subtitles · Video · Sync), Skip Intro / Up Next, the centre flash and
//! the shortcuts overlay. Controls fade after `controls_hide_sec` without input (3 s by default)
//! and stay while paused or while a menu is open.

use std::time::{Duration, Instant};

use egui::{
    Align2, Color32, CursorIcon, Id, Key, Rect, Response, RichText, Sense, Stroke, Ui, pos2, vec2,
};
use klex_core::playback::markers::{self, SkipPrompt};
use klex_core::playback::quality;

use super::{
    ASPECTS, NIGHT, PICTURE_FITS, PlayState, Player, PlayerAction, RoomAct, RoomView,
    SUBTITLE_COLORS, SUBTITLE_SIZES, SUBTITLE_STYLES, Track, VOCAL, apply_prefs, toggle_fullscreen,
};
use crate::theme;
use crate::ui::layout::{self, Dir};
use crate::ui::{buttons, feedback, icons, inputs, motion, text};
use crate::widgets;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Tab {
    Audio,
    Subtitles,
    Video,
    Sync,
}

/// A borderless icon button over the video.
fn vbtn(ui: &mut Ui, rect: Rect, id: Id, icon: &str, size: f32, on: bool, tip: &str) -> Response {
    let (r, lit) = buttons::hit(ui, rect, id);
    let p = ui.painter();
    p.rect_filled(rect, theme::RADIUS, theme::white_alpha(0.14 * lit));
    let c = if on {
        theme::ACCENT
    } else {
        theme::mix(theme::TEXT_SECONDARY, theme::FOCUS, lit)
    };
    p.text(
        rect.center(),
        Align2::CENTER_CENTER,
        icon,
        theme::icon(size),
        c,
    );
    r.on_hover_text(tip)
}

/// A selectable row in the sheet / quick menu: label, cyan bar + check when selected.
fn track_row(ui: &mut Ui, label: &str, selected: bool) -> Response {
    let (rect, resp) = ui.allocate_exact_size(vec2(ui.available_width(), 34.0), Sense::click());
    let lit = motion::fade(ui.ctx(), resp.id.with("lit"), resp.hovered(), theme::FAST);
    let p = ui.painter();
    p.rect_filled(rect, theme::RADIUS, theme::white_alpha(0.08 * lit));
    if selected {
        p.rect_filled(
            Rect::from_min_size(rect.min, vec2(2.0, rect.height())),
            0.0,
            theme::ACCENT,
        );
        p.text(
            pos2(rect.max.x - 12.0, rect.center().y),
            Align2::RIGHT_CENTER,
            icons::CHECK,
            theme::icon(15.0),
            theme::ACCENT,
        );
    }
    p.text(
        pos2(rect.min.x + 12.0, rect.center().y),
        Align2::LEFT_CENTER,
        widgets::elide(label, rect.width() - 44.0, 14.0),
        theme::strong_sized(14.0),
        if selected { theme::ACCENT } else { theme::TEXT },
    );
    resp.on_hover_cursor(CursorIcon::PointingHand)
}

/// A sheet row: title and description, the control under them (the sheet is narrow).
fn srow<R>(
    ui: &mut Ui,
    first: bool,
    title: &str,
    desc: &str,
    control: impl FnOnce(&mut Ui) -> R,
) -> R {
    if !first {
        let r = ui.max_rect();
        let y = ui.cursor().min.y;
        ui.painter().hline(r.min.x..=r.max.x, y, theme::HAIRLINE);
    }
    ui.add_space(theme::SP_2);
    ui.label(text::strong(title));
    if !desc.is_empty() {
        ui.label(text::meta(desc));
    }
    ui.add_space(theme::SP_1);
    let out = control(ui);
    ui.add_space(theme::SP_2);
    out
}

/// The room's status and other devices (Android `player_room_peers`).
fn room_lines(room: &RoomView, st: &PlayState) -> Vec<(String, Color32)> {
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
    lines
}

/// The playback mode badge in the top bar.
fn mode_badge(p: &Player) -> (&'static str, inputs::Tone) {
    if let Some(r) = &p.room {
        return if r.hosting {
            ("Room host", inputs::Tone::Green)
        } else {
            ("In room", inputs::Tone::Green)
        };
    }
    let n = p.stream_note.to_lowercase();
    if n.contains("direct") {
        ("Direct play", inputs::Tone::Outline)
    } else if n.contains("local") || n.contains("download") || n.contains("offline") {
        ("Local", inputs::Tone::Blue)
    } else if n.is_empty() {
        ("Playing", inputs::Tone::Outline)
    } else {
        ("Converting", inputs::Tone::Amber)
    }
}

impl Player {
    /// Everything drawn over the video. Returns what the app must do.
    pub(super) fn overlay(&mut self, ui: &mut Ui, rect: Rect, st: &PlayState) -> PlayerAction {
        let ctx = ui.ctx().clone();
        let p = ui.painter_at(rect);
        let mut action = PlayerAction::None;
        if self.prefs.night_dim_percent > 0 {
            p.rect_filled(
                rect,
                0.0,
                theme::black_alpha(self.prefs.night_dim_percent as f32 / 100.0),
            );
        }
        // Status in the centre.
        if let Some(e) = &st.error {
            p.text(
                rect.center() - vec2(0.0, 18.0),
                Align2::CENTER_CENTER,
                icons::ALERT,
                theme::icon(30.0),
                theme::CORAL,
            );
            p.text(
                rect.center() + vec2(0.0, 18.0),
                Align2::CENTER_CENTER,
                e,
                theme::strong_sized(17.0),
                theme::TEXT,
            );
        } else if !st.loaded || st.buffering {
            let t = ui.input(|i| i.time) as f32;
            let c = rect.center();
            let n = 24;
            let start = if motion::reduced() { 0.0 } else { t * 5.0 };
            let pts: Vec<_> = (0..=n)
                .map(|i| {
                    let a = start + i as f32 / n as f32 * std::f32::consts::PI * 1.4;
                    c + vec2(a.cos(), a.sin()) * 20.0
                })
                .collect();
            p.add(egui::Shape::line(pts, Stroke::new(3.0, theme::ACCENT)));
            if !st.loaded {
                p.text(
                    c + vec2(0.0, 44.0),
                    Align2::CENTER_CENTER,
                    "Loading…",
                    theme::body(),
                    theme::TEXT_SECONDARY,
                );
            }
            ctx.request_repaint_after(Duration::from_millis(33));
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
        let hide = Duration::from_secs(self.prefs.controls_hide_sec.clamp(1, 60) as u64);
        let menus = self.sheet || self.quick || self.shortcuts;
        let show = st.paused
            || !st.loaded
            || menus
            || self.scrub.is_some()
            || self.vol_drag
            || st.error.is_some()
            || self.last_move.elapsed() < hide;
        if show && !st.paused && !menus {
            // One wake-up at the hide time (no polling while the controls are up).
            ctx.request_repaint_after(
                hide.saturating_sub(self.last_move.elapsed()) + Duration::from_millis(30),
            );
        }
        let vis = motion::fade(&ctx, Id::unique("klex-player-controls"), show, theme::BASE);
        let compact = rect.width() < theme::COMPACT_W;
        let sheet_w = if compact { 340.0 } else { 400.0 };
        let sheet_t = motion::movement(
            &ctx,
            Id::unique("klex-player-sheet"),
            self.sheet && show,
            theme::BASE,
        );
        let right_edge = if self.sheet && show {
            rect.max.x - sheet_w
        } else {
            rect.max.x
        };
        let bar = Rect::from_min_max(
            pos2(rect.min.x, rect.max.y - 150.0),
            pos2(right_edge, rect.max.y),
        );
        // Subtitles sit above the control bar while it is up (Android updateSubtitlePosition), and
        // above the Skip button when that shows; the open sheet narrows the picture so neither
        // video nor subtitles run under it.
        let prompt = markers::skip_prompt(st.pos_ms, st.dur_ms, &self.markers, self.next.is_some())
            .filter(|sp| self.dismissed_skip != Some(sp.target_ms));
        let clear_px = if show { 150.0 } else { 0.0 } + if prompt.is_some() { 72.0 } else { 0.0 };
        let lift = (100.0 - clear_px / rect.height().max(1.0) * 100.0).round() as i64;
        let right = if self.sheet && show {
            (sheet_w / rect.width().max(1.0) * 1000.0).round() as i64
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
        let mut consumed = false;

        // Skip Intro / Credits (bottom right, above the bar), with the auto-skip countdown.
        let prompt_top = if show {
            bar.min.y + 8.0
        } else {
            rect.max.y - 24.0
        };
        let mut stack_top = prompt_top;
        match markers::skip_prompt(st.pos_ms, st.dur_ms, &self.markers, self.next.is_some()) {
            Some(sp) => {
                if self.dismissed_skip != Some(sp.target_ms) {
                    let (used, top) = self.skip_prompt(ui, right_edge, prompt_top, &sp);
                    consumed |= used;
                    stack_top = top;
                }
            }
            None => self.auto_skip = None,
        }
        // Up Next: a card with a countdown bar to the end.
        if let Some((key, label)) = self.next.clone()
            && st.dur_ms > 0
            && st.pos_ms >= markers::up_next_start(st.dur_ms, &self.markers)
            && !self.up_next_dismissed
            && !self.follower
        {
            let card = Rect::from_min_size(
                pos2(right_edge - 32.0 - 360.0, stack_top - 12.0 - 118.0),
                vec2(360.0, 118.0),
            );
            p.rect_filled(
                card,
                theme::RADIUS,
                theme::SURFACE_RAISED.gamma_multiply(0.96),
            );
            p.rect_stroke(
                card,
                theme::RADIUS,
                theme::HAIRLINE,
                egui::StrokeKind::Inside,
            );
            p.text(
                card.min + vec2(18.0, 16.0),
                Align2::LEFT_TOP,
                "UP NEXT",
                theme::label(),
                theme::ACCENT,
            );
            let left = ((st.dur_ms - st.pos_ms) / 1000).max(0);
            p.text(
                pos2(card.max.x - 18.0, card.min.y + 16.0),
                Align2::RIGHT_TOP,
                format!("{left}s"),
                theme::label(),
                theme::MUTED,
            );
            p.text(
                card.min + vec2(18.0, 36.0),
                Align2::LEFT_TOP,
                widgets::elide(&label, 320.0, 16.0),
                theme::strong_sized(16.0),
                theme::TEXT,
            );
            let total = (st.dur_ms - markers::up_next_start(st.dur_ms, &self.markers)).max(1);
            let frac = (st.dur_ms - st.pos_ms) as f32 / total as f32;
            feedback::progress_bar(
                &p,
                Rect::from_min_size(pos2(card.min.x, card.max.y - 3.0), vec2(card.width(), 3.0)),
                frac,
                theme::ACCENT,
            );
            ui.scope_builder(
                egui::UiBuilder::new().max_rect(Rect::from_min_size(
                    card.min + vec2(18.0, 64.0),
                    vec2(320.0, 32.0),
                )),
                |ui| {
                    ui.horizontal(|ui| {
                        if buttons::Btn::new(buttons::Kind::Primary, Some(icons::PLAY), "Play now")
                            .small()
                            .show(ui)
                            .clicked()
                        {
                            action = PlayerAction::PlayNext(key.clone());
                        }
                        if buttons::Btn::new(buttons::Kind::Ghost, None, "Hide")
                            .small()
                            .show(ui)
                            .clicked()
                        {
                            self.up_next_dismissed = true;
                        }
                    });
                },
            );
            if pos.is_some_and(|q| card.contains(q)) && clicked {
                consumed = true;
            }
        }

        // ✅ Open before the bar is drawn: the keyboard button in the bar opens the overlay on the
        // same click the overlay would otherwise take as "clicked outside", closing it at once.
        let shortcuts_was_open = self.shortcuts;
        if vis > 0.01 {
            let a = ui
                .scope(|ui| {
                    ui.multiply_opacity(vis);
                    self.chrome(
                        ui, rect, bar, st, pos, down, pressed, released, clicked, compact,
                    )
                })
                .inner;
            if a.0 != PlayerAction::None {
                action = a.0;
            }
            consumed |= a.1;
        } else {
            ctx.set_cursor_icon(CursorIcon::None);
        }
        // The sheet slides in from the right.
        if sheet_t > 0.001 {
            let sr = Rect::from_min_size(
                pos2(rect.max.x - sheet_w * sheet_t, rect.min.y),
                vec2(sheet_w, rect.height()),
            );
            let a = self.sheet_ui(ui, sr, st);
            if a != PlayerAction::None {
                action = a;
            }
            if pos.is_some_and(|q| sr.contains(q)) {
                consumed = true;
            }
        }
        if self.quick && show {
            consumed |= self.quick_menu(ui, rect, bar, pos, clicked);
        }
        if self.shortcuts {
            consumed |= shortcuts_overlay(
                ui,
                rect,
                &mut self.shortcuts,
                pos,
                clicked && shortcuts_was_open,
            );
        }
        // The centre flash (play / pause / seek / volume).
        if let Some((what, icon, at)) = self.flash.clone() {
            let secs = 0.6;
            let t = at.elapsed().as_secs_f32() / secs;
            if t >= 1.0 {
                self.flash = None;
            } else {
                ctx.request_repaint();
                let a = if t < 0.25 {
                    t / 0.25
                } else {
                    1.0 - (t - 0.25) / 0.75
                };
                let grow = if motion::reduced() {
                    1.0
                } else {
                    0.92 + 0.08 * t
                };
                let r = Rect::from_center_size(rect.center(), vec2(84.0, 84.0) * grow);
                p.rect_filled(r, theme::RADIUS, theme::black_alpha(0.55 * a));
                let font = if icon {
                    theme::icon(34.0)
                } else {
                    egui::FontId::new(22.0, theme::family(theme::F_MONO_BOLD))
                };
                p.text(
                    r.center(),
                    Align2::CENTER_CENTER,
                    what,
                    font,
                    theme::TEXT.gamma_multiply(a),
                );
            }
        }
        // A click on the picture toggles pause; a double-click toggles fullscreen.
        let on_picture = pos.is_some_and(|q| {
            rect.contains(q)
                && !(show && (q.y > bar.min.y || q.y < rect.min.y + 76.0))
                && q.x < right_edge
        });
        if dbl && on_picture && !consumed {
            toggle_fullscreen(&ctx);
        } else if clicked && on_picture && !consumed {
            if self.quick {
                self.quick = false;
            } else {
                self.toggle_pause();
            }
        }
        action
    }

    /// Skip Intro / Credits: a button at the bottom right whose bottom sits at `bottom`. Returns
    /// whether the click was used and the button's top.
    fn skip_prompt(
        &mut self,
        ui: &mut Ui,
        right_edge: f32,
        bottom: f32,
        sp: &SkipPrompt,
    ) -> (bool, f32) {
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
                ui.ctx().request_repaint_after(Duration::from_millis(200));
            }
        }
        let text = label.to_uppercase();
        let g = ui
            .painter()
            .layout_no_wrap(text, theme::button_font(false), theme::TEXT);
        let w = g.size().x + 64.0;
        let b = Rect::from_min_size(pos2(right_edge - 32.0 - w, bottom - 48.0), vec2(w, 48.0));
        let (r, lit) = buttons::hit(ui, b, Id::unique("klex-skip-prompt"));
        let p = ui.painter();
        p.rect_filled(
            b,
            theme::RADIUS,
            theme::mix(theme::black_alpha(0.62), theme::ACCENT, lit),
        );
        p.rect_stroke(
            b,
            theme::RADIUS,
            Stroke::new(1.0, theme::mix(theme::TEXT, theme::ACCENT, lit)),
            egui::StrokeKind::Inside,
        );
        let fg = theme::mix(theme::TEXT, theme::TEXT_ON_ACCENT, lit);
        p.galley(pos2(b.min.x + 20.0, b.center().y - g.size().y / 2.0), g, fg);
        p.text(
            pos2(b.max.x - 20.0, b.center().y),
            Align2::CENTER_CENTER,
            icons::SKIP_FORWARD,
            theme::icon(16.0),
            fg,
        );
        if r.clicked() {
            self.seek_to(sp.target_ms);
            self.dismissed_skip = Some(sp.target_ms);
            return (true, b.min.y);
        }
        (r.hovered(), b.min.y)
    }

    /// Scrims, top bar, scrubber and the control row. Returns the action and whether the click
    /// was used.
    #[allow(clippy::too_many_arguments)]
    fn chrome(
        &mut self,
        ui: &mut Ui,
        rect: Rect,
        bar: Rect,
        st: &PlayState,
        pos: Option<egui::Pos2>,
        down: bool,
        pressed: bool,
        released: bool,
        clicked: bool,
        compact: bool,
    ) -> (PlayerAction, bool) {
        let ctx = ui.ctx().clone();
        let mut action = PlayerAction::None;
        let mut used = false;
        let p = ui.painter_at(rect);
        // Scrims.
        layout::scrim(
            &p,
            Rect::from_min_max(rect.min, pos2(rect.max.x, rect.min.y + 150.0)),
            Dir::Down,
            theme::black_alpha(0.72),
            theme::black_alpha(0.0),
        );
        layout::scrim(
            &p,
            Rect::from_min_max(
                pos2(bar.min.x, rect.max.y - 220.0),
                pos2(bar.max.x, rect.max.y),
            ),
            Dir::Down,
            theme::black_alpha(0.0),
            theme::black_alpha(0.86),
        );
        // Top bar: back, title, subtitle, mode badge.
        let back = Rect::from_min_size(rect.min + vec2(20.0, 20.0), vec2(40.0, 40.0));
        if vbtn(
            ui,
            back,
            Id::unique("klex-pl-back"),
            icons::BACK,
            20.0,
            false,
            "Back (Esc)",
        )
        .clicked()
        {
            action = PlayerAction::Close;
            used = true;
        }
        let tx = back.max.x + 12.0;
        let title_w = bar.max.x - tx - 200.0;
        p.text(
            pos2(tx, rect.min.y + 22.0),
            Align2::LEFT_TOP,
            widgets::elide(&self.title, title_w, 20.0),
            theme::section(),
            theme::TEXT,
        );
        let sub = [self.subtitle.clone(), self.stream_note.clone()]
            .into_iter()
            .filter(|s| !s.is_empty())
            .collect::<Vec<_>>()
            .join("  ·  ");
        p.text(
            pos2(tx, rect.min.y + 48.0),
            Align2::LEFT_TOP,
            widgets::elide(&sub, title_w, 13.0),
            theme::meta(),
            theme::TEXT_SECONDARY,
        );
        let (mode, tone) = mode_badge(self);
        inputs::paint_badge(
            ui,
            &p,
            pos2(bar.max.x - 24.0, rect.min.y + 40.0),
            Align2::RIGHT_CENTER,
            mode,
            tone,
        );

        // Scrubber.
        let track_y = bar.max.y - 92.0;
        let track_full = Rect::from_min_max(
            pos2(bar.min.x + 32.0, track_y - 12.0),
            pos2(bar.max.x - 32.0, track_y + 12.0),
        );
        let over = pos.is_some_and(|q| track_full.contains(q));
        let grow = motion::fade(
            &ctx,
            Id::unique("klex-scrub-grow"),
            over || self.scrub.is_some(),
            theme::FAST,
        );
        let th = 5.0 + 4.0 * grow;
        let track = Rect::from_center_size(track_full.center(), vec2(track_full.width(), th));
        let dur = st.dur_ms.max(1) as f32;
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
        p.rect_filled(track, theme::RADIUS, theme::white_alpha(0.22));
        let buf = ((st.pos_ms + st.cache_ms.max(0)) as f32 / dur).clamp(frac, 1.0);
        p.rect_filled(
            Rect::from_min_max(
                pos2(track.min.x + track.width() * frac, track.min.y),
                pos2(track.min.x + track.width() * buf, track.max.y),
            ),
            theme::RADIUS,
            theme::white_alpha(0.38),
        );
        p.rect_filled(
            Rect::from_min_size(track.min, vec2(track.width() * frac, th)),
            theme::RADIUS,
            theme::ACCENT,
        );
        for c in &self.chapters {
            if c.start_ms <= 0 {
                continue;
            }
            let x = track.min.x + track.width() * (c.start_ms as f32 / dur);
            p.line_segment(
                [pos2(x, track.min.y), pos2(x, track.max.y)],
                Stroke::new(2.0, theme::black_alpha(0.85)),
            );
        }
        for m in &self.markers {
            let r = Rect::from_min_max(
                pos2(
                    track.min.x + track.width() * (m.start_ms as f32 / dur),
                    track.max.y + 2.0,
                ),
                pos2(
                    track.min.x + track.width() * (m.end_ms as f32 / dur),
                    track.max.y + 4.0,
                ),
            );
            p.rect_filled(r, 0.0, theme::AMBER);
        }
        // Every other device in the room (Android: played = host white, clients lavender).
        if self.prefs.show_room_timeline
            && let Some(room) = &self.room
        {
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
        let k = 12.0 + 4.0 * grow;
        p.rect_filled(
            Rect::from_center_size(
                pos2(track.min.x + track.width() * frac, track.center().y),
                vec2(k, k),
            ),
            theme::RADIUS,
            theme::FOCUS,
        );
        // Hover / scrub: time and the BIF preview above the bar.
        let hover_frac = self.scrub.or_else(|| {
            pos.filter(|_| over)
                .map(|q| ((q.x - track.min.x) / track.width()).clamp(0.0, 1.0))
        });
        if let Some(f) = hover_frac {
            let at = (f * dur) as i64;
            let mut thumb_size = vec2(0.0, 0.0);
            if let Some((data, bif)) = &self.bif {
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
                    self.thumb = Some((
                        idx,
                        ctx.load_texture("bif", ci, egui::TextureOptions::LINEAR),
                    ));
                }
                if let Some((_, t)) = &self.thumb {
                    thumb_size = t.resolution_vec2() * (240.0 / t.resolution_vec2().x.max(1.0));
                }
            }
            let bw = thumb_size.x.max(72.0);
            let x = (track.min.x + track.width() * f - bw / 2.0)
                .clamp(rect.min.x + 8.0, bar.max.x - bw - 8.0);
            let label_h = 26.0;
            let boxr = Rect::from_min_size(
                pos2(x, track.min.y - 14.0 - thumb_size.y - label_h),
                vec2(bw, thumb_size.y + label_h),
            );
            p.rect_filled(boxr.expand(2.0), theme::RADIUS, theme::SURFACE_RAISED);
            p.rect_stroke(
                boxr.expand(2.0),
                theme::RADIUS,
                theme::HAIRLINE,
                egui::StrokeKind::Inside,
            );
            if let Some((_, t)) = self.thumb.as_ref().filter(|_| thumb_size.y > 0.0) {
                p.image(
                    t.id(),
                    Rect::from_min_size(boxr.min, thumb_size),
                    Rect::from_min_max(pos2(0.0, 0.0), pos2(1.0, 1.0)),
                    Color32::WHITE,
                );
            }
            p.text(
                pos2(boxr.center().x, boxr.max.y - label_h / 2.0),
                Align2::CENTER_CENTER,
                widgets::clock(at),
                egui::FontId::new(13.0, theme::family(theme::F_MONO_BOLD)),
                theme::TEXT,
            );
        }
        // Times under the bar; the right one toggles remaining / duration.
        let pos_ms = (frac * dur) as i64;
        let mono = egui::FontId::new(13.0, egui::FontFamily::Monospace);
        p.text(
            pos2(track.min.x, track_y + 14.0),
            Align2::LEFT_TOP,
            widgets::clock(pos_ms),
            mono.clone(),
            theme::TEXT,
        );
        let right_text = if self.prefs.show_remaining {
            format!("-{}", widgets::clock(st.dur_ms - pos_ms))
        } else {
            widgets::clock(st.dur_ms)
        };
        let rt = Rect::from_min_size(pos2(track.max.x - 90.0, track_y + 10.0), vec2(90.0, 22.0));
        let (rr, lit) = buttons::hit(ui, rt, Id::unique("klex-time-toggle"));
        p.text(
            pos2(track.max.x, track_y + 14.0),
            Align2::RIGHT_TOP,
            right_text,
            mono,
            theme::mix(theme::TEXT, theme::ACCENT, lit),
        );
        if rr.on_hover_text("Remaining time / duration").clicked() {
            self.prefs.show_remaining = !self.prefs.show_remaining;
            action = PlayerAction::Prefs(self.prefs.clone());
            used = true;
        }

        // The control row.
        let cy = bar.max.y - 40.0;
        let sz = 40.0;
        let mut x = track.min.x - 8.0;
        let mut place = |w: f32| {
            let r = Rect::from_center_size(pos2(x + w / 2.0, cy), vec2(w, w));
            x += w + 6.0;
            r
        };
        if !self.follower
            && let Some((key, label)) = self.prev.clone()
        {
            let r = place(sz);
            if vbtn(
                ui,
                r,
                Id::unique("klex-pl-prev"),
                icons::STEP_BACK,
                20.0,
                false,
                &format!("Previous: {label} (P)"),
            )
            .clicked()
            {
                action = PlayerAction::PlayPrev(key);
                used = true;
            }
        }
        let r = place(sz);
        if vbtn(
            ui,
            r,
            Id::unique("klex-pl-rew"),
            icons::REWIND,
            24.0,
            false,
            &format!("Back {} s (←, J)", self.prefs.skip_back_sec),
        )
        .clicked()
        {
            self.seek_by(-(self.prefs.skip_back_sec as i64) * 1000);
            used = true;
        }
        p.text(
            r.center() + vec2(0.0, 1.0),
            Align2::CENTER_CENTER,
            self.prefs.skip_back_sec.to_string(),
            egui::FontId::new(8.5, theme::family(theme::F_MONO_BOLD)),
            theme::TEXT,
        );
        let r = place(52.0);
        let (pr, plit) = buttons::hit(ui, r, Id::unique("klex-pl-play"));
        ui.painter().rect_filled(
            r,
            theme::RADIUS,
            theme::mix(theme::white_alpha(0.12), theme::ACCENT, plit),
        );
        ui.painter().text(
            r.center() + vec2(if st.paused { 2.0 } else { 0.0 }, 0.0),
            Align2::CENTER_CENTER,
            if st.paused { icons::PLAY } else { icons::PAUSE },
            theme::icon(26.0),
            theme::mix(theme::TEXT, theme::TEXT_ON_ACCENT, plit),
        );
        if pr.on_hover_text("Play / pause (Space, K)").clicked() {
            self.toggle_pause();
            used = true;
        }
        let r = place(sz);
        if vbtn(
            ui,
            r,
            Id::unique("klex-pl-ffw"),
            icons::FORWARD,
            24.0,
            false,
            &format!("Forward {} s (→, L)", self.prefs.skip_forward_sec),
        )
        .clicked()
        {
            self.seek_by(self.prefs.skip_forward_sec as i64 * 1000);
            used = true;
        }
        p.text(
            r.center() + vec2(0.0, 1.0),
            Align2::CENTER_CENTER,
            self.prefs.skip_forward_sec.to_string(),
            egui::FontId::new(8.5, theme::family(theme::F_MONO_BOLD)),
            theme::TEXT,
        );
        if !self.follower
            && let Some((key, label)) = self.next.clone()
        {
            let r = place(sz);
            if vbtn(
                ui,
                r,
                Id::unique("klex-pl-next"),
                icons::STEP_FORWARD,
                20.0,
                false,
                &format!("Next: {label} (N)"),
            )
            .clicked()
            {
                action = PlayerAction::PlayNext(key);
                used = true;
            }
        }
        // Volume: the icon mutes; the slider shows on hover (always when there is room).
        let _ = place(4.0);
        let vr = place(sz);
        let vol_icon = if st.muted || st.volume <= 0.0 {
            icons::MUTE
        } else if st.volume < 50.0 {
            icons::VOLUME_LOW
        } else {
            icons::VOLUME
        };
        if vbtn(
            ui,
            vr,
            Id::unique("klex-pl-mute"),
            vol_icon,
            20.0,
            false,
            "Mute (M) · volume ↑/↓",
        )
        .clicked()
        {
            let _ = self.mpv.set_flag("mute", !st.muted);
            used = true;
        }
        let slider_zone =
            Rect::from_min_max(pos2(vr.min.x, vr.min.y), pos2(vr.max.x + 120.0, vr.max.y));
        let vol_open = motion::fade(
            &ctx,
            Id::unique("klex-vol-open"),
            !compact || self.vol_drag || pos.is_some_and(|q| slider_zone.contains(q)),
            theme::FAST,
        );
        if vol_open > 0.01 {
            let tr =
                Rect::from_min_size(pos2(vr.max.x + 6.0, cy - 2.0), vec2(100.0 * vol_open, 4.0));
            let hit = ui.interact(
                tr.expand2(vec2(4.0, 10.0)),
                Id::unique("klex-vol"),
                Sense::click_and_drag(),
            );
            if let Some(q) = hit.interact_pointer_pos()
                && (hit.dragged() || hit.clicked())
            {
                let v = (((q.x - tr.min.x) / 100.0).clamp(0.0, 1.0) * 200.0 / 5.0).round() * 5.0;
                let _ = self.mpv.set_f64("volume", v as f64);
                self.prefs.volume = v as i32;
                used = true;
            }
            self.vol_drag = hit.dragged();
            if hit.drag_stopped() || hit.clicked() {
                action = PlayerAction::Prefs(self.prefs.clone());
            }
            let f = (st.volume as f32 / 200.0).clamp(0.0, 1.0);
            let pp = ui.painter();
            pp.rect_filled(tr, theme::RADIUS, theme::white_alpha(0.25 * vol_open));
            pp.rect_filled(
                Rect::from_min_size(tr.min, vec2(tr.width() * f, 4.0)),
                theme::RADIUS,
                theme::ACCENT.gamma_multiply(vol_open),
            );
            // 100 % mark (the rest is boost).
            pp.vline(
                tr.min.x + tr.width() * 0.5,
                Rect::from_center_size(tr.center(), vec2(1.0, 10.0)).y_range(),
                Stroke::new(1.0, theme::white_alpha(0.5 * vol_open)),
            );
            if !compact || vol_open > 0.9 {
                pp.text(
                    pos2(tr.max.x + 10.0, cy),
                    Align2::LEFT_CENTER,
                    format!("{}%", st.volume as i32),
                    egui::FontId::new(12.0, egui::FontFamily::Monospace),
                    theme::TEXT_SECONDARY.gamma_multiply(vol_open),
                );
            }
        }
        // Right group (right to left): fullscreen, room, settings, CC.
        let mut rx = track.max.x + 8.0;
        let mut place_r = |w: f32| {
            let r = Rect::from_center_size(pos2(rx - w / 2.0, cy), vec2(w, w));
            rx -= w + 6.0;
            r
        };
        let fs = ctx.input(|i| i.viewport().fullscreen.unwrap_or(false));
        if vbtn(
            ui,
            place_r(sz),
            Id::unique("klex-pl-fs"),
            if fs { icons::MINIMIZE } else { icons::MAXIMIZE },
            20.0,
            false,
            "Fullscreen (F, double-click)",
        )
        .clicked()
        {
            toggle_fullscreen(&ctx);
            used = true;
        }
        if self.room.is_some()
            && vbtn(
                ui,
                place_r(sz),
                Id::unique("klex-pl-room"),
                icons::USERS,
                20.0,
                self.sheet && self.tab == Tab::Sync,
                "Watch party (R)",
            )
            .clicked()
        {
            let open = !(self.sheet && self.tab == Tab::Sync);
            self.sheet = open;
            self.tab = Tab::Sync;
            used = true;
        }
        if vbtn(
            ui,
            place_r(sz),
            Id::unique("klex-pl-settings"),
            icons::SETTINGS,
            20.0,
            self.sheet && self.tab != Tab::Sync,
            "Settings (O)",
        )
        .clicked()
        {
            if self.sheet && self.tab == Tab::Sync {
                self.tab = Tab::Audio;
            } else {
                self.sheet = !self.sheet;
            }
            self.quick = false;
            used = true;
        }
        let cc = place_r(sz);
        let subs_on = self.tracks.iter().any(|t| t.kind == "sub" && t.selected);
        if vbtn(
            ui,
            cc,
            Id::unique("klex-pl-cc"),
            icons::CAPTIONS,
            20.0,
            subs_on || self.quick,
            "Audio & subtitles (C)",
        )
        .clicked()
        {
            self.quick = !self.quick;
            self.refresh_tracks();
            used = true;
        }
        if vbtn(
            ui,
            place_r(sz),
            Id::unique("klex-pl-help"),
            icons::KEYBOARD,
            18.0,
            self.shortcuts,
            "Keyboard shortcuts (?)",
        )
        .clicked()
        {
            self.shortcuts = !self.shortcuts;
            used = true;
        }
        // Room status lines above the bar (when the sheet doesn't show them).
        if let Some(room) = self.room.clone()
            && !self.sheet
        {
            for (i, (l, c)) in room_lines(&room, st).iter().rev().enumerate() {
                p.text(
                    pos2(bar.min.x + 32.0, track_y - 26.0 - i as f32 * 20.0),
                    Align2::LEFT_BOTTOM,
                    l,
                    egui::FontId::new(12.0, egui::FontFamily::Monospace),
                    *c,
                );
            }
        }
        if pos.is_some_and(|q| bar.contains(q) || q.y < rect.min.y + 76.0) && clicked {
            used = true;
        }
        (action, used)
    }

    /// The CC quick menu: audio tracks and subtitles side by side, above the button row.
    fn quick_menu(
        &mut self,
        ui: &mut Ui,
        rect: Rect,
        bar: Rect,
        pos: Option<egui::Pos2>,
        clicked: bool,
    ) -> bool {
        self.refresh_tracks();
        let w = 460.0_f32.min(rect.width() - 64.0);
        let audio: Vec<Track> = self
            .tracks
            .iter()
            .filter(|t| t.kind == "audio")
            .cloned()
            .collect();
        let subs: Vec<Track> = self
            .tracks
            .iter()
            .filter(|t| t.kind == "sub")
            .cloned()
            .collect();
        let rows = audio.len().max(subs.len() + 1).min(7) as f32;
        let h = 96.0 + rows * 36.0 + 44.0;
        let r = Rect::from_min_size(pos2(bar.max.x - 32.0 - w, bar.max.y - 72.0 - h), vec2(w, h));
        let p = ui.painter_at(rect);
        p.rect_filled(r, theme::RADIUS, theme::SURFACE_RAISED.gamma_multiply(0.97));
        p.rect_stroke(r, theme::RADIUS, theme::HAIRLINE, egui::StrokeKind::Inside);
        ui.scope_builder(egui::UiBuilder::new().max_rect(r.shrink(14.0)), |ui| {
            ui.columns(2, |cols| {
                cols[0].label(text::label("Audio"));
                cols[0].add_space(theme::SP_1);
                egui::ScrollArea::vertical()
                    .id_salt("quick-audio")
                    .max_height(rows * 36.0)
                    .show(&mut cols[0], |ui| {
                        for t in &audio {
                            if track_row(ui, &t.label, t.selected).clicked() {
                                let _ = self.mpv.set_property_string("aid", &t.id.to_string());
                                self.tracks_at = None;
                            }
                        }
                    });
                cols[1].label(text::label("Subtitles"));
                cols[1].add_space(theme::SP_1);
                egui::ScrollArea::vertical()
                    .id_salt("quick-subs")
                    .max_height(rows * 36.0)
                    .show(&mut cols[1], |ui| {
                        if track_row(ui, "Off", !subs.iter().any(|t| t.selected)).clicked() {
                            if let Some(t) = subs.iter().find(|t| t.selected) {
                                self.last_sid = Some(t.id);
                            }
                            let _ = self.mpv.set_property_string("sid", "no");
                            self.tracks_at = None;
                        }
                        for t in &subs {
                            if track_row(ui, &t.label, t.selected).clicked() {
                                let _ = self.mpv.set_property_string("sid", &t.id.to_string());
                                self.tracks_at = None;
                            }
                        }
                    });
            });
            ui.add_space(theme::SP_2);
            if buttons::Btn::new(buttons::Kind::Ghost, Some(icons::SLIDERS), "More settings")
                .small()
                .show(ui)
                .clicked()
            {
                self.quick = false;
                self.sheet = true;
                self.tab = Tab::Subtitles;
            }
        });
        let inside = pos.is_some_and(|q| r.contains(q));
        if clicked && !inside && pos.is_some_and(|q| q.y < bar.min.y) {
            self.quick = false;
        }
        inside
    }

    /// The settings sheet: Audio · Subtitles · Video · Sync.
    fn sheet_ui(&mut self, ui: &mut Ui, r: Rect, st: &PlayState) -> PlayerAction {
        self.refresh_tracks();
        let mut action = PlayerAction::None;
        let before = self.prefs.clone();
        let mut restart = false;
        let p = ui.painter_at(r);
        p.rect_filled(r, 0.0, theme::SURFACE.gamma_multiply(0.97));
        p.vline(r.min.x, r.y_range(), theme::HAIRLINE);
        ui.scope_builder(
            egui::UiBuilder::new().max_rect(r.shrink2(vec2(20.0, 20.0))),
            |ui| {
                egui::Sides::new().show(
                    ui,
                    |ui| {
                        ui.label(text::label("Playback"));
                    },
                    |ui| {
                        if buttons::icon_button(ui, icons::CLOSE, "Close (Esc)").clicked() {
                            self.sheet = false;
                        }
                    },
                );
                let mut tab = self.tab;
                let mut tabs = vec![
                    (Tab::Audio, "Audio"),
                    (Tab::Subtitles, "Subtitles"),
                    (Tab::Video, "Video"),
                ];
                if self.room.is_some() {
                    tabs.push((Tab::Sync, "Sync"));
                }
                if tab == Tab::Sync && self.room.is_none() {
                    tab = Tab::Audio;
                }
                inputs::segmented(ui, &mut tab, &tabs);
                self.tab = tab;
                ui.add_space(theme::SP_3);
                let row_w = ui.available_width();
                let ctl_w = (row_w - 24.0).min(300.0);
                egui::ScrollArea::vertical()
                    .id_salt("player-sheet")
                    .show(ui, |ui| {
                        ui.set_width(row_w);
                        ui.spacing_mut().item_spacing.y = 2.0;
                        match self.tab {
                            Tab::Audio => {
                                ui.label(text::label_colored("Audio track", theme::MUTED));
                                for t in self.tracks.clone().iter().filter(|t| t.kind == "audio") {
                                    if track_row(ui, &t.label, t.selected).clicked() {
                                        let _ =
                                            self.mpv.set_property_string("aid", &t.id.to_string());
                                        self.tracks_at = None;
                                    }
                                }
                                ui.add_space(theme::SP_3);
                                srow(ui, true, "Audio sync", "Earlier (−) or later (+)", |ui| {
                                    inputs::slider(
                                        ui,
                                        &mut self.prefs.audio_delay_ms,
                                        -500..=500,
                                        50,
                                        "ms",
                                        ctl_w - 80.0,
                                    )
                                });
                                let mut vol = st.volume as i32;
                                srow(
                                    ui,
                                    false,
                                    "Volume",
                                    "Above 100 % boosts quiet titles",
                                    |ui| {
                                        inputs::slider(ui, &mut vol, 0..=200, 5, "%", ctl_w - 80.0)
                                    },
                                );
                                if vol != st.volume as i32 {
                                    self.prefs.volume = vol.max(0);
                                }
                                let mut vb = self.prefs.vocal_boost;
                                srow(ui, false, "Vocal boost", "Clearer dialogue", |ui| {
                                    inputs::segmented(
                                        ui,
                                        &mut vb,
                                        &[(0, VOCAL[0]), (1, VOCAL[1]), (2, VOCAL[2])],
                                    )
                                });
                                self.prefs.vocal_boost = vb;
                                srow(
                                    ui,
                                    false,
                                    "Stereo downmix",
                                    "Fold surround into two speakers",
                                    |ui| inputs::toggle(ui, &mut self.prefs.stereo_downmix),
                                );
                                let mut pt = self.prefs.audio_passthrough;
                                srow(
                                    ui,
                                    false,
                                    "Passthrough",
                                    "Bitstream to a receiver (restarts)",
                                    |ui| {
                                        if inputs::toggle(ui, &mut pt).changed() {
                                            restart = true;
                                        }
                                    },
                                );
                                self.prefs.audio_passthrough = pt;
                            }
                            Tab::Subtitles => {
                                ui.label(text::label_colored("Subtitles", theme::MUTED));
                                let subs: Vec<Track> = self
                                    .tracks
                                    .iter()
                                    .filter(|t| t.kind == "sub")
                                    .cloned()
                                    .collect();
                                if track_row(ui, "Off", !subs.iter().any(|t| t.selected)).clicked()
                                {
                                    let _ = self.mpv.set_property_string("sid", "no");
                                    self.tracks_at = None;
                                }
                                for t in subs {
                                    if track_row(ui, &t.label, t.selected).clicked() {
                                        let _ =
                                            self.mpv.set_property_string("sid", &t.id.to_string());
                                        self.tracks_at = None;
                                    }
                                }
                                ui.add_space(theme::SP_3);
                                let sizes: Vec<String> =
                                    SUBTITLE_SIZES.iter().map(|(l, _)| l.to_string()).collect();
                                srow(ui, true, "Size", "", |ui| {
                                    if let Some(i) = inputs::select(
                                        ui,
                                        "sheet-sub-size",
                                        &sizes,
                                        Some(self.prefs.subtitle_size.clamp(0, 4) as usize),
                                        "Size",
                                        ctl_w,
                                    ) {
                                        self.prefs.subtitle_size = i as i32;
                                    }
                                });
                                let mut style = self.prefs.subtitle_style;
                                srow(ui, false, "Style", "", |ui| {
                                    inputs::segmented(
                                        ui,
                                        &mut style,
                                        &[
                                            (0, SUBTITLE_STYLES[0]),
                                            (1, SUBTITLE_STYLES[1]),
                                            (2, SUBTITLE_STYLES[2]),
                                        ],
                                    )
                                });
                                self.prefs.subtitle_style = style;
                                let mut col = self.prefs.subtitle_color;
                                srow(ui, false, "Colour", "", |ui| {
                                    inputs::segmented(
                                        ui,
                                        &mut col,
                                        &[
                                            (0, SUBTITLE_COLORS[0].0),
                                            (1, SUBTITLE_COLORS[1].0),
                                            (2, SUBTITLE_COLORS[2].0),
                                        ],
                                    )
                                });
                                self.prefs.subtitle_color = col;
                                srow(
                                    ui,
                                    false,
                                    "Subtitle sync",
                                    "Earlier (−) or later (+)",
                                    |ui| {
                                        inputs::slider(
                                            ui,
                                            &mut self.prefs.subtitle_delay_ms,
                                            -10_000..=10_000,
                                            100,
                                            "ms",
                                            ctl_w - 80.0,
                                        )
                                    },
                                );
                            }
                            Tab::Video => {
                                let offered: Vec<_> =
                                    quality::offered(self.source_tier).into_iter().collect();
                                let labels: Vec<String> =
                                    offered.iter().map(|q| q.label.to_string()).collect();
                                let cur =
                                    offered.iter().position(|q| q.id == self.prefs.quality_id);
                                srow(ui, true, "Quality", "Restarts the stream", |ui| {
                                    if let Some(i) = inputs::select(
                                        ui,
                                        "sheet-quality",
                                        &labels,
                                        cur,
                                        "Quality",
                                        ctl_w,
                                    ) && self.prefs.quality_id != offered[i].id
                                    {
                                        self.prefs.quality_id = offered[i].id.to_string();
                                        restart = true;
                                    }
                                });
                                let mut fit = self.prefs.picture_fit.clamp(0, 2);
                                srow(ui, false, "Picture fit", "Zoom fills the screen", |ui| {
                                    inputs::segmented(ui, &mut fit, &PICTURE_FITS)
                                });
                                self.prefs.picture_fit = fit;
                                let aspects: Vec<String> =
                                    ASPECTS.iter().map(|a| a.0.to_string()).collect();
                                srow(ui, false, "Aspect ratio", "This title only", |ui| {
                                    if let Some(i) = inputs::select(
                                        ui,
                                        "sheet-aspect",
                                        &aspects,
                                        Some(self.prefs.aspect.min(ASPECTS.len() - 1)),
                                        "Aspect ratio",
                                        ctl_w,
                                    ) {
                                        self.prefs.aspect = i;
                                    }
                                });
                                if let Some(h) = self.hdr_format.clone() {
                                    let mut hdr = self.prefs.hdr_enabled;
                                    srow(
                                        ui,
                                        false,
                                        &format!("HDR ({h})"),
                                        "Off converts to SDR (restarts)",
                                        |ui| {
                                            if inputs::toggle(ui, &mut hdr).changed() {
                                                restart = true;
                                            }
                                        },
                                    );
                                    self.prefs.hdr_enabled = hdr;
                                }
                                if cfg!(windows) {
                                    let mut out = !self.prefs.compatibility_video;
                                    srow(
                                        ui,
                                        false,
                                        "HDR video output",
                                        "Experimental (restarts)",
                                        |ui| {
                                            if inputs::toggle(ui, &mut out).changed() {
                                                restart = true;
                                            }
                                        },
                                    );
                                    self.prefs.compatibility_video = !out;
                                }
                                let mut night = self.prefs.night_dim_percent;
                                let opts: Vec<(i32, String)> = NIGHT
                                    .iter()
                                    .map(|n| {
                                        (
                                            *n,
                                            if *n == 0 {
                                                "Off".to_string()
                                            } else {
                                                format!("{n}%")
                                            },
                                        )
                                    })
                                    .collect();
                                let opts_ref: Vec<(i32, &str)> =
                                    opts.iter().map(|(n, l)| (*n, l.as_str())).collect();
                                srow(ui, false, "Night mode", "Dims the picture", |ui| {
                                    inputs::segmented(ui, &mut night, &opts_ref)
                                });
                                self.prefs.night_dim_percent = night;
                                if !self.stream_note.is_empty() {
                                    ui.add_space(theme::SP_2);
                                    ui.label(text::label_colored("Stream", theme::MUTED));
                                    ui.label(text::meta(&self.stream_note));
                                }
                                if !self.chapters.is_empty() {
                                    ui.add_space(theme::SP_3);
                                    ui.label(text::label_colored("Chapters", theme::MUTED));
                                    for c in self.chapters.clone() {
                                        let l = format!(
                                            "{}   {}",
                                            widgets::clock(c.start_ms),
                                            c.title
                                                .clone()
                                                .unwrap_or_else(|| format!("Chapter {}", c.index))
                                        );
                                        let on = st.pos_ms >= c.start_ms
                                            && c.end_ms.is_none_or(|e| st.pos_ms < e);
                                        if track_row(ui, &l, on).clicked() {
                                            self.seek_to(c.start_ms);
                                        }
                                    }
                                }
                            }
                            Tab::Sync => self.sync_tab(ui, st),
                        }
                    });
            },
        );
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

    /// The watch party: code, devices with drift, live channel controls and chat.
    fn sync_tab(&mut self, ui: &mut Ui, st: &PlayState) {
        let Some(room) = self.room.clone() else {
            ui.label(text::meta("Not in a watch party."));
            return;
        };
        let title = match (&room.channel, room.hosting) {
            (Some((name, _)), _) => widgets::plain(name),
            (None, true) => "Your room".into(),
            (None, false) => "Room".into(),
        };
        ui.label(text::section(&title));
        if let Some(k) = &room.key {
            ui.horizontal(|ui| {
                ui.label(text::label_colored("Room code", theme::MUTED));
                ui.label(
                    RichText::new(k)
                        .font(egui::FontId::new(16.0, theme::family(theme::F_MONO_BOLD)))
                        .color(theme::ACCENT),
                );
            });
        }
        ui.add_space(theme::SP_2);
        for (l, c) in room_lines(&room, st) {
            ui.label(
                RichText::new(l)
                    .font(egui::FontId::new(12.5, egui::FontFamily::Monospace))
                    .color(c),
            );
        }
        if room.peers.is_empty() && room.hosting {
            ui.label(text::meta("Nobody else is watching yet."));
        }
        if let Some((_, true)) = &room.channel {
            ui.add_space(theme::SP_2);
            ui.horizontal(|ui| {
                for (icon, label, act) in [
                    (icons::PAUSE, "Pause", "pause"),
                    (icons::PLAY, "Play", "play"),
                    (icons::SKIP_FORWARD, "Skip", "skip"),
                ] {
                    if buttons::Btn::new(buttons::Kind::Secondary, Some(icon), label)
                        .small()
                        .show(ui)
                        .clicked()
                    {
                        self.room_acts.push(RoomAct::Channel(act));
                    }
                }
            });
            ui.label(text::meta(
                "You can pause, play and skip this channel for everyone.",
            ));
        }
        ui.add_space(theme::SP_3);
        ui.label(text::label_colored("Chat", theme::MUTED));
        egui::ScrollArea::vertical()
            .id_salt("room-chat")
            .max_height((ui.available_height() - 56.0).max(80.0))
            .stick_to_bottom(true)
            .show(ui, |ui| {
                for c in &room.chat {
                    ui.add(egui::Label::new(text::body(c)).wrap());
                }
            });
        ui.horizontal(|ui| {
            let w = ui.available_width() - 52.0;
            let r = inputs::text_field(ui, &mut self.chat_input, "Say something", w);
            let enter = r.lost_focus() && ui.input(|i| i.key_pressed(Key::Enter));
            if (buttons::icon_button(ui, icons::SEND, "Send").clicked() || enter)
                && !self.chat_input.trim().is_empty()
            {
                self.room_acts
                    .push(RoomAct::Chat(std::mem::take(&mut self.chat_input)));
                r.request_focus();
            }
        });
    }
}

/// Every keyboard shortcut, as the `?` overlay lists them.
pub const SHORTCUTS: &[(&str, &str)] = &[
    ("Space / K", "Play / pause"),
    ("← / J", "Skip back"),
    ("→ / L", "Skip forward"),
    ("↑ / ↓", "Volume"),
    ("M", "Mute"),
    ("F / double-click", "Fullscreen"),
    ("C", "Subtitles on / off"),
    ("Shift+C", "Next subtitle track"),
    ("A", "Next audio track"),
    ("S", "Skip intro / credits"),
    ("N / P", "Next / previous episode"),
    ("O", "Playback settings"),
    ("R", "Watch party"),
    ("0 – 9", "Jump to 0 – 90 %"),
    ("Home", "Back to the start"),
    ("Esc", "Close menu / leave fullscreen / stop"),
    ("?", "This list"),
];

/// The shortcuts overlay. Returns true when it took the click.
fn shortcuts_overlay(
    ui: &mut Ui,
    rect: Rect,
    open: &mut bool,
    pos: Option<egui::Pos2>,
    clicked: bool,
) -> bool {
    let p = ui.painter_at(rect);
    p.rect_filled(rect, 0.0, theme::black_alpha(0.55));
    let w = 560.0_f32.min(rect.width() - 48.0);
    let rows = SHORTCUTS.len().div_ceil(2) as f32;
    let h = 96.0 + rows * 34.0;
    let card = Rect::from_center_size(rect.center(), vec2(w, h));
    p.rect_filled(card, theme::RADIUS, theme::SURFACE_RAISED);
    p.rect_stroke(
        card,
        theme::RADIUS,
        theme::HAIRLINE,
        egui::StrokeKind::Inside,
    );
    p.text(
        card.min + vec2(24.0, 22.0),
        Align2::LEFT_TOP,
        "KEYBOARD",
        theme::label(),
        theme::ACCENT,
    );
    p.text(
        card.min + vec2(24.0, 38.0),
        Align2::LEFT_TOP,
        "Shortcuts",
        theme::section(),
        theme::TEXT,
    );
    let col_w = (w - 48.0) / 2.0;
    for (i, (k, what)) in SHORTCUTS.iter().enumerate() {
        let col = (i as f32 / rows).floor();
        let row = i as f32 % rows;
        let at = card.min + vec2(24.0 + col * col_w, 80.0 + row * 34.0);
        let g = p.layout_no_wrap(
            k.to_string(),
            egui::FontId::new(11.5, theme::family(theme::F_MONO_BOLD)),
            theme::TEXT,
        );
        let cap = Rect::from_min_size(at, vec2(g.size().x + 14.0, 22.0));
        p.rect_filled(cap, theme::RADIUS, theme::STROKE);
        p.galley(
            pos2(cap.min.x + 7.0, cap.center().y - g.size().y / 2.0),
            g,
            theme::TEXT,
        );
        p.text(
            pos2(cap.max.x + 10.0, cap.center().y),
            Align2::LEFT_CENTER,
            *what,
            theme::meta(),
            theme::TEXT_SECONDARY,
        );
    }
    if clicked && !pos.is_some_and(|q| card.contains(q)) {
        *open = false;
    }
    true
}

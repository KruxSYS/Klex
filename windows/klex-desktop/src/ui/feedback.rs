//! Feedback: empty / loading / error / offline states with Retry, skeleton placeholders, toasts,
//! modal dialogs and progress bars.

use std::time::{Duration, Instant};

use egui::{Align2, Context, Id, Painter, Rect, RichText, Ui, pos2, vec2};

use crate::theme;
use crate::ui::layout::{self, Dir};
use crate::ui::{buttons, icons, motion, text};

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum StateKind {
    Loading,
    Empty,
    Error,
    Offline,
}

/// A centred state block: icon, title, message, optional action button. Returns true when the
/// action was pressed.
pub fn state_view(
    ui: &mut Ui,
    kind: StateKind,
    title: &str,
    msg: &str,
    action: Option<&str>,
) -> bool {
    let (icon, tone) = match kind {
        StateKind::Loading => (icons::LOADER, theme::MUTED),
        StateKind::Empty => (icons::LAYERS, theme::MUTED),
        StateKind::Error => (icons::ALERT, theme::CORAL),
        StateKind::Offline => (icons::WIFI_OFF, theme::AMBER),
    };
    let mut pressed = false;
    ui.add_space((ui.available_height() * 0.18).clamp(theme::SP_5, 140.0));
    ui.vertical_centered(|ui| {
        ui.set_max_width(520.0);
        if kind == StateKind::Loading {
            spinner(ui, 28.0);
        } else {
            ui.label(text::icon(icon, 30.0).color(tone));
        }
        ui.add_space(theme::SP_3);
        if !title.is_empty() {
            ui.label(text::section(title));
            ui.add_space(theme::SP_1);
        }
        if !msg.is_empty() {
            ui.add(
                egui::Label::new(
                    RichText::new(msg)
                        .font(theme::body())
                        .color(theme::TEXT_SECONDARY),
                )
                .wrap(),
            );
        }
        if let Some(a) = action {
            ui.add_space(theme::SP_4);
            let ic = match kind {
                StateKind::Error => Some(icons::REFRESH),
                StateKind::Offline => Some(icons::DOWNLOAD),
                _ => None,
            };
            let r = buttons::primary(ui, ic, a);
            pressed = r.clicked();
            // Focus Retry when the error first appears (not on a repeat), as on Android.
            let seen = Id::unique("klex-state-focus").with(msg);
            if !ui.ctx().data(|d| d.get_temp::<bool>(seen).unwrap_or(false)) {
                ui.ctx().data_mut(|d| d.insert_temp(seen, true));
                if matches!(kind, StateKind::Error | StateKind::Offline) {
                    r.request_focus();
                }
            }
        }
    });
    pressed
}

/// A small rotating loader (repaints only while shown).
pub fn spinner(ui: &mut Ui, size: f32) {
    let (rect, _) = ui.allocate_exact_size(vec2(size, size), egui::Sense::hover());
    let t = ui.input(|i| i.time) as f32;
    let p = ui.painter();
    let c = rect.center();
    let r = size / 2.0 - 2.0;
    let n = 24;
    let start = if motion::reduced() { 0.0 } else { t * 5.0 };
    let pts: Vec<_> = (0..=n)
        .map(|i| {
            let a = start + i as f32 / n as f32 * std::f32::consts::PI * 1.4;
            c + vec2(a.cos(), a.sin()) * r
        })
        .collect();
    p.add(egui::Shape::line(
        pts,
        egui::Stroke::new(2.5, theme::ACCENT),
    ));
    ui.ctx().request_repaint_after(Duration::from_millis(33));
}

/// A skeleton block with a shimmer band moving across it (static under Reduce motion). Requests
/// frames only while one is painted.
pub fn skeleton(ui: &Ui, rect: Rect) {
    let p = ui.painter();
    p.rect_filled(rect, theme::RADIUS, theme::SURFACE);
    if motion::reduced() {
        return;
    }
    let t = (ui.input(|i| i.time) % 1.4) as f32 / 1.4;
    // The band sweeps in screen space so neighbouring cards shimmer together.
    let screen = ui.ctx().content_rect();
    let band = 220.0;
    let x = screen.min.x - band + (screen.width() + band * 2.0) * t;
    let b = Rect::from_min_max(pos2(x, rect.min.y), pos2(x + band, rect.max.y)).intersect(rect);
    if b.width() > 0.0 {
        let half = Rect::from_min_max(b.min, pos2(b.center().x, b.max.y));
        let half2 = Rect::from_min_max(pos2(b.center().x, b.min.y), b.max);
        let p = p.with_clip_rect(rect);
        layout::scrim(&p, half, Dir::Right, theme::SURFACE, theme::SURFACE_RAISED);
        layout::scrim(&p, half2, Dir::Right, theme::SURFACE_RAISED, theme::SURFACE);
    }
    ui.ctx().request_repaint_after(Duration::from_millis(33));
}

/// A thin progress bar (downloads, Up Next countdown, resume).
pub fn progress_bar(p: &Painter, rect: Rect, frac: f32, color: egui::Color32) {
    p.rect_filled(rect, theme::RADIUS, theme::white_alpha(0.16));
    p.rect_filled(
        Rect::from_min_size(
            rect.min,
            vec2(rect.width() * frac.clamp(0.0, 1.0), rect.height()),
        ),
        theme::RADIUS,
        color,
    );
}

/// The toast at the bottom centre: slides up 12 pt and fades in, fades out at the end of its
/// life (`life`). Returns false once it is over.
pub fn toast(ctx: &Context, text: &str, at: Instant, life: Duration) -> bool {
    toast_with_action(ctx, text, at, life, None).0
}

/// [`toast`] with an optional action button (e.g. Undo). Returns (still shown, action pressed).
pub fn toast_with_action(
    ctx: &Context,
    text: &str,
    at: Instant,
    life: Duration,
    action: Option<&str>,
) -> (bool, bool) {
    let mut pressed = false;
    let age = at.elapsed();
    if age > life {
        return (false, false);
    }
    let t_in = motion::progress(ctx, at, theme::BASE);
    let left = (life - age).as_secs_f32();
    let t_out = (left / 0.3).clamp(0.0, 1.0);
    let alpha = t_in.min(t_out);
    let dy = if motion::reduced() {
        0.0
    } else {
        (1.0 - t_in) * 12.0
    };
    egui::Area::new(Id::unique("klex-toast"))
        .anchor(Align2::CENTER_BOTTOM, vec2(0.0, -36.0 + dy))
        .order(egui::Order::Tooltip)
        .interactable(action.is_some())
        .show(ctx, |ui| {
            ui.set_opacity(alpha);
            egui::Frame::new()
                .fill(theme::SURFACE_RAISED)
                .stroke(theme::HAIRLINE)
                .inner_margin(egui::Margin::symmetric(18, 12))
                .corner_radius(theme::RADIUS)
                .shadow(ui.visuals().popup_shadow)
                .show(ui, |ui| {
                    // ✅ An anchored Area shrinks a wrapping label to one word per line: short
                    // messages stay on one line, long ones wrap at 640 pt.
                    let long = text.chars().count() > 70;
                    if long {
                        ui.set_min_width(640.0);
                    }
                    ui.horizontal(|ui| {
                        let r = ui.label(text::icon(icons::INFO, 16.0).color(theme::ACCENT));
                        let _ = r;
                        ui.add(
                            egui::Label::new(
                                RichText::new(text).font(theme::body()).color(theme::TEXT),
                            )
                            .wrap_mode(if long {
                                egui::TextWrapMode::Wrap
                            } else {
                                egui::TextWrapMode::Extend
                            }),
                        );
                        if let Some(a) = action {
                            ui.add_space(theme::SP_3);
                            if crate::ui::buttons::Btn::new(
                                crate::ui::buttons::Kind::Secondary,
                                None,
                                a,
                            )
                            .small()
                            .show(ui)
                            .clicked()
                            {
                                pressed = true;
                            }
                        }
                    });
                });
        });
    // Wake up for the fade-out without repainting in between.
    if t_in >= 1.0 {
        let until_fade = (life - age).saturating_sub(Duration::from_millis(300));
        ctx.request_repaint_after(if until_fade.is_zero() {
            Duration::from_millis(16)
        } else {
            until_fade
        });
    }
    (true, pressed)
}

pub enum ModalResult {
    None,
    /// The button at this index was pressed.
    Button(usize),
    /// Esc or a click outside.
    Dismissed,
}

/// A modal dialog: dimmed backdrop, SURFACE_RAISED card, mono title, body, buttons on the right
/// (`buttons[0]` is the primary one). Esc dismisses.
pub fn modal(
    ctx: &Context,
    id: &str,
    kicker: &str,
    title: &str,
    body: impl FnOnce(&mut Ui),
    buttons_: &[&str],
) -> ModalResult {
    let mut res = ModalResult::None;
    let m = egui::Modal::new(Id::unique(id))
        .backdrop_color(theme::bg_alpha(0.72))
        .frame(
            egui::Frame::new()
                .fill(theme::SURFACE_RAISED)
                .stroke(theme::HAIRLINE)
                .corner_radius(theme::RADIUS)
                .inner_margin(egui::Margin::same(28))
                .shadow(ctx.global_style().visuals.window_shadow),
        )
        .show(ctx, |ui| {
            ui.set_max_width(520.0);
            ui.set_min_width(360.0);
            if !kicker.is_empty() {
                ui.label(text::label(kicker));
                ui.add_space(theme::SP_1);
            }
            ui.label(text::section(title));
            ui.add_space(theme::SP_3);
            body(ui);
            ui.add_space(theme::SP_5);
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                // Right to left: the primary button sits at the far right.
                for (i, b) in buttons_.iter().enumerate() {
                    let r = if i == 0 {
                        buttons::primary(ui, None, b)
                    } else {
                        buttons::secondary(ui, None, b)
                    };
                    if i == 0 && !ui.ctx().memory(|m| m.focused().is_some()) {
                        r.request_focus();
                    }
                    if r.clicked() {
                        res = ModalResult::Button(i);
                    }
                }
            });
        });
    if matches!(res, ModalResult::None) && m.should_close() {
        res = ModalResult::Dismissed;
    }
    res
}

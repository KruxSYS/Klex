//! Inputs: toggle switch, segmented control, select (dropdown), slider, text field, chip, badge.

use egui::{
    Align2, Color32, CursorIcon, Id, Key, Popup, PopupCloseBehavior, Rect, Response, RichText,
    Role, Sense, Stroke, StrokeKind, TextWrapMode, Ui, WidgetInfo, WidgetText, pos2, vec2,
};

use crate::theme;
use crate::ui::focus::{self, State};
use crate::ui::{icons, motion};

fn galley(ui: &Ui, text: RichText) -> std::sync::Arc<egui::Galley> {
    WidgetText::from(text).into_galley(
        ui,
        Some(TextWrapMode::Extend),
        f32::INFINITY,
        egui::TextStyle::Body,
    )
}

fn pointer(r: Response) -> Response {
    if r.hovered() && r.enabled() {
        r.on_hover_cursor(CursorIcon::PointingHand)
    } else {
        r
    }
}

/// A square-cornered switch. Returns a response that is `changed()` when flipped.
pub fn toggle(ui: &mut Ui, on: &mut bool) -> Response {
    let size = vec2(40.0, 22.0);
    let (rect, mut resp) = ui.allocate_exact_size(size, Sense::click());
    if resp.clicked() {
        *on = !*on;
        resp.mark_changed();
    }
    resp.widget_info(|| WidgetInfo::selected(Role::CheckBox, ui.is_enabled(), *on, ""));
    if ui.is_rect_visible(rect) {
        let st = State::of(ui, &resp);
        let t = motion::movement(ui.ctx(), resp.id.with("pos"), *on, theme::FAST * 1.5);
        let hov = motion::fade(ui.ctx(), resp.id.with("hov"), st.lit(), theme::FAST);
        let mut p = ui.painter().clone();
        if st.disabled {
            p.multiply_opacity(0.4);
        }
        let track = theme::mix(theme::STROKE, theme::ACCENT, t);
        p.rect(
            rect,
            theme::RADIUS,
            track,
            Stroke::new(
                1.0,
                theme::mix(theme::STROKE, theme::MUTED, hov * (1.0 - t)),
            ),
            StrokeKind::Inside,
        );
        let k = 16.0;
        let x = egui::lerp(rect.min.x + 3.0..=rect.max.x - 3.0 - k, t);
        let knob = Rect::from_min_size(pos2(x, rect.center().y - k / 2.0), vec2(k, k));
        let knob_c = theme::mix(theme::TEXT_SECONDARY, theme::TEXT_ON_ACCENT, t);
        p.rect_filled(
            knob,
            egui::CornerRadius::same(1),
            theme::mix(knob_c, theme::FOCUS, hov * (1.0 - t)),
        );
        focus::ring(ui, st, rect);
    }
    pointer(resp)
}

const SEG_PAD: f32 = 12.0;

fn seg_galley(ui: &Ui, label: &str) -> std::sync::Arc<egui::Galley> {
    // Words go uppercase like every mono label; values ("10s", "720p") stay as written.
    let text = if label.starts_with(|c: char| c.is_ascii_digit()) {
        label.to_string()
    } else {
        label.to_uppercase()
    };
    galley(
        ui,
        RichText::new(text)
            .font(theme::button_font(true))
            .extra_letter_spacing(0.6),
    )
}

/// How wide [`segmented`] would be with these labels.
pub fn segmented_width<'a>(ui: &Ui, labels: impl IntoIterator<Item = &'a str>) -> f32 {
    labels
        .into_iter()
        .map(|l| seg_galley(ui, l).size().x + SEG_PAD * 2.0)
        .sum()
}

/// One cell of [`cell_grid`].
pub struct GridCell {
    pub label: String,
    /// The full name, on hover and for screen readers.
    pub name: String,
    /// 0..=1: a thin bar along the bottom (how much is watched).
    pub progress: f32,
}

/// Places cells of `widths` left to right, wrapping at `max_w`: each cell's x and row.
fn wrap_cells(widths: &[f32], gap: f32, max_w: f32) -> Vec<(f32, usize)> {
    let (mut x, mut row) = (0.0, 0);
    widths
        .iter()
        .map(|w| {
            if x > 0.0 && x + w > max_w {
                x = 0.0;
                row += 1;
            }
            let at = (x, row);
            x += w + gap;
            at
        })
        .collect()
}

/// [`wrap_cells`] in as few rows as fit, evened out so the last row isn't a lone cell.
fn balanced_cells(widths: &[f32], gap: f32, max_w: f32) -> Vec<(f32, usize)> {
    let rows = |at: &[(f32, usize)]| at.last().map_or(0, |p| p.1);
    let mut best = wrap_cells(widths, gap, max_w);
    if rows(&best) == 0 {
        return best;
    }
    let widest = widths.iter().copied().fold(0.0, f32::max);
    let mut w = max_w - 8.0;
    while w >= widest {
        let at = wrap_cells(widths, gap, w);
        if rows(&at) > rows(&best) {
            break;
        }
        best = at;
        w -= 8.0;
    }
    best
}

/// A wrapping strip of small cells for a choice too long for [`segmented`] (a show's 38 seasons):
/// every option stays on screen, one click away, at any width. Returns the selected cell's
/// response (for the first focus) and the pick.
pub fn cell_grid(
    ui: &mut Ui,
    cells: &[GridCell],
    selected: usize,
) -> (Option<Response>, Option<usize>) {
    let (h, gap, min_w) = (36.0, 4.0, 40.0);
    let max_w = ui.available_width();
    let galleys: Vec<_> = cells.iter().map(|c| seg_galley(ui, &c.label)).collect();
    let widths: Vec<f32> = galleys
        .iter()
        .map(|g| (g.size().x + SEG_PAD * 2.0).clamp(min_w, max_w.max(min_w)))
        .collect();
    let places = balanced_cells(&widths, gap, max_w);
    let rows = places.last().map_or(0, |p| p.1 + 1);
    let size = vec2(max_w, (rows as f32 * (h + gap) - gap).max(0.0));
    let (rect, resp) = ui.allocate_exact_size(size, Sense::hover());
    let (mut current, mut picked) = (None, None);
    for (i, (c, g)) in cells.iter().zip(galleys).enumerate() {
        let (x, row) = places[i];
        let cell = Rect::from_min_size(
            rect.min + vec2(x, row as f32 * (h + gap)),
            vec2(widths[i], h),
        );
        let id = resp.id.with(i);
        let r = ui.interact(cell, id, Sense::click());
        let sel = i == selected;
        r.widget_info(|| WidgetInfo::selected(Role::RadioButton, ui.is_enabled(), sel, &c.name));
        if r.clicked() {
            picked = Some(i);
        }
        if r.gained_focus() {
            r.scroll_to_me(None);
        }
        if ui.is_rect_visible(cell) {
            let st = State::of(ui, &r);
            let on = motion::fade(ui.ctx(), id.with("sel"), sel, theme::FAST);
            let hov = motion::fade(ui.ctx(), id.with("hov"), st.lit(), theme::FAST);
            let fill = theme::mix(theme::SURFACE, theme::STROKE, hov);
            let fg = theme::mix(theme::TEXT_SECONDARY, theme::TEXT, hov);
            let p = ui.painter().with_clip_rect(cell.intersect(ui.clip_rect()));
            p.rect(
                cell,
                theme::RADIUS,
                theme::mix(fill, theme::ACCENT, on),
                Stroke::new(1.0, theme::mix(theme::STROKE, theme::ACCENT, on)),
                StrokeKind::Inside,
            );
            let at = Align2::CENTER_CENTER
                .anchor_size(cell.center() + vec2(0.0, 0.5), g.size())
                .min;
            p.galley(at, g, theme::mix(fg, theme::TEXT_ON_ACCENT, on));
            if c.progress > 0.0 {
                let w = cell.width() * c.progress.min(1.0);
                p.rect_filled(
                    Rect::from_min_max(
                        pos2(cell.min.x, cell.max.y - 3.0),
                        pos2(cell.min.x + w, cell.max.y),
                    ),
                    0.0,
                    theme::mix(theme::ACCENT, theme::ACCENT_DARK, on),
                );
            }
            focus::ring(ui, st, cell);
        }
        let r = pointer(r).on_hover_text(&c.name);
        if sel {
            current = Some(r);
        }
    }
    (current, picked)
}

/// A row of joined cells; the selected one is cyan with dark text. `changed()` on a pick.
pub fn segmented<T: PartialEq + Copy>(
    ui: &mut Ui,
    value: &mut T,
    options: &[(T, &str)],
) -> Response {
    let h = 32.0;
    let pad = SEG_PAD;
    let galleys: Vec<_> = options.iter().map(|(_, l)| seg_galley(ui, l)).collect();
    let widths: Vec<f32> = galleys.iter().map(|g| g.size().x + pad * 2.0).collect();
    let total: f32 = widths.iter().sum();
    let (rect, mut resp) = ui.allocate_exact_size(vec2(total, h), Sense::hover());
    let mut x = rect.min.x;
    let mut picked = None;
    for (i, ((v, label), g)) in options.iter().zip(galleys).enumerate() {
        let cell = Rect::from_min_size(pos2(x, rect.min.y), vec2(widths[i], h));
        x += widths[i];
        let id = resp.id.with(i);
        let r = ui.interact(cell, id, Sense::click());
        r.widget_info(|| {
            WidgetInfo::selected(Role::RadioButton, ui.is_enabled(), *v == *value, *label)
        });
        if r.clicked() {
            picked = Some(*v);
        }
        if !ui.is_rect_visible(cell) {
            continue;
        }
        let st = State::of(ui, &r);
        let sel = *v == *value;
        let on = motion::fade(ui.ctx(), id.with("sel"), sel, theme::FAST);
        let hov = motion::fade(ui.ctx(), id.with("hov"), st.lit(), theme::FAST);
        let fill = theme::mix(theme::white_alpha(0.08 * hov), theme::ACCENT, on);
        let fg = theme::mix(
            theme::mix(theme::TEXT_SECONDARY, theme::TEXT, hov),
            theme::TEXT_ON_ACCENT,
            on,
        );
        let p = ui.painter();
        p.rect_filled(cell, theme::RADIUS, fill);
        p.galley(
            Align2::CENTER_CENTER
                .anchor_size(cell.center() + vec2(0.0, 0.5), g.size())
                .min,
            g,
            fg,
        );
        focus::ring(ui, st, cell);
        pointer(r);
    }
    ui.painter()
        .rect_stroke(rect, theme::RADIUS, theme::HAIRLINE, StrokeKind::Inside);
    let mut cx = rect.min.x;
    for w in &widths[..widths.len().saturating_sub(1)] {
        cx += w;
        ui.painter().vline(cx, rect.y_range(), theme::HAIRLINE);
    }
    if let Some(v) = picked
        && v != *value
    {
        *value = v;
        resp.mark_changed();
    }
    resp
}

/// A dropdown: a field showing `options[selected]` (or `placeholder`) and a list popup with
/// keyboard ↑/↓/Enter/Esc. Returns the picked index.
pub fn select(
    ui: &mut Ui,
    id_salt: impl std::hash::Hash + std::fmt::Debug,
    options: &[String],
    selected: Option<usize>,
    placeholder: &str,
    width: f32,
) -> Option<usize> {
    let h = 36.0;
    let (rect, resp) = ui.allocate_exact_size(vec2(width, h), Sense::click());
    let resp = resp.on_hover_cursor(CursorIcon::PointingHand);
    let id = ui.make_persistent_id(id_salt);
    let popup_id = id.with("popup");
    let open = Popup::is_id_open(ui.ctx(), popup_id);
    let text = selected
        .and_then(|i| options.get(i))
        .cloned()
        .unwrap_or_else(|| placeholder.to_string());
    if ui.is_rect_visible(rect) {
        let st = State::of(ui, &resp);
        let hov = motion::fade(ui.ctx(), resp.id.with("hov"), st.lit() || open, theme::FAST);
        let p = ui.painter();
        p.rect(
            rect,
            theme::RADIUS,
            theme::SURFACE,
            Stroke::new(
                1.0,
                theme::mix(
                    theme::STROKE,
                    if open { theme::ACCENT } else { theme::MUTED },
                    hov,
                ),
            ),
            StrokeKind::Inside,
        );
        let g = galley(ui, RichText::new(&text).font(theme::body()));
        let clip = Rect::from_min_max(
            rect.min + vec2(12.0, 0.0),
            pos2(rect.max.x - 30.0, rect.max.y),
        );
        ui.painter().with_clip_rect(clip).galley(
            pos2(clip.min.x, rect.center().y - g.size().y / 2.0),
            g,
            if selected.is_some() {
                theme::TEXT
            } else {
                theme::MUTED
            },
        );
        ui.painter().text(
            pos2(rect.max.x - 16.0, rect.center().y),
            Align2::CENTER_CENTER,
            if open {
                icons::CHEVRON_UP
            } else {
                icons::CHEVRON_DOWN
            },
            theme::icon(15.0),
            theme::TEXT_SECONDARY,
        );
        focus::ring(ui, st, rect);
    }
    // Keyboard highlight inside the open list.
    let hl_id = id.with("hl");
    if resp.clicked() {
        ui.ctx()
            .data_mut(|d| d.insert_temp(hl_id, selected.unwrap_or(0)));
    }
    let mut picked = None;
    let mut hl: usize = ui
        .ctx()
        .data(|d| d.get_temp(hl_id).unwrap_or(selected.unwrap_or(0)));
    if open && !options.is_empty() {
        let (down, up, enter) = ui.ctx().input_mut(|i| {
            (
                i.consume_key(egui::Modifiers::NONE, Key::ArrowDown),
                i.consume_key(egui::Modifiers::NONE, Key::ArrowUp),
                i.consume_key(egui::Modifiers::NONE, Key::Enter),
            )
        });
        if down {
            hl = (hl + 1).min(options.len() - 1);
        }
        if up {
            hl = hl.saturating_sub(1);
        }
        if enter {
            picked = Some(hl);
            Popup::close_id(ui.ctx(), popup_id);
        }
        if ui
            .ctx()
            .input_mut(|i| i.consume_key(egui::Modifiers::NONE, Key::Escape))
        {
            Popup::close_id(ui.ctx(), popup_id);
        }
        ui.ctx().data_mut(|d| d.insert_temp(hl_id, hl));
    }
    Popup::from_toggle_button_response(&resp)
        .id(popup_id)
        .width(width)
        .gap(4.0)
        .close_behavior(PopupCloseBehavior::CloseOnClick)
        .frame(
            egui::Frame::new()
                .fill(theme::SURFACE_RAISED)
                .stroke(theme::HAIRLINE)
                .corner_radius(theme::RADIUS)
                .inner_margin(egui::Margin::same(4))
                .shadow(ui.visuals().popup_shadow),
        )
        .show(|ui| {
            egui::ScrollArea::vertical()
                .max_height(320.0)
                .show(ui, |ui| {
                    ui.spacing_mut().item_spacing.y = 0.0;
                    for (i, o) in options.iter().enumerate() {
                        let (r, row) = ui
                            .allocate_exact_size(vec2(ui.available_width(), 32.0), Sense::click());
                        let row = pointer(row);
                        let lit = row.hovered() || i == hl;
                        if lit {
                            ui.painter()
                                .rect_filled(r, theme::RADIUS, theme::white_alpha(0.08));
                        }
                        let sel = Some(i) == selected;
                        if sel {
                            ui.painter().rect_filled(
                                Rect::from_min_size(r.min, vec2(2.0, r.height())),
                                0.0,
                                theme::ACCENT,
                            );
                        }
                        let g = galley(ui, RichText::new(o).font(theme::body()));
                        ui.painter().galley(
                            pos2(r.min.x + 12.0, r.center().y - g.size().y / 2.0),
                            g,
                            if sel { theme::ACCENT } else { theme::TEXT },
                        );
                        if i == hl && (down_or_up(ui)) {
                            row.scroll_to_me(None);
                        }
                        if row.clicked() {
                            picked = Some(i);
                        }
                    }
                });
        });
    picked
}

fn down_or_up(ui: &Ui) -> bool {
    ui.ctx()
        .input(|i| i.key_down(Key::ArrowDown) || i.key_down(Key::ArrowUp))
}

/// A slider over `range` in `step`s, with the value and `unit` on its right. `changed()` while
/// dragged or moved with ←/→ when focused.
pub fn slider(
    ui: &mut Ui,
    v: &mut i32,
    range: std::ops::RangeInclusive<i32>,
    step: i32,
    unit: &str,
    width: f32,
) -> Response {
    let label = format!(
        "{}{}",
        if *v > 0 && range.start() < &0 {
            "+"
        } else {
            ""
        },
        *v
    );
    let g = galley(
        ui,
        RichText::new(format!("{label} {unit}").trim().to_string()).font(theme::strong_sized(13.0)),
    );
    let value_w = 72.0;
    let (rect, mut resp) =
        ui.allocate_exact_size(vec2(width + value_w, 28.0), Sense::click_and_drag());
    let track = Rect::from_min_max(
        pos2(rect.min.x + 7.0, rect.center().y - 2.0),
        pos2(rect.min.x + width - 7.0, rect.center().y + 2.0),
    );
    let (lo, hi) = (*range.start(), *range.end());
    let old = *v;
    if let Some(p) = resp.interact_pointer_pos()
        && (resp.dragged() || resp.clicked())
    {
        let f = ((p.x - track.min.x) / track.width()).clamp(0.0, 1.0);
        let raw = lo as f32 + f * (hi - lo) as f32;
        *v = ((raw / step as f32).round() as i32 * step).clamp(lo, hi);
    }
    if resp.has_focus() {
        let (l, r) = ui.ctx().input(|i| {
            (
                i.key_pressed(Key::ArrowLeft),
                i.key_pressed(Key::ArrowRight),
            )
        });
        if l {
            *v = (*v - step).max(lo);
        }
        if r {
            *v = (*v + step).min(hi);
        }
    }
    if *v != old {
        resp.mark_changed();
    }
    resp.widget_info(|| WidgetInfo::slider(ui.is_enabled(), *v as f64, unit));
    if ui.is_rect_visible(rect) {
        let st = State::of(ui, &resp);
        let hov = motion::fade(
            ui.ctx(),
            resp.id.with("hov"),
            st.lit() || resp.dragged(),
            theme::FAST,
        );
        let f = (*v - lo) as f32 / (hi - lo).max(1) as f32;
        let p = ui.painter();
        p.rect_filled(track, theme::RADIUS, theme::STROKE);
        // Centred ranges (±) fill from zero; others from the start.
        let zero = if lo < 0 {
            (0 - lo) as f32 / (hi - lo) as f32
        } else {
            0.0
        };
        let (a, b) = if f >= zero { (zero, f) } else { (f, zero) };
        p.rect_filled(
            Rect::from_min_max(
                pos2(track.min.x + track.width() * a, track.min.y),
                pos2(track.min.x + track.width() * b, track.max.y),
            ),
            theme::RADIUS,
            theme::ACCENT,
        );
        let kx = track.min.x + track.width() * f;
        let k = 14.0 + 2.0 * hov;
        p.rect_filled(
            Rect::from_center_size(pos2(kx, rect.center().y), vec2(k, k)),
            egui::CornerRadius::same(1),
            theme::mix(theme::TEXT_SECONDARY, theme::FOCUS, hov),
        );
        p.galley(
            pos2(
                rect.min.x + width + 10.0,
                rect.center().y - g.size().y / 2.0,
            ),
            g,
            theme::TEXT,
        );
        focus::ring(
            ui,
            st,
            Rect::from_min_max(rect.min, pos2(rect.min.x + width, rect.max.y)),
        );
    }
    pointer(resp)
}

/// A one-line text field: SURFACE fill, hairline, cyan underline while focused.
pub fn text_field(ui: &mut Ui, s: &mut String, hint: &str, width: f32) -> Response {
    field(ui, s, hint, width, false)
}

/// [`text_field`] for secrets (dots; never kept by the app beyond the sign-in call).
pub fn password_field(ui: &mut Ui, s: &mut String, hint: &str, width: f32) -> Response {
    field(ui, s, hint, width, true)
}

fn field(ui: &mut Ui, s: &mut String, hint: &str, width: f32, password: bool) -> Response {
    let id = ui.next_auto_id();
    let focused = ui.ctx().memory(|m| m.has_focus(id));
    let out = egui::Frame::new()
        .fill(theme::SURFACE)
        .stroke(Stroke::new(
            1.0,
            if focused { theme::MUTED } else { theme::STROKE },
        ))
        .corner_radius(theme::RADIUS)
        .inner_margin(egui::Margin::symmetric(10, 4))
        .show(ui, |ui| {
            ui.add(
                egui::TextEdit::singleline(s)
                    .id(id)
                    .password(password)
                    .align(egui::Align2::LEFT_CENTER)
                    .frame(egui::Frame::NONE)
                    .hint_text(RichText::new(hint).font(theme::body()).color(theme::MUTED))
                    .font(theme::body())
                    .text_color(theme::TEXT)
                    .desired_width(width - 20.0),
            )
        });
    let r = out.inner;
    if r.has_focus() {
        let fr = out.response.rect;
        ui.painter().hline(
            fr.x_range(),
            fr.max.y - 1.0,
            Stroke::new(2.0, theme::ACCENT),
        );
    }
    r
}

/// An outlined chip; selected = cyan outline and text.
pub fn chip(ui: &mut Ui, label: &str, selected: bool) -> Response {
    chip_icon(ui, None, label, selected)
}
pub fn chip_icon(ui: &mut Ui, icon: Option<&str>, label: &str, selected: bool) -> Response {
    let g = galley(ui, RichText::new(label).font(theme::strong_sized(13.0)));
    let ig = icon.map(|i| galley(ui, RichText::new(i).font(theme::icon(14.0))));
    let iw = ig.as_ref().map(|g| g.size().x + 6.0).unwrap_or(0.0);
    let (rect, resp) = ui.allocate_exact_size(vec2(g.size().x + iw + 28.0, 32.0), Sense::click());
    resp.widget_info(|| WidgetInfo::selected(Role::Button, ui.is_enabled(), selected, label));
    if ui.is_rect_visible(rect) {
        let st = State::of(ui, &resp);
        let hov = motion::fade(ui.ctx(), resp.id.with("hov"), st.lit(), theme::FAST);
        let on = motion::fade(ui.ctx(), resp.id.with("sel"), selected, theme::FAST);
        let stroke_c = theme::mix(
            theme::mix(theme::STROKE, theme::MUTED, hov),
            theme::ACCENT,
            on,
        );
        let fg = theme::mix(
            theme::mix(theme::TEXT_SECONDARY, theme::TEXT, hov),
            theme::ACCENT,
            on,
        );
        let p = ui.painter();
        p.rect(
            rect,
            theme::RADIUS,
            theme::mix(
                theme::white_alpha(0.06 * hov),
                theme::ACCENT.gamma_multiply(0.08),
                on,
            ),
            Stroke::new(1.0, stroke_c),
            StrokeKind::Inside,
        );
        let mut x = rect.min.x + 14.0;
        if let Some(ig) = ig {
            p.galley(pos2(x, rect.center().y - ig.size().y / 2.0), ig, fg);
            x += iw;
        }
        p.galley(pos2(x, rect.center().y - g.size().y / 2.0), g, fg);
        focus::ring(ui, st, rect);
    }
    pointer(resp)
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Tone {
    Accent,
    Green,
    Blue,
    Amber,
    Coral,
    /// Hairline outline with secondary text (neutral facts: 4K, HDR10).
    Outline,
}

impl Tone {
    pub fn fill(self) -> Color32 {
        match self {
            Tone::Accent => theme::ACCENT,
            Tone::Green => theme::GREEN,
            Tone::Blue => theme::BLUE,
            Tone::Amber => theme::AMBER,
            Tone::Coral => theme::CORAL,
            Tone::Outline => Color32::TRANSPARENT,
        }
    }
}

/// Paints a badge with its top-left (`Align2`) at `at`; returns its rect.
pub fn paint_badge(
    ui: &Ui,
    painter: &egui::Painter,
    at: egui::Pos2,
    align: Align2,
    text: &str,
    tone: Tone,
) -> Rect {
    let g = galley(
        ui,
        RichText::new(text.to_uppercase())
            .font(egui::FontId::new(10.0, theme::family(theme::F_MONO_BOLD)))
            .extra_letter_spacing(0.8),
    );
    let size = vec2(g.size().x + 10.0, 18.0);
    let r = align.anchor_size(at, size);
    if tone == Tone::Outline {
        painter.rect(
            r,
            theme::RADIUS,
            theme::bg_alpha(0.6),
            Stroke::new(1.0, theme::MUTED),
            StrokeKind::Inside,
        );
    } else {
        painter.rect_filled(r, theme::RADIUS, tone.fill());
    }
    let fg = if tone == Tone::Outline {
        theme::TEXT_SECONDARY
    } else {
        theme::TEXT_ON_BADGE
    };
    painter.galley(
        Align2::CENTER_CENTER
            .anchor_size(r.center() + vec2(0.0, 0.5), g.size())
            .min,
        g,
        fg,
    );
    r
}

/// A badge laid out inline.
pub fn badge(ui: &mut Ui, text: &str, tone: Tone) -> Response {
    let g = galley(
        ui,
        RichText::new(text.to_uppercase())
            .font(egui::FontId::new(10.0, theme::family(theme::F_MONO_BOLD)))
            .extra_letter_spacing(0.8),
    );
    let (rect, resp) = ui.allocate_exact_size(vec2(g.size().x + 10.0, 18.0), Sense::hover());
    let p = ui.painter().clone();
    paint_badge(ui, &p, rect.min, Align2::LEFT_TOP, text, tone);
    resp
}

/// Remembers a boolean per id (popovers, view toggles) without a field on the screen.
pub fn flag(ui: &Ui, id: Id) -> bool {
    ui.ctx().data(|d| d.get_temp(id).unwrap_or(false))
}
pub fn set_flag(ui: &Ui, id: Id, v: bool) {
    ui.ctx().data_mut(|d| d.insert_temp(id, v));
}

#[cfg(test)]
mod tests {
    use super::{balanced_cells, wrap_cells};

    #[test]
    fn cells_wrap_inside_the_width() {
        let widths = vec![44.0; 38];
        for max_w in [300.0, 984.0, 1760.0] {
            let at = wrap_cells(&widths, 4.0, max_w);
            assert_eq!(at.len(), 38);
            assert!(at.iter().all(|(x, _)| x + 44.0 <= max_w));
            assert!(
                at.windows(2)
                    .all(|w| w[1].1 == w[0].1 || w[1] == (0.0, w[0].1 + 1))
            );
        }
        assert_eq!(wrap_cells(&widths, 4.0, 1830.0).last().unwrap().1, 0);
        assert_eq!(wrap_cells(&widths, 4.0, 984.0).last().unwrap().1, 1);
    }

    #[test]
    fn rows_are_evened_out() {
        let widths = vec![40.0; 38];
        // The operator's 2078 px window: one row, no lone 38.
        assert_eq!(balanced_cells(&widths, 4.0, 1782.0).last().unwrap().1, 0);
        // One cell too many for a row: two halves, not 37 + 1.
        let at = balanced_cells(&widths, 4.0, 1640.0);
        let first = at.iter().filter(|p| p.1 == 0).count();
        assert_eq!(at.last().unwrap().1, 1);
        assert!((19..=20).contains(&first), "{first}");
        assert!(balanced_cells(&[], 4.0, 100.0).is_empty());
    }

    #[test]
    fn a_cell_wider_than_the_row_gets_its_own() {
        let at = wrap_cells(&[44.0, 500.0, 44.0], 4.0, 200.0);
        assert_eq!(at, vec![(0.0, 0), (0.0, 1), (0.0, 2)]);
    }
}

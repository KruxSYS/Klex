//! Layout pieces: KruxSYS section headers, cards and settings rows, gradient scrims, cover-cropped
//! artwork.

use egui::{
    Align2, Color32, Mesh, Painter, Pos2, Rect, Response, RichText, Sense, Shape, TextureId, Ui,
    pos2, vec2,
};

use crate::theme;
use crate::ui::text;

/// `02  RECENTLY ADDED  ────────`: mono cyan index, mono label, hairline to the edge.
pub fn section_header(ui: &mut Ui, index: Option<&str>, label: &str) -> Response {
    let r = ui
        .horizontal(|ui| {
            ui.spacing_mut().item_spacing.x = theme::SP_3;
            if let Some(i) = index {
                ui.label(text::label(i));
            }
            ui.label(text::label_colored(label, theme::TEXT_SECONDARY));
            let left = ui.cursor().min.x;
            let right = ui.max_rect().max.x;
            let y = ui.min_rect().center().y;
            if right > left + 8.0 {
                ui.painter()
                    .hline(left..=right, y, egui::Stroke::new(1.0, theme::STROKE));
            }
        })
        .response;
    ui.add_space(theme::SP_2);
    r
}

/// A titled settings card: SURFACE fill + hairline.
pub fn card_frame() -> egui::Frame {
    egui::Frame::new()
        .fill(theme::SURFACE)
        .stroke(theme::HAIRLINE)
        .corner_radius(theme::RADIUS)
        .inner_margin(egui::Margin::symmetric(20, 8))
}

/// A settings row: title + one-line description on the left, the control right-aligned. Rows
/// inside a card are separated by hairlines (pass `first = true` for the first).
pub fn setting_row<R>(
    ui: &mut Ui,
    first: bool,
    title: &str,
    desc: &str,
    control: impl FnOnce(&mut Ui) -> R,
) -> R {
    if !first {
        let r = ui.max_rect();
        let y = ui.cursor().min.y;
        ui.painter()
            .hline(r.min.x..=r.max.x, y, egui::Stroke::new(1.0, theme::STROKE));
    }
    ui.add_space(theme::SP_3);
    // ✅ shrink_left: the control is laid out first and the text wraps in what is left. Without
    // it a long description (Connection's "· now https://…plex.direct:32400") widened the card,
    // and every card below it with it.
    let out = egui::Sides::new()
        .height(36.0)
        .spacing(theme::SP_5)
        .shrink_left()
        .show(
            ui,
            |ui| {
                ui.vertical(|ui| {
                    ui.spacing_mut().item_spacing.y = 2.0;
                    ui.label(text::strong(title));
                    if !desc.is_empty() {
                        ui.add(egui::Label::new(text::meta(desc)).wrap());
                    }
                });
            },
            |ui| control(ui),
        );
    ui.add_space(theme::SP_3);
    out.1
}

/// A hairline across the available width.
pub fn hairline(ui: &mut Ui) {
    let r = ui.available_rect_before_wrap();
    let y = ui.cursor().min.y;
    ui.painter()
        .hline(r.min.x..=r.max.x, y, egui::Stroke::new(1.0, theme::STROKE));
    ui.add_space(1.0);
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Dir {
    /// `from` at the top, `to` at the bottom.
    Down,
    /// `from` on the left, `to` on the right.
    Right,
}

/// A two-colour linear gradient over `rect` (vertex colours; no texture).
pub fn scrim(p: &Painter, rect: Rect, dir: Dir, from: Color32, to: Color32) {
    let mut m = Mesh::default();
    let (a, b, c, d) = match dir {
        Dir::Down => (from, from, to, to),
        Dir::Right => (from, to, to, from),
    };
    m.colored_vertex(rect.left_top(), a);
    m.colored_vertex(rect.right_top(), b);
    m.colored_vertex(rect.right_bottom(), c);
    m.colored_vertex(rect.left_bottom(), d);
    m.add_triangle(0, 1, 2);
    m.add_triangle(0, 2, 3);
    p.add(Shape::mesh(m));
}

/// A gradient over `rect` whose `BG` opacity follows `alpha(t)` (t = 0..1 along `dir`), in enough
/// steps to look smooth. ✅ For scrims over a whole backdrop: a two-colour [`scrim`] that ends part of
/// the way across with some opacity left shows a hard edge in a wide window.
pub fn scrim_curve(p: &Painter, rect: Rect, dir: Dir, alpha: impl Fn(f32) -> f32) {
    const STEPS: u32 = 24;
    let mut m = Mesh::default();
    for i in 0..=STEPS {
        let t = i as f32 / STEPS as f32;
        let c = theme::bg_alpha(alpha(t));
        let (a, b) = match dir {
            Dir::Down => {
                let y = egui::lerp(rect.y_range(), t);
                (pos2(rect.min.x, y), pos2(rect.max.x, y))
            }
            Dir::Right => {
                let x = egui::lerp(rect.x_range(), t);
                (pos2(x, rect.max.y), pos2(x, rect.min.y))
            }
        };
        m.colored_vertex(a, c);
        m.colored_vertex(b, c);
        if i > 0 {
            let k = i * 2;
            m.add_triangle(k - 2, k - 1, k);
            m.add_triangle(k - 1, k + 1, k);
        }
    }
    p.add(Shape::mesh(m));
}

/// 0 up to `from`, 1 from `to`, eased in between.
pub fn smoothstep(from: f32, to: f32, t: f32) -> f32 {
    let u = ((t - from) / (to - from).max(1e-6)).clamp(0.0, 1.0);
    u * u * (3.0 - 2.0 * u)
}

/// Paints `tex` (`tex_size` px) to fill `rect`, cropping the overflow (CSS `object-fit: cover`),
/// at `alpha` opacity. `focus` places the crop (0.5 = centre; 0.3 keeps the upper part).
pub fn paint_cover(
    p: &Painter,
    rect: Rect,
    tex: TextureId,
    tex_size: egui::Vec2,
    alpha: f32,
    focus_y: f32,
) {
    if tex_size.x <= 0.0 || tex_size.y <= 0.0 || rect.width() <= 0.0 {
        return;
    }
    let want = rect.width() / rect.height();
    let have = tex_size.x / tex_size.y;
    let uv = if have > want {
        let w = want / have;
        let x0 = (1.0 - w) / 2.0;
        Rect::from_min_max(pos2(x0, 0.0), pos2(x0 + w, 1.0))
    } else {
        let h = have / want;
        let y0 = (1.0 - h) * focus_y.clamp(0.0, 1.0);
        Rect::from_min_max(pos2(0.0, y0), pos2(1.0, y0 + h))
    };
    p.image(tex, rect, uv, Color32::WHITE.gamma_multiply(alpha));
}

/// A round photo (cast, avatars): the image drawn into a circle via a textured mesh fan.
pub fn paint_round(
    p: &Painter,
    center: Pos2,
    radius: f32,
    tex: TextureId,
    tex_size: egui::Vec2,
    alpha: f32,
) {
    let have = tex_size.x / tex_size.y.max(1.0);
    let (uw, uh) = if have > 1.0 {
        (1.0 / have, 1.0)
    } else {
        (1.0, have)
    };
    let (u0, v0) = ((1.0 - uw) / 2.0, (1.0 - uh) * 0.3);
    let mut m = Mesh::with_texture(tex);
    let c = Color32::WHITE.gamma_multiply(alpha);
    m.vertices.push(egui::epaint::Vertex {
        pos: center,
        uv: pos2(u0 + uw / 2.0, v0 + uh / 2.0),
        color: c,
    });
    let n = 48;
    for i in 0..=n {
        let a = i as f32 / n as f32 * std::f32::consts::TAU;
        let (s, co) = a.sin_cos();
        m.vertices.push(egui::epaint::Vertex {
            pos: center + vec2(co, s) * radius,
            uv: pos2(u0 + uw * (0.5 + co / 2.0), v0 + uh * (0.5 + s / 2.0)),
            color: c,
        });
        if i > 0 {
            m.add_triangle(0, i as u32, i as u32 + 1);
        }
    }
    p.add(Shape::mesh(m));
}

/// A round avatar with an initial on a per-name tone (the only round shapes besides photos).
pub fn avatar(ui: &mut Ui, name: &str, size: f32) -> Response {
    let (rect, resp) = ui.allocate_exact_size(vec2(size, size), Sense::hover());
    paint_avatar(ui.painter(), rect.center(), size / 2.0, name);
    resp
}
pub fn paint_avatar(p: &Painter, center: Pos2, radius: f32, name: &str) {
    let tone = theme::AVATAR_TONES[name
        .bytes()
        .fold(0usize, |a, b| a.wrapping_mul(31).wrapping_add(b as usize))
        % theme::AVATAR_TONES.len()];
    p.circle_filled(center, radius, tone);
    let initial = name
        .chars()
        .next()
        .map(|c| c.to_uppercase().to_string())
        .unwrap_or_default();
    p.text(
        center + vec2(0.0, 0.5),
        Align2::CENTER_CENTER,
        initial,
        egui::FontId::new(radius * 0.8, theme::family(theme::F_BOLD)),
        theme::TEXT_ON_BADGE,
    );
}

/// Label + value pair in mono/body ("GENRES  Drama · Thriller").
pub fn fact(ui: &mut Ui, label: &str, value: &str) {
    ui.horizontal_wrapped(|ui| {
        ui.label(text::label_colored(label, theme::MUTED));
        ui.label(
            RichText::new(value)
                .font(theme::meta())
                .color(theme::TEXT_SECONDARY),
        );
    });
}

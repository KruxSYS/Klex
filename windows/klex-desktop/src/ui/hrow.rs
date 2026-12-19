//! A horizontal row of cards: hidden scrollbar, ‹ / › buttons that fade in on hover (hidden at
//! either end) and scroll by a page with an eased animation. Shift+wheel and trackpads scroll it
//! directly. Rows are padded so a lifted card's ring isn't clipped.

use egui::{Align2, Id, Rect, Ui, pos2, vec2};

use crate::theme;
use crate::ui::{buttons, icons, motion};

/// Shows `add` in a horizontal row. `art_h` is the height of the artwork (arrows centre on it).
pub fn hrow<R>(
    ui: &mut Ui,
    id_salt: impl std::hash::Hash + std::fmt::Debug,
    art_h: f32,
    add: impl FnOnce(&mut Ui) -> R,
) -> R {
    let id = ui.make_persistent_id(id_salt);
    let ctx = ui.ctx().clone();
    let target_id = id.with("target");
    let anim_id = id.with("anim");
    let target: Option<f32> = ctx.data(|d| d.get_temp(target_id));
    let mut area = egui::ScrollArea::horizontal()
        .id_salt(id)
        .scroll_bar_visibility(egui::scroll_area::ScrollBarVisibility::AlwaysHidden);
    if let Some(t) = target {
        let x = motion::value(&ctx, anim_id, t, theme::SLOW);
        area = area.horizontal_scroll_offset(x);
        if (x - t).abs() < 0.5 {
            ctx.data_mut(|d| d.remove::<f32>(target_id));
        }
    }
    // Room above and below for the hover lift and ring.
    let out = egui::Frame::NONE
        .inner_margin(egui::Margin::symmetric(0, 8))
        .show(ui, |ui| {
            area.show(ui, |ui| {
                ui.horizontal(|ui| {
                    ui.add_space(4.0);
                    let r = add(ui);
                    ui.add_space(4.0);
                    r
                })
                .inner
            })
        })
        .inner;
    let off = out.state.clamped_offset().x;
    let view = out.inner_rect;
    let max = (out.content_size.x - view.width()).max(0.0);
    if target.is_none() {
        motion::snap(&ctx, anim_id, off);
    }
    let hovered = ui.rect_contains_pointer(view);
    let step = (view.width() - 120.0).max(200.0);
    for (left, glyph) in [(true, icons::CHEVRON_LEFT), (false, icons::CHEVRON_RIGHT)] {
        let show = hovered && if left { off > 1.0 } else { off < max - 1.0 };
        let a = motion::fade(&ctx, id.with(left), show, theme::FAST);
        if a <= 0.01 {
            continue;
        }
        let x = if left { view.min.x } else { view.max.x - 44.0 };
        // Card rows: arrows over the artwork. A short row (season chips): centred on it.
        let rect = if art_h < 48.0 {
            let h = art_h.min(view.height());
            Rect::from_center_size(pos2(x + 22.0, view.center().y), vec2(44.0, h))
        } else {
            let h = art_h.min(view.height()).max(48.0);
            Rect::from_min_size(pos2(x, view.min.y + 4.0), vec2(44.0, h))
        };
        let (r, lit) = buttons::hit(ui, rect, Id::unique(("hrow-arrow", id, left)));
        let p = ui.painter();
        p.rect_filled(
            rect,
            theme::RADIUS,
            theme::bg_alpha((0.78 + 0.15 * lit) * a),
        );
        p.text(
            rect.center(),
            Align2::CENTER_CENTER,
            glyph,
            theme::icon(24.0),
            theme::mix(theme::TEXT_SECONDARY, theme::ACCENT, lit).gamma_multiply(a),
        );
        if r.clicked() {
            let base = target.unwrap_or(off);
            let t = if left { base - step } else { base + step }.clamp(0.0, max);
            ctx.data_mut(|d| d.insert_temp(target_id, t));
            ctx.request_repaint();
        }
    }
    out.inner
}

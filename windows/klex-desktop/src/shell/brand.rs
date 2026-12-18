//! The branded frame for everything before the library: sign-in, adding a source, Who's
//! watching?, connecting. A KruxSYS panel on the left (K mark, "Klex", BY KRUXSYS, tagline, the
//! MOD/05 tag) and the step on the right; narrow windows stack them, centred.

use egui::{Align2, Rect, Response, Sense, Stroke, Ui, pos2, vec2};

use crate::theme;
use crate::ui::focus::{self, State};
use crate::ui::{motion, text};

/// Lays out the brand panel and runs `content` in the step column (max 480 pt wide).
pub fn split<R>(ui: &mut Ui, content: impl FnOnce(&mut Ui) -> R) -> R {
    let full = ui.max_rect();
    ui.painter().rect_filled(full, 0.0, theme::BG);
    let wide = full.width() >= 900.0;
    let (panel, step) = if wide {
        let pw = (full.width() * 0.4).clamp(360.0, 560.0);
        (
            Some(Rect::from_min_size(full.min, vec2(pw, full.height()))),
            Rect::from_min_max(pos2(full.min.x + pw, full.min.y), full.max),
        )
    } else {
        (None, full)
    };
    if let Some(p) = panel {
        let painter = ui.painter_at(p);
        painter.rect_filled(p, 0.0, theme::SURFACE);
        painter.vline(p.max.x - 0.5, p.y_range(), theme::HAIRLINE);
        // A faint grid, as on the site's hero.
        for i in 1..12 {
            let x = p.min.x + p.width() * i as f32 / 12.0;
            painter.vline(
                x,
                p.y_range(),
                Stroke::new(1.0, theme::STROKE.gamma_multiply(0.35)),
            );
        }
        let x = p.min.x + 48.0;
        let y = p.min.y + p.height() * 0.30;
        let mark = Rect::from_min_size(pos2(x, y), vec2(56.0, 56.0));
        crate::shell::sidebar::paint_mark(&painter, mark);
        painter.text(
            pos2(x, mark.max.y + 22.0),
            Align2::LEFT_TOP,
            "Klex",
            egui::FontId::new(64.0, theme::family(theme::F_BLACK)),
            theme::TEXT,
        );
        painter.text(
            pos2(x + 2.0, mark.max.y + 104.0),
            Align2::LEFT_TOP,
            "BY KRUXSYS",
            theme::label(),
            theme::ACCENT,
        );
        let tag = painter.layout(
            "Plex, Jellyfin and Emby in one player — with watch parties and offline downloads."
                .into(),
            theme::body(),
            theme::TEXT_SECONDARY,
            p.width() - 96.0,
        );
        painter.galley(pos2(x, mark.max.y + 134.0), tag, theme::TEXT_SECONDARY);
        let v = format!("MOD/05  ·  WINDOWS {}", crate::update::VERSION);
        let g = painter.layout_no_wrap(v, theme::label(), theme::ACCENT);
        let r = Rect::from_min_size(pos2(x, p.max.y - 64.0), g.size() + vec2(16.0, 10.0));
        painter.rect_stroke(
            r,
            theme::RADIUS,
            Stroke::new(1.0, theme::ACCENT_DARK),
            egui::StrokeKind::Inside,
        );
        painter.galley(r.min + vec2(8.0, 5.0), g, theme::ACCENT);
    }
    let col_w = 480.0_f32.min(step.width() - 48.0);
    let col = Rect::from_min_size(
        pos2(
            step.center().x - col_w / 2.0,
            step.min.y + (step.height() * if wide { 0.2 } else { 0.08 }),
        ),
        vec2(col_w, step.height() * if wide { 0.78 } else { 0.9 }),
    );
    ui.scope_builder(egui::UiBuilder::new().max_rect(col), |ui| {
        if !wide {
            ui.horizontal(|ui| {
                let (r, _) = ui.allocate_exact_size(vec2(36.0, 36.0), Sense::hover());
                crate::shell::sidebar::paint_mark(ui.painter(), r);
                ui.vertical(|ui| {
                    ui.spacing_mut().item_spacing.y = 0.0;
                    ui.label(
                        egui::RichText::new("Klex")
                            .font(egui::FontId::new(22.0, theme::family(theme::F_BLACK))),
                    );
                    ui.label(text::label("by KruxSYS"));
                });
            });
            ui.add_space(theme::SP_5);
        }
        egui::ScrollArea::vertical()
            .id_salt("brand-step")
            .show(ui, content)
            .inner
    })
    .inner
}

/// A large outlined choice: icon, title, description (Plex / Jellyfin / Emby, a user, …).
pub fn option_card(ui: &mut Ui, icon: &str, title: &str, desc: &str) -> Response {
    let (rect, resp) = ui.allocate_exact_size(vec2(ui.available_width(), 72.0), Sense::click());
    let st = State::of(ui, &resp);
    let lit = motion::fade(ui.ctx(), resp.id.with("lit"), st.lit(), theme::FAST);
    let p = ui.painter();
    p.rect(
        rect,
        theme::RADIUS,
        theme::mix(theme::SURFACE, theme::SURFACE_RAISED, lit),
        Stroke::new(1.0, theme::mix(theme::STROKE, theme::ACCENT, lit)),
        egui::StrokeKind::Inside,
    );
    let ic = Rect::from_min_size(rect.min + vec2(16.0, 16.0), vec2(40.0, 40.0));
    p.rect_filled(
        ic,
        theme::RADIUS,
        theme::mix(theme::STROKE, theme::ACCENT, lit),
    );
    p.text(
        ic.center(),
        Align2::CENTER_CENTER,
        icon,
        theme::icon(20.0),
        theme::mix(theme::TEXT, theme::TEXT_ON_ACCENT, lit),
    );
    p.text(
        pos2(ic.max.x + 16.0, rect.center().y - 10.0),
        Align2::LEFT_CENTER,
        title,
        theme::strong_sized(16.0),
        theme::TEXT,
    );
    p.text(
        pos2(ic.max.x + 16.0, rect.center().y + 11.0),
        Align2::LEFT_CENTER,
        desc,
        theme::meta(),
        theme::MUTED,
    );
    p.text(
        pos2(rect.max.x - 20.0, rect.center().y),
        Align2::CENTER_CENTER,
        crate::ui::icons::ARROW_RIGHT,
        theme::icon(16.0),
        theme::mix(theme::MUTED, theme::ACCENT, lit),
    );
    focus::ring(ui, st, rect);
    resp.on_hover_cursor(egui::CursorIcon::PointingHand)
}

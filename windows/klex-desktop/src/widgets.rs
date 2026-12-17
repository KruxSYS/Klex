//! Shared pieces: cards, rows, chips, buttons, status lines.

use egui::{
    Align2, Color32, FontId, Rect, Response, Sense, Stroke, StrokeKind, Ui, Vec2, pos2, vec2,
};
use klex_core::model::PlexItem;

use crate::app::Session;
use crate::images::Images;
use crate::theme;

/// Card sizes (Android CardSizes): Extra small … Large.
pub const CARD_LABELS: [&str; 5] = ["Extra small", "Small", "Compact", "Medium", "Large"];
const CARD_SCALES: [f32; 5] = [0.62, 0.75, 0.87, 1.0, 1.2];
pub const POSTER: Vec2 = vec2(160.0, 240.0);
pub const WIDE: Vec2 = vec2(288.0, 162.0);

pub fn card_scale(index: i32) -> f32 {
    CARD_SCALES[index.clamp(0, 4) as usize]
}

/// Server-resized artwork through the item's server.
pub fn artwork(
    ui: &Ui,
    images: &mut Images,
    s: &Session,
    path: Option<&str>,
    w: u32,
    h: u32,
) -> Option<egui::TextureHandle> {
    let path = path?;
    let key = format!("{}|{}|{}x{}", s.server.client_identifier, path, w, h);
    // Jellyfin/Emby artwork (`jf:` paths) needs no auth: no token in the request at all.
    if klex_core::mb::core::is_image_path(Some(path)) {
        let dialect = if s.server.is_emby() {
            klex_core::mb::MbDialect::Emby
        } else {
            klex_core::mb::MbDialect::Jellyfin
        };
        let url = klex_core::mb::core::image_url(dialect, &s.server.base_url, path, w, h);
        return images.get(ui.ctx(), &key, url, vec![]);
    }
    let url = klex_core::plex::playback::image_url(&s.server.base_url, None, Some(path), w, h);
    images.get(
        ui.ctx(),
        &key,
        url,
        vec![("X-Plex-Token", s.server.access_token.clone())],
    )
}

pub fn paint_image(ui: &Ui, rect: Rect, tex: Option<&egui::TextureHandle>, fallback: &str) {
    let p = ui.painter_at(rect);
    match tex {
        Some(t) => {
            p.image(
                t.id(),
                rect,
                Rect::from_min_max(pos2(0.0, 0.0), pos2(1.0, 1.0)),
                Color32::WHITE,
            );
        }
        None => {
            p.rect_filled(rect, theme::RADIUS, theme::SURFACE_RAISED);
            p.text(
                rect.center(),
                Align2::CENTER_CENTER,
                fallback,
                FontId::proportional(14.0),
                theme::MUTED,
            );
        }
    }
}

/// The second line under a card.
pub fn caption(item: &PlexItem) -> String {
    if let Some(c) = &item.caption {
        return c.clone();
    }
    match item.kind.as_str() {
        "episode" => match (item.parent_index, item.index) {
            (Some(s), Some(e)) => format!(
                "{} · S{s} E{e}",
                item.grandparent_title.clone().unwrap_or_default()
            ),
            _ => item.grandparent_title.clone().unwrap_or_default(),
        },
        "season" => item.title.clone(),
        _ => item.year.map(|y| y.to_string()).unwrap_or_default(),
    }
}

/// A focusable card (poster 2:3, or wide 16:9 backdrop). Enter/Space/click activate it.
pub fn card(
    ui: &mut Ui,
    images: &mut Images,
    s: &Session,
    item: &PlexItem,
    wide: bool,
    scale: f32,
) -> Response {
    let size = if wide { WIDE } else { POSTER } * scale;
    let (rect, resp) = ui.allocate_exact_size(vec2(size.x, size.y + 44.0), Sense::click());
    let img = Rect::from_min_size(rect.min, size);
    if ui.is_rect_visible(rect) {
        let path = if wide {
            item.art.as_deref().or(item.thumb.as_deref())
        } else if item.kind == "episode" {
            item.grandparent_thumb.as_deref().or(item.thumb.as_deref())
        } else {
            item.thumb.as_deref()
        };
        let ppp = ui.ctx().pixels_per_point();
        let on = s.on(item.server_id.as_deref());
        let tex = artwork(
            ui,
            images,
            &on,
            path,
            (size.x * ppp) as u32,
            (size.y * ppp) as u32,
        );
        paint_image(ui, img, tex.as_ref(), &item.title);
        let p = ui.painter();
        if let Some(pr) = item.progress() {
            let bar = Rect::from_min_size(
                pos2(img.min.x, img.max.y - 4.0),
                vec2(img.width() * pr, 4.0),
            );
            p.rect_filled(
                Rect::from_min_size(pos2(img.min.x, img.max.y - 4.0), vec2(img.width(), 4.0)),
                0.0,
                Color32::from_black_alpha(160),
            );
            p.rect_filled(bar, 0.0, theme::ACCENT);
        } else if item.is_watched() {
            let r = Rect::from_min_size(pos2(img.max.x - 26.0, img.min.y + 6.0), vec2(20.0, 20.0));
            p.rect_filled(r, theme::RADIUS, theme::ACCENT);
            p.text(
                r.center(),
                Align2::CENTER_CENTER,
                "W",
                FontId::proportional(13.0),
                theme::TEXT_ON_ACCENT,
            );
        } else if let Some(n) = item.unwatched_count() {
            let r = Rect::from_min_size(pos2(img.max.x - 34.0, img.min.y + 6.0), vec2(28.0, 20.0));
            p.rect_filled(r, theme::RADIUS, theme::ACCENT);
            p.text(
                r.center(),
                Align2::CENTER_CENTER,
                n.to_string(),
                FontId::proportional(13.0),
                theme::TEXT_ON_ACCENT,
            );
        }
        if resp.has_focus() || resp.hovered() {
            p.rect_stroke(
                img.expand(2.0),
                theme::RADIUS,
                Stroke::new(3.0, theme::FOCUS),
                StrokeKind::Outside,
            );
        }
        let t = Rect::from_min_size(pos2(rect.min.x, img.max.y + 4.0), vec2(size.x, 20.0));
        p.text(
            t.left_top(),
            Align2::LEFT_TOP,
            elide(&item.title, size.x, 15.0),
            FontId::proportional(15.0),
            theme::TEXT,
        );
        p.text(
            pos2(t.min.x, t.min.y + 20.0),
            Align2::LEFT_TOP,
            elide(&caption(item), size.x, 13.0),
            FontId::proportional(13.0),
            theme::MUTED,
        );
    }
    if resp.gained_focus() {
        resp.scroll_to_me(None);
    }
    resp
}

/// Cuts `s` to about the characters that fit `width` at `size` px.
pub fn elide(s: &str, width: f32, size: f32) -> String {
    let max = ((width / (size * 0.52)) as usize).max(4);
    if s.chars().count() <= max {
        s.to_string()
    } else {
        format!("{}…", s.chars().take(max - 1).collect::<String>())
    }
}

/// A chip: outlined, white when focused, cyan outline when selected.
pub fn chip(ui: &mut Ui, label: &str, selected: bool) -> Response {
    let b = egui::Button::new(egui::RichText::new(label).size(15.0).color(if selected {
        theme::ACCENT
    } else {
        theme::TEXT
    }))
    .fill(theme::SURFACE)
    .stroke(Stroke::new(
        if selected { 2.0 } else { 1.0 },
        if selected {
            theme::ACCENT
        } else {
            theme::STROKE
        },
    ))
    .corner_radius(theme::RADIUS);
    let r = ui.add(b);
    if r.has_focus() {
        ui.painter().rect_stroke(
            r.rect,
            theme::RADIUS,
            Stroke::new(2.0, theme::FOCUS),
            StrokeKind::Outside,
        );
    }
    r
}

/// Filled primary button (light; cyan when focused or hovered).
pub fn primary(ui: &mut Ui, label: &str) -> Response {
    let b = egui::Button::new(
        egui::RichText::new(label)
            .size(17.0)
            .strong()
            .color(theme::TEXT_ON_ACCENT),
    )
    .fill(theme::TEXT)
    .corner_radius(theme::RADIUS)
    .min_size(vec2(120.0, 40.0));
    let r = ui.add(b);
    if r.has_focus() || r.hovered() {
        ui.painter()
            .rect_filled(r.rect, theme::RADIUS, theme::ACCENT);
        ui.painter().text(
            r.rect.center(),
            Align2::CENTER_CENTER,
            label,
            FontId::proportional(17.0),
            theme::TEXT_ON_ACCENT,
        );
    }
    r
}

/// Translucent secondary button.
pub fn button(ui: &mut Ui, label: &str) -> Response {
    let r = ui.add(
        egui::Button::new(egui::RichText::new(label).size(16.0))
            .fill(theme::STROKE)
            .corner_radius(theme::RADIUS)
            .min_size(vec2(100.0, 40.0)),
    );
    if r.has_focus() {
        ui.painter()
            .rect_filled(r.rect, theme::RADIUS, theme::ACCENT);
        ui.painter().text(
            r.rect.center(),
            Align2::CENTER_CENTER,
            label,
            FontId::proportional(16.0),
            theme::TEXT_ON_ACCENT,
        );
    }
    r
}

pub fn row_title(ui: &mut Ui, title: &str) {
    ui.add_space(6.0);
    ui.label(egui::RichText::new(title).size(20.0).strong());
}

/// Loading / error line; returns true when Retry was pressed.
pub fn status(ui: &mut Ui, text: &str, retry: bool) -> bool {
    ui.add_space(40.0);
    ui.vertical_centered(|ui| {
        ui.label(
            egui::RichText::new(text)
                .size(18.0)
                .color(theme::TEXT_SECONDARY),
        );
        retry && button(ui, "Retry").clicked()
    })
    .inner
}

/// "1h 32m" / "47m".
pub fn runtime(ms: i64) -> String {
    let m = (ms / 60_000).max(0);
    if m >= 60 {
        format!("{}h {:02}m", m / 60, m % 60)
    } else {
        format!("{m}m")
    }
}

/// "1:02:03" / "4:05".
pub fn clock(ms: i64) -> String {
    let s = (ms / 1000).max(0);
    let (h, m, sec) = (s / 3600, (s % 3600) / 60, s % 60);
    if h > 0 {
        format!("{h}:{m:02}:{sec:02}")
    } else {
        format!("{m}:{sec:02}")
    }
}

/// `s` without the emoji egui's fonts can't draw (the sync server prefixes channel names with 📺).
pub fn plain(s: &str) -> String {
    s.chars()
        .filter(|c| {
            let u = *c as u32;
            !((0x1F000..=0x1FAFF).contains(&u)
                || (0x2600..=0x27BF).contains(&u)
                || (0xFE00..=0xFE0F).contains(&u)
                || u == 0x200D)
        })
        .collect::<String>()
        .trim()
        .to_string()
}

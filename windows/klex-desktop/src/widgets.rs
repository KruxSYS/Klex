//! Shared pieces: cards, rows, chips, buttons, status lines.

use egui::{Rect, Response, Ui, Vec2, vec2};
use klex_core::model::PlexItem;

use crate::app::Session;
use crate::images::{Art, Images};
use crate::theme;
use crate::ui::cards::CardOpts;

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
    artwork_fade(ui, images, s, path, w, h).map(|a| a.tex)
}

/// [`artwork`] with its fade-in opacity.
pub fn artwork_fade(
    ui: &Ui,
    images: &mut Images,
    s: &Session,
    path: Option<&str>,
    w: u32,
    h: u32,
) -> Option<Art> {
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
        return images.get_art(ui.ctx(), &key, url, vec![]);
    }
    let url = klex_core::plex::playback::image_url(&s.server.base_url, None, Some(path), w, h);
    images.get_art(
        ui.ctx(),
        &key,
        url,
        vec![("X-Plex-Token", s.server.access_token.clone())],
    )
}

/// Artwork (cover crop) or a titled placeholder.
pub fn paint_image(ui: &Ui, rect: Rect, tex: Option<&egui::TextureHandle>, fallback: &str) {
    let art = tex.map(|t| Art {
        tex: t.clone(),
        alpha: 1.0,
    });
    crate::ui::cards::paint_art(ui, rect, art.as_ref(), fallback);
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
    let w = if wide { WIDE.x } else { POSTER.x } * scale;
    let mut o = if wide {
        CardOpts::wide(w)
    } else {
        CardOpts::poster(w)
    };
    o.playable = false;
    crate::ui::cards::media_card(ui, images, s, item, o).resp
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

/// A chip: outlined, cyan outline when selected.
pub fn chip(ui: &mut Ui, label: &str, selected: bool) -> Response {
    crate::ui::inputs::chip(ui, label, selected)
}

/// Filled primary button (cyan).
pub fn primary(ui: &mut Ui, label: &str) -> Response {
    crate::ui::buttons::primary(ui, None, label)
}

/// Outlined secondary button.
pub fn button(ui: &mut Ui, label: &str) -> Response {
    crate::ui::buttons::secondary(ui, None, label)
}

pub fn row_title(ui: &mut Ui, title: &str) {
    ui.add_space(theme::SP_3);
    crate::ui::layout::section_header(ui, None, title);
}

/// Loading / error line; returns true when Retry was pressed.
pub fn status(ui: &mut Ui, text: &str, retry: bool) -> bool {
    use crate::ui::feedback::{StateKind, state_view};
    let kind = if retry {
        StateKind::Error
    } else if text.ends_with('…') {
        StateKind::Loading
    } else {
        StateKind::Empty
    };
    state_view(ui, kind, "", text, retry.then_some("Retry"))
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

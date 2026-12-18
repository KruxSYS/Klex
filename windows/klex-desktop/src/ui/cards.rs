//! Media cards: poster (2:3) and wide (16:9) with progress, watched / unwatched / downloaded
//! badges and a hover lift with a play affordance; list rows; round person cards; skeletons.

use egui::{Align2, CursorIcon, Rect, Response, Sense, Stroke, StrokeKind, Ui, Vec2, pos2, vec2};
use klex_core::model::PlexItem;

use crate::app::Session;
use crate::images::{Art, Images};
use crate::theme;
use crate::ui::focus::{self, State};
use crate::ui::inputs::{Tone, paint_badge};
use crate::ui::layout::{self, Dir};
use crate::ui::{feedback, icons, motion};

/// Height of the two caption lines under a card.
pub const CAPTION_H: f32 = 46.0;

pub struct CardOut {
    pub resp: Response,
    /// The hover play square was clicked (play / resume instead of opening Details).
    pub play: bool,
}

#[derive(Clone, Copy)]
pub struct CardOpts {
    pub wide: bool,
    pub width: f32,
    pub downloaded: bool,
    /// Show the play square on hover (rows of playable items).
    pub playable: bool,
}

impl CardOpts {
    pub fn poster(width: f32) -> CardOpts {
        CardOpts {
            wide: false,
            width,
            downloaded: false,
            playable: true,
        }
    }
    pub fn wide(width: f32) -> CardOpts {
        CardOpts {
            wide: true,
            width,
            downloaded: false,
            playable: true,
        }
    }
    pub fn art_size(&self) -> Vec2 {
        if self.wide {
            vec2(self.width, (self.width * 9.0 / 16.0).round())
        } else {
            vec2(self.width, (self.width * 1.5).round())
        }
    }
    pub fn size(&self) -> Vec2 {
        self.art_size() + vec2(0.0, CAPTION_H)
    }
}

/// The artwork path a card shows.
pub fn card_path(item: &PlexItem, wide: bool) -> Option<&str> {
    if wide {
        item.art.as_deref().or(item.thumb.as_deref())
    } else if item.kind == "episode" {
        item.grandparent_thumb.as_deref().or(item.thumb.as_deref())
    } else {
        item.thumb.as_deref()
    }
}

/// Artwork through the item's server at `size` points.
pub fn art_for(
    ui: &Ui,
    images: &mut Images,
    s: &Session,
    item: &PlexItem,
    path: Option<&str>,
    size: Vec2,
) -> Option<Art> {
    let ppp = ui.ctx().pixels_per_point();
    let on = s.on(item.server_id.as_deref());
    crate::widgets::artwork_fade(
        ui,
        images,
        &on,
        path,
        ((size.x * ppp) as u32).min(1920),
        ((size.y * ppp) as u32).min(1920),
    )
}

/// Paints artwork (cover crop, fade-in) or a titled placeholder.
pub fn paint_art(ui: &Ui, rect: Rect, art: Option<&Art>, fallback: &str) {
    let p = ui.painter_at(rect);
    p.rect_filled(rect, theme::RADIUS, theme::SURFACE_RAISED);
    match art {
        Some(a) => {
            let size = a.tex.resolution_vec2();
            layout::paint_cover(&p, rect, a.tex.id(), size, a.alpha, 0.35);
        }
        None => {
            p.text(
                rect.center(),
                Align2::CENTER_CENTER,
                crate::widgets::elide(fallback, rect.width() - 16.0, 13.0),
                theme::meta(),
                theme::MUTED,
            );
        }
    }
}

pub fn media_card(
    ui: &mut Ui,
    images: &mut Images,
    s: &Session,
    item: &PlexItem,
    o: CardOpts,
) -> CardOut {
    let art_size = o.art_size();
    let (rect, resp) = ui.allocate_exact_size(o.size(), Sense::click());
    let mut play = false;
    let art_rect = Rect::from_min_size(rect.min, art_size);
    if ui.is_rect_visible(rect.expand(12.0)) {
        let st = State::of(ui, &resp);
        let lit = motion::fade(ui.ctx(), resp.id.with("lit"), st.lit(), theme::FAST);
        let lift = motion::movement(ui.ctx(), resp.id.with("lift"), st.lit(), theme::FAST * 1.5);
        let img = Rect::from_center_size(
            art_rect.center(),
            art_size * (1.0 + motion::scale(0.04) * lift),
        );
        let art = art_for(ui, images, s, item, card_path(item, o.wide), art_size);
        // Paint on a layer above the row so the lifted card isn't covered by its neighbours.
        paint_art(ui, img, art.as_ref(), &item.title);
        let p = ui.painter().clone();
        // Hover: a bottom scrim and the play square.
        if lit > 0.01 {
            let sh = Rect::from_min_max(pos2(img.min.x, img.max.y - img.height() * 0.5), img.max);
            layout::scrim(
                &p,
                sh,
                Dir::Down,
                theme::bg_alpha(0.0),
                theme::bg_alpha(0.75 * lit),
            );
            if o.playable {
                let sq = Rect::from_center_size(img.center(), vec2(44.0, 44.0));
                let hot = ui.rect_contains_pointer(sq);
                p.rect_filled(
                    sq,
                    theme::RADIUS,
                    theme::ACCENT.gamma_multiply(lit * if hot { 1.0 } else { 0.92 }),
                );
                p.text(
                    sq.center() + vec2(1.5, 0.0),
                    Align2::CENTER_CENTER,
                    icons::PLAY,
                    theme::icon(20.0),
                    theme::TEXT_ON_ACCENT.gamma_multiply(lit),
                );
                if hot && resp.clicked() {
                    play = true;
                }
            }
            if let Some(d) = item
                .duration_ms
                .filter(|_| item.kind != "show" && item.kind != "season")
            {
                let left = if item.view_offset_ms > 0 {
                    format!("{} left", crate::widgets::runtime(d - item.view_offset_ms))
                } else {
                    crate::widgets::runtime(d)
                };
                p.text(
                    pos2(img.min.x + 8.0, img.max.y - 10.0),
                    Align2::LEFT_BOTTOM,
                    left,
                    theme::meta(),
                    theme::TEXT.gamma_multiply(lit),
                );
            }
        }
        // Progress, flush along the bottom.
        if let Some(pr) = item.progress() {
            let bar = Rect::from_min_size(pos2(img.min.x, img.max.y - 4.0), vec2(img.width(), 4.0));
            p.rect_filled(bar, 0.0, theme::black_alpha(0.6));
            p.rect_filled(
                Rect::from_min_size(bar.min, vec2(bar.width() * pr, 4.0)),
                0.0,
                theme::ACCENT,
            );
        }
        // Badges, top-right: watched ✓ / unwatched count; downloaded ↓ / Seerr status top-left.
        let tr = pos2(img.max.x - 6.0, img.min.y + 6.0);
        if item.progress().is_none() && item.is_watched() {
            let r = Rect::from_min_size(pos2(tr.x - 22.0, tr.y), vec2(22.0, 22.0));
            p.rect_filled(r, theme::RADIUS, theme::ACCENT);
            p.text(
                r.center(),
                Align2::CENTER_CENTER,
                icons::CHECK,
                theme::icon(14.0),
                theme::TEXT_ON_ACCENT,
            );
        } else if let Some(n) = item.unwatched_count().filter(|n| *n > 0) {
            paint_badge(ui, &p, tr, Align2::RIGHT_TOP, &n.to_string(), Tone::Accent);
        }
        let mut tl = pos2(img.min.x + 6.0, img.min.y + 6.0);
        if o.downloaded {
            let r = Rect::from_min_size(tl, vec2(22.0, 22.0));
            p.rect_filled(r, theme::RADIUS, theme::BLUE);
            p.text(
                r.center(),
                Align2::CENTER_CENTER,
                icons::DOWNLOAD,
                theme::icon(14.0),
                theme::TEXT_ON_BADGE,
            );
            tl.x += 28.0;
        }
        if let Some(b) = &item.badge {
            let tone = match item.badge_color {
                Some(klex_core::model::BadgeColor::Green) => Tone::Green,
                Some(klex_core::model::BadgeColor::Blue) => Tone::Blue,
                Some(klex_core::model::BadgeColor::Amber) => Tone::Amber,
                Some(klex_core::model::BadgeColor::Coral) => Tone::Coral,
                _ => Tone::Outline,
            };
            paint_badge(ui, &p, tl, Align2::LEFT_TOP, b, tone);
        }
        // Hover / focus ring.
        if lit > 0.01 {
            p.rect_stroke(
                img.expand(1.0),
                theme::RADIUS,
                Stroke::new(
                    2.0,
                    theme::FOCUS.gamma_multiply(if st.focused { 1.0 } else { 0.85 * lit }),
                ),
                StrokeKind::Outside,
            );
        }
        focus::ring(ui, st, img);
        // Caption.
        let t = pos2(rect.min.x, art_rect.max.y + 8.0);
        p.text(
            t,
            Align2::LEFT_TOP,
            crate::widgets::elide(&item.title, o.width, 14.0),
            theme::strong_sized(14.0),
            theme::mix(theme::TEXT_SECONDARY, theme::TEXT, lit),
        );
        p.text(
            t + vec2(0.0, 20.0),
            Align2::LEFT_TOP,
            crate::widgets::elide(&crate::widgets::caption(item), o.width, 12.5),
            theme::meta(),
            theme::MUTED,
        );
    }
    if resp.gained_focus() {
        resp.scroll_to_me(None);
    }
    let resp = if resp.hovered() {
        resp.on_hover_cursor(CursorIcon::PointingHand)
    } else {
        resp
    };
    CardOut { resp, play }
}

/// A list row (library list view, search episodes): small art, title, meta, state.
pub fn list_row(
    ui: &mut Ui,
    images: &mut Images,
    s: &Session,
    item: &PlexItem,
    meta: &str,
) -> CardOut {
    let h = 76.0;
    let (rect, resp) = ui.allocate_exact_size(vec2(ui.available_width(), h), Sense::click());
    if ui.is_rect_visible(rect) {
        let st = State::of(ui, &resp);
        let lit = motion::fade(ui.ctx(), resp.id.with("lit"), st.lit(), theme::FAST);
        let p = ui.painter().clone();
        p.rect_filled(rect, theme::RADIUS, theme::white_alpha(0.05 * lit));
        let wide = item.kind == "episode";
        let a = if wide {
            vec2(110.0, 62.0)
        } else {
            vec2(42.0, 62.0)
        };
        let ar = Rect::from_min_size(pos2(rect.min.x + 8.0, rect.center().y - a.y / 2.0), a);
        let art = art_for(
            ui,
            images,
            s,
            item,
            card_path(item, false)
                .filter(|_| !wide)
                .or(item.thumb.as_deref()),
            a,
        );
        paint_art(ui, ar, art.as_ref(), "");
        if let Some(pr) = item.progress() {
            feedback::progress_bar(
                &p,
                Rect::from_min_size(pos2(ar.min.x, ar.max.y - 3.0), vec2(ar.width(), 3.0)),
                pr,
                theme::ACCENT,
            );
        }
        let x = ar.max.x + 16.0;
        p.text(
            pos2(x, rect.center().y - 11.0),
            Align2::LEFT_CENTER,
            &item.title,
            theme::strong(),
            theme::TEXT,
        );
        p.text(
            pos2(x, rect.center().y + 11.0),
            Align2::LEFT_CENTER,
            meta,
            theme::meta(),
            theme::MUTED,
        );
        if item.is_watched() && item.progress().is_none() {
            p.text(
                pos2(rect.max.x - 16.0, rect.center().y),
                Align2::RIGHT_CENTER,
                icons::CHECK,
                theme::icon(16.0),
                theme::ACCENT,
            );
        }
        p.hline(rect.x_range(), rect.max.y, theme::HAIRLINE);
        focus::ring(ui, st, rect);
    }
    let resp = if resp.hovered() {
        resp.on_hover_cursor(CursorIcon::PointingHand)
    } else {
        resp
    };
    CardOut { resp, play: false }
}

/// A skeleton card of `o`'s size (art block + two caption bars).
pub fn skeleton_card(ui: &mut Ui, o: CardOpts) -> Response {
    let (rect, resp) = ui.allocate_exact_size(o.size(), Sense::hover());
    if ui.is_rect_visible(rect) {
        let art = Rect::from_min_size(rect.min, o.art_size());
        feedback::skeleton(ui, art);
        feedback::skeleton(
            ui,
            Rect::from_min_size(
                pos2(rect.min.x, art.max.y + 10.0),
                vec2(o.width * 0.7, 10.0),
            ),
        );
        feedback::skeleton(
            ui,
            Rect::from_min_size(pos2(rect.min.x, art.max.y + 28.0), vec2(o.width * 0.4, 8.0)),
        );
    }
    resp
}

/// A round person card (cast & crew): photo or initials, name, role.
pub fn person_card(ui: &mut Ui, art: Option<&Art>, name: &str, role: &str, width: f32) -> Response {
    let (rect, resp) = ui.allocate_exact_size(vec2(width, width + 46.0), Sense::click());
    if ui.is_rect_visible(rect) {
        let st = State::of(ui, &resp);
        let lit = motion::fade(ui.ctx(), resp.id.with("lit"), st.lit(), theme::FAST);
        let c = pos2(rect.center().x, rect.min.y + width / 2.0);
        let r = width / 2.0 - 4.0;
        let p = ui.painter();
        match art {
            Some(a) => layout::paint_round(p, c, r, a.tex.id(), a.tex.resolution_vec2(), a.alpha),
            None => layout::paint_avatar(p, c, r, name),
        }
        p.circle_stroke(
            c,
            r + 2.0,
            Stroke::new(2.0, theme::FOCUS.gamma_multiply(lit)),
        );
        p.text(
            pos2(rect.center().x, rect.min.y + width + 6.0),
            Align2::CENTER_TOP,
            crate::widgets::elide(name, width, 13.5),
            theme::strong_sized(13.5),
            theme::TEXT,
        );
        p.text(
            pos2(rect.center().x, rect.min.y + width + 25.0),
            Align2::CENTER_TOP,
            crate::widgets::elide(role, width, 12.0),
            theme::meta(),
            theme::MUTED,
        );
    }
    if resp.hovered() {
        resp.on_hover_cursor(CursorIcon::PointingHand)
    } else {
        resp
    }
}

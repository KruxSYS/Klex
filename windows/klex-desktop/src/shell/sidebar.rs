//! The sidebar: the Klex mark, primary items, libraries grouped by source (merged Movies / TV
//! Shows first), Settings and the profile pinned at the bottom. It collapses to icons (toggle, or
//! by itself below 1280 pt with Settings › Appearance › Sidebar on Automatic) and animates its
//! width over `theme::BASE`.

use egui::{Align2, CursorIcon, Id, Rect, Response, RichText, Sense, Stroke, Ui, pos2, vec2};

use crate::theme;
use crate::ui::focus::{self, State};
use crate::ui::inputs::{Tone, paint_badge};
use crate::ui::{icons, motion, text};

pub const EXPANDED_W: f32 = 232.0;
pub const COLLAPSED_W: f32 = 64.0;
/// Automatic mode expands the sidebar in windows at least this wide (points).
pub const AUTO_EXPAND_AT: f32 = 1280.0;

/// One row: where it goes (`T`, the app's root), its icon, label and an optional badge.
pub struct NavItem<T> {
    pub target: T,
    pub icon: &'static str,
    pub label: String,
    pub badge: Option<(String, Tone)>,
    /// Shown in the collapsed tooltip (e.g. the library's source).
    pub hint: String,
}

pub struct LibGroup<T> {
    /// `PLEX · ALICE'S PLEX` (None when there is only one source).
    pub heading: Option<String>,
    pub items: Vec<NavItem<T>>,
}

pub struct Model<T> {
    pub selected: T,
    pub primary: Vec<NavItem<T>>,
    pub groups: Vec<LibGroup<T>>,
    pub settings: NavItem<T>,
    pub user: String,
    pub user_sub: String,
    pub can_switch_user: bool,
    /// The Plex server being watched from, when the account has more than one to pick.
    pub plex_server: Option<String>,
}

pub enum Pick<T> {
    Go(T),
    SwitchUser,
    /// Pick another Plex server.
    SwitchServer,
}

/// Collapse state: the user's toggle holds until the window crosses the auto threshold.
#[derive(Default)]
pub struct SidebarState {
    manual: Option<bool>,
    last_wide: Option<bool>,
}

impl SidebarState {
    /// Whether the sidebar is expanded this frame, for `mode` (settings `sidebarMode`).
    pub fn expanded(&mut self, mode: &str, window_w: f32) -> bool {
        use klex_core::settings::sidebar_mode as sm;
        let wide = window_w >= AUTO_EXPAND_AT;
        if self.last_wide != Some(wide) {
            self.last_wide = Some(wide);
            self.manual = None;
        }
        match mode {
            sm::EXPANDED => self.manual.unwrap_or(true),
            sm::COLLAPSED => self.manual.unwrap_or(false),
            _ => self.manual.unwrap_or(wide),
        }
    }
    pub fn toggle(&mut self, now_expanded: bool) {
        self.manual = Some(!now_expanded);
    }
}

/// Draws the sidebar as a left panel; returns what was picked.
pub fn show<T: PartialEq + Copy>(
    ui: &mut Ui,
    model: &Model<T>,
    state: &mut SidebarState,
    mode: &str,
) -> Option<Pick<T>> {
    let ctx = ui.ctx().clone();
    let expanded = state.expanded(mode, ctx.content_rect().width());
    let t = motion::movement(&ctx, Id::unique("klex-sidebar-w"), expanded, theme::BASE);
    let w = egui::lerp(COLLAPSED_W..=EXPANDED_W, t);
    let mut pick = None;
    let mut toggle = false;
    egui::Panel::left("klex-sidebar")
        .exact_size(w)
        .resizable(false)
        .frame(egui::Frame::NONE.fill(theme::SURFACE))
        .show(ui, |ui| {
            let full = ui.max_rect();
            // The hairline on the right edge.
            ui.painter().vline(
                full.max.x - 0.5,
                full.y_range(),
                Stroke::new(1.0, theme::STROKE),
            );
            let labels = t > 0.55;
            let label_a = ((t - 0.55) / 0.45).clamp(0.0, 1.0);
            // Header: the K mark + wordmark, and the collapse toggle.
            let head = Rect::from_min_size(full.min, vec2(full.width(), 72.0));
            {
                let p = ui.painter();
                let mark = Rect::from_min_size(
                    pos2(full.min.x + 18.0, head.min.y + 20.0),
                    vec2(28.0, 28.0),
                );
                paint_mark(p, mark);
                if labels {
                    p.text(
                        pos2(mark.max.x + 12.0, mark.center().y - 6.0),
                        Align2::LEFT_CENTER,
                        "Klex",
                        egui::FontId::new(20.0, theme::family(theme::F_BLACK)),
                        theme::TEXT.gamma_multiply(label_a),
                    );
                    p.text(
                        pos2(mark.max.x + 12.0, mark.center().y + 12.0),
                        Align2::LEFT_CENTER,
                        "BY KRUXSYS",
                        theme::label(),
                        theme::ACCENT.gamma_multiply(label_a),
                    );
                }
            }
            let tog = if labels {
                Rect::from_min_size(pos2(full.max.x - 44.0, head.min.y + 18.0), vec2(32.0, 32.0))
            } else {
                Rect::from_min_size(pos2(full.min.x + 16.0, head.max.y), vec2(32.0, 32.0))
            };
            let tr = icon_hit(
                ui,
                tog,
                Id::unique("klex-sidebar-toggle"),
                if expanded {
                    icons::SIDEBAR_CLOSE
                } else {
                    icons::SIDEBAR_OPEN
                },
            )
            .on_hover_text(if expanded {
                "Collapse the sidebar"
            } else {
                "Expand the sidebar"
            });
            if tr.clicked() {
                toggle = true;
            }
            // Bottom block: Settings + profile.
            let bottom_h = 44.0 + 64.0 + 8.0;
            let body = Rect::from_min_max(
                pos2(
                    full.min.x,
                    if labels { head.max.y } else { tog.max.y + 8.0 },
                ),
                pos2(full.max.x, full.max.y - bottom_h),
            );
            let bottom = Rect::from_min_max(pos2(full.min.x, full.max.y - bottom_h), full.max);
            ui.scope_builder(egui::UiBuilder::new().max_rect(body), |ui| {
                egui::ScrollArea::vertical()
                    .id_salt("klex-sidebar-scroll")
                    .scroll_bar_visibility(
                        egui::scroll_area::ScrollBarVisibility::VisibleWhenNeeded,
                    )
                    .show(ui, |ui| {
                        ui.spacing_mut().item_spacing.y = 2.0;
                        for it in &model.primary {
                            if row(ui, it, model.selected == it.target, labels, label_a).clicked() {
                                pick = Some(Pick::Go(it.target));
                            }
                        }
                        for (gi, g) in model.groups.iter().enumerate() {
                            ui.add_space(theme::SP_3);
                            let head_text = match (&g.heading, gi) {
                                (Some(h), _) => Some(h.clone()),
                                (None, 0) => Some("Libraries".to_string()),
                                _ => None,
                            };
                            if let Some(h) = head_text {
                                if labels {
                                    ui.horizontal(|ui| {
                                        ui.add_space(20.0);
                                        ui.set_opacity(label_a);
                                        ui.add(
                                            egui::Label::new(text::label_colored(
                                                &crate::widgets::elide(&h, w - 40.0, 11.0),
                                                if gi == 0 && g.heading.is_none() {
                                                    theme::ACCENT
                                                } else {
                                                    theme::MUTED
                                                },
                                            ))
                                            .truncate(),
                                        );
                                    });
                                    ui.add_space(theme::SP_1);
                                } else {
                                    let r = ui.available_rect_before_wrap();
                                    ui.painter().hline(
                                        r.min.x + 18.0..=r.max.x - 18.0,
                                        r.min.y + 2.0,
                                        Stroke::new(1.0, theme::STROKE),
                                    );
                                    ui.add_space(6.0);
                                }
                            }
                            for it in &g.items {
                                if row(ui, it, model.selected == it.target, labels, label_a)
                                    .clicked()
                                {
                                    pick = Some(Pick::Go(it.target));
                                }
                            }
                        }
                        ui.add_space(theme::SP_3);
                    });
            });
            ui.scope_builder(egui::UiBuilder::new().max_rect(bottom), |ui| {
                ui.spacing_mut().item_spacing.y = 2.0;
                let r = ui.max_rect();
                ui.painter()
                    .hline(r.x_range(), r.min.y, Stroke::new(1.0, theme::STROKE));
                ui.add_space(4.0);
                let s = &model.settings;
                if row(ui, s, model.selected == s.target, labels, label_a).clicked() {
                    pick = Some(Pick::Go(s.target));
                }
                if let Some(p) = profile(ui, model, labels, label_a) {
                    pick = Some(p);
                }
                if let Some(name) = &model.plex_server
                    && server_row(ui, name, labels, label_a)
                {
                    pick = Some(Pick::SwitchServer);
                }
            });
        });
    if toggle {
        state.toggle(expanded);
    }
    pick
}

/// The KruxSYS K mark: a cyan-bordered square with a K, as on the site header.
pub fn paint_mark(p: &egui::Painter, r: Rect) {
    p.rect_stroke(
        r,
        theme::RADIUS,
        Stroke::new(2.0, theme::ACCENT),
        egui::StrokeKind::Inside,
    );
    p.text(
        r.center() + vec2(0.5, 0.5),
        Align2::CENTER_CENTER,
        "K",
        egui::FontId::new(r.height() * 0.62, theme::family(theme::F_BLACK)),
        theme::TEXT,
    );
}

fn icon_hit(ui: &mut Ui, rect: Rect, id: Id, icon: &str) -> Response {
    let (r, lit) = crate::ui::buttons::hit(ui, rect, id);
    let p = ui.painter();
    p.rect_filled(rect, theme::RADIUS, theme::white_alpha(0.08 * lit));
    p.text(
        rect.center(),
        Align2::CENTER_CENTER,
        icon,
        theme::icon(17.0),
        theme::mix(theme::MUTED, theme::TEXT, lit),
    );
    r
}

fn row<T>(ui: &mut Ui, it: &NavItem<T>, selected: bool, labels: bool, label_a: f32) -> Response {
    let w = ui.available_width();
    let (rect, resp) = ui.allocate_exact_size(vec2(w, 40.0), Sense::click());
    let st = State::of(ui, &resp);
    let lit = motion::fade(ui.ctx(), resp.id.with("lit"), st.lit(), theme::FAST);
    let on = motion::fade(ui.ctx(), resp.id.with("on"), selected, theme::FAST);
    let inner = rect.shrink2(vec2(8.0, 0.0));
    let p = ui.painter();
    p.rect_filled(
        inner,
        theme::RADIUS,
        theme::mix(theme::white_alpha(0.06 * lit), theme::SURFACE_RAISED, on),
    );
    if on > 0.01 {
        p.rect_filled(
            Rect::from_min_size(inner.min, vec2(2.0, inner.height())),
            0.0,
            theme::ACCENT.gamma_multiply(on),
        );
    }
    let fg = theme::mix(
        theme::mix(theme::TEXT_SECONDARY, theme::TEXT, lit),
        theme::ACCENT,
        on,
    );
    let icon_x = rect.min.x + COLLAPSED_W / 2.0;
    p.text(
        pos2(icon_x, rect.center().y),
        Align2::CENTER_CENTER,
        it.icon,
        theme::icon(18.0),
        fg,
    );
    if labels {
        let max = inner.max.x - icon_x - 24.0 - if it.badge.is_some() { 44.0 } else { 0.0 };
        p.text(
            pos2(icon_x + 22.0, rect.center().y),
            Align2::LEFT_CENTER,
            crate::widgets::elide(&it.label, max, 14.5),
            theme::strong_sized(14.5),
            fg.gamma_multiply(label_a),
        );
        if let Some((b, tone)) = &it.badge {
            let pp = p.clone();
            paint_badge(
                ui,
                &pp,
                pos2(inner.max.x - 8.0, rect.center().y),
                Align2::RIGHT_CENTER,
                b,
                *tone,
            );
        }
    } else if it.badge.is_some() {
        p.circle_filled(
            pos2(icon_x + 11.0, rect.center().y - 10.0),
            4.0,
            theme::ACCENT,
        );
    }
    focus::ring(ui, st, inner);
    let resp = resp.on_hover_cursor(CursorIcon::PointingHand);
    if !labels {
        let tip = if it.hint.is_empty() {
            it.label.clone()
        } else {
            format!("{} · {}", it.label, it.hint)
        };
        resp.on_hover_text(tip)
    } else if it.label.chars().count() > 22 {
        resp.on_hover_text(&it.label)
    } else {
        resp
    }
}

fn profile<T: Copy>(ui: &mut Ui, model: &Model<T>, labels: bool, label_a: f32) -> Option<Pick<T>> {
    let w = ui.available_width();
    let (rect, resp) = ui.allocate_exact_size(vec2(w, 60.0), Sense::click());
    let st = State::of(ui, &resp);
    let lit = motion::fade(ui.ctx(), resp.id.with("lit"), st.lit(), theme::FAST);
    let inner = rect.shrink2(vec2(8.0, 6.0));
    let p = ui.painter();
    p.rect_filled(inner, theme::RADIUS, theme::white_alpha(0.06 * lit));
    let c = pos2(rect.min.x + COLLAPSED_W / 2.0, rect.center().y);
    crate::ui::layout::paint_avatar(p, c, 15.0, &model.user);
    if labels {
        p.text(
            pos2(c.x + 24.0, rect.center().y - 9.0),
            Align2::LEFT_CENTER,
            crate::widgets::elide(&model.user, inner.max.x - c.x - 56.0, 14.0),
            theme::strong_sized(14.0),
            theme::TEXT.gamma_multiply(label_a),
        );
        p.text(
            pos2(c.x + 24.0, rect.center().y + 9.0),
            Align2::LEFT_CENTER,
            crate::widgets::elide(&model.user_sub, inner.max.x - c.x - 56.0, 12.0),
            theme::meta(),
            theme::MUTED.gamma_multiply(label_a),
        );
        if model.can_switch_user {
            p.text(
                pos2(inner.max.x - 14.0, rect.center().y),
                Align2::CENTER_CENTER,
                icons::SWITCH,
                theme::icon(15.0),
                theme::mix(theme::MUTED, theme::TEXT, lit).gamma_multiply(label_a),
            );
        }
    }
    focus::ring(ui, st, inner);
    let resp = resp.on_hover_cursor(CursorIcon::PointingHand);
    let resp = if model.can_switch_user {
        resp.on_hover_text(RichText::new(format!("{} · Switch user", model.user)))
    } else {
        resp.on_hover_text(&model.user)
    };
    if resp.clicked() {
        return Some(if model.can_switch_user {
            Pick::SwitchUser
        } else {
            Pick::Go(model.settings.target)
        });
    }
    None
}

/// The Plex server row under the profile (Android's rail header has the same): click to pick
/// another server.
fn server_row(ui: &mut Ui, name: &str, labels: bool, label_a: f32) -> bool {
    let w = ui.available_width();
    let (rect, resp) = ui.allocate_exact_size(vec2(w, 40.0), Sense::click());
    let st = State::of(ui, &resp);
    let lit = motion::fade(ui.ctx(), resp.id.with("lit"), st.lit(), theme::FAST);
    let inner = rect.shrink2(vec2(8.0, 4.0));
    let p = ui.painter();
    p.rect_filled(inner, theme::RADIUS, theme::white_alpha(0.06 * lit));
    let c = pos2(rect.min.x + COLLAPSED_W / 2.0, rect.center().y);
    p.text(
        c,
        Align2::CENTER_CENTER,
        icons::SERVER,
        theme::icon(16.0),
        theme::mix(theme::MUTED, theme::TEXT, lit),
    );
    if labels {
        p.text(
            pos2(c.x + 24.0, rect.center().y),
            Align2::LEFT_CENTER,
            crate::widgets::elide(name, inner.max.x - c.x - 56.0, 13.0),
            theme::body(),
            theme::TEXT_SECONDARY.gamma_multiply(label_a),
        );
        p.text(
            pos2(inner.max.x - 14.0, rect.center().y),
            Align2::CENTER_CENTER,
            icons::CHEVRON_DOWN,
            theme::icon(15.0),
            theme::mix(theme::MUTED, theme::TEXT, lit).gamma_multiply(label_a),
        );
    }
    focus::ring(ui, st, inner);
    resp.on_hover_cursor(CursorIcon::PointingHand)
        .on_hover_text(format!("{name} · Switch Plex server"))
        .clicked()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn auto_follows_width_and_toggle_holds_until_threshold() {
        let mut s = SidebarState::default();
        assert!(s.expanded("auto", 1400.0));
        assert!(!s.expanded("auto", 1000.0));
        s.toggle(false); // user expands while narrow
        assert!(s.expanded("auto", 1000.0));
        assert!(s.expanded("auto", 1100.0));
        // Crossing the threshold drops the manual choice.
        assert!(s.expanded("auto", 1400.0));
        assert!(!s.expanded("auto", 1000.0));
        assert!(!s.expanded("collapsed", 1400.0) || s.manual.is_some());
        let mut f = SidebarState::default();
        assert!(f.expanded("expanded", 900.0));
        assert!(!SidebarState::default().expanded("collapsed", 1900.0));
    }
}

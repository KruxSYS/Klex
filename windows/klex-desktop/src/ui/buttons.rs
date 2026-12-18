//! Buttons: primary (cyan fill, dark mono uppercase), secondary (outlined), ghost, danger and
//! square icon buttons. Hover and press animate over `theme::FAST`; keyboard focus adds the ring.

use egui::{
    Align2, Color32, CursorIcon, Rect, Response, RichText, Role, Sense, Stroke, StrokeKind,
    TextWrapMode, Ui, Vec2, WidgetInfo, WidgetText, vec2,
};

use crate::theme;
use crate::ui::focus::{self, State};
use crate::ui::motion;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Kind {
    Primary,
    Secondary,
    Ghost,
    Danger,
}

/// A button; build with [`Btn::new`] or the shorthands below.
pub struct Btn<'a> {
    kind: Kind,
    icon: Option<&'a str>,
    label: &'a str,
    small: bool,
    min_width: f32,
    selected: bool,
    tooltip: Option<&'a str>,
}

impl<'a> Btn<'a> {
    pub fn new(kind: Kind, icon: Option<&'a str>, label: &'a str) -> Btn<'a> {
        Btn {
            kind,
            icon,
            label,
            small: false,
            min_width: 0.0,
            selected: false,
            tooltip: None,
        }
    }
    pub fn small(mut self) -> Self {
        self.small = true;
        self
    }
    pub fn min_width(mut self, w: f32) -> Self {
        self.min_width = w;
        self
    }
    /// Ghost/icon buttons: shows the cyan "on" colour (e.g. subtitles on).
    pub fn selected(mut self, on: bool) -> Self {
        self.selected = on;
        self
    }
    pub fn tooltip(mut self, t: &'a str) -> Self {
        self.tooltip = Some(t);
        self
    }

    pub fn show(self, ui: &mut Ui) -> Response {
        let h = if self.small { 32.0 } else { 40.0 };
        let text = self.label.to_uppercase();
        let galley = (!text.is_empty()).then(|| {
            WidgetText::from(
                RichText::new(&text)
                    .font(theme::button_font(self.small))
                    .extra_letter_spacing(theme::BUTTON_TRACKING),
            )
            .into_galley(
                ui,
                Some(TextWrapMode::Extend),
                f32::INFINITY,
                egui::TextStyle::Button,
            )
        });
        let icon = self.icon.map(|g| {
            WidgetText::from(RichText::new(g).font(theme::icon(if self.small {
                15.0
            } else {
                17.0
            })))
            .into_galley(
                ui,
                Some(TextWrapMode::Extend),
                f32::INFINITY,
                egui::TextStyle::Button,
            )
        });
        let pad = if self.small { 12.0 } else { 18.0 };
        let gap = 8.0;
        let tw = galley.as_ref().map(|g| g.size().x).unwrap_or(0.0);
        let iw = icon.as_ref().map(|g| g.size().x).unwrap_or(0.0);
        let w = match (&galley, &icon) {
            (None, _) => h,
            (Some(_), None) => tw + pad * 2.0,
            (Some(_), Some(_)) => iw + gap + tw + pad * 2.0,
        }
        .max(self.min_width);
        let (rect, resp) = ui.allocate_exact_size(vec2(w, h), Sense::click());
        resp.widget_info(|| {
            WidgetInfo::labeled(
                Role::Button,
                ui.is_enabled(),
                self.tooltip.unwrap_or(self.label),
            )
        });
        if ui.is_rect_visible(rect) {
            let st = State::of(ui, &resp);
            let (fill, stroke, fg) = colours(ui, &resp, self.kind, st, self.selected);
            let mut p = ui.painter().clone();
            if st.disabled {
                p.multiply_opacity(0.4);
            }
            p.rect(rect, theme::RADIUS, fill, stroke, StrokeKind::Inside);
            let content_w = match (&galley, &icon) {
                (Some(_), Some(_)) => iw + gap + tw,
                (Some(_), None) => tw,
                (None, Some(_)) => iw,
                (None, None) => 0.0,
            };
            let mut x = rect.center().x - content_w / 2.0;
            if let Some(g) = icon {
                let pos = Align2::LEFT_CENTER
                    .anchor_size(egui::pos2(x, rect.center().y), g.size())
                    .min;
                x += iw + gap;
                p.galley(pos, g, fg);
            }
            if let Some(g) = galley {
                let pos = Align2::LEFT_CENTER
                    .anchor_size(egui::pos2(x, rect.center().y + 0.5), g.size())
                    .min;
                p.galley(pos, g, fg);
            }
            focus::ring(ui, st, rect);
        }
        let resp = if resp.hovered() && ui.is_enabled() {
            resp.on_hover_cursor(CursorIcon::PointingHand)
        } else {
            resp
        };
        match self.tooltip {
            Some(t) if !t.is_empty() => resp.on_hover_text(t),
            _ => resp,
        }
    }
}

fn colours(
    ui: &Ui,
    r: &Response,
    kind: Kind,
    st: State,
    selected: bool,
) -> (Color32, Stroke, Color32) {
    let ctx = ui.ctx();
    let hov = motion::fade(ctx, r.id.with("hov"), st.lit(), theme::FAST);
    let prs = motion::fade(ctx, r.id.with("prs"), st.pressed, theme::FAST * 0.6);
    match kind {
        Kind::Primary => {
            let lit = theme::mix(theme::ACCENT, theme::FOCUS, 0.18);
            let fill = theme::mix(theme::mix(theme::ACCENT, lit, hov), theme::ACCENT_DARK, prs);
            let fg = theme::mix(theme::TEXT_ON_ACCENT, theme::TEXT, prs);
            (fill, Stroke::NONE, fg)
        }
        Kind::Secondary => {
            let fill = theme::white_alpha(0.07 * hov + 0.05 * prs);
            let stroke = Stroke::new(1.0, theme::mix(theme::MUTED, theme::TEXT, hov));
            (fill, stroke, theme::TEXT)
        }
        Kind::Ghost => {
            let fill = theme::white_alpha(0.09 * hov + 0.06 * prs);
            let base = if selected {
                theme::ACCENT
            } else {
                theme::TEXT_SECONDARY
            };
            let fg = if selected {
                base
            } else {
                theme::mix(base, theme::TEXT, hov)
            };
            (fill, Stroke::NONE, fg)
        }
        Kind::Danger => {
            let fill = theme::CORAL.gamma_multiply(0.14 * hov + 0.08 * prs);
            (fill, Stroke::new(1.0, theme::CORAL), theme::CORAL)
        }
    }
}

pub fn primary(ui: &mut Ui, icon: Option<&str>, label: &str) -> Response {
    Btn::new(Kind::Primary, icon, label).show(ui)
}
pub fn secondary(ui: &mut Ui, icon: Option<&str>, label: &str) -> Response {
    Btn::new(Kind::Secondary, icon, label).show(ui)
}
pub fn ghost(ui: &mut Ui, icon: Option<&str>, label: &str) -> Response {
    Btn::new(Kind::Ghost, icon, label).show(ui)
}
pub fn danger(ui: &mut Ui, icon: Option<&str>, label: &str) -> Response {
    Btn::new(Kind::Danger, icon, label).show(ui)
}
/// A square ghost button with an icon and a tooltip.
pub fn icon_button(ui: &mut Ui, icon: &str, tooltip: &str) -> Response {
    Btn::new(Kind::Ghost, Some(icon), "")
        .tooltip(tooltip)
        .show(ui)
}

/// A bare icon hit area painted by the caller's look (used over artwork and video): returns the
/// response and the animated "lit" amount.
pub fn hit(ui: &mut Ui, rect: Rect, id: egui::Id) -> (Response, f32) {
    let r = ui.interact(rect, id, Sense::click());
    let st = State::of(ui, &r);
    let lit = motion::fade(ui.ctx(), id.with("lit"), st.lit(), theme::FAST);
    focus::ring(ui, st, rect);
    let r = if r.hovered() {
        r.on_hover_cursor(CursorIcon::PointingHand)
    } else {
        r
    };
    (r, lit)
}

/// Size of a square icon button.
pub const ICON_BUTTON: Vec2 = vec2(40.0, 40.0);

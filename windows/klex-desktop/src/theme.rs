//! KruxSYS design tokens (Android `res/values/colors.xml`, the kruxsys.com site): navy surfaces, cyan
//! accent, white focus ring, hairlines instead of shadows, corners of 2 px or less, Inter for text
//! and tracked uppercase JetBrains Mono for labels. Every colour the app paints comes from here.

use egui::{Color32, CornerRadius, FontFamily, FontId, Stroke, TextStyle};

// ── Colours ────────────────────────────────────────────────────────────────────────────────────
pub const BG: Color32 = Color32::from_rgb(0x0C, 0x10, 0x16);
pub const SURFACE: Color32 = Color32::from_rgb(0x11, 0x16, 0x20);
pub const SURFACE_RAISED: Color32 = Color32::from_rgb(0x1A, 0x21, 0x2C);
pub const STROKE: Color32 = Color32::from_rgb(0x2A, 0x34, 0x42);
pub const TEXT: Color32 = Color32::from_rgb(0xE8, 0xEC, 0xF2);
pub const TEXT_SECONDARY: Color32 = Color32::from_rgb(0xC9, 0xD1, 0xDD);
pub const MUTED: Color32 = Color32::from_rgb(0x8E, 0x9B, 0xB0);
pub const ACCENT: Color32 = Color32::from_rgb(0x22, 0xD3, 0xEE);
pub const ACCENT_DARK: Color32 = Color32::from_rgb(0x15, 0x5E, 0x75);
pub const TEXT_ON_ACCENT: Color32 = Color32::from_rgb(0x03, 0x10, 0x14);
/// Dark text on the status badges (green / blue / amber / coral).
pub const TEXT_ON_BADGE: Color32 = Color32::from_rgb(0x03, 0x10, 0x14);
/// Subtitles on white focused rows (9.6:1).
pub const TEXT_ON_LIGHT_MUTED: Color32 = Color32::from_rgb(0x3A, 0x46, 0x58);
pub const FOCUS: Color32 = Color32::WHITE;
pub const GREEN: Color32 = Color32::from_rgb(0x6F, 0xDC, 0x95);
pub const BLUE: Color32 = Color32::from_rgb(0x60, 0xA5, 0xFA);
pub const AMBER: Color32 = Color32::from_rgb(0xFF, 0xB5, 0x47);
pub const CORAL: Color32 = Color32::from_rgb(0xFF, 0x8A, 0x80);
/// Other devices on the time bar (Android `room_peer`).
pub const ROOM_PEER: Color32 = Color32::from_rgb(0xC4, 0xB5, 0xFD);
/// Per-user avatar tones (Who's watching?, the sidebar profile): the badge colours.
pub const AVATAR_TONES: [Color32; 5] = [ACCENT, GREEN, BLUE, AMBER, CORAL];

/// `BG` at an opacity (scrims over artwork; never a new hue).
pub fn bg_alpha(a: f32) -> Color32 {
    BG.gamma_multiply(a.clamp(0.0, 1.0))
}
/// Black at an opacity (the player's scrims and dimming).
pub fn black_alpha(a: f32) -> Color32 {
    Color32::from_black_alpha((a.clamp(0.0, 1.0) * 255.0) as u8)
}
/// White at an opacity (hover washes on dark surfaces).
pub fn white_alpha(a: f32) -> Color32 {
    Color32::from_white_alpha((a.clamp(0.0, 1.0) * 255.0) as u8)
}
/// Mixes two token colours (`t` = 0 → `a`, 1 → `b`), for animated state changes.
pub fn mix(a: Color32, b: Color32, t: f32) -> Color32 {
    a.lerp_to_gamma(b, t.clamp(0.0, 1.0))
}

// ── Shape, spacing, motion ─────────────────────────────────────────────────────────────────────
pub const RADIUS: CornerRadius = CornerRadius::same(2);
pub const HAIRLINE: Stroke = Stroke {
    width: 1.0,
    color: STROKE,
};
/// Spacing scale (points).
pub const SP_1: f32 = 4.0;
pub const SP_2: f32 = 8.0;
pub const SP_3: f32 = 12.0;
pub const SP_4: f32 = 16.0;
pub const SP_5: f32 = 24.0;
pub const SP_6: f32 = 32.0;
pub const SP_7: f32 = 48.0;
pub const SP_8: f32 = 64.0;
/// Below this content width layouts go compact (gutters, display size, poster on Details).
pub const COMPACT_W: f32 = 1000.0;
/// The page gutter for a content width.
pub fn gutter(width: f32) -> f32 {
    if width < COMPACT_W { SP_5 } else { SP_6 }
}
/// Motion durations (seconds) and the one easing curve.
pub const FAST: f32 = 0.10;
pub const BASE: f32 = 0.20;
pub const SLOW: f32 = 0.35;
pub fn ease_out(t: f32) -> f32 {
    let u = 1.0 - t.clamp(0.0, 1.0);
    1.0 - u * u * u
}

// ── Type ───────────────────────────────────────────────────────────────────────────────────────
/// Font family names registered by `ui::fonts::install`.
pub const F_SEMIBOLD: &str = "inter-semibold";
pub const F_BOLD: &str = "inter-bold";
pub const F_BLACK: &str = "inter-black";
pub const F_MONO_BOLD: &str = "mono-bold";
pub const F_ICONS: &str = "icons";

pub fn family(name: &str) -> FontFamily {
    FontFamily::Name(name.into())
}
/// Display: Inter Black 44 (34 when compact) — hero and details titles, the sign-in wordmark.
pub fn display(compact: bool) -> FontId {
    FontId::new(if compact { 34.0 } else { 44.0 }, family(F_BLACK))
}
/// Title: Inter Bold 28 — screen titles.
pub fn title() -> FontId {
    FontId::new(28.0, family(F_BOLD))
}
/// Section: Inter Bold 20 — card titles, sheet headings.
pub fn section() -> FontId {
    FontId::new(20.0, family(F_BOLD))
}
/// Strong body: Inter SemiBold 15 — row labels, card titles, tabs.
pub fn strong() -> FontId {
    FontId::new(15.0, family(F_SEMIBOLD))
}
pub fn strong_sized(size: f32) -> FontId {
    FontId::new(size, family(F_SEMIBOLD))
}
/// Body: Inter Regular 15.
pub fn body() -> FontId {
    FontId::proportional(15.0)
}
/// Meta: Inter Regular 13 (MUTED / TEXT_SECONDARY).
pub fn meta() -> FontId {
    FontId::proportional(13.0)
}
/// Label: JetBrains Mono Bold 11, uppercase, tracked (`LABEL_TRACKING`).
pub fn label() -> FontId {
    FontId::new(11.0, family(F_MONO_BOLD))
}
pub const LABEL_TRACKING: f32 = 1.6;
/// Button text: JetBrains Mono Bold 13, uppercase, tracked (`BUTTON_TRACKING`).
pub fn button_font(small: bool) -> FontId {
    FontId::new(if small { 12.0 } else { 13.0 }, family(F_MONO_BOLD))
}
pub const BUTTON_TRACKING: f32 = 1.0;
/// An icon glyph at `size` points.
pub fn icon(size: f32) -> FontId {
    FontId::new(size, family(F_ICONS))
}

pub fn apply(ctx: &egui::Context) {
    // ✅ Always dark: eframe otherwise follows the system theme, and Windows' light mode replaced
    // these visuals with egui's light ones (found on the Windows 11 VM).
    ctx.options_mut(|o| o.theme_preference = egui::ThemePreference::Dark);
    crate::ui::fonts::install(ctx);
    let mut style = (*ctx.global_style()).clone();
    style.text_styles = [
        (TextStyle::Heading, title()),
        (TextStyle::Body, body()),
        (TextStyle::Monospace, FontId::monospace(13.0)),
        (TextStyle::Button, strong_sized(14.0)),
        (TextStyle::Small, meta()),
    ]
    .into();
    style.spacing.item_spacing = egui::vec2(SP_3, SP_2);
    style.spacing.button_padding = egui::vec2(14.0, 8.0);
    style.spacing.interact_size.y = 32.0;
    style.spacing.scroll.bar_width = 6.0;
    style.spacing.scroll.floating = true;
    let v = &mut style.visuals;
    *v = egui::Visuals::dark();
    v.panel_fill = BG;
    v.window_fill = SURFACE_RAISED;
    v.window_stroke = HAIRLINE;
    v.extreme_bg_color = SURFACE;
    v.faint_bg_color = SURFACE;
    v.override_text_color = Some(TEXT);
    v.hyperlink_color = ACCENT;
    v.selection.bg_fill = ACCENT_DARK;
    v.selection.stroke = Stroke::new(2.0, FOCUS);
    v.text_cursor.stroke = Stroke::new(2.0, ACCENT);
    v.window_corner_radius = RADIUS;
    v.menu_corner_radius = RADIUS;
    v.window_shadow = egui::Shadow {
        offset: [0, 8],
        blur: 24,
        spread: 0,
        color: black_alpha(0.4),
    };
    v.popup_shadow = egui::Shadow {
        offset: [0, 6],
        blur: 16,
        spread: 0,
        color: black_alpha(0.35),
    };
    for w in [
        &mut v.widgets.noninteractive,
        &mut v.widgets.inactive,
        &mut v.widgets.hovered,
        &mut v.widgets.active,
        &mut v.widgets.open,
    ] {
        w.corner_radius = RADIUS;
        w.expansion = 0.0;
    }
    v.widgets.noninteractive.bg_stroke = HAIRLINE;
    v.widgets.noninteractive.fg_stroke = Stroke::new(1.0, TEXT_SECONDARY);
    v.widgets.inactive.weak_bg_fill = SURFACE_RAISED;
    v.widgets.inactive.bg_fill = STROKE;
    v.widgets.inactive.bg_stroke = HAIRLINE;
    v.widgets.inactive.fg_stroke = Stroke::new(1.0, TEXT);
    v.widgets.hovered.weak_bg_fill = STROKE;
    v.widgets.hovered.bg_fill = ACCENT_DARK;
    v.widgets.hovered.bg_stroke = Stroke::new(1.0, TEXT_SECONDARY);
    v.widgets.hovered.fg_stroke = Stroke::new(1.0, TEXT);
    v.widgets.active.weak_bg_fill = ACCENT_DARK;
    v.widgets.active.bg_fill = ACCENT;
    v.widgets.active.bg_stroke = Stroke::new(1.0, ACCENT);
    v.widgets.active.fg_stroke = Stroke::new(1.0, TEXT);
    v.widgets.open.weak_bg_fill = SURFACE_RAISED;
    v.widgets.open.bg_stroke = Stroke::new(1.0, ACCENT);
    ctx.set_global_style(style);
}

#[cfg(test)]
mod tests {
    use super::*;

    /// WCAG 2 relative luminance / contrast for the pairs this design adds (CLAUDE.md table).
    fn lum(c: Color32) -> f64 {
        let f = |v: u8| {
            let s = v as f64 / 255.0;
            if s <= 0.04045 {
                s / 12.92
            } else {
                ((s + 0.055) / 1.055).powf(2.4)
            }
        };
        0.2126 * f(c.r()) + 0.7152 * f(c.g()) + 0.0722 * f(c.b())
    }
    fn contrast(a: Color32, b: Color32) -> f64 {
        let (x, y) = (lum(a), lum(b));
        (x.max(y) + 0.05) / (x.min(y) + 0.05)
    }

    #[test]
    fn text_pairs_meet_4_5() {
        for (fg, bg, what) in [
            (TEXT, BG, "text on bg"),
            (TEXT, SURFACE, "text on surface"),
            (TEXT, SURFACE_RAISED, "text on raised"),
            (TEXT_SECONDARY, SURFACE_RAISED, "secondary on raised"),
            (MUTED, BG, "muted on bg"),
            (MUTED, SURFACE, "muted on surface"),
            (MUTED, SURFACE_RAISED, "muted on raised"),
            (ACCENT, BG, "cyan label on bg"),
            (ACCENT, SURFACE, "cyan on surface"),
            (ACCENT, SURFACE_RAISED, "cyan on raised"),
            (TEXT_ON_ACCENT, ACCENT, "button text on cyan"),
            (TEXT, ACCENT_DARK, "pressed primary"),
            (TEXT_ON_BADGE, GREEN, "badge green"),
            (TEXT_ON_BADGE, BLUE, "badge blue"),
            (TEXT_ON_BADGE, AMBER, "badge amber"),
            (TEXT_ON_BADGE, CORAL, "badge coral"),
            (CORAL, SURFACE, "error text"),
            (TEXT_ON_LIGHT_MUTED, TEXT, "muted on white row"),
            (TEXT, STROKE, "text on a stroke-filled chip"),
        ] {
            let c = contrast(fg, bg);
            assert!(c >= 4.5, "{what}: {c:.2}");
        }
    }

    #[test]
    fn ease_out_ends() {
        assert_eq!(ease_out(0.0), 0.0);
        assert_eq!(ease_out(1.0), 1.0);
        assert!(ease_out(0.5) > 0.5);
    }
}

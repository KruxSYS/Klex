//! KruxSYS tokens (Android `res/values/colors.xml`): navy surfaces, cyan accent, white focus ring,
//! corners of 2 px or less.

use egui::{Color32, CornerRadius, FontId, Stroke, TextStyle};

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
pub const FOCUS: Color32 = Color32::WHITE;
pub const GREEN: Color32 = Color32::from_rgb(0x6F, 0xDC, 0x95);
pub const AMBER: Color32 = Color32::from_rgb(0xFF, 0xB5, 0x47);
pub const CORAL: Color32 = Color32::from_rgb(0xFF, 0x8A, 0x80);
/// Other devices on the time bar (Android `room_peer`).
pub const ROOM_PEER: Color32 = Color32::from_rgb(0xC4, 0xB5, 0xFD);
pub const RADIUS: CornerRadius = CornerRadius::same(2);

pub fn apply(ctx: &egui::Context) {
    // ✅ Always dark: eframe otherwise follows the system theme, and Windows' light mode replaced
    // these visuals with egui's light ones (found on the Windows 11 VM).
    ctx.options_mut(|o| o.theme_preference = egui::ThemePreference::Dark);
    let mut style = (*ctx.global_style()).clone();
    style.text_styles = [
        (TextStyle::Heading, FontId::proportional(28.0)),
        (TextStyle::Body, FontId::proportional(16.0)),
        (TextStyle::Monospace, FontId::monospace(14.0)),
        (TextStyle::Button, FontId::proportional(16.0)),
        (TextStyle::Small, FontId::proportional(13.0)),
    ]
    .into();
    style.spacing.item_spacing = egui::vec2(10.0, 8.0);
    style.spacing.button_padding = egui::vec2(14.0, 8.0);
    let v = &mut style.visuals;
    *v = egui::Visuals::dark();
    v.panel_fill = BG;
    v.window_fill = SURFACE_RAISED;
    v.extreme_bg_color = SURFACE;
    v.faint_bg_color = SURFACE;
    v.override_text_color = Some(TEXT);
    v.hyperlink_color = ACCENT;
    v.selection.bg_fill = ACCENT_DARK;
    v.selection.stroke = Stroke::new(2.0, FOCUS);
    v.window_corner_radius = RADIUS;
    v.menu_corner_radius = RADIUS;
    for w in [
        &mut v.widgets.noninteractive,
        &mut v.widgets.inactive,
        &mut v.widgets.hovered,
        &mut v.widgets.active,
        &mut v.widgets.open,
    ] {
        w.corner_radius = RADIUS;
    }
    v.widgets.noninteractive.bg_stroke = Stroke::new(1.0, STROKE);
    v.widgets.inactive.weak_bg_fill = STROKE;
    v.widgets.inactive.bg_fill = STROKE;
    v.widgets.hovered.weak_bg_fill = ACCENT_DARK;
    v.widgets.hovered.bg_fill = ACCENT_DARK;
    v.widgets.hovered.bg_stroke = Stroke::new(2.0, FOCUS);
    v.widgets.active.weak_bg_fill = ACCENT;
    v.widgets.active.bg_fill = ACCENT;
    ctx.set_global_style(style);
}

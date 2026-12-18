//! The type scale as ready-made `RichText` (theme.rs has the fonts).

use egui::{Color32, RichText, Ui};

use crate::theme;

/// `MOD/05`-style label: mono bold 11, uppercase, tracked, cyan.
pub fn label(text: &str) -> RichText {
    label_colored(text, theme::ACCENT)
}
pub fn label_colored(text: &str, color: Color32) -> RichText {
    RichText::new(text.to_uppercase())
        .font(theme::label())
        .extra_letter_spacing(theme::LABEL_TRACKING)
        .color(color)
}
pub fn display(text: &str, compact: bool) -> RichText {
    RichText::new(text)
        .font(theme::display(compact))
        .color(theme::TEXT)
}
pub fn title(text: &str) -> RichText {
    RichText::new(text).font(theme::title()).color(theme::TEXT)
}
pub fn section(text: &str) -> RichText {
    RichText::new(text)
        .font(theme::section())
        .color(theme::TEXT)
}
pub fn strong(text: &str) -> RichText {
    RichText::new(text).font(theme::strong()).color(theme::TEXT)
}
pub fn body(text: &str) -> RichText {
    RichText::new(text)
        .font(theme::body())
        .color(theme::TEXT_SECONDARY)
}
pub fn meta(text: &str) -> RichText {
    RichText::new(text).font(theme::meta()).color(theme::MUTED)
}
pub fn icon(glyph: &str, size: f32) -> RichText {
    RichText::new(glyph).font(theme::icon(size))
}

/// A mono cyan kicker above a title (`LIBRARY · PLEX` / `Movies`).
pub fn page_title(ui: &mut Ui, kicker: &str, title_text: &str) {
    if !kicker.is_empty() {
        ui.label(label(kicker));
        ui.add_space(theme::SP_1);
    }
    ui.label(title(title_text));
}

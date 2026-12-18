//! The bundled fonts (assets/fonts, fetched and pinned by fetch-fonts.sh; licences in
//! windows/licenses/): Inter for text, JetBrains Mono for labels, a Lucide subset for icons.
//! epaint has no weight axis, so each weight is a static TTF registered as its own family. egui's
//! default fonts stay behind each family as fallbacks, so glyph coverage is never below 1.0.0's.

use std::sync::Arc;

use egui::{FontData, FontDefinitions, FontFamily};

use crate::theme;

const FILES: [(&str, &[u8]); 7] = [
    (
        "Inter-Regular",
        include_bytes!("../../assets/fonts/Inter-Regular.ttf"),
    ),
    (
        "Inter-SemiBold",
        include_bytes!("../../assets/fonts/Inter-SemiBold.ttf"),
    ),
    (
        "Inter-Bold",
        include_bytes!("../../assets/fonts/Inter-Bold.ttf"),
    ),
    (
        "Inter-Black",
        include_bytes!("../../assets/fonts/Inter-Black.ttf"),
    ),
    (
        "JetBrainsMono-Regular",
        include_bytes!("../../assets/fonts/JetBrainsMono-Regular.ttf"),
    ),
    (
        "JetBrainsMono-Bold",
        include_bytes!("../../assets/fonts/JetBrainsMono-Bold.ttf"),
    ),
    (
        "lucide",
        include_bytes!("../../assets/fonts/lucide-klex.ttf"),
    ),
];

pub fn definitions() -> FontDefinitions {
    let mut f = FontDefinitions::default();
    for (name, bytes) in FILES {
        f.font_data
            .insert(name.into(), Arc::new(FontData::from_static(bytes)));
    }
    let egui_prop = f
        .families
        .get(&FontFamily::Proportional)
        .cloned()
        .unwrap_or_default();
    let egui_mono = f
        .families
        .get(&FontFamily::Monospace)
        .cloned()
        .unwrap_or_default();
    let chain = |first: &str, rest: &[String]| {
        let mut v = vec![first.to_string()];
        v.extend(rest.iter().cloned());
        // Icons are private-use glyphs: they never clash with text, and may sit inside a label.
        v.push("lucide".into());
        v
    };
    f.families
        .insert(FontFamily::Proportional, chain("Inter-Regular", &egui_prop));
    f.families.insert(
        FontFamily::Monospace,
        chain("JetBrainsMono-Regular", &egui_mono),
    );
    for (fam, first) in [
        (theme::F_SEMIBOLD, "Inter-SemiBold"),
        (theme::F_BOLD, "Inter-Bold"),
        (theme::F_BLACK, "Inter-Black"),
    ] {
        f.families
            .insert(theme::family(fam), chain(first, &egui_prop));
    }
    f.families.insert(
        theme::family(theme::F_MONO_BOLD),
        chain("JetBrainsMono-Bold", &egui_mono),
    );
    f.families
        .insert(theme::family(theme::F_ICONS), vec!["lucide".into()]);
    f
}

pub fn install(ctx: &egui::Context) {
    ctx.set_fonts(definitions());
}

#[cfg(test)]
mod tests {
    #[test]
    fn every_family_has_a_bundled_font_first() {
        let f = super::definitions();
        for (fam, list) in &f.families {
            let first = &list[0];
            assert!(
                f.font_data.contains_key(first),
                "{fam:?} starts with {first}"
            );
        }
        assert_eq!(f.families.len(), 7);
    }
}

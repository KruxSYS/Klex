//! TEST ONLY (debug builds, `KLEX_UI_GALLERY=1`): every component in every state, for screenshots
//! of the design system.

use egui::Ui;

use crate::theme;
use crate::ui::focus::{self, State};
use crate::ui::inputs::Tone;
use crate::ui::{buttons, cards, feedback, icons, inputs, layout, text};

#[derive(Default)]
pub struct Gallery {
    on: bool,
    seg: usize,
    sel: Option<usize>,
    slider: i32,
    field: String,
}

const STATES: [(&str, State); 5] = [
    (
        "default",
        State {
            hovered: false,
            pressed: false,
            focused: false,
            disabled: false,
        },
    ),
    (
        "hover",
        State {
            hovered: true,
            pressed: false,
            focused: false,
            disabled: false,
        },
    ),
    (
        "pressed",
        State {
            hovered: true,
            pressed: true,
            focused: false,
            disabled: false,
        },
    ),
    (
        "focused",
        State {
            hovered: false,
            pressed: false,
            focused: true,
            disabled: false,
        },
    ),
    (
        "disabled",
        State {
            hovered: false,
            pressed: false,
            focused: false,
            disabled: true,
        },
    ),
];

impl Gallery {
    pub fn ui(&mut self, ui: &mut Ui) {
        egui::ScrollArea::vertical().show(ui, |ui| {
            ui.add_space(theme::SP_5);
            ui.label(text::label("MOD/05 · Design system"));
            ui.label(text::display("Klex components", false));
            ui.label(text::body(
                "Inter for text, JetBrains Mono for labels, Lucide icons. Corners 2 px.",
            ));
            ui.add_space(theme::SP_5);
            layout::section_header(ui, Some("01"), "Type scale");
            ui.label(text::display("Display 44 Black", false));
            ui.label(text::title("Title 28 Bold"));
            ui.label(text::section("Section 20 Bold"));
            ui.label(text::strong("Strong 15 SemiBold"));
            ui.label(text::body(
                "Body 15 Regular — The quick brown fox jumps over the lazy dog.",
            ));
            ui.label(text::meta("Meta 13 · 2025 · 1h 52m · R"));
            ui.label(text::label("Label 11 mono tracked"));
            ui.add_space(theme::SP_5);
            layout::section_header(ui, Some("02"), "Buttons × states");
            for (name, st) in STATES {
                ui.horizontal(|ui| {
                    ui.add_sized([90.0, 40.0], egui::Label::new(text::meta(name)));
                    focus::forced(ui, st, |ui| {
                        let en = !st.disabled;
                        ui.add_enabled_ui(en, |ui| {
                            buttons::primary(ui, Some(icons::PLAY), "Resume 46:10");
                            buttons::secondary(ui, Some(icons::INFO), "More info");
                            buttons::ghost(ui, Some(icons::DOWNLOAD), "Download");
                            buttons::danger(ui, Some(icons::LOG_OUT), "Sign out");
                            buttons::icon_button(ui, icons::SETTINGS, "Settings");
                            let mut on = name != "default";
                            inputs::toggle(ui, &mut on);
                            inputs::chip(ui, "Unwatched", name == "pressed");
                        });
                    });
                });
            }
            ui.add_space(theme::SP_5);
            layout::section_header(ui, Some("03"), "Inputs");
            ui.horizontal(|ui| {
                inputs::toggle(ui, &mut self.on);
                ui.add_space(theme::SP_4);
                let mut s = self.seg;
                inputs::segmented(
                    ui,
                    &mut s,
                    &[
                        (0, "Default"),
                        (1, "Ask"),
                        (2, "Resume"),
                        (3, "From the start"),
                    ],
                );
                self.seg = s;
            });
            ui.horizontal(|ui| {
                let opts: Vec<String> = ["Original", "Auto", "4K", "1080p", "720p", "480p"]
                    .iter()
                    .map(|s| s.to_string())
                    .collect();
                if let Some(i) = inputs::select(
                    ui,
                    "gallery-select",
                    &opts,
                    self.sel.or(Some(1)),
                    "Choose",
                    220.0,
                ) {
                    self.sel = Some(i);
                }
                inputs::slider(ui, &mut self.slider, -500..=500, 10, "ms", 220.0);
                inputs::text_field(ui, &mut self.field, "Search settings…", 260.0);
            });
            ui.horizontal(|ui| {
                for (t, tone) in [
                    ("Available", Tone::Green),
                    ("Processing", Tone::Blue),
                    ("Requested", Tone::Amber),
                    ("Declined", Tone::Coral),
                    ("Plex", Tone::Accent),
                    ("4K", Tone::Outline),
                    ("HDR10", Tone::Outline),
                ] {
                    inputs::badge(ui, t, tone);
                }
            });
            ui.add_space(theme::SP_5);
            layout::section_header(ui, Some("04"), "Settings card");
            layout::card_frame().show(ui, |ui| {
                ui.label(text::section("Playback"));
                let mut b = true;
                layout::setting_row(
                    ui,
                    true,
                    "Play next episode",
                    "Roll into the next episode when one ends",
                    |ui| inputs::toggle(ui, &mut b),
                );
                let mut q = 1usize;
                layout::setting_row(
                    ui,
                    false,
                    "Skip back",
                    "What ← and the ⟲ button skip",
                    |ui| {
                        inputs::segmented(
                            ui,
                            &mut q,
                            &[(0, "5s"), (1, "10s"), (2, "15s"), (3, "30s")],
                        )
                    },
                );
            });
            ui.add_space(theme::SP_5);
            layout::section_header(ui, Some("05"), "Loading, states, progress");
            ui.horizontal(|ui| {
                cards::skeleton_card(ui, cards::CardOpts::poster(150.0));
                cards::skeleton_card(ui, cards::CardOpts::wide(260.0));
                ui.vertical(|ui| {
                    ui.set_width(380.0);
                    feedback::state_view(
                        ui,
                        feedback::StateKind::Error,
                        "Can't reach Klex Test Emby",
                        "Connection refused or no route.",
                        Some("Retry"),
                    );
                });
            });
            let (r, _) = ui.allocate_exact_size(egui::vec2(320.0, 6.0), egui::Sense::hover());
            feedback::progress_bar(ui.painter(), r, 0.64, theme::ACCENT);
            ui.add_space(theme::SP_5);
            layout::section_header(ui, Some("06"), "Icons");
            ui.horizontal_wrapped(|ui| {
                for (name, g) in icons::ALL {
                    ui.label(text::icon(g, 22.0).color(theme::TEXT_SECONDARY))
                        .on_hover_text(*name);
                }
            });
            ui.horizontal(|ui| {
                for n in ["Alice", "Robin", "Carol", "Dev", "Frank"] {
                    layout::avatar(ui, n, 44.0);
                }
            });
            ui.add_space(theme::SP_7);
        });
    }
}

//! Downloads (Android `DownloadsFragment`): space used and free, statistics, the list (movies;
//! shows › seasons › episodes) with Play / Pause / Resume / Retry / Delete, and bulk deletes
//! (watched, a show, a season, everything) that confirm with the space they free.

use egui::{RichText, vec2};
use klex_core::downloads::{
    self as dl, DownloadEntry, DownloadRow, DownloadStatus, engine::Engine,
};

use crate::theme;
use crate::ui::feedback::{self, ModalResult, StateKind};
use crate::ui::inputs::{self, Tone};
use crate::ui::{buttons, icons, layout, text};

pub enum DownloadsAct {
    None,
    Play { id: String, from_start: bool },
    OpenSettings,
}

#[derive(Default)]
pub struct DownloadsScreen {
    /// A delete waiting for its second click: (what, ids).
    confirm: Option<(String, Vec<String>)>,
}

impl DownloadsScreen {
    pub fn ui(
        &mut self,
        ui: &mut egui::Ui,
        engine: &Engine,
        lifetime: i64,
        limit_gb: i64,
        offline: bool,
    ) -> DownloadsAct {
        let mut act = DownloadsAct::None;
        let entries = engine.entries();
        if entries.iter().any(|e| e.status.is_active()) {
            ui.ctx()
                .request_repaint_after(std::time::Duration::from_secs(1));
        }
        let stats = dl::DownloadStats::of(&entries, lifetime);
        egui::Sides::new().show(
            ui,
            |ui| ui.vertical(|ui| text::page_title(ui, "Offline viewing", "Downloads")),
            |ui| {
                if offline {
                    inputs::badge(ui, "Offline", Tone::Amber);
                }
            },
        );
        if offline {
            ui.label(text::meta("Offline – only downloads are available"));
        }
        ui.add_space(theme::SP_3);
        // The folder may not exist yet (nothing downloaded): ask its nearest existing parent.
        let free = engine
            .root()
            .ancestors()
            .find(|p| p.exists())
            .and_then(|p| fs4::available_space(p).ok())
            .map(|b| b as i64);
        // Space: used vs the limit (or the disk), as a bar.
        let cap = if limit_gb > 0 {
            Some(limit_gb * 1_000_000_000)
        } else {
            free.map(|f| f + stats.on_disk_bytes)
        };
        let mut usage = format!("{} used", dl::size(stats.on_disk_bytes));
        if limit_gb > 0 {
            usage.push_str(&format!(" of your {} limit", dl::limit_label(limit_gb)));
        }
        if let Some(f) = free {
            usage.push_str(&format!(" · {} free", dl::size(f)));
        }
        layout::card_frame().show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.add_space(theme::SP_2);
            ui.horizontal(|ui| {
                ui.label(text::strong(&usage));
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    ui.label(
                        RichText::new(engine.root().display().to_string())
                            .font(egui::FontId::new(12.0, egui::FontFamily::Monospace))
                            .color(theme::MUTED),
                    );
                });
            });
            if let Some(c) = cap.filter(|c| *c > 0) {
                let (r, _) =
                    ui.allocate_exact_size(vec2(ui.available_width(), 6.0), egui::Sense::hover());
                feedback::progress_bar(
                    ui.painter(),
                    r,
                    stats.on_disk_bytes as f32 / c as f32,
                    theme::ACCENT,
                );
            }
            ui.add_space(theme::SP_3);
            ui.horizontal_wrapped(|ui| {
                ui.spacing_mut().item_spacing.x = theme::SP_6;
                let cell = |ui: &mut egui::Ui, n: String, what: &str| {
                    ui.vertical(|ui| {
                        ui.spacing_mut().item_spacing.y = 2.0;
                        ui.label(
                            RichText::new(n)
                                .font(egui::FontId::new(22.0, theme::family(theme::F_MONO_BOLD)))
                                .color(theme::TEXT),
                        );
                        ui.label(text::label_colored(what, theme::MUTED));
                    });
                };
                cell(ui, stats.movies.to_string(), "movies");
                cell(
                    ui,
                    stats.episodes.to_string(),
                    &format!("episodes · {} shows", stats.shows),
                );
                cell(ui, stats.completed.to_string(), "downloaded");
                cell(
                    ui,
                    (stats.downloading + stats.queued).to_string(),
                    "in progress",
                );
                cell(ui, stats.watched.to_string(), "watched");
                cell(ui, dl::size(stats.lifetime_bytes), "to date");
            });
            ui.add_space(theme::SP_2);
        });
        ui.add_space(theme::SP_3);
        ui.horizontal(|ui| {
            let watched = dl::select_watched(&entries);
            if !watched.is_empty()
                && buttons::secondary(ui, Some(icons::CHECK), "Delete watched").clicked()
            {
                self.ask(dl::count(watched.len(), "watched download", None), &watched);
            }
            if !entries.is_empty() && buttons::danger(ui, Some(icons::TRASH), "Clear all").clicked()
            {
                self.ask(
                    format!("all {}", dl::count(entries.len(), "download", None)),
                    &entries,
                );
            }
            if buttons::ghost(ui, Some(icons::SETTINGS), "Download settings").clicked() {
                act = DownloadsAct::OpenSettings;
            }
        });
        if let Some((what, ids)) = self.confirm.clone() {
            let chosen: Vec<DownloadEntry> = entries
                .iter()
                .filter(|e| ids.contains(&e.record.id))
                .cloned()
                .collect();
            match feedback::modal(
                ui.ctx(),
                "klex-dl-delete",
                "Downloads",
                &dl::confirm_title(&what, &chosen),
                |ui| {
                    ui.label(text::body(
                        "The files are removed from this PC. You can download them again.",
                    ));
                },
                &["Delete", "Cancel"],
            ) {
                ModalResult::Button(0) => {
                    for id in &ids {
                        engine.delete(id);
                    }
                    self.confirm = None;
                }
                ModalResult::Button(_) | ModalResult::Dismissed => self.confirm = None,
                ModalResult::None => {}
            }
        }
        ui.add_space(theme::SP_3);
        if entries.is_empty() {
            feedback::state_view(
                ui,
                StateKind::Empty,
                "Nothing downloaded yet",
                "Use Download on a movie or a season to watch it offline.",
                None,
            );
            return act;
        }
        egui::ScrollArea::vertical()
            .id_salt("downloads")
            .show(ui, |ui| {
                for row in dl::rows(&entries) {
                    match row {
                        DownloadRow::Heading(t) => {
                            ui.add_space(theme::SP_3);
                            layout::section_header(ui, None, &t);
                        }
                        DownloadRow::Show {
                            show_key,
                            title,
                            episodes,
                            bytes,
                            ..
                        } => {
                            ui.horizontal(|ui| {
                                ui.label(text::section(&title));
                                ui.label(text::meta(&format!(
                                    "{} · {}",
                                    dl::count(episodes, "episode", None),
                                    dl::size(bytes)
                                )));
                                if buttons::icon_button(
                                    ui,
                                    icons::TRASH,
                                    "Delete the show's downloads",
                                )
                                .clicked()
                                {
                                    self.ask(title.clone(), &dl::select_show(&entries, &show_key));
                                }
                            });
                        }
                        DownloadRow::Season { show_key, number } => {
                            ui.horizontal(|ui| {
                                ui.add_space(theme::SP_3);
                                ui.label(text::label(&dl::season_label(number)));
                                if buttons::icon_button(
                                    ui,
                                    icons::TRASH,
                                    "Delete the season's downloads",
                                )
                                .clicked()
                                {
                                    self.ask(
                                        dl::season_label(number),
                                        &dl::select_season(&entries, &show_key, number),
                                    );
                                }
                            });
                        }
                        DownloadRow::Item(e) => {
                            if let Some(a) = item(ui, engine, &e, &mut self.confirm) {
                                act = a;
                            }
                        }
                    }
                }
            });
        act
    }

    fn ask(&mut self, what: String, entries: &[DownloadEntry]) {
        self.confirm = Some((what, entries.iter().map(|e| e.record.id.clone()).collect()));
    }
}

fn item(
    ui: &mut egui::Ui,
    engine: &Engine,
    e: &DownloadEntry,
    confirm: &mut Option<(String, Vec<String>)>,
) -> Option<DownloadsAct> {
    let mut act = None;
    let r = &e.record;
    egui::Frame::new()
        .fill(theme::SURFACE)
        .stroke(theme::HAIRLINE)
        .corner_radius(theme::RADIUS)
        .inner_margin(egui::Margin::symmetric(16, 12))
        .show(ui, |ui| {
            ui.set_width(ui.available_width().min(960.0));
            ui.horizontal(|ui| {
                let (icon, tone) = match e.status {
                    DownloadStatus::Done => (icons::CHECK, theme::GREEN),
                    DownloadStatus::Failed(_) => (icons::ALERT, theme::CORAL),
                    DownloadStatus::Paused(_) => (icons::PAUSE, theme::AMBER),
                    _ => (icons::DOWNLOAD, theme::BLUE),
                };
                ui.label(text::icon(icon, 18.0).color(tone));
                ui.add_space(theme::SP_2);
                ui.vertical(|ui| {
                    ui.spacing_mut().item_spacing.y = 3.0;
                    let title = if r.is_episode() {
                        [
                            dl::episode_code(r.season_number, r.episode_number),
                            Some(r.title.clone()),
                        ]
                        .into_iter()
                        .flatten()
                        .collect::<Vec<_>>()
                        .join(" · ")
                    } else {
                        dl::display_title(r)
                    };
                    ui.label(text::strong(&title));
                    let mut bits = vec![dl::status_line(&e.status), dl::size(r.size_bytes)];
                    if let Some(q) = &r.quality {
                        bits.push(q.clone());
                    }
                    if r.watched {
                        bits.push("Watched".into());
                    }
                    let color = match e.status {
                        DownloadStatus::Failed(_) => theme::CORAL,
                        DownloadStatus::Done => theme::MUTED,
                        _ => theme::AMBER,
                    };
                    ui.label(
                        RichText::new(bits.join("  ·  "))
                            .font(theme::meta())
                            .color(color),
                    );
                    if let Some(p) = dl::progress(r) {
                        let (rect, _) =
                            ui.allocate_exact_size(vec2(280.0, 4.0), egui::Sense::hover());
                        feedback::progress_bar(ui.painter(), rect, p, theme::ACCENT);
                    }
                });
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if buttons::icon_button(ui, icons::TRASH, "Delete").clicked() {
                        *confirm = Some((dl::display_title(r), vec![r.id.clone()]));
                    }
                    match &e.status {
                        DownloadStatus::Done => {
                            if dl::progress(r).is_some() {
                                if buttons::icon_button(ui, icons::REWIND, "Play from the start")
                                    .clicked()
                                {
                                    act = Some(DownloadsAct::Play {
                                        id: r.id.clone(),
                                        from_start: true,
                                    });
                                }
                                if buttons::Btn::new(
                                    buttons::Kind::Primary,
                                    Some(icons::PLAY),
                                    "Resume",
                                )
                                .small()
                                .show(ui)
                                .clicked()
                                {
                                    act = Some(DownloadsAct::Play {
                                        id: r.id.clone(),
                                        from_start: false,
                                    });
                                }
                            } else if buttons::Btn::new(
                                buttons::Kind::Primary,
                                Some(icons::PLAY),
                                "Play",
                            )
                            .small()
                            .show(ui)
                            .clicked()
                            {
                                act = Some(DownloadsAct::Play {
                                    id: r.id.clone(),
                                    from_start: true,
                                });
                            }
                        }
                        DownloadStatus::Paused(_) => {
                            if buttons::icon_button(ui, icons::PLAY, "Resume the download")
                                .clicked()
                            {
                                engine.resume(&r.id);
                            }
                        }
                        DownloadStatus::Failed(_) => {
                            if buttons::icon_button(ui, icons::REFRESH, "Retry").clicked() {
                                engine.resume(&r.id);
                            }
                        }
                        s if s.is_active()
                            && buttons::icon_button(ui, icons::PAUSE, "Pause the download")
                                .clicked() =>
                        {
                            engine.pause(&r.id)
                        }
                        _ => {}
                    }
                });
            });
        });
    ui.add_space(4.0);
    act
}

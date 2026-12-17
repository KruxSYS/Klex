//! Downloads (Android `DownloadsFragment`): space used and free, statistics, the list (movies;
//! shows › seasons › episodes) with Play / Pause / Resume / Retry / Delete, and bulk deletes
//! (watched, a show, a season, everything) that confirm with the space they free.

use egui::{RichText, vec2};
use klex_core::downloads::{
    self as dl, DownloadEntry, DownloadRow, DownloadStatus, engine::Engine,
};

use crate::{theme, widgets};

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
        ui.label(RichText::new("Downloads").size(28.0).strong());
        if offline {
            ui.label(RichText::new("Offline – only downloads are available").color(theme::AMBER));
        }
        let free = fs4::available_space(engine.root()).ok().map(|b| b as i64);
        let mut usage = format!("{} used", dl::size(stats.on_disk_bytes));
        if limit_gb > 0 {
            usage.push_str(&format!(" of your {} limit", dl::limit_label(limit_gb)));
        }
        if let Some(f) = free {
            usage.push_str(&format!(" · {} free", dl::size(f)));
        }
        ui.label(RichText::new(usage).color(theme::TEXT_SECONDARY));
        ui.label(
            RichText::new(engine.root().display().to_string())
                .size(13.0)
                .color(theme::MUTED),
        );
        ui.add_space(6.0);
        egui::Grid::new("dl-stats")
            .num_columns(6)
            .spacing(vec2(22.0, 4.0))
            .show(ui, |ui| {
                let cell = |ui: &mut egui::Ui, n: String, what: &str| {
                    ui.vertical(|ui| {
                        ui.add(
                            egui::Label::new(RichText::new(n).size(20.0).strong())
                                .wrap_mode(egui::TextWrapMode::Extend),
                        );
                        ui.add(
                            egui::Label::new(RichText::new(what).size(13.0).color(theme::MUTED))
                                .wrap_mode(egui::TextWrapMode::Extend),
                        );
                    });
                };
                cell(ui, stats.movies.to_string(), "movies");
                cell(
                    ui,
                    stats.episodes.to_string(),
                    &format!("episodes of {} shows", stats.shows),
                );
                cell(ui, stats.completed.to_string(), "downloaded");
                cell(
                    ui,
                    (stats.downloading + stats.queued).to_string(),
                    "downloading or queued",
                );
                cell(ui, stats.watched.to_string(), "watched");
                cell(ui, dl::size(stats.lifetime_bytes), "downloaded to date");
                ui.end_row();
            });
        ui.add_space(8.0);
        ui.horizontal(|ui| {
            let watched = dl::select_watched(&entries);
            if !watched.is_empty() && widgets::button(ui, "Delete watched").clicked() {
                self.ask(dl::count(watched.len(), "watched download", None), &watched);
            }
            if !entries.is_empty() && widgets::button(ui, "Clear all downloads").clicked() {
                self.ask(
                    format!("all {}", dl::count(entries.len(), "download", None)),
                    &entries,
                );
            }
            if widgets::button(ui, "Download settings").clicked() {
                act = DownloadsAct::OpenSettings;
            }
        });
        if let Some((what, ids)) = self.confirm.clone() {
            let chosen: Vec<DownloadEntry> = entries
                .iter()
                .filter(|e| ids.contains(&e.record.id))
                .cloned()
                .collect();
            ui.horizontal(|ui| {
                ui.label(RichText::new(dl::confirm_title(&what, &chosen)).color(theme::AMBER));
                if widgets::button(ui, "Delete").clicked() {
                    for id in &ids {
                        engine.delete(id);
                    }
                    self.confirm = None;
                }
                if widgets::button(ui, "Cancel").clicked() {
                    self.confirm = None;
                }
            });
        }
        ui.add_space(8.0);
        if entries.is_empty() {
            ui.label(
                RichText::new("Nothing downloaded yet. Use Download on a movie or a season.")
                    .color(theme::MUTED),
            );
            return act;
        }
        egui::ScrollArea::vertical()
            .id_salt("downloads")
            .show(ui, |ui| {
                for row in dl::rows(&entries) {
                    match row {
                        DownloadRow::Heading(t) => {
                            ui.add_space(8.0);
                            widgets::row_title(ui, &t);
                        }
                        DownloadRow::Show {
                            show_key,
                            title,
                            episodes,
                            bytes,
                            ..
                        } => {
                            ui.horizontal(|ui| {
                                ui.label(RichText::new(&title).size(18.0).strong());
                                ui.label(
                                    RichText::new(format!(
                                        "{} · {}",
                                        dl::count(episodes, "episode", None),
                                        dl::size(bytes)
                                    ))
                                    .color(theme::MUTED),
                                );
                                if ui.small_button("Delete show").clicked() {
                                    self.ask(title.clone(), &dl::select_show(&entries, &show_key));
                                }
                            });
                        }
                        DownloadRow::Season { show_key, number } => {
                            ui.horizontal(|ui| {
                                ui.add_space(12.0);
                                ui.label(
                                    RichText::new(dl::season_label(number)).color(theme::ACCENT),
                                );
                                if ui.small_button("Delete season").clicked() {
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
    egui::Frame::NONE
        .fill(theme::SURFACE_RAISED)
        .corner_radius(theme::RADIUS)
        .inner_margin(10.0)
        .show(ui, |ui| {
            ui.set_width(ui.available_width().min(900.0));
            ui.horizontal(|ui| {
                ui.vertical(|ui| {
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
                    ui.label(RichText::new(title).size(16.0).strong());
                    let mut bits = vec![dl::status_line(&e.status), dl::size(r.size_bytes)];
                    if let Some(q) = &r.quality {
                        bits.push(q.clone());
                    }
                    if r.watched {
                        bits.push("Watched".into());
                    }
                    let color = match e.status {
                        DownloadStatus::Failed(_) => theme::CORAL,
                        DownloadStatus::Done => theme::TEXT_SECONDARY,
                        _ => theme::AMBER,
                    };
                    ui.label(RichText::new(bits.join(" · ")).color(color));
                    if let Some(p) = dl::progress(r) {
                        let (rect, _) =
                            ui.allocate_exact_size(vec2(240.0, 3.0), egui::Sense::hover());
                        ui.painter().rect_filled(rect, 0.0, theme::STROKE);
                        ui.painter().rect_filled(
                            egui::Rect::from_min_size(rect.min, vec2(240.0 * p, 3.0)),
                            0.0,
                            theme::ACCENT,
                        );
                    }
                });
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if ui.button("Delete").clicked() {
                        *confirm = Some((dl::display_title(r), vec![r.id.clone()]));
                    }
                    match &e.status {
                        DownloadStatus::Done => {
                            if dl::progress(r).is_some() {
                                if ui.button("From start").clicked() {
                                    act = Some(DownloadsAct::Play {
                                        id: r.id.clone(),
                                        from_start: true,
                                    });
                                }
                                if ui.button("Resume").clicked() {
                                    act = Some(DownloadsAct::Play {
                                        id: r.id.clone(),
                                        from_start: false,
                                    });
                                }
                            } else if ui.button("Play").clicked() {
                                act = Some(DownloadsAct::Play {
                                    id: r.id.clone(),
                                    from_start: true,
                                });
                            }
                        }
                        DownloadStatus::Paused(_) => {
                            if ui.button("Resume download").clicked() {
                                engine.resume(&r.id);
                            }
                        }
                        DownloadStatus::Failed(_) => {
                            if ui.button("Retry").clicked() {
                                engine.resume(&r.id);
                            }
                        }
                        s if s.is_active() && ui.button("Pause").clicked() => engine.pause(&r.id),
                        _ => {}
                    }
                });
            });
        });
    ui.add_space(4.0);
    act
}

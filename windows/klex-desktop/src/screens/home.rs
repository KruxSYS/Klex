//! Home: a billboard for the focused (or first Continue Watching) title over 16:9 rows —
//! Continue Watching, then the server's hubs (Recently Added …), as on Android.

use std::time::{Duration, Instant};

use egui::{Rect, RichText, pos2, vec2};
use klex_core::error::describe;
use klex_core::model::{PlexHub, PlexItem};

use crate::app::{Action, Session};
use crate::images::Images;
use crate::rt::{self, Pending, ready};
use crate::ui::feedback::{self, StateKind};
use crate::ui::inputs::{self, Tone};
use crate::ui::layout::{self, Dir};
use crate::ui::{buttons, cards, hrow, icons, motion, text};
use crate::{theme, widgets};

/// Home's rows and the sources that didn't answer.
type Loaded = Result<(Vec<PlexHub>, Vec<String>), String>;

pub struct Home {
    rows: Option<Result<Vec<PlexHub>, String>>,
    loading: Pending<Loaded>,
    failed: Vec<String>,
    hero: Option<PlexItem>,
    /// The row the hero came from (its mono label).
    hero_from: String,
    /// The backdrop fading out under a new hero.
    prev_hero: Option<(PlexItem, Instant)>,
    candidate: Option<(PlexItem, String, Instant)>,
    focused_once: bool,
    opened: bool,
}

/// Hubs Home shows from `/hubs` besides Continue Watching (which has its own call).
fn keep_hub(h: &PlexHub) -> bool {
    let id = h.identifier.to_lowercase();
    !(id.contains("ondeck")
        || id.contains("continue")
        || id.contains("playlists")
        || h.title == "Continue Watching"
        || h.items.is_empty())
}

impl Home {
    pub fn new(ctx: &egui::Context, s: &Session) -> Home {
        let mut h = Home {
            failed: vec![],
            rows: None,
            loading: None,
            hero: None,
            hero_from: String::new(),
            prev_hero: None,
            candidate: None,
            focused_once: false,
            opened: false,
        };
        h.refresh(ctx, s);
        h
    }

    /// Loads every source at once (10 s each); one failing never blocks the others. With two or
    /// more sources the rows are merged (or shown per source when merging is off).
    pub fn refresh(&mut self, ctx: &egui::Context, s: &Session) {
        let servers: Vec<(String, String, String, klex_core::sources::Lib)> = s
            .servers
            .iter()
            .map(|(srv, lib)| {
                (
                    srv.name.clone(),
                    srv.base_url.clone(),
                    srv.access_token.clone(),
                    lib.clone(),
                )
            })
            .collect();
        let merging = s.merging();
        let preferred = s.settings.preferred_sources.clone();
        let order = s.source_order();
        let mut failed: Vec<String> = s.errors.iter().map(|e| e.1.clone()).collect();
        self.loading = rt::task(ctx, async move {
            let loads = servers
                .into_iter()
                .map(|(name, base, token, lib)| async move {
                    let work = async {
                        let (cw, hubs) = tokio::join!(
                            lib.fetch_continue_watching(&base, &token, 30),
                            lib.fetch_home_hubs(&base, &token, 20)
                        );
                        let hubs =
                            hubs.map_err(|e| format!("Can't reach {name}: {}", describe(&e)))?;
                        Ok::<_, String>(klex_core::merge::SourceHome {
                            label: name.clone(),
                            continue_watching: cw.unwrap_or_default(),
                            hubs,
                        })
                    };
                    tokio::time::timeout(std::time::Duration::from_secs(10), work)
                        .await
                        .unwrap_or_else(|_| Err(format!("Can't reach {name} (timed out).")))
                });
            let mut homes = vec![];
            for r in futures_util::future::join_all(loads).await {
                match r {
                    Ok(h) => homes.push(h),
                    Err(e) => failed.push(e),
                }
            }
            if homes.is_empty() {
                return Err(failed
                    .first()
                    .cloned()
                    .unwrap_or_else(|| "Can't load Home.".into()));
            }
            let rows: Vec<PlexHub> = if homes.len() == 1 && failed.is_empty() {
                let h = homes.remove(0);
                let mut rows = vec![];
                if !h.continue_watching.is_empty() {
                    rows.push(PlexHub {
                        identifier: "home.continue".into(),
                        key: None,
                        title: "Continue Watching".into(),
                        kind: "mixed".into(),
                        more: false,
                        items: h.continue_watching,
                    });
                }
                rows.extend(h.hubs.into_iter().filter(keep_hub));
                rows
            } else {
                let pick = |g: &[PlexItem]| {
                    klex_core::merge::choose_copy(g, &preferred, &order, &|_| None).clone()
                };
                let rows = if merging {
                    klex_core::merge::merged_home(&homes, &pick, 30)
                } else {
                    klex_core::merge::by_source(&homes, 30)
                };
                rows.into_iter()
                    .map(|r| PlexHub {
                        identifier: if r.id == klex_core::merge::CONTINUE_ID {
                            "home.continue".into()
                        } else {
                            r.id
                        },
                        key: None,
                        title: r.title,
                        kind: "mixed".into(),
                        more: false,
                        items: r.items,
                    })
                    .collect()
            };
            Ok((rows, failed))
        });
    }

    pub fn ui(&mut self, ui: &mut egui::Ui, images: &mut Images, s: &Session) -> Action {
        if let Some(r) = ready(&mut self.loading) {
            let r = r.map(|(rows, failed)| {
                self.failed = failed;
                rows
            });
            if let Ok(rows) = &r
                && self.hero.is_none()
            {
                self.hero = rows.first().and_then(|h| h.items.first().cloned());
                self.hero_from = rows.first().map(|h| h.title.clone()).unwrap_or_default();
            }
            self.rows = Some(r);
        }
        let full = ui.max_rect();
        let g = theme::gutter(full.width());
        let rows = match &self.rows {
            None => {
                return self.padded(ui, |ui| {
                    feedback::state_view(
                        ui,
                        StateKind::Loading,
                        "",
                        "Loading your libraries…",
                        None,
                    );
                });
            }
            // Started offline (no source reached): say so, and point at the downloads.
            Some(Err(_)) if s.servers.is_empty() => {
                let mut open = false;
                self.padded(ui, |ui| {
                    open = feedback::state_view(
                        ui,
                        StateKind::Offline,
                        "You're offline",
                        "Klex can't reach any of your servers. Your downloads still play.",
                        Some("Open Downloads"),
                    );
                });
                return if open {
                    Action::OpenDownloads
                } else {
                    Action::None
                };
            }
            Some(Err(e)) => {
                let e = e.clone();
                let mut retry = false;
                self.padded(ui, |ui| {
                    retry = feedback::state_view(
                        ui,
                        StateKind::Error,
                        "Can't load Home",
                        &e,
                        Some("Retry"),
                    );
                });
                if retry {
                    self.refresh(ui.ctx(), s);
                }
                return Action::None;
            }
            Some(Ok(r)) if r.is_empty() => {
                return self.padded(ui, |ui| {
                    feedback::state_view(
                        ui,
                        StateKind::Empty,
                        "Nothing here yet",
                        "Add titles to your libraries and they show up here.",
                        None,
                    );
                });
            }
            Some(Ok(r)) => r.clone(),
        };
        // The hero follows the hovered / focused card after 300 ms, cross-fading.
        if let Some((item, from, at)) = &self.candidate {
            if at.elapsed() >= Duration::from_millis(300) {
                self.prev_hero = self.hero.take().map(|h| (h, Instant::now()));
                self.hero = Some(item.clone());
                self.hero_from = from.clone();
                self.candidate = None;
            } else {
                ui.ctx()
                    .request_repaint_after(Duration::from_millis(300) - at.elapsed());
            }
        }
        let mut action = Action::None;
        let wide_w = ((full.width() - g) / 3.4).clamp(220.0, 320.0);
        let mut area = egui::ScrollArea::vertical().id_salt("home");
        if !self.opened {
            // A new Home starts at the top; one restored by Back keeps its place.
            self.opened = true;
            area = area.vertical_scroll_offset(0.0);
        }
        area.show(ui, |ui| {
            ui.spacing_mut().item_spacing.y = 0.0;
            if let Some(h) = self.hero.clone() {
                let a = self.hero_ui(ui, images, s, &h, full);
                if !matches!(a, Action::None) {
                    action = a;
                }
            }
            for (ri, hub) in rows.iter().enumerate() {
                ui.add_space(theme::SP_4);
                ui.horizontal(|ui| {
                    ui.add_space(g);
                    ui.vertical(|ui| {
                        ui.set_width(full.width() - g * 2.0);
                        layout::section_header(ui, Some(&format!("{:02}", ri + 1)), &hub.title);
                    });
                });
                let o = cards::CardOpts::wide(wide_w);
                ui.horizontal(|ui| {
                    ui.add_space(g - 4.0);
                    hrow::hrow(ui, ("hub", ri), o.art_size().y, |ui| {
                        ui.spacing_mut().item_spacing.x = theme::SP_4;
                        for (ci, item) in hub.items.iter().enumerate() {
                            let out = cards::media_card(ui, images, s, item, o);
                            let r = &out.resp;
                            // Home always starts on the first card of the first row.
                            if ri == 0 && ci == 0 && !self.focused_once {
                                r.request_focus();
                                self.focused_once = true;
                            }
                            if (r.gained_focus() || r.hovered())
                                && self.hero.as_ref().map(|h| &h.rating_key)
                                    != Some(&item.rating_key)
                            {
                                let same = self.candidate.as_ref().map(|c| &c.0.rating_key)
                                    == Some(&item.rating_key);
                                if !same {
                                    self.candidate =
                                        Some((item.clone(), hub.title.clone(), Instant::now()));
                                }
                            }
                            let playable = matches!(item.kind.as_str(), "movie" | "episode");
                            if out.play && playable {
                                action = Action::Play {
                                    server: item.server_id.clone(),
                                    rating_key: item.rating_key.clone(),
                                    from_start: false,
                                };
                            } else if r.clicked() {
                                // Continue Watching resumes; every other card opens Details.
                                action = if hub.identifier == "home.continue"
                                    && item.progress().is_some()
                                {
                                    Action::Play {
                                        server: item.server_id.clone(),
                                        rating_key: item.rating_key.clone(),
                                        from_start: false,
                                    }
                                } else {
                                    Action::Open(Box::new(item.clone()))
                                };
                            }
                        }
                    });
                });
            }
            ui.add_space(theme::SP_6);
        });
        action
    }

    /// A state view inside the page gutter, under the top bar.
    fn padded(&self, ui: &mut egui::Ui, add: impl FnOnce(&mut egui::Ui)) -> Action {
        let full = ui.max_rect();
        let g = theme::gutter(full.width());
        let r = Rect::from_min_max(
            pos2(full.min.x + g, full.min.y + 60.0),
            pos2(full.max.x - g, full.max.y),
        );
        ui.scope_builder(egui::UiBuilder::new().max_rect(r), add);
        Action::None
    }

    /// The full-bleed hero: backdrop (cross-fading), scrims into the page, label, title, facts,
    /// summary, Resume/Play + More info, and the sources that didn't answer.
    fn hero_ui(
        &mut self,
        ui: &mut egui::Ui,
        images: &mut Images,
        s: &Session,
        item: &PlexItem,
        full: Rect,
    ) -> Action {
        let w = full.width();
        let h = (full.height() * 0.6).clamp(300.0, 620.0);
        let compact = w < theme::COMPACT_W;
        let g = theme::gutter(w);
        let (rect, _) = ui.allocate_exact_size(vec2(w, h), egui::Sense::hover());
        let p = ui.painter_at(rect);
        p.rect_filled(rect, 0.0, theme::SURFACE);
        let size = vec2(w, h);
        let art_of = |ui: &egui::Ui, images: &mut Images, it: &PlexItem| {
            cards::art_for(
                ui,
                images,
                s,
                it,
                it.art.as_deref().or(it.thumb.as_deref()),
                size,
            )
        };
        // Cross-fade: the previous backdrop stays under the new one until it has faded in.
        let fade = match &self.prev_hero {
            Some((_, at)) => motion::progress(ui.ctx(), *at, theme::SLOW),
            None => 1.0,
        };
        if fade < 1.0
            && let Some((old, _)) = self.prev_hero.clone()
            && let Some(a) = art_of(ui, images, &old)
        {
            layout::paint_cover(&p, rect, a.tex.id(), a.tex.resolution_vec2(), 1.0, 0.25);
        }
        if fade >= 1.0 {
            self.prev_hero = None;
        }
        if let Some(a) = art_of(ui, images, item) {
            layout::paint_cover(
                &p,
                rect,
                a.tex.id(),
                a.tex.resolution_vec2(),
                a.alpha.min(fade),
                0.25,
            );
        }
        // Scrims: left for the text, bottom into the page, top under the top bar.
        layout::scrim(
            &p,
            Rect::from_min_max(rect.min, pos2(rect.min.x + w * 0.7, rect.max.y)),
            Dir::Right,
            theme::bg_alpha(0.92),
            theme::bg_alpha(0.0),
        );
        layout::scrim(
            &p,
            Rect::from_min_max(pos2(rect.min.x, rect.max.y - h * 0.45), rect.max),
            Dir::Down,
            theme::bg_alpha(0.0),
            theme::BG,
        );
        layout::scrim(
            &p,
            Rect::from_min_max(rect.min, pos2(rect.max.x, rect.min.y + 90.0)),
            Dir::Down,
            theme::bg_alpha(0.65),
            theme::bg_alpha(0.0),
        );
        let mut action = Action::None;
        // Sources that didn't answer: top right, with Retry.
        if !self.failed.is_empty() {
            let r = Rect::from_min_max(
                pos2(rect.min.x + g, rect.min.y + 60.0),
                pos2(rect.max.x - g, rect.min.y + 100.0),
            );
            let mut retry = false;
            ui.scope_builder(
                egui::UiBuilder::new()
                    .max_rect(r)
                    .layout(egui::Layout::right_to_left(egui::Align::Center)),
                |ui| {
                    retry =
                        buttons::Btn::new(buttons::Kind::Secondary, Some(icons::REFRESH), "Retry")
                            .small()
                            .show(ui)
                            .clicked();
                    ui.label(
                        RichText::new(self.failed.join("  ·  "))
                            .font(theme::meta())
                            .color(theme::CORAL),
                    );
                    ui.label(text::icon(icons::ALERT, 15.0).color(theme::CORAL));
                },
            );
            if retry {
                self.failed.clear();
                self.refresh(ui.ctx(), s);
            }
        }
        let text_w = (w * 0.5).clamp(380.0, 680.0);
        let inner = Rect::from_min_max(
            pos2(rect.min.x + g, rect.min.y + 80.0),
            pos2(rect.min.x + g + text_w, rect.max.y - theme::SP_5),
        );
        ui.scope_builder(
            egui::UiBuilder::new()
                .max_rect(inner)
                .layout(egui::Layout::bottom_up(egui::Align::Min)),
            |ui| {
                ui.spacing_mut().item_spacing.y = theme::SP_2;
                // Bottom-up: buttons first, then summary, facts, title, label.
                ui.horizontal(|ui| {
                    ui.spacing_mut().item_spacing.x = theme::SP_3;
                    let playable = matches!(item.kind.as_str(), "movie" | "episode");
                    if playable {
                        let label = match item.progress() {
                            Some(_) => format!("Resume {}", widgets::clock(item.view_offset_ms)),
                            None => "Play".to_string(),
                        };
                        if buttons::primary(ui, Some(icons::PLAY), &label).clicked() {
                            action = Action::Play {
                                server: item.server_id.clone(),
                                rating_key: item.rating_key.clone(),
                                from_start: false,
                            };
                        }
                    }
                    if buttons::secondary(ui, Some(icons::INFO), "More info").clicked() {
                        action = Action::Open(Box::new(item.clone()));
                    }
                    if let (Some(pr), Some(d)) = (item.progress(), item.duration_ms) {
                        ui.add_space(theme::SP_2);
                        let (bar, _) =
                            ui.allocate_exact_size(vec2(96.0, 4.0), egui::Sense::hover());
                        feedback::progress_bar(ui.painter(), bar, pr, theme::ACCENT);
                        ui.label(text::meta(&format!(
                            "{} left",
                            widgets::runtime(d - item.view_offset_ms)
                        )));
                    }
                });
                ui.add_space(theme::SP_2);
                if let Some(sum) = item.summary.as_deref().filter(|x| !x.is_empty()) {
                    let lines = if compact { 2.0 } else { 3.0 };
                    ui.add(
                        egui::Label::new(
                            RichText::new(widgets::elide(sum, text_w * lines * 0.95, 15.0))
                                .font(theme::body())
                                .color(theme::TEXT_SECONDARY),
                        )
                        .wrap(),
                    );
                }
                ui.horizontal_wrapped(|ui| {
                    ui.spacing_mut().item_spacing.x = theme::SP_2;
                    let mut meta = vec![];
                    if item.kind == "episode" {
                        if let (Some(se), Some(ep)) = (item.parent_index, item.index) {
                            meta.push(format!("S{se} E{ep} · {}", item.title));
                        }
                    } else if let Some(y) = item.year {
                        meta.push(y.to_string());
                    }
                    if let Some(d) = item.duration_ms {
                        meta.push(widgets::runtime(d));
                    }
                    if let Some(c) = &item.content_rating {
                        meta.push(c.clone());
                    }
                    ui.label(
                        RichText::new(meta.join("  ·  "))
                            .font(theme::body())
                            .color(theme::TEXT),
                    );
                    if let Some(r) = item.rating {
                        ui.label(text::icon(icons::STAR, 14.0).color(theme::AMBER));
                        ui.label(
                            RichText::new(format!("{r:.1}"))
                                .font(theme::body())
                                .color(theme::TEXT),
                        );
                    }
                    if s.servers.len() > 1 {
                        inputs::badge(
                            ui,
                            crate::app::source_tag(item.server_id.as_deref()),
                            Tone::Outline,
                        );
                    }
                });
                let title = if item.kind == "episode" {
                    item.grandparent_title
                        .clone()
                        .unwrap_or_else(|| item.title.clone())
                } else {
                    item.title.clone()
                };
                ui.add(egui::Label::new(text::display(&title, compact)).truncate());
                ui.label(text::label(if self.hero_from.is_empty() {
                    "Featured"
                } else {
                    &self.hero_from
                }));
            },
        );
        action
    }
}

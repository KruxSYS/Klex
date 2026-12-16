//! Home: a billboard for the focused (or first Continue Watching) title over 16:9 rows —
//! Continue Watching, then the server's hubs (Recently Added …), as on Android.

use std::time::{Duration, Instant};

use egui::{Color32, Rect, RichText, pos2, vec2};
use klex_core::error::describe;
use klex_core::model::{PlexHub, PlexItem};

use crate::app::{Action, Session};
use crate::images::Images;
use crate::rt::{self, Pending, ready};
use crate::{theme, widgets};

/// Home's rows and the sources that didn't answer.
type Loaded = Result<(Vec<PlexHub>, Vec<String>), String>;

pub struct Home {
    rows: Option<Result<Vec<PlexHub>, String>>,
    loading: Pending<Loaded>,
    failed: Vec<String>,
    hero: Option<PlexItem>,
    candidate: Option<(PlexItem, Instant)>,
    focused_once: bool,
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
            candidate: None,
            focused_once: false,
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
            }
            self.rows = Some(r);
        }
        // A source that didn't answer is named, with Retry.
        if !self.failed.is_empty() && self.rows.is_some() {
            let mut retry = false;
            ui.horizontal(|ui| {
                ui.label(RichText::new(self.failed.join("  ·  ")).color(theme::CORAL));
                retry = widgets::button(ui, "Retry").clicked();
            });
            if retry {
                self.failed.clear();
                self.refresh(ui.ctx(), s);
            }
        }
        let rows = match &self.rows {
            None => {
                widgets::status(ui, "Loading…", false);
                return Action::None;
            }
            Some(Err(e)) => {
                let e = e.clone();
                if widgets::status(ui, &e, true) {
                    self.refresh(ui.ctx(), s);
                }
                return Action::None;
            }
            Some(Ok(r)) if r.is_empty() => {
                widgets::status(
                    ui,
                    "Nothing here yet. Add titles to your Plex libraries.",
                    false,
                );
                return Action::None;
            }
            Some(Ok(r)) => r.clone(),
        };
        // Hero follows the focused card after 300 ms.
        if let Some((item, at)) = &self.candidate {
            if at.elapsed() >= Duration::from_millis(300) {
                self.hero = Some(item.clone());
                self.candidate = None;
            } else {
                ui.ctx().request_repaint_after(Duration::from_millis(320));
            }
        }
        let mut action = Action::None;
        if let Some(h) = self.hero.clone() {
            action = hero(ui, images, s, &h);
        }
        egui::ScrollArea::vertical().id_salt("home").show(ui, |ui| {
            for (ri, hub) in rows.iter().enumerate() {
                widgets::row_title(ui, &hub.title);
                egui::ScrollArea::horizontal()
                    .id_salt(("hub", ri))
                    .show(ui, |ui| {
                        ui.horizontal(|ui| {
                            for (ci, item) in hub.items.iter().enumerate() {
                                let r = widgets::card(ui, images, s, item, true, 1.0);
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
                                        self.candidate = Some((item.clone(), Instant::now()));
                                    }
                                }
                                if r.clicked() {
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
        });
        action
    }
}

fn hero(ui: &mut egui::Ui, images: &mut Images, s: &Session, item: &PlexItem) -> Action {
    let w = ui.available_width();
    let h = 280.0_f32.min(ui.available_height() * 0.42);
    let (rect, _) = ui.allocate_exact_size(vec2(w, h), egui::Sense::hover());
    let ppp = ui.ctx().pixels_per_point();
    let art = item.art.as_deref().or(item.thumb.as_deref());
    let on = s.on(item.server_id.as_deref());
    if let Some(t) = widgets::artwork(
        ui,
        images,
        &on,
        art,
        (w * ppp).min(1920.0) as u32,
        (h * ppp).min(1080.0) as u32,
    ) {
        // Cover the area, cropped from the top.
        let size = t.resolution_vec2();
        let ratio = (rect.width() / size.x).max(rect.height() / size.y);
        let (uw, uh) = (
            rect.width() / (size.x * ratio),
            rect.height() / (size.y * ratio),
        );
        ui.painter().image(
            t.id(),
            rect,
            Rect::from_min_max(pos2(1.0 - uw, 0.0), pos2(1.0, uh)),
            Color32::from_white_alpha(150),
        );
    }
    let p = ui.painter();
    p.rect_filled(
        Rect::from_min_max(rect.min, pos2(rect.min.x + w * 0.65, rect.max.y)),
        0.0,
        Color32::from_black_alpha(120),
    );
    let mut action = Action::None;
    let inner = Rect::from_min_max(
        rect.min + vec2(16.0, 16.0),
        pos2(rect.min.x + w * 0.6, rect.max.y - 8.0),
    );
    ui.scope_builder(egui::UiBuilder::new().max_rect(inner), |ui| {
        let title = if item.kind == "episode" {
            item.grandparent_title
                .clone()
                .unwrap_or_else(|| item.title.clone())
        } else {
            item.title.clone()
        };
        ui.label(RichText::new(title).size(34.0).strong());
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
        if let Some(r) = item.rating {
            meta.push(format!("Rating {r:.1}"));
        }
        ui.label(
            RichText::new(meta.join(" · "))
                .size(16.0)
                .color(theme::TEXT_SECONDARY),
        );
        if let Some(sum) = &item.summary {
            ui.label(
                RichText::new(widgets::elide(sum, inner.width() * 2.6, 15.0))
                    .size(15.0)
                    .color(theme::TEXT_SECONDARY),
            );
        }
        ui.add_space(6.0);
        ui.horizontal(|ui| {
            let play = if item.progress().is_some() {
                "Resume"
            } else {
                "Play"
            };
            let playable = matches!(item.kind.as_str(), "movie" | "episode");
            if playable && widgets::primary(ui, play).clicked() {
                action = Action::Play {
                    server: item.server_id.clone(),
                    rating_key: item.rating_key.clone(),
                    from_start: false,
                };
            }
            if widgets::button(ui, "More Info").clicked() {
                action = Action::Open(Box::new(item.clone()));
            }
        });
    });
    action
}

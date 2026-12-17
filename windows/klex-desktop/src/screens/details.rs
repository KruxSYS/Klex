//! Details: header (title, meta line with resolution/HDR/audio badges, ratings, tagline, summary,
//! people, progress), Resume/Play · Play from start · Mark watched, season chips and episodes for
//! a show, Cast & Crew, Extras and related rows.

use egui::{Color32, Rect, RichText, Stroke, pos2, vec2};
use klex_core::details_format;
use klex_core::error::describe;
use klex_core::model::{PlexDetails, PlexEpisode, PlexExtra, PlexHub, PlexItem, PlexSeason};
use klex_core::plex::details::rating_source;

use crate::app::{Action, Session};
use crate::images::Images;
use crate::rt::{self, Pending, ready};
use crate::{theme, widgets};

type Loaded = Result<(PlexDetails, Vec<PlexSeason>), String>;

pub struct Details {
    item: PlexItem,
    details: Option<Loaded>,
    loading: Pending<Loaded>,
    season: usize,
    episodes: Vec<PlexEpisode>,
    episodes_loading: Pending<Vec<PlexEpisode>>,
    extras: Vec<PlexExtra>,
    extras_loading: Pending<Vec<PlexExtra>>,
    related: Vec<PlexHub>,
    related_loading: Pending<Vec<PlexHub>>,
    marking: Pending<Result<(), String>>,
    focused: bool,
    /// Every copy (this one included) with its details, for Available on.
    copies: Vec<(PlexItem, Option<PlexDetails>)>,
    copies_loading: Pending<Vec<(PlexItem, Option<PlexDetails>)>>,
    show_copies: bool,
}

impl Details {
    pub fn new(ctx: &egui::Context, s: &Session, item: PlexItem) -> Details {
        // An episode opens its show's page.
        let mut d = Details {
            item,
            details: None,
            loading: None,
            season: 0,
            episodes: vec![],
            episodes_loading: None,
            extras: vec![],
            extras_loading: None,
            related: vec![],
            related_loading: None,
            marking: None,
            focused: false,
            copies: vec![],
            copies_loading: None,
            show_copies: false,
        };
        d.refresh(ctx, s);
        let (api, base, token, key) = (s.api.clone(), s.base(), s.token(), d.key());
        d.extras_loading = rt::task(ctx, async move {
            api.fetch_extras(&base, &token, &key)
                .await
                .unwrap_or_default()
        });
        let (api, base, token, key) = (s.api.clone(), s.base(), s.token(), d.key());
        d.copies_loading = find_copies(ctx, s, &d.item);
        d.related_loading = rt::task(ctx, async move {
            api.fetch_related(&base, &token, &key)
                .await
                .unwrap_or_default()
        });
        d
    }

    fn key(&self) -> String {
        if self.item.kind == "episode" {
            self.item
                .grandparent_rating_key
                .clone()
                .unwrap_or_else(|| self.item.rating_key.clone())
        } else if self.item.kind == "season" {
            self.item
                .parent_rating_key
                .clone()
                .unwrap_or_else(|| self.item.rating_key.clone())
        } else {
            self.item.rating_key.clone()
        }
    }

    /// Re-reads the header (and a show's episodes) after playback or marking.
    pub fn refresh(&mut self, ctx: &egui::Context, s: &Session) {
        let (api, base, token, key) = (s.api.clone(), s.base(), s.token(), self.key());
        self.loading = rt::task(ctx, async move {
            let d = api
                .fetch_details(&base, &token, &key)
                .await
                .map_err(|e| describe(&e))?;
            let seasons = if d.is_show() {
                api.fetch_seasons(&base, &token, &key)
                    .await
                    .unwrap_or_default()
            } else {
                vec![]
            };
            Ok((d, seasons))
        });
    }

    fn load_episodes(&mut self, ctx: &egui::Context, s: &Session) {
        let Some(Ok((_, seasons))) = &self.details else {
            return;
        };
        let Some(season) = seasons.get(self.season) else {
            return;
        };
        let (api, base, token, key) = (
            s.api.clone(),
            s.base(),
            s.token(),
            season.rating_key.clone(),
        );
        self.episodes_loading = rt::task(ctx, async move {
            api.fetch_episodes(&base, &token, &key)
                .await
                .unwrap_or_default()
        });
    }

    /// The server this title lives on.
    pub fn server(&self) -> Option<&str> {
        self.item.server_id.as_deref()
    }

    pub fn back(&mut self) -> bool {
        false
    }

    pub fn ui(&mut self, ui: &mut egui::Ui, images: &mut Images, s: &Session) -> Action {
        let ctx = ui.ctx().clone();
        if let Some(r) = ready(&mut self.loading) {
            let first = self.details.is_none();
            if let Ok((_, seasons)) = &r
                && first
            {
                // Start on the season of the episode that was opened, else the first real season.
                let want = self
                    .item
                    .parent_index
                    .filter(|_| self.item.kind == "episode");
                self.season = seasons
                    .iter()
                    .position(|x| want.is_some() && x.index == want)
                    .or_else(|| seasons.iter().position(|x| x.index.unwrap_or(0) > 0))
                    .unwrap_or(0);
            }
            self.details = Some(r);
            self.load_episodes(&ctx, s);
        }
        if let Some(e) = ready(&mut self.episodes_loading) {
            self.episodes = e;
        }
        if let Some(e) = ready(&mut self.extras_loading) {
            self.extras = e;
        }
        if let Some(c) = ready(&mut self.copies_loading) {
            self.copies = c;
        }
        if let Some(r) = ready(&mut self.related_loading) {
            self.related = r;
        }
        let mut action = Action::None;
        if let Some(r) = ready(&mut self.marking) {
            match r {
                Ok(()) => {
                    self.refresh(&ctx, s);
                    action = Action::Changed;
                }
                Err(e) => action = Action::Toast(format!("Can't mark it: {e}")),
            }
        }
        let (d, seasons) = match &self.details {
            None => {
                widgets::status(ui, "Loading…", false);
                return action;
            }
            Some(Err(e)) => {
                let e = format!("Can't load this title: {e}");
                if widgets::status(ui, &e, true) {
                    self.refresh(&ctx, s);
                }
                return action;
            }
            Some(Ok((d, se))) => (d.clone(), se.clone()),
        };

        // Backdrop.
        let full = ui.max_rect();
        let ppp = ctx.pixels_per_point();
        if let Some(t) = widgets::artwork(
            ui,
            images,
            s,
            d.art.as_deref(),
            (full.width() * ppp).min(1920.0) as u32,
            (full.height() * ppp).min(1080.0) as u32,
        ) {
            ui.painter().image(
                t.id(),
                full,
                Rect::from_min_max(pos2(0.0, 0.0), pos2(1.0, 1.0)),
                Color32::from_white_alpha(45),
            );
        }

        egui::ScrollArea::vertical()
            .id_salt(("details", &d.rating_key))
            .show(ui, |ui| {
                ui.horizontal_top(|ui| {
                    let poster = vec2(220.0, 330.0);
                    let tex = widgets::artwork(
                        ui,
                        images,
                        s,
                        d.thumb.as_deref(),
                        (poster.x * ppp) as u32,
                        (poster.y * ppp) as u32,
                    );
                    let (r, _) = ui.allocate_exact_size(poster, egui::Sense::hover());
                    widgets::paint_image(ui, r, tex.as_ref(), "");
                    ui.add_space(16.0);
                    ui.vertical(|ui| {
                        ui.set_max_width(ui.available_width().min(900.0));
                        ui.label(RichText::new(&d.title).size(36.0).strong());
                        ui.label(
                            RichText::new(meta_line(&d, seasons.len()))
                                .size(16.0)
                                .color(theme::TEXT_SECONDARY),
                        );
                        let ratings: Vec<String> = d
                            .ratings
                            .iter()
                            .map(|r| {
                                details_format::rating(
                                    &rating_source(r.image.as_deref()),
                                    &r.kind,
                                    r.value,
                                )
                            })
                            .collect();
                        if !ratings.is_empty() {
                            ui.label(RichText::new(ratings.join("    ")).size(16.0));
                        }
                        if let Some(t) = &d.tagline {
                            ui.label(RichText::new(t).italics().color(theme::TEXT_SECONDARY));
                        }
                        if let Some(sum) = &d.summary {
                            ui.label(RichText::new(sum).size(15.0));
                        }
                        let people = |label: &str, v: &[String]| {
                            if v.is_empty() {
                                None
                            } else {
                                Some(format!("{label}: {}", v.join(", ")))
                            }
                        };
                        for line in [
                            people("Genres", &d.genres),
                            people(
                                "Director",
                                &d.directors
                                    .iter()
                                    .map(|p| p.name.clone())
                                    .collect::<Vec<_>>(),
                            ),
                            people(
                                "Starring",
                                &d.roles
                                    .iter()
                                    .take(4)
                                    .map(|p| p.name.clone())
                                    .collect::<Vec<_>>(),
                            ),
                        ]
                        .into_iter()
                        .flatten()
                        {
                            ui.label(RichText::new(line).size(14.0).color(theme::MUTED));
                        }
                        if !d.is_show()
                            && d.view_offset_ms > 0
                            && let Some(dur) = d.duration_ms
                        {
                            let frac =
                                (d.view_offset_ms as f32 / dur.max(1) as f32).clamp(0.0, 1.0);
                            let (r, _) =
                                ui.allocate_exact_size(vec2(320.0, 4.0), egui::Sense::hover());
                            ui.painter().rect_filled(r, 0.0, theme::STROKE);
                            ui.painter().rect_filled(
                                Rect::from_min_size(r.min, vec2(r.width() * frac, 4.0)),
                                0.0,
                                theme::ACCENT,
                            );
                            ui.label(
                                RichText::new(format!(
                                    "{} left",
                                    widgets::runtime(dur - d.view_offset_ms)
                                ))
                                .size(14.0)
                                .color(theme::MUTED),
                            );
                        }
                        ui.add_space(8.0);
                        ui.horizontal(|ui| {
                            if !d.is_show() {
                                let label = if d.view_offset_ms > 0 {
                                    "Resume"
                                } else {
                                    "Play"
                                };
                                let b = widgets::primary(ui, label);
                                if !self.focused {
                                    b.request_focus();
                                    self.focused = true;
                                }
                                if b.clicked() {
                                    // Preferred source, else the best quality copy.
                                    let (server, key) = if self.copies.len() > 1 {
                                        let items: Vec<PlexItem> =
                                            self.copies.iter().map(|c| c.0.clone()).collect();
                                        let dets = self.copies.clone();
                                        let q = move |i: &PlexItem| {
                                            copy_quality(
                                                dets.iter()
                                                    .find(|c| {
                                                        c.0.rating_key == i.rating_key
                                                            && c.0.server_id == i.server_id
                                                    })
                                                    .and_then(|c| c.1.as_ref()),
                                            )
                                        };
                                        let c = klex_core::merge::choose_copy(
                                            &items,
                                            &s.settings.preferred_sources,
                                            &s.source_order(),
                                            &q,
                                        )
                                        .clone();
                                        (c.server_id.clone(), c.rating_key.clone())
                                    } else {
                                        (
                                            Some(s.server.client_identifier.clone()),
                                            d.rating_key.clone(),
                                        )
                                    };
                                    action = Action::Play {
                                        server,
                                        rating_key: key,
                                        from_start: false,
                                    };
                                }
                                if d.view_offset_ms > 0
                                    && widgets::button(ui, "Play from start").clicked()
                                {
                                    action = Action::Play {
                                        server: Some(s.server.client_identifier.clone()),
                                        rating_key: d.rating_key.clone(),
                                        from_start: true,
                                    };
                                }
                            }
                            if let Some(t) = self.extras.iter().find(|e| e.is_trailer())
                                && widgets::button(ui, "Trailer").clicked()
                            {
                                action = Action::Play {
                                    server: Some(s.server.client_identifier.clone()),
                                    rating_key: t.item.rating_key.clone(),
                                    from_start: true,
                                };
                            }
                            if self.copies.len() > 1
                                && widgets::button(
                                    ui,
                                    &format!("Available on {}", self.copies.len()),
                                )
                                .clicked()
                            {
                                self.show_copies = !self.show_copies;
                            }
                            // Downloads are Plex-only (as on Android): a movie, or the season shown.
                            if s.plex_api().is_some() && s.server.is_plex() {
                                let keys: Vec<String> = if d.is_show() {
                                    self.episodes.iter().map(|e| e.rating_key.clone()).collect()
                                } else {
                                    vec![d.rating_key.clone()]
                                };
                                let label = if d.is_show() {
                                    "Download season"
                                } else {
                                    "Download"
                                };
                                if !keys.is_empty() && widgets::button(ui, label).clicked() {
                                    action = Action::Download {
                                        keys,
                                        server: Some(s.server.client_identifier.clone()),
                                    };
                                }
                            }
                            let label = if d.is_watched() {
                                "Mark unwatched"
                            } else {
                                "Mark watched"
                            };
                            if self.marking.is_none() && widgets::button(ui, label).clicked() {
                                let (api, base, token, key, w) = (
                                    s.api.clone(),
                                    s.base(),
                                    s.token(),
                                    d.rating_key.clone(),
                                    !d.is_watched(),
                                );
                                self.marking = rt::task(&ctx, async move {
                                    api.set_watched(&base, &token, &key, w)
                                        .await
                                        .map_err(|e| describe(&e))
                                });
                            }
                        });
                    });
                });

                // Available on: a line per copy (server, resolution, HDR, audio), each playable.
                if self.show_copies {
                    ui.add_space(8.0);
                    for (c, cd) in self.copies.clone() {
                        ui.horizontal(|ui| {
                            let line = cd.as_ref().and_then(|x| {
                                let video: Vec<String> = [
                                    klex_core::details_format::resolution(
                                        x.video_resolution.as_deref(),
                                    ),
                                    x.hdr_format.clone(),
                                ]
                                .into_iter()
                                .flatten()
                                .collect();
                                klex_core::merge::copy_line(
                                    x.is_show(),
                                    x.child_count,
                                    (!video.is_empty()).then(|| video.join(" ")).as_deref(),
                                    klex_core::details_format::audio_badge(
                                        x.audio_codec.as_deref(),
                                        x.audio_channels,
                                        x.audio_atmos,
                                    )
                                    .as_deref(),
                                )
                            });
                            ui.label(
                                RichText::new(s.server_name(c.server_id.as_deref()))
                                    .size(17.0)
                                    .strong(),
                            );
                            ui.label(
                                RichText::new(line.unwrap_or_default())
                                    .color(theme::TEXT_SECONDARY),
                            );
                            if d.is_show() {
                                if widgets::button(ui, "Open").clicked() {
                                    action = Action::Open(Box::new(c.clone()));
                                }
                            } else if widgets::button(ui, "Play this copy").clicked() {
                                action = Action::Play {
                                    server: c.server_id.clone(),
                                    rating_key: c.rating_key.clone(),
                                    from_start: false,
                                };
                            }
                        });
                    }
                }

                // Seasons and episodes.
                if d.is_show() && !seasons.is_empty() {
                    ui.add_space(12.0);
                    let mut pick = None;
                    ui.horizontal_wrapped(|ui| {
                        for (i, se) in seasons.iter().enumerate() {
                            let r = widgets::chip(ui, &se.title, i == self.season);
                            if !self.focused {
                                r.request_focus();
                                self.focused = true;
                            }
                            if r.clicked() {
                                pick = Some(i);
                            }
                        }
                    });
                    if let Some(i) = pick
                        && i != self.season
                    {
                        self.season = i;
                        self.episodes.clear();
                        self.load_episodes(&ctx, s);
                    }
                    for e in self.episodes.clone() {
                        if episode_row(ui, images, s, &e).clicked() {
                            action = Action::Play {
                                server: Some(s.server.client_identifier.clone()),
                                rating_key: e.rating_key.clone(),
                                from_start: false,
                            };
                        }
                    }
                }

                if !d.roles.is_empty() {
                    widgets::row_title(ui, "Cast & Crew");
                    egui::ScrollArea::horizontal()
                        .id_salt("cast")
                        .show(ui, |ui| {
                            ui.horizontal(|ui| {
                                for p in d.directors.iter().chain(d.roles.iter()) {
                                    let mut card = PlexItem::new(
                                        p.id.as_deref().unwrap_or(""),
                                        &p.name,
                                        "person",
                                    );
                                    card.thumb = p.thumb.clone();
                                    card.caption =
                                        Some(p.role.clone().unwrap_or_else(|| "Director".into()));
                                    if widgets::card(ui, images, s, &card, false, 0.62).clicked() {
                                        action = Action::Person {
                                            name: p.name.clone(),
                                            id: p.id.clone(),
                                        };
                                    }
                                }
                            });
                        });
                }
                if !self.extras.is_empty() {
                    widgets::row_title(ui, "Extras");
                    egui::ScrollArea::horizontal()
                        .id_salt("extras")
                        .show(ui, |ui| {
                            ui.horizontal(|ui| {
                                for e in &self.extras {
                                    if widgets::card(ui, images, s, &e.item, true, 0.8).clicked() {
                                        action = Action::Play {
                                            server: Some(s.server.client_identifier.clone()),
                                            rating_key: e.item.rating_key.clone(),
                                            from_start: true,
                                        };
                                    }
                                }
                            });
                        });
                }
                for (i, hub) in self.related.iter().enumerate() {
                    widgets::row_title(ui, &hub.title);
                    egui::ScrollArea::horizontal()
                        .id_salt(("related", i))
                        .show(ui, |ui| {
                            ui.horizontal(|ui| {
                                for item in &hub.items {
                                    if widgets::card(ui, images, s, item, false, 0.75).clicked() {
                                        action = Action::Open(Box::new(item.clone()));
                                    }
                                }
                            });
                        });
                }
            });
        action
    }
}

/// "2016 · 1h 32m · PG · 4K HDR10 · TrueHD Atmos 7.1" (a show: "N Seasons").
fn meta_line(d: &PlexDetails, seasons: usize) -> String {
    let mut parts: Vec<String> = vec![];
    if let Some(y) = d.year {
        parts.push(y.to_string());
    }
    if d.is_show() {
        let n = d.child_count.map(|c| c as usize).unwrap_or(seasons);
        if n > 0 {
            parts.push(format!("{n} Season{}", if n == 1 { "" } else { "s" }));
        }
    } else if let Some(ms) = d.duration_ms {
        parts.push(widgets::runtime(ms));
    }
    if let Some(c) = &d.content_rating {
        parts.push(c.clone());
    }
    let video: Vec<String> = [
        details_format::resolution(d.video_resolution.as_deref()),
        d.hdr_format.clone(),
    ]
    .into_iter()
    .flatten()
    .collect();
    if !video.is_empty() {
        parts.push(video.join(" "));
    }
    if let Some(a) =
        details_format::audio_badge(d.audio_codec.as_deref(), d.audio_channels, d.audio_atmos)
    {
        parts.push(a);
    }
    parts.join(" · ")
}

fn episode_row(
    ui: &mut egui::Ui,
    images: &mut Images,
    s: &Session,
    e: &PlexEpisode,
) -> egui::Response {
    let w = ui.available_width().min(1100.0);
    let (rect, resp) = ui.allocate_exact_size(vec2(w, 108.0), egui::Sense::click());
    let thumb = Rect::from_min_size(rect.min + vec2(0.0, 6.0), vec2(170.0, 96.0));
    let ppp = ui.ctx().pixels_per_point();
    let tex = widgets::artwork(
        ui,
        images,
        s,
        e.thumb.as_deref(),
        (170.0 * ppp) as u32,
        (96.0 * ppp) as u32,
    );
    widgets::paint_image(ui, thumb, tex.as_ref(), "");
    let p = ui.painter();
    if let Some(pr) = e.progress() {
        p.rect_filled(
            Rect::from_min_size(
                pos2(thumb.min.x, thumb.max.y - 4.0),
                vec2(thumb.width() * pr, 4.0),
            ),
            0.0,
            theme::ACCENT,
        );
    }
    let x = thumb.max.x + 14.0;
    let num = e
        .episode_index
        .map(|i| format!("{i}. "))
        .unwrap_or_default();
    let watched = if e.is_watched { "  (watched)" } else { "" };
    p.text(
        pos2(x, rect.min.y + 10.0),
        egui::Align2::LEFT_TOP,
        format!("{num}{}{watched}", e.title),
        egui::FontId::proportional(17.0),
        theme::TEXT,
    );
    let dur = e.duration_ms.map(widgets::runtime).unwrap_or_default();
    p.text(
        pos2(x, rect.min.y + 34.0),
        egui::Align2::LEFT_TOP,
        dur,
        egui::FontId::proportional(13.0),
        theme::MUTED,
    );
    if let Some(sum) = &e.summary {
        p.text(
            pos2(x, rect.min.y + 56.0),
            egui::Align2::LEFT_TOP,
            widgets::elide(sum, (w - 200.0) * 1.0, 14.0),
            egui::FontId::proportional(14.0),
            theme::TEXT_SECONDARY,
        );
    }
    if resp.has_focus() || resp.hovered() {
        p.rect_stroke(
            rect,
            theme::RADIUS,
            Stroke::new(2.0, theme::FOCUS),
            egui::StrokeKind::Outside,
        );
    }
    if resp.gained_focus() {
        resp.scroll_to_me(None);
    }
    resp
}

/// The title's copies on every source: the merged card's, else found by searching the other
/// sources by title (same ids or title + year), each with its details for the quality line.
fn find_copies(
    ctx: &egui::Context,
    s: &Session,
    item: &PlexItem,
) -> Pending<Vec<(PlexItem, Option<PlexDetails>)>> {
    if s.servers.len() < 2 || !matches!(item.kind.as_str(), "movie" | "show") {
        return None;
    }
    let servers: Vec<(String, String, String, klex_core::sources::Lib)> = s
        .servers
        .iter()
        .map(|(x, l)| {
            (
                x.client_identifier.clone(),
                x.base_url.clone(),
                x.access_token.clone(),
                l.clone(),
            )
        })
        .collect();
    let item = PlexItem {
        server_id: item
            .server_id
            .clone()
            .or_else(|| Some(s.server.client_identifier.clone())),
        ..item.clone()
    };
    rt::task(ctx, async move {
        let mut copies = klex_core::merge::all_copies(&item);
        if item.copies.is_empty() {
            for (id, base, token, lib) in &servers {
                if Some(id) == item.server_id.as_ref() {
                    continue;
                }
                if let Ok(found) = lib.search(base, token, &item.title, 20).await
                    && let Some(c) = found.into_iter().find(|c| klex_core::merge::same(c, &item))
                {
                    copies.push(c);
                }
            }
        }
        let mut out = vec![];
        for c in copies {
            let d = match servers.iter().find(|x| Some(&x.0) == c.server_id.as_ref()) {
                Some((_, base, token, lib)) => {
                    lib.fetch_details(base, token, &c.rating_key).await.ok()
                }
                None => None,
            };
            out.push((c, d));
        }
        out
    })
}

fn copy_quality(d: Option<&PlexDetails>) -> Option<klex_core::merge::CopyQuality> {
    let d = d?;
    Some(klex_core::merge::CopyQuality {
        resolution: d.video_resolution.clone(),
        hdr: d.hdr_format.clone(),
        audio_channels: d.audio_channels,
        atmos: d.audio_atmos,
        bitrate_kbps: None,
    })
}

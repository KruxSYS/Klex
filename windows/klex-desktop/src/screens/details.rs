//! Details: header (title, meta line with resolution/HDR/audio badges, ratings, tagline, summary,
//! people, progress), Resume/Play · Play from start · Mark watched, season chips and episodes for
//! a show, Cast & Crew, Extras and related rows.

use egui::{Rect, RichText, pos2, vec2};
use klex_core::details_format;
use klex_core::error::describe;
use klex_core::model::{PlexDetails, PlexEpisode, PlexExtra, PlexHub, PlexItem, PlexSeason};
use klex_core::plex::details::rating_source;

use crate::app::{Action, Session};
use crate::images::Images;
use crate::rt::{self, Pending, ready};
use crate::ui::feedback::{self, StateKind};
use crate::ui::inputs::{self, Tone};
use crate::ui::layout::{self, Dir};
use crate::ui::{buttons, cards, focus, hrow, icons, motion, text};
use crate::{theme, widgets};
use klex_core::sync::ChannelSource;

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
    /// Height of the header (title to cast line) in the last frame: how far down the backdrop goes.
    header_h: f32,
    /// Plex servers we may make live channels on (set by the shell each frame).
    pub channel_servers: Vec<String>,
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
            header_h: 480.0,
            channel_servers: vec![],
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
                pad(ui, |ui| {
                    feedback::state_view(ui, StateKind::Loading, "", "Loading…", None);
                });
                return action;
            }
            Some(Err(e)) => {
                let e = e.clone();
                let mut retry = false;
                pad(ui, |ui| {
                    retry = feedback::state_view(
                        ui,
                        StateKind::Error,
                        "Can't load this title",
                        &e,
                        Some("Retry"),
                    );
                });
                if retry {
                    self.refresh(&ctx, s);
                }
                return action;
            }
            Some(Ok((d, se))) => (d.clone(), se.clone()),
        };

        let full = ui.max_rect();
        let w = full.width();
        let compact = w < theme::COMPACT_W;
        let g = theme::gutter(w);
        let mut idx = 0usize;
        let mut next_idx = || {
            idx += 1;
            format!("{idx:02}")
        };
        egui::ScrollArea::vertical()
            .id_salt(("details", &d.rating_key))
            // The full width, so the scroll bar is at the window's edge, not the text's.
            .auto_shrink(false)
            .show(ui, |ui| {
                let top = ui.cursor().min.y;
                self.backdrop(ui, images, s, &d, top);
                ui.add_space(72.0);
                ui.horizontal(|ui| {
                    ui.add_space(g);
                    ui.vertical(|ui| {
                        ui.set_width(w - g * 2.0);
                        ui.spacing_mut().item_spacing.y = theme::SP_2;
                        ui.horizontal_top(|ui| {
                            ui.spacing_mut().item_spacing.x = theme::SP_6;
                            if !compact {
                                let poster = POSTER;
                                let (r, _) = ui.allocate_exact_size(poster, egui::Sense::hover());
                                let art = cards::art_for(
                                    ui,
                                    images,
                                    s,
                                    &self.item,
                                    d.thumb.as_deref(),
                                    poster,
                                );
                                cards::paint_art(ui, r, art.as_ref(), &d.title);
                                ui.painter().rect_stroke(
                                    r,
                                    theme::RADIUS,
                                    theme::HAIRLINE,
                                    egui::StrokeKind::Outside,
                                );
                            }
                            ui.vertical(|ui| {
                                ui.set_max_width(ui.available_width().min(TEXT_W));
                                ui.spacing_mut().item_spacing.y = theme::SP_2;
                                let kind = if d.is_show() {
                                    "Series"
                                } else if d.kind == "episode" {
                                    "Episode"
                                } else {
                                    "Movie"
                                };
                                let kicker = if s.servers.len() > 1 {
                                    format!("{kind} · {}", s.server.name)
                                } else {
                                    kind.to_string()
                                };
                                ui.label(text::label(&kicker));
                                ui.add(egui::Label::new(text::display(&d.title, compact)).wrap());
                                // Facts and badges.
                                ui.horizontal_wrapped(|ui| {
                                    ui.spacing_mut().item_spacing.x = theme::SP_2;
                                    ui.label(
                                        RichText::new(meta_facts(&d, seasons.len()))
                                            .font(theme::body())
                                            .color(theme::TEXT),
                                    );
                                    for b in meta_badges(&d) {
                                        inputs::badge(ui, &b, Tone::Outline);
                                    }
                                });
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
                                    ui.label(
                                        RichText::new(ratings.join("   ·   "))
                                            .font(theme::meta())
                                            .color(theme::TEXT_SECONDARY),
                                    );
                                }
                                if let Some(t) = &d.tagline {
                                    ui.label(
                                        RichText::new(t)
                                            .font(theme::strong())
                                            .italics()
                                            .color(theme::TEXT_SECONDARY),
                                    );
                                }
                                if let Some(sum) = &d.summary {
                                    ui.add(egui::Label::new(text::body(sum)).wrap());
                                }
                                if !d.is_show()
                                    && d.view_offset_ms > 0
                                    && let Some(dur) = d.duration_ms
                                {
                                    ui.horizontal(|ui| {
                                        let frac = (d.view_offset_ms as f32 / dur.max(1) as f32)
                                            .clamp(0.0, 1.0);
                                        let (r, _) = ui.allocate_exact_size(
                                            vec2(240.0, 4.0),
                                            egui::Sense::hover(),
                                        );
                                        feedback::progress_bar(
                                            ui.painter(),
                                            r,
                                            frac,
                                            theme::ACCENT,
                                        );
                                        ui.label(text::meta(&format!(
                                            "{} left",
                                            widgets::runtime(dur - d.view_offset_ms)
                                        )));
                                    });
                                }
                                ui.add_space(theme::SP_2);
                                ui.horizontal_wrapped(|ui| {
                                    ui.spacing_mut().item_spacing = vec2(theme::SP_3, theme::SP_3);
                                    if !d.is_show() {
                                        let label = if d.view_offset_ms > 0 {
                                            format!("Resume {}", widgets::clock(d.view_offset_ms))
                                        } else {
                                            "Play".to_string()
                                        };
                                        let b = buttons::primary(ui, Some(icons::PLAY), &label);
                                        if !self.focused {
                                            b.request_focus();
                                            self.focused = true;
                                        }
                                        if b.clicked() {
                                            // Preferred source, else the best quality copy.
                                            let (server, key) = if self.copies.len() > 1 {
                                                let items: Vec<PlexItem> = self
                                                    .copies
                                                    .iter()
                                                    .map(|c| c.0.clone())
                                                    .collect();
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
                                            && buttons::Btn::new(
                                                buttons::Kind::Secondary,
                                                Some(icons::REWIND),
                                                "",
                                            )
                                            .tooltip("Play from the start")
                                            .show(ui)
                                            .clicked()
                                        {
                                            action = Action::Play {
                                                server: Some(s.server.client_identifier.clone()),
                                                rating_key: d.rating_key.clone(),
                                                from_start: true,
                                            };
                                        }
                                    }
                                    // Downloads are Plex-only (as on Android): a movie, or the season shown.
                                    if s.plex_api().is_some() && s.server.is_plex() {
                                        let keys: Vec<String> = if d.is_show() {
                                            self.episodes
                                                .iter()
                                                .map(|e| e.rating_key.clone())
                                                .collect()
                                        } else {
                                            vec![d.rating_key.clone()]
                                        };
                                        let label = if d.is_show() {
                                            "Download season"
                                        } else {
                                            "Download"
                                        };
                                        if !keys.is_empty()
                                            && buttons::secondary(ui, Some(icons::DOWNLOAD), label)
                                                .clicked()
                                        {
                                            action = Action::Download {
                                                keys,
                                                server: Some(s.server.client_identifier.clone()),
                                            };
                                        }
                                    }
                                    // Add to live channel: Plex movies and shows on a server we may
                                    // make channels on (the picker offers the season shown, too).
                                    if s.server.is_plex()
                                        && (d.is_show() || d.kind == "movie")
                                        && self
                                            .channel_servers
                                            .contains(&s.server.client_identifier)
                                        && buttons::Btn::new(
                                            buttons::Kind::Secondary,
                                            Some(icons::RADIO),
                                            "Add to channel",
                                        )
                                        .tooltip("Add to live channel")
                                        .show(ui)
                                        .clicked()
                                    {
                                        let (kind, title) = if d.is_show() {
                                            ("show", d.title.clone())
                                        } else {
                                            (
                                                "movie",
                                                match d.year {
                                                    Some(y) => format!("{} ({y})", d.title),
                                                    None => d.title.clone(),
                                                },
                                            )
                                        };
                                        let season = d
                                            .is_show()
                                            .then(|| seasons.get(self.season))
                                            .flatten()
                                            .map(|x| {
                                                ChannelSource::new(
                                                    "season",
                                                    &x.rating_key,
                                                    &format!("{} · {}", d.title, x.title),
                                                )
                                            });
                                        action = Action::AddToChannel {
                                            server_id: s.server.client_identifier.clone(),
                                            title: d.title.clone(),
                                            source: ChannelSource::new(kind, &d.rating_key, &title),
                                            season,
                                        };
                                    }
                                    if let Some(t) = self.extras.iter().find(|e| e.is_trailer())
                                        && buttons::secondary(
                                            ui,
                                            Some(icons::CLAPPERBOARD),
                                            "Trailer",
                                        )
                                        .clicked()
                                    {
                                        action = Action::Play {
                                            server: Some(s.server.client_identifier.clone()),
                                            rating_key: t.item.rating_key.clone(),
                                            from_start: true,
                                        };
                                    }
                                    let watched = d.is_watched();
                                    if self.marking.is_none()
                                        && buttons::Btn::new(
                                            buttons::Kind::Ghost,
                                            Some(icons::CHECK),
                                            if watched { "Watched" } else { "Mark watched" },
                                        )
                                        .selected(watched)
                                        .tooltip(if watched {
                                            "Mark unwatched"
                                        } else {
                                            "Mark watched"
                                        })
                                        .show(ui)
                                        .clicked()
                                    {
                                        let (api, base, token, key, w) = (
                                            s.api.clone(),
                                            s.base(),
                                            s.token(),
                                            d.rating_key.clone(),
                                            !watched,
                                        );
                                        self.marking = rt::task(&ctx, async move {
                                            api.set_watched(&base, &token, &key, w)
                                                .await
                                                .map_err(|e| describe(&e))
                                        });
                                    }
                                    if self.copies.len() > 1
                                        && buttons::Btn::new(
                                            buttons::Kind::Ghost,
                                            Some(icons::LAYERS),
                                            &format!("On {} sources", self.copies.len()),
                                        )
                                        .selected(self.show_copies)
                                        .tooltip("Available on: pick a copy")
                                        .show(ui)
                                        .clicked()
                                    {
                                        self.show_copies = !self.show_copies;
                                    }
                                });
                                // Available on: a line per copy (server, resolution, HDR, audio), each playable.
                                if self.show_copies {
                                    layout::card_frame().show(ui, |ui| {
                                        ui.label(text::label("Available on"));
                                        for (ci, (c, cd)) in
                                            self.copies.clone().into_iter().enumerate()
                                        {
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
                                                    (!video.is_empty())
                                                        .then(|| video.join(" "))
                                                        .as_deref(),
                                                    klex_core::details_format::audio_badge(
                                                        x.audio_codec.as_deref(),
                                                        x.audio_channels,
                                                        x.audio_atmos,
                                                    )
                                                    .as_deref(),
                                                )
                                            });
                                            let name = s.server_name(c.server_id.as_deref());
                                            layout::setting_row(
                                                ui,
                                                ci == 0,
                                                &name,
                                                &line.unwrap_or_default(),
                                                |ui| {
                                                    if d.is_show() {
                                                        if buttons::secondary(
                                                            ui,
                                                            Some(icons::ARROW_RIGHT),
                                                            "Open",
                                                        )
                                                        .clicked()
                                                        {
                                                            action =
                                                                Action::Open(Box::new(c.clone()));
                                                        }
                                                    } else if buttons::secondary(
                                                        ui,
                                                        Some(icons::PLAY),
                                                        "Play this copy",
                                                    )
                                                    .clicked()
                                                    {
                                                        action = Action::Play {
                                                            server: c.server_id.clone(),
                                                            rating_key: c.rating_key.clone(),
                                                            from_start: false,
                                                        };
                                                    }
                                                },
                                            );
                                        }
                                    });
                                }
                                let names = |v: &[klex_core::model::PlexPerson], n: usize| {
                                    v.iter()
                                        .take(n)
                                        .map(|p| p.name.clone())
                                        .collect::<Vec<_>>()
                                        .join(", ")
                                };
                                ui.add_space(theme::SP_1);
                                if !d.genres.is_empty() {
                                    layout::fact(ui, "Genres", &d.genres.join(" · "));
                                }
                                if !d.directors.is_empty() {
                                    layout::fact(ui, "Director", &names(&d.directors, 3));
                                }
                                if !d.roles.is_empty() {
                                    layout::fact(ui, "Starring", &names(&d.roles, 4));
                                }
                            });
                        });

                        let header_h = ui.min_rect().max.y - top;
                        if (header_h - self.header_h).abs() > 1.0 {
                            self.header_h = header_h;
                            ui.ctx().request_repaint();
                        }

                        // Seasons and episodes.
                        if d.is_show() && !seasons.is_empty() {
                            ui.add_space(theme::SP_6);
                            layout::section_header(ui, Some(&next_idx()), "Seasons");
                            let pick = self.season_picker(ui, &seasons);
                            if pick != self.season {
                                self.season = pick;
                                self.episodes.clear();
                                self.load_episodes(&ctx, s);
                            }
                            ui.add_space(theme::SP_3);
                            let (cols, col_w) = episode_columns(ui.available_width());
                            if self.episodes.is_empty() && self.episodes_loading.is_some() {
                                for _ in 0..3 {
                                    ui.horizontal(|ui| {
                                        ui.spacing_mut().item_spacing.x = theme::SP_5;
                                        for _ in 0..cols {
                                            episode_skeleton(ui, col_w);
                                        }
                                    });
                                }
                            }
                            for row in self.episodes.chunks(cols) {
                                ui.horizontal(|ui| {
                                    ui.spacing_mut().item_spacing.x = theme::SP_5;
                                    for e in row {
                                        if episode_row(ui, images, s, e, col_w).clicked() {
                                            action = Action::Play {
                                                server: Some(s.server.client_identifier.clone()),
                                                rating_key: e.rating_key.clone(),
                                                from_start: false,
                                            };
                                        }
                                    }
                                });
                            }
                        }

                        if !d.roles.is_empty() || !d.directors.is_empty() {
                            ui.add_space(theme::SP_5);
                            layout::section_header(ui, Some(&next_idx()), "Cast & crew");
                            hrow::hrow(ui, "cast", 120.0, |ui| {
                                ui.spacing_mut().item_spacing.x = theme::SP_4;
                                for p in d.directors.iter().chain(d.roles.iter()) {
                                    let mut card = PlexItem::new(
                                        p.id.as_deref().unwrap_or(""),
                                        &p.name,
                                        "person",
                                    );
                                    card.thumb = p.thumb.clone();
                                    let art = cards::art_for(
                                        ui,
                                        images,
                                        s,
                                        &card,
                                        p.thumb.as_deref(),
                                        vec2(120.0, 120.0),
                                    );
                                    let role = p.role.clone().unwrap_or_else(|| "Director".into());
                                    if cards::person_card(ui, art.as_ref(), &p.name, &role, 120.0)
                                        .clicked()
                                    {
                                        action = Action::Person {
                                            name: p.name.clone(),
                                            id: p.id.clone(),
                                        };
                                    }
                                }
                            });
                        }
                        if !self.extras.is_empty() {
                            ui.add_space(theme::SP_5);
                            layout::section_header(ui, Some(&next_idx()), "Extras");
                            let o = cards::CardOpts::wide(260.0);
                            hrow::hrow(ui, "extras", o.art_size().y, |ui| {
                                ui.spacing_mut().item_spacing.x = theme::SP_4;
                                for e in &self.extras {
                                    let out = cards::media_card(ui, images, s, &e.item, o);
                                    if out.resp.clicked() {
                                        action = Action::Play {
                                            server: Some(s.server.client_identifier.clone()),
                                            rating_key: e.item.rating_key.clone(),
                                            from_start: true,
                                        };
                                    }
                                }
                            });
                        }
                        for (i, hub) in self.related.iter().enumerate() {
                            ui.add_space(theme::SP_5);
                            layout::section_header(ui, Some(&next_idx()), &hub.title);
                            let o = cards::CardOpts {
                                playable: false,
                                ..cards::CardOpts::poster(150.0)
                            };
                            hrow::hrow(ui, ("related", i), o.art_size().y, |ui| {
                                ui.spacing_mut().item_spacing.x = theme::SP_4;
                                for item in &hub.items {
                                    if cards::media_card(ui, images, s, item, o).resp.clicked() {
                                        action = Action::Open(Box::new(item.clone()));
                                    }
                                }
                            });
                        }
                        ui.add_space(theme::SP_6);
                    });
                });
            });
        action
    }

    /// The art behind the header. It scrolls with the page and has faded into it where the seasons
    /// (or the cast) start, so no list is ever read over artwork, however wide the window is.
    fn backdrop(&self, ui: &egui::Ui, images: &mut Images, s: &Session, d: &PlexDetails, top: f32) {
        let full = ui.clip_rect();
        let w = full.width();
        let back = Rect::from_min_size(
            pos2(full.min.x, top),
            vec2(w, (self.header_h + 120.0).max(480.0)),
        );
        if !ui.is_rect_visible(back) {
            return;
        }
        let p = ui.painter_at(back.intersect(full));
        // A 16:9 picture in steps of 320: resizing the window doesn't fetch one per pixel.
        let art_w = (w / 320.0).ceil() * 320.0;
        let size = vec2(art_w, art_w * 9.0 / 16.0);
        if let Some(a) = cards::art_for(ui, images, s, &self.item, d.art.as_deref(), size) {
            layout::paint_cover(
                &p,
                back,
                a.tex.id(),
                a.tex.resolution_vec2(),
                a.alpha * 0.85,
                0.25,
            );
        }
        // Dark behind the text column, easing off all the way to the right edge.
        let text_end = ((theme::gutter(w) + POSTER.x + theme::SP_6 + TEXT_W) / w).min(1.0);
        layout::scrim_curve(&p, back, Dir::Right, |t| {
            0.95 - 0.8 * layout::smoothstep(text_end * 0.5, 1.0, t)
        });
        layout::scrim_curve(&p, back, Dir::Down, |t| layout::smoothstep(0.4, 1.0, t));
        layout::scrim(
            &p,
            Rect::from_min_max(back.min, pos2(back.max.x, back.min.y + 90.0)),
            Dir::Down,
            theme::bg_alpha(0.6),
            theme::bg_alpha(0.0),
        );
    }

    /// The season tabs while they fit on one line; a longer show gets every season as a numbered
    /// cell on as many lines as it takes, with ‹ › and the season's name under them.
    fn season_picker(&mut self, ui: &mut egui::Ui, seasons: &[PlexSeason]) -> usize {
        let mut pick = self.season;
        let resp;
        if inputs::segmented_width(ui, seasons.iter().map(|x| x.title.as_str()))
            <= ui.available_width()
        {
            let opts: Vec<(usize, &str)> = seasons
                .iter()
                .enumerate()
                .map(|(i, x)| (i, x.title.as_str()))
                .collect();
            resp = Some(inputs::segmented(ui, &mut pick, &opts));
        } else {
            let cells: Vec<inputs::GridCell> = seasons
                .iter()
                .map(|x| inputs::GridCell {
                    label: season_label(x),
                    name: x.title.clone(),
                    progress: watched_part(x),
                })
                .collect();
            let (r, p) = inputs::cell_grid(ui, &cells, pick);
            resp = r;
            pick = p.unwrap_or(pick);
            ui.add_space(theme::SP_1);
            ui.horizontal(|ui| {
                ui.spacing_mut().item_spacing.x = theme::SP_2;
                let step = |ui: &mut egui::Ui, on: bool, icon: &str, tip: &str| {
                    ui.add_enabled_ui(on, |ui| buttons::icon_button(ui, icon, tip).clicked())
                        .inner
                };
                if step(ui, pick > 0, icons::CHEVRON_LEFT, "Previous season") {
                    pick -= 1;
                }
                let last = pick + 1 >= seasons.len();
                if step(ui, !last, icons::CHEVRON_RIGHT, "Next season") {
                    pick += 1;
                }
                if let Some(x) = seasons.get(pick) {
                    ui.add_space(theme::SP_1);
                    ui.label(text::section(&x.title));
                    ui.label(text::meta(&season_facts(x)));
                }
            });
        }
        if !self.focused
            && let Some(r) = resp
        {
            r.request_focus();
            self.focused = true;
        }
        pick
    }
}

/// The poster beside the header, and the widest its text column gets.
const POSTER: egui::Vec2 = vec2(220.0, 330.0);
const TEXT_W: f32 = 860.0;

/// Episode columns for a page width, and how wide each is: a wide window fills with them.
fn episode_columns(w: f32) -> (usize, f32) {
    const MIN_W: f32 = 600.0;
    let n = (((w + theme::SP_5) / (MIN_W + theme::SP_5)) as usize).clamp(1, 4);
    (n, (w - theme::SP_5 * (n - 1) as f32) / n as f32)
}

/// A season's cell: its number; specials and unnumbered seasons keep their name (shortened).
fn season_label(s: &PlexSeason) -> String {
    match s.index {
        Some(n) if n > 0 => n.to_string(),
        _ if s.title.chars().count() > 18 => {
            format!(
                "{}…",
                s.title.chars().take(17).collect::<String>().trim_end()
            )
        }
        _ => s.title.clone(),
    }
}

/// How much of a season is watched, 0..=1.
fn watched_part(s: &PlexSeason) -> f32 {
    match (s.leaf_count, s.viewed_leaf_count) {
        (Some(n), Some(v)) if n > 0 => (v as f32 / n as f32).clamp(0.0, 1.0),
        _ => 0.0,
    }
}

/// "22 episodes · 5 watched".
fn season_facts(s: &PlexSeason) -> String {
    let Some(n) = s.leaf_count.filter(|n| *n > 0) else {
        return String::new();
    };
    let eps = format!("{n} episode{}", if n == 1 { "" } else { "s" });
    match s.viewed_leaf_count.unwrap_or(0) {
        0 => eps,
        v if v >= n => format!("{eps}  ·  watched"),
        v => format!("{eps}  ·  {v} watched"),
    }
}

/// "2016 · 1h 32m · PG" (a show: "N Seasons").
fn meta_facts(d: &PlexDetails, seasons: usize) -> String {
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
    parts.join("  ·  ")
}

/// Resolution, HDR and audio as badges ("4K", "HDR10", "TrueHD Atmos 7.1").
fn meta_badges(d: &PlexDetails) -> Vec<String> {
    [
        details_format::resolution(d.video_resolution.as_deref()),
        d.hdr_format.clone(),
        details_format::audio_badge(d.audio_codec.as_deref(), d.audio_channels, d.audio_atmos),
    ]
    .into_iter()
    .flatten()
    .collect()
}

fn episode_skeleton(ui: &mut egui::Ui, w: f32) {
    let (r, _) = ui.allocate_exact_size(vec2(w, 128.0), egui::Sense::hover());
    let thumb = Rect::from_min_size(r.min + vec2(8.0, 8.0), vec2(200.0, 112.0));
    feedback::skeleton(ui, thumb);
    feedback::skeleton(
        ui,
        Rect::from_min_size(r.min + vec2(228.0, 18.0), vec2(260.0, 14.0)),
    );
}

fn episode_row(
    ui: &mut egui::Ui,
    images: &mut Images,
    s: &Session,
    e: &PlexEpisode,
    w: f32,
) -> egui::Response {
    let (rect, resp) = ui.allocate_exact_size(vec2(w, 128.0), egui::Sense::click());
    if !ui.is_rect_visible(rect) {
        return resp;
    }
    let st = focus::State::of(ui, &resp);
    let lit = motion::fade(ui.ctx(), resp.id.with("lit"), st.lit(), theme::FAST);
    let p = ui.painter().clone();
    p.rect_filled(rect, theme::RADIUS, theme::white_alpha(0.05 * lit));
    let thumb = Rect::from_min_size(rect.min + vec2(8.0, 8.0), vec2(200.0, 112.0));
    let mut card = PlexItem::new(&e.rating_key, &e.title, "episode");
    card.thumb = e.thumb.clone();
    let art = cards::art_for(ui, images, s, &card, e.thumb.as_deref(), thumb.size());
    cards::paint_art(ui, thumb, art.as_ref(), "");
    if let Some(pr) = e.progress() {
        feedback::progress_bar(
            &p,
            Rect::from_min_size(
                pos2(thumb.min.x, thumb.max.y - 4.0),
                vec2(thumb.width(), 4.0),
            ),
            pr,
            theme::ACCENT,
        );
    }
    if lit > 0.01 {
        let sq = Rect::from_center_size(thumb.center(), vec2(40.0, 40.0));
        p.rect_filled(sq, theme::RADIUS, theme::ACCENT.gamma_multiply(lit));
        p.text(
            sq.center() + vec2(1.0, 0.0),
            egui::Align2::CENTER_CENTER,
            icons::PLAY,
            theme::icon(18.0),
            theme::TEXT_ON_ACCENT.gamma_multiply(lit),
        );
    }
    let x = thumb.max.x + 20.0;
    let num = e
        .episode_index
        .map(|i| format!("{i}  ·  "))
        .unwrap_or_default();
    let title = egui::text::LayoutJob {
        wrap: egui::text::TextWrapping::truncate_at_width(rect.max.x - x - 16.0),
        ..egui::text::LayoutJob::single_section(
            format!("{num}{}", e.title),
            egui::TextFormat::simple(theme::strong_sized(16.0), theme::TEXT),
        )
    };
    let title = ui.fonts_mut(|f| f.layout_job(title));
    p.galley(pos2(x, rect.min.y + 18.0), title, theme::TEXT);
    let mut meta = e.duration_ms.map(widgets::runtime).unwrap_or_default();
    if e.progress().is_some()
        && let Some(d) = e.duration_ms
    {
        meta = format!("{meta}  ·  {} left", widgets::runtime(d - e.view_offset_ms));
    }
    let mg = p.layout_no_wrap(meta, theme::meta(), theme::MUTED);
    let mw = mg.size().x;
    p.galley(pos2(x, rect.min.y + 42.0), mg, theme::MUTED);
    if e.is_watched {
        p.text(
            pos2(x + mw + 10.0, rect.min.y + 42.0),
            egui::Align2::LEFT_TOP,
            icons::CHECK,
            theme::icon(13.0),
            theme::ACCENT,
        );
    }
    if let Some(sum) = &e.summary {
        let job = egui::text::LayoutJob {
            wrap: egui::text::TextWrapping {
                max_width: rect.max.x - x - 16.0,
                max_rows: 2,
                break_anywhere: false,
                overflow_character: Some('…'),
            },
            ..egui::text::LayoutJob::single_section(
                sum.clone(),
                egui::TextFormat::simple(theme::meta(), theme::TEXT_SECONDARY),
            )
        };
        let gal = ui.fonts_mut(|f| f.layout_job(job));
        p.galley(pos2(x, rect.min.y + 66.0), gal, theme::TEXT_SECONDARY);
    }
    p.hline(rect.x_range(), rect.max.y, theme::HAIRLINE);
    focus::ring(ui, st, rect);
    if resp.gained_focus() {
        resp.scroll_to_me(None);
    }
    resp.on_hover_cursor(egui::CursorIcon::PointingHand)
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

/// Under the top bar, inside the page gutter (loading / error states).
fn pad(ui: &mut egui::Ui, add: impl FnOnce(&mut egui::Ui)) {
    let full = ui.max_rect();
    let g = theme::gutter(full.width());
    let r = Rect::from_min_max(
        pos2(full.min.x + g, full.min.y + 60.0),
        pos2(full.max.x - g, full.max.y),
    );
    ui.scope_builder(egui::UiBuilder::new().max_rect(r), add);
}

#[cfg(test)]
mod tests {
    use super::*;

    fn season(title: &str, index: Option<i32>, n: i32, seen: i32) -> PlexSeason {
        PlexSeason {
            rating_key: "1".into(),
            title: title.into(),
            index,
            thumb: None,
            leaf_count: Some(n),
            viewed_leaf_count: Some(seen),
        }
    }

    #[test]
    fn episode_columns_fill_the_page() {
        // The default window, the operator's 2078 px one, 4K.
        assert_eq!(episode_columns(984.0), (1, 984.0));
        assert_eq!(episode_columns(1780.0), (2, 878.0));
        assert_eq!(episode_columns(3540.0).0, 4);
        assert_eq!(episode_columns(300.0), (1, 300.0));
        for w in [700.0, 1223.0, 1224.0, 2500.0] {
            let (n, c) = episode_columns(w);
            assert!((c * n as f32 + theme::SP_5 * (n - 1) as f32 - w).abs() < 0.1);
        }
    }

    #[test]
    fn season_cells() {
        assert_eq!(season_label(&season("Season 12", Some(12), 22, 0)), "12");
        assert_eq!(season_label(&season("Specials", Some(0), 3, 0)), "Specials");
        assert_eq!(
            season_label(&season("The Collected Lost Episodes", None, 3, 0)),
            "The Collected Los…"
        );
        assert_eq!(
            season_facts(&season("", None, 22, 5)),
            "22 episodes  ·  5 watched"
        );
        assert_eq!(
            season_facts(&season("", None, 1, 1)),
            "1 episode  ·  watched"
        );
        assert_eq!(season_facts(&season("", None, 0, 0)), "");
        assert_eq!(watched_part(&season("", None, 4, 1)), 0.25);
        assert_eq!(watched_part(&season("", None, 0, 0)), 0.0);
    }
}

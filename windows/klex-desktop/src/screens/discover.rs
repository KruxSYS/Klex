//! Discover (Android `DiscoverFragment`): a hero over the TMDB backdrop of the picked title
//! (meta line, ratings, credits, overview, Request / Play on Plex) above Seerr's rows. Unlinked,
//! it shows the link form.

use egui::{RichText, vec2};
use klex_core::seerr::{self as sr, SeerrClient, SeerrTitle};
use serde_json::Value;

use crate::images::Images;
use crate::rt::{self, Pending, ready};
use crate::screens::link::{LinkAct, LinkForm, Service};
use crate::ui::feedback::{self, StateKind};
use crate::ui::inputs::{self, Tone};
use crate::ui::layout::{self, Dir};
use crate::ui::{buttons, cards, focus, hrow, icons, motion, text};
use crate::{theme, widgets};

/// Request status badges: green available, blue processing, amber requested.
fn status_tone(status: i64) -> Tone {
    match status {
        sr::media_status::AVAILABLE | sr::media_status::PARTIALLY_AVAILABLE => Tone::Green,
        sr::media_status::PROCESSING => Tone::Blue,
        sr::media_status::PENDING => Tone::Amber,
        _ => Tone::Outline,
    }
}

pub enum DiscoverAct {
    None,
    Linked(sr::SeerrLink),
    Play(String),
    Toast(String),
}

const ROWS: [(&str, &str); 5] = [
    ("trending", "Trending"),
    ("movies", "Popular Movies"),
    ("tv", "Popular Series"),
    ("movies/upcoming", "Upcoming Movies"),
    ("tv/upcoming", "Upcoming Series"),
];

type Details = (Value, Option<sr::SeerrRatings>);
/// Rows of titles: (heading, titles).
type Rows = Vec<(String, Vec<SeerrTitle>)>;

pub struct Discover {
    rows: Rows,
    loading: Pending<Result<Rows, String>>,
    picked: Option<SeerrTitle>,
    details: Option<Details>,
    details_loading: Pending<Option<Details>>,
    requesting: Pending<Result<(), String>>,
    error: Option<String>,
    pub form: Option<LinkForm>,
    linking: Pending<Result<sr::SeerrLink, String>>,
}

impl Discover {
    pub fn new(ctx: &egui::Context, client: Option<&SeerrClient>, url: Option<String>) -> Discover {
        let mut d = Discover {
            rows: vec![],
            loading: None,
            picked: None,
            details: None,
            details_loading: None,
            requesting: None,
            error: None,
            form: None,
            linking: None,
        };
        match client {
            Some(c) => d.load(ctx, c.clone()),
            None => d.form = Some(LinkForm::new(Service::Seerr, url)),
        }
        d
    }

    fn load(&mut self, ctx: &egui::Context, c: SeerrClient) {
        self.loading = rt::task(ctx, async move {
            let mut out = vec![];
            for (list, title) in ROWS {
                match c.discover(list, 1).await {
                    Ok(v) if !v.is_empty() => out.push((title.to_string(), v)),
                    Ok(_) => {}
                    Err(e) if out.is_empty() => return Err(klex_core::error::describe(&e)),
                    Err(_) => {}
                }
            }
            Ok(out)
        });
    }

    fn pick(&mut self, ctx: &egui::Context, c: &SeerrClient, t: SeerrTitle) {
        let (c, kind, id) = (c.clone(), t.media_type.clone(), t.tmdb_id);
        self.picked = Some(t);
        self.details = None;
        self.details_loading = rt::task(ctx, async move {
            let d = c.details(&kind, id).await.ok()?;
            Some((d, c.ratings(&kind, id).await))
        });
    }

    pub fn ui(
        &mut self,
        ui: &mut egui::Ui,
        images: &mut Images,
        client: Option<&SeerrClient>,
        plex_token: &str,
    ) -> DiscoverAct {
        let ctx = ui.ctx().clone();
        let mut act = DiscoverAct::None;
        if let Some(r) = ready(&mut self.linking) {
            if let Some(f) = &mut self.form {
                f.busy = false;
            }
            match r {
                Ok(l) => return DiscoverAct::Linked(l),
                Err(e) => {
                    if let Some(f) = &mut self.form {
                        f.status = e;
                    }
                }
            }
        }
        if let Some(f) = &mut self.form {
            text::page_title(ui, "Seerr", "Discover");
            ui.label(text::body(
                "Link your Seerr server to browse and request titles.",
            ));
            ui.add_space(theme::SP_3);
            if let LinkAct::Submit = f.ui(ui) {
                f.busy = true;
                f.status.clear();
                let (url, method, email, pw, key, tok) = (
                    f.url.clone(),
                    f.method,
                    f.email.clone(),
                    std::mem::take(&mut f.password),
                    f.api_key.clone(),
                    plex_token.to_string(),
                );
                self.linking = rt::task(&ctx, async move {
                    let auth = sr::SeerrAuth::from_id(method).unwrap_or(sr::SeerrAuth::Plex);
                    SeerrClient::link(
                        klex_core::http::download_client(),
                        &url,
                        auth,
                        &email,
                        &pw,
                        &key,
                        &tok,
                    )
                    .await
                    .map_err(|e| klex_core::error::describe(&e))
                });
            }
            return act;
        }
        let Some(c) = client else { return act };
        if let Some(r) = ready(&mut self.loading) {
            match r {
                Ok(rows) => {
                    if self.picked.is_none()
                        && let Some(t) = rows.first().and_then(|r| r.1.first()).cloned()
                    {
                        self.pick(&ctx, c, t);
                    }
                    self.rows = rows;
                }
                Err(e) => self.error = Some(e),
            }
        }
        if let Some(d) = ready(&mut self.details_loading) {
            self.details = d;
        }
        if let Some(r) = ready(&mut self.requesting) {
            act = DiscoverAct::Toast(match r {
                Ok(()) => "Requested".into(),
                Err(e) => e,
            });
            if let Some(t) = &mut self.picked {
                t.status = sr::media_status::PENDING;
            }
        }
        if let Some(e) = self.error.clone() {
            if feedback::state_view(ui, StateKind::Error, "Can't reach Seerr", &e, Some("Retry")) {
                self.error = None;
                self.load(&ctx, c.clone());
            }
            return act;
        }
        if self.loading.is_some() {
            text::page_title(ui, "Seerr", "Discover");
            ui.add_space(theme::SP_4);
            let o = cards::CardOpts::poster(140.0);
            ui.horizontal_wrapped(|ui| {
                ui.spacing_mut().item_spacing = vec2(theme::SP_4, theme::SP_4);
                for _ in 0..12 {
                    cards::skeleton_card(ui, o);
                }
            });
            return act;
        }
        // Hero.
        if let Some(t) = self.picked.clone() {
            let w = ui.available_width();
            let h = (ui.available_height() * 0.5).clamp(260.0, 360.0);
            let (rect, _) = ui.allocate_exact_size(vec2(w, h), egui::Sense::hover());
            let p = ui.painter_at(rect);
            p.rect_filled(rect, theme::RADIUS, theme::SURFACE);
            if let Some(url) = sr::backdrop_url(t.backdrop_path.as_deref())
                && let Some(a) = images.get_art(&ctx, &url, Some(url.clone()), vec![])
            {
                layout::paint_cover(&p, rect, a.tex.id(), a.tex.resolution_vec2(), a.alpha, 0.3);
            }
            layout::scrim(
                &p,
                egui::Rect::from_min_max(rect.min, egui::pos2(rect.min.x + w * 0.75, rect.max.y)),
                Dir::Right,
                theme::bg_alpha(0.94),
                theme::bg_alpha(0.1),
            );
            layout::scrim(
                &p,
                egui::Rect::from_min_max(egui::pos2(rect.min.x, rect.max.y - h * 0.4), rect.max),
                Dir::Down,
                theme::bg_alpha(0.0),
                theme::bg_alpha(0.7),
            );
            p.rect_stroke(
                rect,
                theme::RADIUS,
                theme::HAIRLINE,
                egui::StrokeKind::Inside,
            );
            let mut child =
                ui.new_child(egui::UiBuilder::new().max_rect(egui::Rect::from_min_max(
                    rect.min + vec2(28.0, 24.0),
                    egui::pos2(rect.min.x + (w * 0.62).max(420.0), rect.max.y - 20.0),
                )));
            child.spacing_mut().item_spacing.y = theme::SP_2;
            child.horizontal(|ui| {
                ui.label(text::label("Discover · Seerr"));
                if let Some(b) = t.badge() {
                    inputs::badge(ui, b, status_tone(t.status));
                }
            });
            child.add(egui::Label::new(text::display(&t.title, w < theme::COMPACT_W)).truncate());
            let (runtime, seasons, cert, genres) = match &self.details {
                Some((d, _)) => (
                    d.get("runtime").and_then(Value::as_i64).map(|v| v as i32),
                    d.get("numberOfSeasons")
                        .and_then(Value::as_i64)
                        .map(|v| v as i32),
                    sr::certification(d, t.is_movie()),
                    d.get("genres")
                        .and_then(Value::as_array)
                        .map(|g| {
                            g.iter()
                                .filter_map(|x| {
                                    x.get("name").and_then(Value::as_str).map(str::to_string)
                                })
                                .collect::<Vec<_>>()
                        })
                        .unwrap_or_default(),
                ),
                None => (None, None, None, vec![]),
            };
            let meta = sr::meta_line(
                t.year,
                t.is_movie(),
                runtime,
                seasons,
                t.vote_average,
                cert.as_deref(),
            );
            child.label(
                RichText::new(meta.replace('★', "Rating"))
                    .font(theme::body())
                    .color(theme::TEXT),
            );
            if let Some((d, r)) = &self.details {
                if let Some(line) = sr::ratings_line(r.as_ref()) {
                    child.label(text::meta(&line));
                }
                // A short hero (small windows) keeps the facts and drops the credits.
                for l in sr::credit_lines(
                    &genres,
                    &sr::directors(d, t.is_movie()),
                    t.is_movie(),
                    &sr::cast(d, sr::CAST_MAX),
                )
                .into_iter()
                .filter(|_| h >= 320.0)
                {
                    child.label(text::meta(&l));
                }
            }
            if let Some(o) = &t.overview {
                child.add(
                    egui::Label::new(text::body(&widgets::elide(
                        o,
                        (w * 0.62).max(420.0) * if h >= 320.0 { 2.8 } else { 1.8 },
                        15.0,
                    )))
                    .wrap(),
                );
            }
            child.horizontal(|ui| {
                if let Some(rk) = &t.rating_key
                    && t.status >= sr::media_status::PARTIALLY_AVAILABLE
                    && buttons::primary(ui, Some(icons::PLAY), "Play on Plex").clicked()
                {
                    act = DiscoverAct::Play(rk.clone());
                }
                if t.status <= sr::media_status::UNKNOWN
                    && self.requesting.is_none()
                    && buttons::primary(ui, Some(icons::PLUS), "Request").clicked()
                {
                    let (c, t) = (c.clone(), t.clone());
                    self.requesting = rt::task(&ctx, async move {
                        c.request(&t)
                            .await
                            .map_err(|e| klex_core::error::describe(&e))
                    });
                }
                if let Some((d, _)) = &self.details
                    && let Some(u) = sr::trailer_url(d)
                    && buttons::secondary(ui, Some(icons::CLAPPERBOARD), "Trailer").clicked()
                {
                    ui.ctx().open_url(egui::OpenUrl::new_tab(u));
                }
            });
        }
        let mut pick = None;
        egui::ScrollArea::vertical()
            .id_salt("discover")
            .show(ui, |ui| {
                for (ri, (title, items)) in self.rows.iter().enumerate() {
                    ui.add_space(theme::SP_4);
                    layout::section_header(ui, Some(&format!("{:02}", ri + 1)), title);
                    hrow::hrow(ui, ("discover-row", ri), 210.0, |ui| {
                        ui.spacing_mut().item_spacing.x = theme::SP_4;
                        for t in items {
                            let (r, resp) = ui.allocate_exact_size(
                                vec2(140.0, 210.0 + 46.0),
                                egui::Sense::click(),
                            );
                            let art = egui::Rect::from_min_size(r.min, vec2(140.0, 210.0));
                            let st = focus::State::of(ui, &resp);
                            let lit =
                                motion::fade(ui.ctx(), resp.id.with("lit"), st.lit(), theme::FAST);
                            let picked =
                                self.picked.as_ref().is_some_and(|p| p.tmdb_id == t.tmdb_id);
                            let p = ui.painter().clone();
                            p.rect_filled(art, theme::RADIUS, theme::SURFACE_RAISED);
                            if let Some(url) = sr::poster_url(t.poster_path.as_deref())
                                && let Some(a) =
                                    images.get_art(&ctx, &url, Some(url.clone()), vec![])
                            {
                                layout::paint_cover(
                                    &p,
                                    art,
                                    a.tex.id(),
                                    a.tex.resolution_vec2(),
                                    a.alpha,
                                    0.5,
                                );
                            } else {
                                p.text(
                                    art.center(),
                                    egui::Align2::CENTER_CENTER,
                                    widgets::elide(&t.title, 120.0, 13.0),
                                    theme::meta(),
                                    theme::MUTED,
                                );
                            }
                            if let Some(b) = t.badge() {
                                inputs::paint_badge(
                                    ui,
                                    &p,
                                    art.min + vec2(6.0, 6.0),
                                    egui::Align2::LEFT_TOP,
                                    b,
                                    status_tone(t.status),
                                );
                            }
                            if lit > 0.01 || picked {
                                p.rect_stroke(
                                    art.expand(1.0),
                                    theme::RADIUS,
                                    egui::Stroke::new(
                                        2.0,
                                        if picked {
                                            theme::ACCENT
                                        } else {
                                            theme::FOCUS.gamma_multiply(lit)
                                        },
                                    ),
                                    egui::StrokeKind::Outside,
                                );
                            }
                            p.text(
                                egui::pos2(r.min.x, art.max.y + 8.0),
                                egui::Align2::LEFT_TOP,
                                widgets::elide(&t.title, 140.0, 14.0),
                                theme::strong_sized(14.0),
                                theme::TEXT,
                            );
                            p.text(
                                egui::pos2(r.min.x, art.max.y + 28.0),
                                egui::Align2::LEFT_TOP,
                                sr::caption(t.year, t.is_movie(), t.vote_average)
                                    .replace('★', "Rating"),
                                theme::meta(),
                                theme::MUTED,
                            );
                            focus::ring(ui, st, art);
                            if resp
                                .on_hover_cursor(egui::CursorIcon::PointingHand)
                                .clicked()
                            {
                                pick = Some(t.clone());
                            }
                        }
                    });
                }
            });
        if let Some(t) = pick {
            self.pick(&ctx, c, t);
        }
        act
    }
}

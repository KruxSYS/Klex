//! Discover (Android `DiscoverFragment`): a hero over the TMDB backdrop of the picked title
//! (meta line, ratings, credits, overview, Request / Play on Plex) above Seerr's rows. Unlinked,
//! it shows the link form.

use egui::{RichText, vec2};
use klex_core::seerr::{self as sr, SeerrClient, SeerrTitle};
use serde_json::Value;

use crate::images::Images;
use crate::rt::{self, Pending, ready};
use crate::screens::link::{LinkAct, LinkForm, Service};
use crate::{theme, widgets};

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
            ui.label(RichText::new("Discover").size(28.0).strong());
            ui.label(
                RichText::new("Link your Seerr server to browse and request titles.")
                    .color(theme::MUTED),
            );
            ui.add_space(10.0);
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
        if let Some(e) = &self.error {
            if widgets::status(ui, e, true) {
                self.error = None;
                self.load(&ctx, c.clone());
            }
            return act;
        }
        if self.loading.is_some() {
            widgets::status(ui, "Loading…", false);
            return act;
        }
        // Hero.
        if let Some(t) = self.picked.clone() {
            let w = ui.available_width();
            let (rect, _) = ui.allocate_exact_size(vec2(w, 300.0), egui::Sense::hover());
            let p = ui.painter_at(rect);
            if let Some(url) = sr::backdrop_url(t.backdrop_path.as_deref())
                && let Some(tex) = images.get(&ctx, &url, Some(url.clone()), vec![])
            {
                let sz = tex.resolution_vec2();
                let scale = (rect.width() / sz.x).max(rect.height() / sz.y);
                let img = egui::Rect::from_min_size(rect.min, sz * scale);
                p.image(
                    tex.id(),
                    img.intersect(rect),
                    egui::Rect::from_min_max(
                        egui::pos2(0.0, 0.0),
                        egui::pos2(
                            (rect.width() / img.width()).min(1.0),
                            (rect.height() / img.height()).min(1.0),
                        ),
                    ),
                    egui::Color32::WHITE,
                );
            }
            p.rect_filled(rect, 0.0, egui::Color32::from_black_alpha(150));
            let mut child = ui.new_child(egui::UiBuilder::new().max_rect(rect.shrink(18.0)));
            child.label(RichText::new(&t.title).size(30.0).strong());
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
            let mut meta = sr::meta_line(
                t.year,
                t.is_movie(),
                runtime,
                seasons,
                t.vote_average,
                cert.as_deref(),
            );
            if let Some(b) = t.badge() {
                meta.push_str(&format!(" · {b}"));
            }
            child.label(RichText::new(meta.replace('★', "Rating")).color(theme::TEXT_SECONDARY));
            if let Some((d, r)) = &self.details {
                if let Some(line) = sr::ratings_line(r.as_ref()) {
                    child.label(line);
                }
                for l in sr::credit_lines(
                    &genres,
                    &sr::directors(d, t.is_movie()),
                    t.is_movie(),
                    &sr::cast(d, sr::CAST_MAX),
                ) {
                    child.label(RichText::new(l).size(13.0).color(theme::MUTED));
                }
            }
            if let Some(o) = &t.overview {
                child.add(egui::Label::new(RichText::new(o).size(14.0)).wrap());
            }
            child.horizontal(|ui| {
                if let Some(rk) = &t.rating_key
                    && t.status >= sr::media_status::PARTIALLY_AVAILABLE
                    && widgets::button(ui, "Play on Plex").clicked()
                {
                    act = DiscoverAct::Play(rk.clone());
                }
                if t.status <= sr::media_status::UNKNOWN
                    && self.requesting.is_none()
                    && widgets::button(ui, "Request").clicked()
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
                    && widgets::button(ui, "Trailer").clicked()
                {
                    ui.ctx().open_url(egui::OpenUrl::new_tab(u));
                }
            });
        }
        let mut pick = None;
        egui::ScrollArea::vertical()
            .id_salt("discover")
            .show(ui, |ui| {
                for (title, items) in &self.rows {
                    widgets::row_title(ui, title);
                    egui::ScrollArea::horizontal()
                        .id_salt(title)
                        .show(ui, |ui| {
                            ui.horizontal(|ui| {
                                for t in items {
                                    ui.vertical(|ui| {
                                        let (r, resp) = ui.allocate_exact_size(
                                            vec2(140.0, 210.0),
                                            egui::Sense::click(),
                                        );
                                        ui.painter().rect_filled(
                                            r,
                                            theme::RADIUS,
                                            theme::SURFACE_RAISED,
                                        );
                                        if let Some(url) = sr::poster_url(t.poster_path.as_deref())
                                            && let Some(tex) =
                                                images.get(&ctx, &url, Some(url.clone()), vec![])
                                        {
                                            ui.painter().image(
                                                tex.id(),
                                                r,
                                                egui::Rect::from_min_max(
                                                    egui::pos2(0.0, 0.0),
                                                    egui::pos2(1.0, 1.0),
                                                ),
                                                egui::Color32::WHITE,
                                            );
                                        }
                                        if let Some(b) = t.badge() {
                                            let br = egui::Rect::from_min_size(
                                                r.min + vec2(6.0, 6.0),
                                                vec2(9.0 * b.len() as f32 + 8.0, 20.0),
                                            );
                                            let col = if t.status
                                                >= sr::media_status::PARTIALLY_AVAILABLE
                                            {
                                                theme::GREEN
                                            } else {
                                                theme::AMBER
                                            };
                                            ui.painter().rect_filled(br, theme::RADIUS, col);
                                            ui.painter().text(
                                                br.center(),
                                                egui::Align2::CENTER_CENTER,
                                                b,
                                                egui::FontId::proportional(12.0),
                                                theme::TEXT_ON_ACCENT,
                                            );
                                        }
                                        if resp.hovered()
                                            || self
                                                .picked
                                                .as_ref()
                                                .is_some_and(|p| p.tmdb_id == t.tmdb_id)
                                        {
                                            ui.painter().rect_stroke(
                                                r,
                                                theme::RADIUS,
                                                egui::Stroke::new(2.0, theme::FOCUS),
                                                egui::StrokeKind::Outside,
                                            );
                                        }
                                        ui.add_sized(
                                            [140.0, 18.0],
                                            egui::Label::new(widgets::elide(&t.title, 140.0, 14.0)),
                                        );
                                        ui.label(
                                            RichText::new(
                                                sr::caption(t.year, t.is_movie(), t.vote_average)
                                                    .replace('★', "Rating"),
                                            )
                                            .size(12.0)
                                            .color(theme::MUTED),
                                        );
                                        if resp.clicked() {
                                            pick = Some(t.clone());
                                        }
                                    });
                                }
                            });
                        });
                }
            });
        if let Some(t) = pick {
            self.pick(&ctx, c, t);
        }
        act
    }
}

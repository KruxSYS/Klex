//! Search: movies & shows first, then episodes under an "Episodes" heading (SearchResults).

use std::time::{Duration, Instant};

use egui::RichText;
use klex_core::error::describe;
use klex_core::model::PlexItem;

use crate::app::{Action, Session};
use crate::images::Images;
use crate::rt::{self, Pending, ready};
use crate::ui::feedback::{self, StateKind};
use crate::ui::{cards, icons, layout, text};
use crate::{theme, widgets};

#[derive(Default)]
pub struct Search {
    query: String,
    sent: String,
    edited: Option<Instant>,
    results: Option<Result<Vec<PlexItem>, String>>,
    loading: Pending<Result<Vec<PlexItem>, String>>,
    focused: bool,
}

impl Search {
    pub fn new() -> Search {
        Search::default()
    }

    /// Puts the cursor back in the field (Ctrl+K while already on Search).
    pub fn focus(&mut self) {
        self.focused = false;
    }

    /// An actor's titles (cast card): every movie/TV section by the Role's id, else by name.
    pub fn person(
        ctx: &egui::Context,
        s: &Session,
        name: &str,
        actor_id: Option<String>,
    ) -> Search {
        let mut se = Search::new();
        se.query = name.to_string();
        se.sent = name.to_string();
        let (api, base, token, sections, name) = (
            s.api.clone(),
            s.base(),
            s.token(),
            s.sections.clone(),
            name.to_string(),
        );
        se.loading = rt::task(ctx, async move {
            let mut out = Vec::new();
            if let Some(id) = actor_id {
                for sec in sections
                    .iter()
                    .filter(|x| x.kind == "movie" || x.kind == "show")
                {
                    if let Ok(items) = api
                        .fetch_actor_items(&base, &token, &sec.key, &id, 100)
                        .await
                    {
                        out.extend(items);
                    }
                }
            }
            if out.is_empty() {
                out = api
                    .search(&base, &token, &name, 60)
                    .await
                    .map_err(|e| describe(&e))?;
            }
            Ok(out)
        });
        se.focused = true;
        se
    }

    pub fn ui(&mut self, ui: &mut egui::Ui, images: &mut Images, s: &Session) -> Action {
        if let Some(r) = ready(&mut self.loading) {
            self.results = Some(r);
        }
        ui.label(text::label("Search · every source"));
        ui.add_space(theme::SP_1);
        let w = ui.available_width().min(720.0);
        let field = egui::Frame::new()
            .fill(theme::SURFACE)
            .stroke(egui::Stroke::new(1.0, theme::STROKE))
            .corner_radius(theme::RADIUS)
            .inner_margin(egui::Margin::symmetric(16, 10))
            .show(ui, |ui| {
                ui.horizontal(|ui| {
                    ui.label(text::icon(icons::SEARCH, 22.0).color(theme::ACCENT));
                    // ✅ The hint uses the field's own font: in the body font it sat at the top
                    // of the 24 pt line instead of in the middle.
                    let font = egui::FontId::new(24.0, theme::family(theme::F_SEMIBOLD));
                    let r = ui.add(
                        egui::TextEdit::singleline(&mut self.query)
                            .frame(egui::Frame::NONE)
                            .hint_text(
                                RichText::new("Search movies, shows and people")
                                    .font(font.clone())
                                    .color(theme::MUTED),
                            )
                            .align(egui::Align2::LEFT_CENTER)
                            .desired_width(w - 150.0)
                            .font(font),
                    );
                    ui.label(text::label_colored("Ctrl K", theme::MUTED));
                    r
                })
                .inner
            })
            .inner;
        if !self.focused {
            field.request_focus();
            self.focused = true;
        }
        if field.changed() {
            self.edited = Some(Instant::now());
        }
        if let Some(at) = self.edited {
            if at.elapsed() >= Duration::from_millis(400) && self.query.trim() != self.sent {
                self.edited = None;
                self.sent = self.query.trim().to_string();
                let q = self.sent.clone();
                let servers: Vec<(String, String, klex_core::sources::Lib)> = s
                    .servers
                    .iter()
                    .map(|(x, l)| (x.base_url.clone(), x.access_token.clone(), l.clone()))
                    .collect();
                let merging = s.merging();
                // Every source; with merging, each title once.
                self.loading = rt::task(ui.ctx(), async move {
                    let calls = servers
                        .iter()
                        .map(|(base, token, lib)| lib.search(base, token, &q, 60));
                    let mut all = vec![];
                    let mut err = None;
                    for r in futures_util::future::join_all(calls).await {
                        match r {
                            Ok(v) => all.extend(v),
                            Err(e) => err = Some(describe(&e)),
                        }
                    }
                    if all.is_empty()
                        && let Some(e) = err
                    {
                        return Err(e);
                    }
                    Ok(if merging {
                        klex_core::merge::merge(&all, &|g| g[0].clone())
                    } else {
                        all
                    })
                });
            } else {
                ui.ctx().request_repaint_after(Duration::from_millis(420));
            }
        }
        let status = match (&self.results, self.loading.is_some()) {
            (_, true) => "Searching…".to_string(),
            (Some(Err(e)), _) => format!("Search failed: {e}"),
            (Some(Ok(r)), _) if r.is_empty() && !self.sent.is_empty() => {
                format!("Nothing found for “{}”", self.sent)
            }
            _ => String::new(),
        };
        ui.add_space(theme::SP_2);
        if self.loading.is_some() {
            ui.horizontal(|ui| {
                feedback::spinner(ui, 16.0);
                ui.label(text::meta(&status));
            });
        } else if matches!(self.results, Some(Err(_))) {
            if feedback::state_view(
                ui,
                StateKind::Error,
                "Search failed",
                &status,
                Some("Retry"),
            ) {
                self.sent.clear();
                self.edited = Some(Instant::now());
            }
            return Action::None;
        } else if !status.is_empty() {
            feedback::state_view(
                ui,
                StateKind::Empty,
                &status,
                "Try another title, or a person's name.",
                None,
            );
            return Action::None;
        }
        let Some(Ok(items)) = &self.results else {
            return Action::None;
        };
        let (titles, episodes): (Vec<&PlexItem>, Vec<&PlexItem>) =
            items.iter().partition(|i| i.kind != "episode");
        let mut action = Action::None;
        egui::ScrollArea::vertical()
            .id_salt("search")
            .show(ui, |ui| {
                if !titles.is_empty() {
                    ui.add_space(theme::SP_3);
                    layout::section_header(
                        ui,
                        Some("01"),
                        &format!("Movies & shows · {}", titles.len()),
                    );
                    let o = cards::CardOpts {
                        playable: false,
                        ..cards::CardOpts::poster(150.0)
                    };
                    ui.horizontal_wrapped(|ui| {
                        ui.spacing_mut().item_spacing = egui::vec2(theme::SP_4, theme::SP_4);
                        for item in titles {
                            if cards::media_card(ui, images, s, item, o).resp.clicked() {
                                action = Action::Open(Box::new(item.clone()));
                            }
                        }
                    });
                }
                if !episodes.is_empty() {
                    ui.add_space(theme::SP_5);
                    layout::section_header(
                        ui,
                        Some("02"),
                        &format!("Episodes · {}", episodes.len()),
                    );
                    for item in episodes {
                        let meta = widgets::caption(item);
                        if cards::list_row(ui, images, s, item, &meta).resp.clicked() {
                            action = Action::Open(Box::new(item.clone()));
                        }
                    }
                }
            });
        action
    }
}

//! Search: movies & shows first, then episodes under an "Episodes" heading (SearchResults).

use std::time::{Duration, Instant};

use egui::RichText;
use klex_core::error::describe;
use klex_core::model::PlexItem;

use crate::app::{Action, Session};
use crate::images::Images;
use crate::rt::{self, Pending, ready};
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
        let field = ui.add(
            egui::TextEdit::singleline(&mut self.query)
                .hint_text("Search movies, shows and people")
                .desired_width(520.0)
                .font(egui::TextStyle::Heading),
        );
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
        ui.label(RichText::new(status).color(theme::MUTED));
        let Some(Ok(items)) = &self.results else {
            return Action::None;
        };
        let (titles, episodes): (Vec<&PlexItem>, Vec<&PlexItem>) =
            items.iter().partition(|i| i.kind != "episode");
        let mut action = Action::None;
        egui::ScrollArea::vertical()
            .id_salt("search")
            .show(ui, |ui| {
                for (label, list) in [("", titles), ("Episodes", episodes)] {
                    if list.is_empty() {
                        continue;
                    }
                    if !label.is_empty() {
                        widgets::row_title(ui, label);
                    }
                    ui.horizontal_wrapped(|ui| {
                        for item in list {
                            if widgets::card(ui, images, s, item, false, 0.87).clicked() {
                                action = Action::Open(Box::new(item.clone()));
                            }
                        }
                    });
                }
            });
        action
    }
}

//! A library: sort / filter / genre / size chips, the paged poster grid (pages loaded as they
//! scroll into view, placeholders until then) and the A–Z strip that marks the current letter.

use std::collections::HashMap;

use egui::{RichText, vec2};
use klex_core::error::describe;
use klex_core::library_scroll::{self, LetterPick};
use klex_core::model::{LibraryQuery, Page, PlexGenre, PlexItem, PlexSection};

use crate::app::{Action, Session};
use crate::images::Images;
use crate::rt::{self, Pending, ready};
use crate::{theme, widgets};

const PAGE: usize = 60;
const LETTERS: &str = "#ABCDEFGHIJKLMNOPQRSTUVWXYZ";

pub struct Library {
    section: PlexSection,
    query: LibraryQuery,
    genres: Vec<PlexGenre>,
    genres_loading: Pending<Vec<PlexGenre>>,
    card_size: i32,
    total: Option<usize>,
    error: Option<String>,
    pages: HashMap<usize, Vec<PlexItem>>,
    inflight: HashMap<usize, Pending<Result<Page<PlexItem>, String>>>,
    scroll_to: Option<f32>,
    jump: Pending<Result<usize, String>>,
    jump_letter: Option<char>,
    current: Option<char>,
    first_visible: usize,
    pending_jump: Option<usize>,
    anchor: Option<usize>,
}

impl Library {
    pub fn new(ctx: &egui::Context, s: &Session, section: PlexSection) -> Library {
        let card_size = s
            .settings
            .library_card_sizes
            .get(&section.key)
            .copied()
            .unwrap_or(s.settings.card_size);
        let (api, base, token, key) = (s.api.clone(), s.base(), s.token(), section.key.clone());
        let genres_loading = rt::task(ctx, async move {
            api.fetch_genres(&base, &token, &key)
                .await
                .unwrap_or_default()
        });
        let mut l = Library {
            section,
            query: LibraryQuery::default(),
            genres: vec![],
            genres_loading,
            card_size,
            total: None,
            error: None,
            pages: HashMap::new(),
            inflight: HashMap::new(),
            scroll_to: None,
            jump: None,
            jump_letter: None,
            current: None,
            first_visible: 0,
            pending_jump: None,
            anchor: None,
        };
        l.reload(ctx, s);
        l
    }

    fn reload(&mut self, ctx: &egui::Context, s: &Session) {
        self.pages.clear();
        self.inflight.clear();
        self.total = None;
        self.error = None;
        self.scroll_to = Some(0.0);
        self.load_page(ctx, s, 0);
    }

    fn load_page(&mut self, ctx: &egui::Context, s: &Session, page: usize) {
        if self.pages.contains_key(&page) || self.inflight.contains_key(&page) {
            return;
        }
        let (api, base, token, key, q) = (
            s.api.clone(),
            s.base(),
            s.token(),
            self.section.key.clone(),
            self.query.clone(),
        );
        let p = rt::task(ctx, async move {
            api.fetch_section_items_paged(&base, &token, &key, page * PAGE, PAGE, &q)
                .await
                .map_err(|e| describe(&e))
        });
        self.inflight.insert(page, p);
    }

    /// BACK from a scrolled grid goes to the top first.
    pub fn back(&mut self) -> bool {
        if library_scroll::back_goes_to_top(self.first_visible as i64) {
            self.scroll_to = Some(0.0);
            true
        } else {
            false
        }
    }

    fn item(&self, idx: usize) -> Option<&PlexItem> {
        self.pages
            .get(&(idx / PAGE))
            .and_then(|p| p.get(idx % PAGE))
    }

    pub fn ui(&mut self, ui: &mut egui::Ui, images: &mut Images, s: &Session) -> Action {
        let ctx = ui.ctx().clone();
        if let Some(g) = ready(&mut self.genres_loading) {
            self.genres = g;
        }
        let done: Vec<usize> = self.inflight.keys().copied().collect();
        for page in done {
            if let Some(slot) = self.inflight.get_mut(&page)
                && let Some(r) = ready(slot)
            {
                self.inflight.remove(&page);
                match r {
                    Ok(p) => {
                        self.total = Some(p.total);
                        self.pages.insert(page, p.items);
                    }
                    Err(e) => self.error = Some(e),
                }
            }
        }

        // Header: title and chips.
        let mut reload = false;
        ui.horizontal_wrapped(|ui| {
            ui.label(RichText::new(&self.section.title).size(28.0).strong());
            ui.add_space(16.0);
            for (label, sort) in [
                ("Title", LibraryQuery::SORT_TITLE),
                ("Recently added", LibraryQuery::SORT_ADDED),
                ("Year", LibraryQuery::SORT_YEAR),
                ("Rating", LibraryQuery::SORT_RATING),
            ] {
                if widgets::chip(ui, label, self.query.sort == sort).clicked()
                    && self.query.sort != sort
                {
                    self.query.sort = sort.into();
                    reload = true;
                }
            }
            ui.add_space(8.0);
            if widgets::chip(ui, "Unwatched", self.query.unwatched).clicked() {
                self.query.unwatched = !self.query.unwatched;
                reload = true;
            }
            if widgets::chip(ui, "In progress", self.query.in_progress).clicked() {
                self.query.in_progress = !self.query.in_progress;
                reload = true;
            }
            let genre_label = self
                .query
                .genre_id
                .as_ref()
                .and_then(|g| self.genres.iter().find(|x| &x.id == g))
                .map(|g| format!("Genre: {}", g.title))
                .unwrap_or_else(|| "All genres".into());
            egui::ComboBox::from_id_salt("genre")
                .selected_text(genre_label)
                .show_ui(ui, |ui| {
                    if ui
                        .selectable_label(self.query.genre_id.is_none(), "All genres")
                        .clicked()
                    {
                        self.query.genre_id = None;
                        reload = true;
                    }
                    for g in &self.genres {
                        if ui
                            .selectable_label(self.query.genre_id.as_ref() == Some(&g.id), &g.title)
                            .clicked()
                        {
                            self.query.genre_id = Some(g.id.clone());
                            reload = true;
                        }
                    }
                });
            egui::ComboBox::from_id_salt("size")
                .selected_text(format!(
                    "Size: {}",
                    widgets::CARD_LABELS[self.card_size.clamp(0, 4) as usize]
                ))
                .show_ui(ui, |ui| {
                    for (i, l) in widgets::CARD_LABELS.iter().enumerate() {
                        ui.selectable_value(&mut self.card_size, i as i32, *l);
                    }
                });
            if let Some(t) = self.total {
                ui.label(RichText::new(format!("{t} titles")).color(theme::MUTED));
            }
        });
        if reload {
            self.reload(&ctx, s);
        }
        if let Some(e) = self.error.clone() {
            if widgets::status(ui, &format!("Can't load this library: {e}"), true) {
                self.reload(&ctx, s);
            }
            return Action::None;
        }
        let Some(total) = self.total else {
            widgets::status(ui, "Loading…", false);
            return Action::None;
        };
        if total == 0 {
            widgets::status(ui, "Nothing matches these filters.", false);
            return Action::None;
        }

        // A–Z jump result.
        if let Some(Ok(idx)) = ready(&mut self.jump) {
            self.pending_jump = Some(idx);
            self.anchor = Some(idx);
            self.jump_letter = None;
        }
        let mut action = Action::None;
        let scale = widgets::card_scale(self.card_size);
        let card = widgets::POSTER * scale;
        let gap = ui.spacing().item_spacing;
        let strip_w = if self.query.is_title_sort() {
            34.0
        } else {
            0.0
        };
        let grid_w = ui.available_width() - strip_w - 8.0;
        let cols = ((grid_w + gap.x) / (card.x + gap.x)).floor().max(2.0) as usize;
        let row_h = card.y + 44.0;
        let rows = total.div_ceil(cols);
        if let Some(idx) = self.pending_jump.take() {
            self.scroll_to = Some((idx / cols) as f32 * (row_h + gap.y));
        }
        ui.add_space(8.0);
        ui.horizontal_top(|ui| {
            let mut area = egui::ScrollArea::vertical()
                .id_salt(("lib", &self.section.key))
                .max_width(grid_w)
                .auto_shrink([false, false]);
            if let Some(y) = self.scroll_to.take() {
                area = area.vertical_scroll_offset(y);
            }
            let mut visible_rows = 0;
            area.show_rows(ui, row_h, rows, |ui, range| {
                visible_rows = range.len();
                ui.set_min_width(grid_w);
                self.first_visible = range.start * cols;
                // Load the pages on screen (and the next one).
                let (from, to) = (
                    range.start * cols / PAGE,
                    ((range.end + 1) * cols).min(total) / PAGE,
                );
                for page in from..=to.min((total - 1) / PAGE) {
                    self.load_page(&ctx, s, page);
                }
                ui.vertical(|ui| {
                    for row in range {
                        ui.horizontal(|ui| {
                            for c in 0..cols {
                                let idx = row * cols + c;
                                if idx >= total {
                                    break;
                                }
                                match self.item(idx).cloned() {
                                    Some(item) => {
                                        if widgets::card(ui, images, s, &item, false, scale)
                                            .clicked()
                                        {
                                            action = Action::Open(Box::new(item));
                                        }
                                    }
                                    None => {
                                        let (r, _) = ui.allocate_exact_size(
                                            vec2(card.x, row_h),
                                            egui::Sense::hover(),
                                        );
                                        ui.painter().rect_filled(
                                            egui::Rect::from_min_size(r.min, card),
                                            theme::RADIUS,
                                            theme::SURFACE,
                                        );
                                    }
                                }
                            }
                        });
                    }
                });
            });
            // The current letter (LibraryScroll): the jump's target while it is on screen, else the
            // first loaded title on screen.
            let last_visible =
                (self.first_visible + visible_rows.max(1) * cols).saturating_sub(1) as i64;
            let anchor = self.anchor.filter(|a| {
                library_scroll::anchor_holds(
                    self.first_visible as i64,
                    last_visible,
                    0,
                    Some(*a as i64),
                )
            });
            if anchor.is_none() {
                self.anchor = None;
            }
            match library_scroll::current_letter(
                self.first_visible as i64,
                last_visible,
                0,
                total,
                |i| self.item(i).cloned(),
                anchor,
            ) {
                LetterPick::Show(l) => self.current = Some(l),
                LetterPick::Clear => self.current = None,
                LetterPick::Keep => {}
            }
            if let Some(l) = self.jump_letter
                && self.jump.is_some()
            {
                self.current = Some(l);
            }
            if strip_w > 0.0 {
                ui.vertical(|ui| {
                    ui.spacing_mut().item_spacing.y = 1.0;
                    for l in LETTERS.chars() {
                        let sel = self.current == Some(l);
                        let b = egui::Button::new(RichText::new(l.to_string()).size(13.0).color(
                            if sel {
                                theme::ACCENT
                            } else {
                                theme::TEXT_SECONDARY
                            },
                        ))
                        .min_size(vec2(28.0, 20.0))
                        .fill(theme::BG)
                        .stroke(egui::Stroke::new(
                            if sel { 1.5 } else { 0.0 },
                            theme::ACCENT,
                        ));
                        if ui.add(b).clicked() {
                            self.jump_letter = Some(l);
                            let (api, base, token, key, q) = (
                                s.api.clone(),
                                s.base(),
                                s.token(),
                                self.section.key.clone(),
                                self.query.clone(),
                            );
                            self.jump = rt::task(&ctx, async move {
                                api.find_start_for_letter(
                                    &base,
                                    &token,
                                    &key,
                                    &l.to_string(),
                                    120,
                                    &q,
                                )
                                .await
                                .map_err(|e| describe(&e))
                            });
                        }
                    }
                });
            }
        });
        // A scroll releases the jump's anchor.
        if ui.input(|i| i.smooth_scroll_delta.y != 0.0) {
            self.anchor = None;
        }
        action
    }
}

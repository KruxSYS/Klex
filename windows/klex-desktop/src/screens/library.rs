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

/// The merged Movies / TV Shows: every library of that kind on every source, merged.
struct MergedView {
    all: Option<Vec<PlexItem>>,
    view: Vec<PlexItem>,
    loading: Pending<Result<Vec<PlexItem>, String>>,
}

pub struct Library {
    merged: Option<MergedView>,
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
            merged: None,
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

    /// The merged library of `kind` ("movie" / "show") across every source.
    pub fn merged(ctx: &egui::Context, s: &Session, kind: &str) -> Library {
        let title = if kind == "movie" {
            "Movies"
        } else {
            "TV Shows"
        };
        let section = PlexSection {
            key: format!("merged:{kind}"),
            title: title.into(),
            kind: kind.into(),
            server_id: None,
        };
        let mut l = Library::new_blank(s, section);
        let sources: Vec<(String, String, klex_core::sources::Lib, String)> = s
            .sections
            .iter()
            .filter(|x| x.kind == kind)
            .map(|x| {
                let on = s.on(x.server_id.as_deref());
                (on.base(), on.token(), on.api.clone(), x.key.clone())
            })
            .collect();
        let preferred = s.settings.preferred_sources.clone();
        let order = s.source_order();
        let loading = rt::task(ctx, async move {
            let mut all = vec![];
            for (base, token, lib, key) in sources {
                let mut start = 0;
                loop {
                    let page = lib
                        .fetch_section_items_paged(
                            &base,
                            &token,
                            &key,
                            start,
                            500,
                            &LibraryQuery::default(),
                        )
                        .await
                        .map_err(|e| describe(&e))?;
                    let n = page.items.len();
                    all.extend(page.items);
                    start += n;
                    if n == 0 || start >= page.total || all.len() >= 20_000 {
                        break;
                    }
                }
            }
            Ok(klex_core::merge::merge(&all, &|g| {
                klex_core::merge::choose_copy(g, &preferred, &order, &|_| None).clone()
            }))
        });
        l.merged = Some(MergedView {
            all: None,
            view: vec![],
            loading,
        });
        l
    }

    fn new_blank(s: &Session, section: PlexSection) -> Library {
        Library {
            merged: None,
            card_size: s.settings.card_size,
            section,
            query: LibraryQuery::default(),
            genres: vec![],
            genres_loading: None,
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
        }
    }

    /// The server this library lives on (None for a merged one).
    pub fn server(&self) -> Option<&str> {
        if self.merged.is_some() {
            None
        } else {
            self.section.server_id.as_deref()
        }
    }

    /// Sorts and filters the merged list in memory (as the server would).
    fn apply_merged(&mut self) {
        let Some(m) = &mut self.merged else { return };
        let Some(all) = &m.all else { return };
        let q = &self.query;
        let mut v: Vec<PlexItem> = all
            .iter()
            .filter(|i| !q.unwatched || !i.is_watched())
            .filter(|i| !q.in_progress || i.progress().is_some())
            .cloned()
            .collect();
        let key = |i: &PlexItem| {
            i.title_sort
                .clone()
                .unwrap_or_else(|| i.title.clone())
                .to_lowercase()
        };
        match q.sort.as_str() {
            LibraryQuery::SORT_ADDED => {
                v.sort_by_key(|i| std::cmp::Reverse(i.added_at.unwrap_or(0)))
            }
            LibraryQuery::SORT_YEAR => v.sort_by_key(|i| std::cmp::Reverse(i.year.unwrap_or(0))),
            LibraryQuery::SORT_RATING => {
                v.sort_by(|a, b| b.rating.unwrap_or(0.0).total_cmp(&a.rating.unwrap_or(0.0)))
            }
            _ => v.sort_by_key(key),
        }
        self.total = Some(v.len());
        m.view = v;
    }

    fn reload(&mut self, ctx: &egui::Context, s: &Session) {
        if self.merged.is_some() {
            self.scroll_to = Some(0.0);
            self.anchor = None;
            self.apply_merged();
            return;
        }
        self.pages.clear();
        self.inflight.clear();
        self.total = None;
        self.error = None;
        self.scroll_to = Some(0.0);
        self.anchor = None;
        self.load_page(ctx, s, 0);
    }

    fn load_page(&mut self, ctx: &egui::Context, s: &Session, page: usize) {
        if self.merged.is_some()
            || self.pages.contains_key(&page)
            || self.inflight.contains_key(&page)
        {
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
        if let Some(m) = &self.merged {
            return m.view.get(idx);
        }
        self.pages
            .get(&(idx / PAGE))
            .and_then(|p| p.get(idx % PAGE))
    }

    pub fn ui(&mut self, ui: &mut egui::Ui, images: &mut Images, s: &Session) -> Action {
        let ctx = ui.ctx().clone();
        if let Some(g) = ready(&mut self.genres_loading) {
            self.genres = g;
        }
        if let Some(m) = &mut self.merged
            && let Some(r) = ready(&mut m.loading)
        {
            match r {
                Ok(all) => {
                    m.all = Some(all);
                    self.apply_merged();
                }
                Err(e) => self.error = Some(e),
            }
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
            // The anchor holds until the user scrolls or the query changes (the jump always puts
            // its target on screen).
            let anchor = self.anchor;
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
                            if let Some(m) = &self.merged {
                                let idx = m
                                    .view
                                    .iter()
                                    .position(|i| klex_core::library_scroll::item_letter(i) >= l)
                                    .unwrap_or(m.view.len().saturating_sub(1));
                                self.pending_jump = Some(idx);
                                self.anchor = Some(idx);
                                self.jump_letter = None;
                                continue;
                            }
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
        if ui.input(|i| {
            i.smooth_scroll_delta.y != 0.0
                || (i.pointer.is_decidedly_dragging() && i.pointer.primary_down())
        }) {
            self.anchor = None;
        }
        action
    }
}

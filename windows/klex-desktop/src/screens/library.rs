//! A library: sort / filter / genre / size chips, the paged poster grid (pages loaded as they
//! scroll into view, placeholders until then) and the A–Z strip that marks the current letter.

use std::collections::HashMap;

use egui::vec2;
use klex_core::error::describe;
use klex_core::library_scroll::{self, LetterPick};
use klex_core::model::{LibraryQuery, Page, PlexGenre, PlexItem, PlexSection};

use crate::app::{Action, Session};
use crate::images::Images;
use crate::rt::{self, Pending, ready};
use crate::ui::feedback::{self, StateKind};
use crate::ui::{cards, hrow, icons, inputs, layout, text};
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
    /// Merged libraries: only titles available on this server.
    source_filter: Option<String>,
    /// List rows instead of the poster grid.
    list_view: bool,
    /// Recently Added / Recently Played above the grid (empty until loaded, or none).
    recent_added: Vec<PlexItem>,
    recent_played: Vec<PlexItem>,
    rows_loading: Pending<(Vec<PlexItem>, Vec<PlexItem>)>,
    /// Height of those rows in the scroll content (last frame), for jumps.
    rows_h: f32,
    /// The scroll is below the very top (BACK goes to the top first).
    scrolled: bool,
}

/// Cards per Recently Added / Recently Played row.
const ROW_COUNT: usize = 24;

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
            // A newly opened library starts at the top (egui remembers offsets by id, even
            // across runs); one restored by Back keeps where it was.
            scroll_to: Some(0.0),
            jump: None,
            jump_letter: None,
            current: None,
            first_visible: 0,
            pending_jump: None,
            anchor: None,
            source_filter: None,
            list_view: false,
            recent_added: vec![],
            recent_played: vec![],
            rows_loading: None,
            rows_h: 0.0,
            scrolled: false,
        };
        l.load_rows(ctx, s);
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
            // A newly opened library starts at the top (egui remembers offsets by id, even
            // across runs); one restored by Back keeps where it was.
            scroll_to: Some(0.0),
            jump: None,
            jump_letter: None,
            current: None,
            first_visible: 0,
            pending_jump: None,
            anchor: None,
            source_filter: None,
            list_view: false,
            recent_added: vec![],
            recent_played: vec![],
            rows_loading: None,
            rows_h: 0.0,
            scrolled: false,
        }
    }

    /// Recently Added (the server's own hub for this library, else newest by date added) and
    /// Recently Played (last viewed first) for one library.
    fn load_rows(&mut self, ctx: &egui::Context, s: &Session) {
        let (api, base, token, key) =
            (s.api.clone(), s.base(), s.token(), self.section.key.clone());
        self.rows_loading = rt::task(ctx, async move {
            let added = match api.fetch_section_hubs(&base, &token, &key, ROW_COUNT).await {
                Ok(h) => klex_core::model::recently_added_hub(&h).map(|h| h.items.clone()),
                Err(_) => None,
            };
            let added = match added {
                Some(v) => v,
                None => {
                    let q = LibraryQuery {
                        sort: LibraryQuery::SORT_ADDED.into(),
                        ..LibraryQuery::default()
                    };
                    api.fetch_section_items_paged(&base, &token, &key, 0, ROW_COUNT, &q)
                        .await
                        .map(|p| p.items)
                        .unwrap_or_default()
                }
            };
            let played = api
                .fetch_recently_played(&base, &token, &key, ROW_COUNT * 2)
                .await
                .unwrap_or_default();
            (added, played.into_iter().take(ROW_COUNT).collect())
        });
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
            .filter(|i| match &self.source_filter {
                None => true,
                Some(f) => {
                    i.server_id.as_ref() == Some(f)
                        || i.copies.iter().any(|c| c.server_id.as_ref() == Some(f))
                }
            })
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
        if self.scrolled || library_scroll::back_goes_to_top(self.first_visible as i64) {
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
                    let mut added = all.clone();
                    added.sort_by_key(|i| std::cmp::Reverse(i.added_at.unwrap_or(0)));
                    added.truncate(ROW_COUNT);
                    self.recent_added = added;
                    let mut played = klex_core::model::recently_played(all.clone());
                    played.truncate(ROW_COUNT);
                    self.recent_played = played;
                    m.all = Some(all);
                    self.apply_merged();
                }
                Err(e) => self.error = Some(e),
            }
        }
        if let Some((a, p)) = ready(&mut self.rows_loading) {
            self.recent_added = a;
            self.recent_played = p;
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

        // Header: kicker, title, count; then the toolbar.
        let mut reload = false;
        let kicker = if self.merged.is_some() {
            "Library · all sources".to_string()
        } else if s.servers.len() > 1 {
            format!("Library · {}", s.server.name)
        } else {
            "Library".to_string()
        };
        egui::Sides::new().show(
            ui,
            |ui| {
                ui.vertical(|ui| {
                    ui.spacing_mut().item_spacing.y = theme::SP_1;
                    ui.label(text::label(&kicker));
                    ui.label(text::title(&self.section.title));
                });
            },
            |ui| {
                if let Some(t) = self.total {
                    ui.label(text::label_colored(
                        &format!("{t} {}", if t == 1 { "title" } else { "titles" }),
                        theme::MUTED,
                    ));
                }
            },
        );
        ui.add_space(theme::SP_3);
        ui.horizontal_wrapped(|ui| {
            ui.spacing_mut().item_spacing = vec2(theme::SP_2, theme::SP_2);
            let sorts = [
                ("Title", LibraryQuery::SORT_TITLE),
                ("Date added", LibraryQuery::SORT_ADDED),
                ("Year", LibraryQuery::SORT_YEAR),
                ("Rating", LibraryQuery::SORT_RATING),
            ];
            let labels: Vec<String> = sorts.iter().map(|(l, _)| format!("Sort: {l}")).collect();
            let cur = sorts.iter().position(|(_, k)| self.query.sort == *k);
            if let Some(i) =
                inputs::select(ui, ("sort", &self.section.key), &labels, cur, "Sort", 170.0)
                && self.query.sort != sorts[i].1
            {
                self.query.sort = sorts[i].1.into();
                reload = true;
            }
            if inputs::chip_icon(ui, Some(icons::EYE_OFF), "Unwatched", self.query.unwatched)
                .clicked()
            {
                self.query.unwatched = !self.query.unwatched;
                reload = true;
            }
            if inputs::chip_icon(
                ui,
                Some(icons::CLOCK),
                "In progress",
                self.query.in_progress,
            )
            .clicked()
            {
                self.query.in_progress = !self.query.in_progress;
                reload = true;
            }
            if !self.genres.is_empty() {
                let mut opts = vec!["All genres".to_string()];
                opts.extend(self.genres.iter().map(|g| g.title.clone()));
                let cur = match &self.query.genre_id {
                    None => Some(0),
                    Some(id) => self.genres.iter().position(|g| &g.id == id).map(|i| i + 1),
                };
                if let Some(i) =
                    inputs::select(ui, ("genre", &self.section.key), &opts, cur, "Genre", 170.0)
                {
                    let g = if i == 0 {
                        None
                    } else {
                        Some(self.genres[i - 1].id.clone())
                    };
                    if g != self.query.genre_id {
                        self.query.genre_id = g;
                        reload = true;
                    }
                }
            }
            if self.merged.is_some() && s.servers.len() > 1 {
                let mut opts = vec!["All sources".to_string()];
                opts.extend(s.servers.iter().map(|(x, _)| x.name.clone()));
                let cur = match &self.source_filter {
                    None => Some(0),
                    Some(id) => s
                        .servers
                        .iter()
                        .position(|(x, _)| &x.client_identifier == id)
                        .map(|i| i + 1),
                };
                if let Some(i) = inputs::select(
                    ui,
                    ("source", &self.section.key),
                    &opts,
                    cur,
                    "Source",
                    190.0,
                ) {
                    let f = (i > 0).then(|| s.servers[i - 1].0.client_identifier.clone());
                    if f != self.source_filter {
                        self.source_filter = f;
                        reload = true;
                    }
                }
            }
            ui.add_space(theme::SP_2);
            let mut list = self.list_view;
            if inputs::segmented(ui, &mut list, &[(false, icons::GRID), (true, icons::LIST)])
                .on_hover_text("Grid or list")
                .changed()
            {
                self.list_view = list;
            }
            if !self.list_view {
                let sizes: Vec<String> = widgets::CARD_LABELS
                    .iter()
                    .map(|l| format!("Size: {l}"))
                    .collect();
                if let Some(i) = inputs::select(
                    ui,
                    ("size", &self.section.key),
                    &sizes,
                    Some(self.card_size.clamp(0, 4) as usize),
                    "Size",
                    170.0,
                ) {
                    self.card_size = i as i32;
                }
            }
        });
        ui.add_space(theme::SP_3);
        layout::hairline(ui);
        if reload {
            self.reload(&ctx, s);
        }
        if let Some(e) = self.error.clone() {
            if feedback::state_view(
                ui,
                StateKind::Error,
                "Can't load this library",
                &e,
                Some("Retry"),
            ) {
                self.reload(&ctx, s);
            }
            return Action::None;
        }
        let Some(total) = self.total else {
            // Skeleton cards until the first page arrives.
            ui.add_space(theme::SP_3);
            let o =
                cards::CardOpts::poster(widgets::POSTER.x * widgets::card_scale(self.card_size));
            ui.horizontal_wrapped(|ui| {
                ui.spacing_mut().item_spacing = vec2(theme::SP_4, theme::SP_4);
                for _ in 0..12 {
                    cards::skeleton_card(ui, o);
                }
            });
            return Action::None;
        };
        if total == 0 {
            feedback::state_view(
                ui,
                StateKind::Empty,
                "Nothing matches these filters",
                "Turn a filter off to see more titles.",
                None,
            );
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
        let gap = vec2(theme::SP_4, theme::SP_4);
        let strip_w = if self.query.is_title_sort() {
            32.0
        } else {
            0.0
        };
        let grid_w = ui.available_width() - strip_w - theme::SP_3;
        // Columns from the target card width; cards then stretch so rows end flush.
        let target = widgets::POSTER.x * scale;
        let cols = if self.list_view {
            1
        } else {
            ((grid_w + gap.x) / (target + gap.x)).floor().max(2.0) as usize
        };
        let card_w = ((grid_w - gap.x * (cols as f32 - 1.0)) / cols as f32).floor();
        let o = cards::CardOpts {
            playable: false,
            ..cards::CardOpts::poster(card_w)
        };
        let row_h = if self.list_view {
            76.0
        } else {
            o.size().y + 8.0
        };
        let rows = total.div_ceil(cols);
        if let Some(idx) = self.pending_jump.take() {
            self.scroll_to = Some(self.rows_h + (idx / cols) as f32 * (row_h + gap.y));
        }
        ui.add_space(theme::SP_2);
        ui.horizontal_top(|ui| {
            let mut area = egui::ScrollArea::vertical()
                .id_salt(("lib", &self.section.key))
                .max_width(grid_w + 8.0)
                .auto_shrink([false, false]);
            if let Some(y) = self.scroll_to.take() {
                area = area.vertical_scroll_offset(y);
            }
            let mut visible_rows = 0;
            // The first grid index whose row is at least half on screen (the current letter).
            let mut letter_first = 0usize;
            let list_view = self.list_view;
            // Rows only on the unfiltered library (they don't follow the filters).
            let show_rows = !self.query.unwatched
                && !self.query.in_progress
                && self.query.genre_id.is_none()
                && self.source_filter.is_none();
            let step = row_h + gap.y;
            let out = area.show_viewport(ui, |ui, viewport| {
                ui.set_min_width(grid_w);
                let top = ui.max_rect().top();
                let rows_h = if show_rows {
                    // ✅ Top-down: the scroll area sits in a left-to-right row (grid + A–Z strip),
                    // and a plain scope inherited that, putting the cards beside their heading.
                    let r = ui.vertical(|ui| {
                        ui.set_width(grid_w);
                        self.rows_ui(ui, images, s, grid_w, &mut action)
                    });
                    r.response.rect.height()
                } else {
                    0.0
                };
                self.rows_h = rows_h;
                ui.set_min_height(rows_h + step * rows as f32);
                let min_row =
                    (((viewport.min.y - rows_h) / step).floor().max(0.0) as usize).min(rows);
                let max_row =
                    ((((viewport.max.y - rows_h) / step).ceil().max(0.0) as usize) + 1).min(rows);
                let grid_rect = egui::Rect::from_x_y_ranges(
                    ui.max_rect().x_range(),
                    (top + rows_h + min_row as f32 * step)..=(top + rows_h + max_row as f32 * step),
                );
                let range = min_row..max_row;
                letter_first = ((((viewport.min.y - rows_h) / step + 0.5).floor().max(0.0)
                    as usize)
                    .min(rows.saturating_sub(1)))
                    * cols;
                ui.scope_builder(egui::UiBuilder::new().max_rect(grid_rect), |ui| {
                    ui.skip_ahead_auto_ids(min_row);
                    visible_rows = range.len();
                    ui.spacing_mut().item_spacing = gap;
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
                        ui.add_space(6.0);
                        for row in range {
                            ui.horizontal(|ui| {
                                ui.add_space(4.0);
                                for c in 0..cols {
                                    let idx = row * cols + c;
                                    if idx >= total {
                                        break;
                                    }
                                    match self.item(idx).cloned() {
                                        Some(item) if list_view => {
                                            let meta = list_meta(&item);
                                            if cards::list_row(ui, images, s, &item, &meta)
                                                .resp
                                                .clicked()
                                            {
                                                action = Action::Open(Box::new(item));
                                            }
                                        }
                                        Some(item) => {
                                            if cards::media_card(ui, images, s, &item, o)
                                                .resp
                                                .clicked()
                                            {
                                                action = Action::Open(Box::new(item));
                                            }
                                        }
                                        None if list_view => {
                                            let (r, _) = ui.allocate_exact_size(
                                                vec2(grid_w, 76.0),
                                                egui::Sense::hover(),
                                            );
                                            feedback::skeleton(ui, r.shrink(8.0));
                                        }
                                        None => {
                                            cards::skeleton_card(ui, o);
                                        }
                                    }
                                }
                            });
                        }
                    });
                });
            });
            self.scrolled = out.state.clamped_offset().y > 1.0;
            // The current letter (LibraryScroll): the jump's target while it is on screen, else the
            // first loaded title on screen.
            let last_visible =
                (self.first_visible + visible_rows.max(1) * cols).saturating_sub(1) as i64;
            let letter_first = letter_first.max(self.first_visible) as i64;
            // The anchor holds until the user scrolls or the query changes (the jump always puts
            // its target on screen).
            let anchor = self.anchor;
            match library_scroll::current_letter(
                letter_first,
                last_visible.max(letter_first),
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
                    ui.spacing_mut().item_spacing.y = 0.0;
                    // ✅ Spread over the whole height (was capped at 22 pt a letter, so on a tall
                    // window the strip stopped partway down).
                    let lh = ((ui.available_height() - 8.0) / LETTERS.len() as f32).max(14.0);
                    for l in LETTERS.chars() {
                        let sel = self.current == Some(l);
                        let (r, resp) =
                            ui.allocate_exact_size(vec2(28.0, lh), egui::Sense::click());
                        let st = crate::ui::focus::State::of(ui, &resp);
                        let lit = crate::ui::motion::fade(
                            ui.ctx(),
                            resp.id.with("lit"),
                            st.lit(),
                            theme::FAST,
                        );
                        let p = ui.painter();
                        // The current letter: a solid cyan tile with dark text (10.7:1).
                        let tile = r
                            .shrink2(vec2(1.0, 1.0))
                            .intersect(egui::Rect::from_center_size(r.center(), vec2(28.0, 24.0)));
                        if sel {
                            p.rect_filled(tile, theme::RADIUS, theme::ACCENT);
                        } else {
                            p.rect_filled(tile, theme::RADIUS, theme::white_alpha(0.1 * lit));
                        }
                        p.text(
                            r.center(),
                            egui::Align2::CENTER_CENTER,
                            l.to_string(),
                            egui::FontId::new(
                                (lh * 0.62).min(13.0),
                                theme::family(theme::F_MONO_BOLD),
                            ),
                            if sel {
                                theme::TEXT_ON_ACCENT
                            } else {
                                theme::mix(theme::MUTED, theme::TEXT, lit)
                            },
                        );
                        crate::ui::focus::ring(ui, st, r);
                        let resp = resp.on_hover_cursor(egui::CursorIcon::PointingHand);
                        if resp.clicked() {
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

impl Library {
    /// Recently Added and Recently Played, as 16:9 card rows (what Home shows, for this library).
    fn rows_ui(
        &mut self,
        ui: &mut egui::Ui,
        images: &mut Images,
        s: &Session,
        width: f32,
        action: &mut Action,
    ) {
        let wide_w = (width / 3.4).clamp(220.0, 320.0);
        let o = cards::CardOpts::wide(wide_w);
        let mut n = 0;
        for (id, title, items) in [
            ("added", "Recently Added", &self.recent_added),
            ("played", "Recently Played", &self.recent_played),
        ] {
            if items.is_empty() {
                continue;
            }
            n += 1;
            ui.vertical(|ui| {
                ui.set_width(width);
                layout::section_header(ui, Some(&format!("{n:02}")), title);
            });
            hrow::hrow(
                ui,
                ("lib-row", &self.section.key, id),
                o.art_size().y,
                |ui| {
                    ui.spacing_mut().item_spacing.x = theme::SP_4;
                    for item in items {
                        let out = cards::media_card(ui, images, s, item, o);
                        let playable = matches!(item.kind.as_str(), "movie" | "episode");
                        if out.play && playable {
                            *action = Action::Play {
                                server: item.server_id.clone(),
                                rating_key: item.rating_key.clone(),
                                from_start: false,
                            };
                        } else if out.resp.clicked() {
                            *action = Action::Open(Box::new(item.clone()));
                        }
                    }
                },
            );
            ui.add_space(theme::SP_3);
        }
        if n > 0 {
            ui.vertical(|ui| {
                ui.set_width(width);
                layout::section_header(ui, Some(&format!("{:02}", n + 1)), "All titles");
            });
        }
    }
}

/// The list view's second line: year · runtime · rating · watched state.
fn list_meta(i: &PlexItem) -> String {
    let mut v = vec![];
    if let Some(y) = i.year {
        v.push(y.to_string());
    }
    if let Some(d) = i.duration_ms.filter(|_| i.kind == "movie") {
        v.push(widgets::runtime(d));
    }
    if let Some(n) = i.leaf_count {
        v.push(format!("{n} episodes"));
    }
    if let Some(c) = &i.content_rating {
        v.push(c.clone());
    }
    if let Some(r) = i.rating {
        v.push(format!("★ {r:.1}"));
    }
    if i.progress().is_some() {
        v.push("In progress".into());
    } else if i.is_watched() {
        v.push("Watched".into());
    }
    v.join("  ·  ")
}

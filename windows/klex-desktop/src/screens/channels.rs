//! Live channels: the manager on the Watch party screen (the web player's Live channels tab) and
//! the "Add to live channel" picker opened from Details.
//!
//! Channels are Plex-only. Every library read happens here, against the user's own Plex server;
//! the sync server gets only item metadata through `channelSave`. A channel belongs to its
//! creator: Pause/Play, Skip, Edit and Delete show only with `canAdmin`; any manager may reorder.
//! The state lives in the shell (`Main.channels`) so Details can share it, and [`ChannelManager::poll`]
//! runs every frame: an expansion finishing, or the sync server answering a save, may happen on
//! any screen.

use std::sync::{Arc, Mutex};

use egui::RichText;
use klex_core::plex::api::PlexApi;
use klex_core::plex::channel_lib::{ChannelPick, check_items, with_source};
use klex_core::sync::channels::{
    ChannelItem, ChannelMode, ChannelRow, ChannelSource, creator_label, fmt_duration, kind_label,
    reorder_ids,
};
use klex_core::sync::room::Room;

use crate::app::Session;
use crate::rt::{self, Pending};
use crate::ui::feedback::{self, ModalResult, StateKind};
use crate::ui::inputs::{self, Tone};
use crate::ui::{buttons, icons, layout, text};
use crate::{theme, widgets};

const NOT_MANAGER_REASON: &str = "Only the server owner can add channels";
const RESTART_NOTE: &str =
    "Changing a channel's content restarts it from the top for everyone watching.";

/// The channel being made or edited.
#[derive(Clone)]
pub struct Editor {
    pub id: Option<String>,
    pub name: String,
    pub group: String,
    pub mode: ChannelMode,
    pub sources: Vec<ChannelSource>,
    pub status: String,
    /// The status line is a problem (coral) rather than progress.
    pub status_bad: bool,
}

impl Editor {
    fn new() -> Editor {
        Editor {
            id: None,
            name: String::new(),
            group: String::new(),
            mode: ChannelMode::InOrder,
            sources: Vec::new(),
            status: String::new(),
            status_bad: false,
        }
    }
    fn of(c: &ChannelRow) -> Editor {
        Editor {
            id: Some(c.id.clone()),
            name: c.name.clone(),
            group: c.group.clone(),
            mode: c.mode,
            sources: c.sources.clone(),
            status: String::new(),
            status_bad: false,
        }
    }
}

/// Who asked for a save, and what to say when it's answered.
#[derive(Clone)]
enum Purpose {
    /// The manager's editor.
    Editor,
    /// "Add to live channel": a toast either way.
    AddTo { title: String, channel: String },
}

/// Sources being read for a save.
struct Saving {
    server_id: String,
    id: Option<String>,
    name: String,
    group: String,
    mode: ChannelMode,
    sources: Vec<ChannelSource>,
    cap: usize,
    progress: Arc<Mutex<String>>,
    task: Pending<Result<Vec<ChannelItem>, String>>,
    purpose: Purpose,
}

/// A save sent; waiting for the sync server's `channels` (or a refusal).
struct Waiting {
    rev: u64,
    name: String,
    count: usize,
    total_ms: i64,
    purpose: Purpose,
}

/// "Add to live channel" from Details.
pub struct Picker {
    pub server_id: String,
    pub title: String,
    pub source: ChannelSource,
    /// The season shown on a show's page, offered instead of the whole show.
    pub season: Option<ChannelSource>,
    use_season: bool,
}

impl Picker {
    pub fn new(
        server_id: String,
        title: String,
        source: ChannelSource,
        season: Option<ChannelSource>,
    ) -> Picker {
        Picker {
            server_id,
            title,
            source,
            season,
            use_season: false,
        }
    }
    fn chosen(&self) -> ChannelSource {
        match (&self.season, self.use_season) {
            (Some(s), true) => s.clone(),
            _ => self.source.clone(),
        }
    }
}

/// What the manager asks the shell to do.
pub enum ChannelAct {
    None,
    /// Show the Watch party screen's Live channels tab (New channel… from the picker).
    OpenManager,
}

#[derive(Default)]
pub struct ChannelManager {
    /// Watch party shows the manager rather than the rooms.
    pub show_manager: bool,
    pub server_id: Option<String>,
    pub editor: Option<Editor>,
    pub picker: Option<Picker>,
    search: String,
    section: Option<usize>,
    results: Vec<ChannelPick>,
    results_note: String,
    results_task: Pending<Result<Vec<ChannelPick>, String>>,
    saving: Option<Saving>,
    waiting: Option<Waiting>,
    /// A control/reorder/delete was sent: buttons wait for the answer.
    busy_rev: Option<u64>,
    confirm_delete: Option<(String, String)>,
    /// The server whose list was last asked for (asked again when it changes).
    listed: Option<String>,
    /// Messages for the shell's toast.
    pub toasts: Vec<String>,
    /// When [`Self::wake_sync`] last opened the connection.
    last_wake: Option<std::time::Instant>,
}

/// The signed-in Plex servers, each with whether we may manage channels on it.
pub fn plex_servers(room: &Room, s: &Session) -> Vec<(String, String, bool)> {
    s.servers
        .iter()
        .filter(|(srv, _)| srv.is_plex())
        .filter_map(|(srv, _)| {
            let a = room
                .channels
                .plex_servers()
                .into_iter()
                .find(|a| a.server_id == srv.client_identifier)?;
            Some((
                srv.client_identifier.clone(),
                srv.name.clone(),
                a.can_manage,
            ))
        })
        .collect()
}

/// Whether the manager has anything to show: a sync server and a signed-in Plex server we may
/// manage.
pub fn available(room: &Room, s: &Session) -> bool {
    room.has_server() && plex_servers(room, s).iter().any(|x| x.2)
}

/// The Plex servers Details may offer "Add to live channel" for.
pub fn manageable_ids(room: &Room, s: &Session) -> Vec<String> {
    if !room.has_server() {
        return Vec::new();
    }
    plex_servers(room, s)
        .into_iter()
        .filter(|x| x.2)
        .map(|x| x.0)
        .collect()
}

fn plex_ctx(s: &Session, server_id: &str) -> Option<(PlexApi, String, String)> {
    let on = s.on(Some(server_id));
    if on.server.client_identifier != server_id {
        return None;
    }
    let api = on.plex_api()?.clone();
    Some((api, on.base(), on.token()))
}

impl ChannelManager {
    /// ✅ The sync socket connects on its first send, so `auth.servers` (which servers we may
    /// make channels on) is unknown until something is sent. Details calls this so "Add to
    /// channel" can appear without visiting Watch party first: one `listHosts`, at most every 30 s,
    /// while a sync server is set and no `auth` reply has come.
    pub fn wake_sync(&mut self, room: &mut Room) {
        if !room.has_server() || !room.channels.servers.is_empty() {
            return;
        }
        if self
            .last_wake
            .is_none_or(|t| t.elapsed() >= std::time::Duration::from_secs(30))
        {
            self.last_wake = Some(std::time::Instant::now());
            room.refresh_list();
        }
    }

    // ------------------- every frame -------------------

    /// Finish expansions and saves. Runs on every screen.
    pub fn poll(&mut self, room: &mut Room) {
        if let Some(sv) = self.saving.as_mut()
            && let Some(r) = rt::ready(&mut sv.task)
        {
            let sv = self.saving.take().expect("saving");
            let cap = sv.cap;
            match r
                .map_err(|e| format!("Couldn't read the library: {e}"))
                .and_then(|items| check_items(items, cap).map_err(|p| p.to_string()))
            {
                Err(msg) => self.fail(&sv.purpose, &msg),
                Ok((items, total)) => {
                    if let (Purpose::Editor, Some(e)) = (&sv.purpose, self.editor.as_mut()) {
                        e.status =
                            format!("Saving {} items ({})…", items.len(), fmt_duration(total));
                        e.status_bad = false;
                    }
                    self.waiting = Some(Waiting {
                        rev: room.channels.rev,
                        name: sv.name.clone(),
                        count: items.len(),
                        total_ms: total,
                        purpose: sv.purpose.clone(),
                    });
                    room.channel_save(
                        &sv.server_id,
                        sv.id.as_deref(),
                        &sv.name,
                        &sv.group,
                        sv.mode,
                        &sv.sources,
                        &items,
                    );
                }
            }
        }
        if let Some(w) = &self.waiting
            && room.channels.rev != w.rev
        {
            let w = self.waiting.take().expect("waiting");
            match room.channels.error.clone() {
                Some(err) => self.fail(&w.purpose, &err.text),
                None => match &w.purpose {
                    Purpose::Editor => {
                        self.editor = None;
                        self.toasts.push(format!(
                            "Saved {}: {} items, {}. It's on air now.",
                            w.name,
                            w.count,
                            fmt_duration(w.total_ms)
                        ));
                    }
                    Purpose::AddTo { title, channel } => {
                        self.toasts.push(format!("Added {title} to {channel}"));
                    }
                },
            }
        }
        // A lost connection never answers: don't leave the buttons waiting for it.
        if !room.is_open() {
            if let Some(w) = self.waiting.take() {
                self.fail(
                    &w.purpose,
                    "The connection to the sync server dropped before the channel was saved. Try again.",
                );
            }
            self.busy_rev = None;
        }
        if let Some(r) = self.busy_rev
            && room.channels.rev != r
        {
            self.busy_rev = None;
        }
    }

    fn fail(&mut self, purpose: &Purpose, msg: &str) {
        match (purpose, self.editor.as_mut()) {
            (Purpose::Editor, Some(e)) => {
                e.status = msg.to_string();
                e.status_bad = true;
            }
            (Purpose::AddTo { channel, .. }, _) => self
                .toasts
                .push(format!("Couldn't change {channel}: {msg}")),
            _ => self.toasts.push(msg.to_string()),
        }
    }

    fn working(&self) -> bool {
        self.saving.is_some() || self.waiting.is_some()
    }

    /// Read the sources and send `channelSave` (answered through [`Self::poll`]).
    #[allow(clippy::too_many_arguments)]
    fn start_save(
        &mut self,
        ctx: &egui::Context,
        room: &Room,
        s: &Session,
        server_id: &str,
        id: Option<String>,
        name: String,
        group: String,
        mode: ChannelMode,
        sources: Vec<ChannelSource>,
        purpose: Purpose,
    ) {
        let Some((api, base, token)) = plex_ctx(s, server_id) else {
            self.fail(
                &purpose,
                "That Plex server isn't signed in on this computer.",
            );
            return;
        };
        let cap = room.channels.limits.items_per_channel.max(1) as usize;
        let progress = Arc::new(Mutex::new(String::new()));
        let p2 = progress.clone();
        let srcs = sources.clone();
        let task = rt::task(ctx, async move {
            api.expand_channel_sources(&base, &token, &srcs, cap, move |m| {
                if let Ok(mut g) = p2.lock() {
                    *g = m.to_string();
                }
            })
            .await
            .map_err(|e| e.to_string())
        });
        self.saving = Some(Saving {
            server_id: server_id.to_string(),
            id,
            name,
            group,
            mode,
            sources,
            cap,
            progress,
            task,
            purpose,
        });
    }

    fn progress_text(&self) -> Option<String> {
        self.saving
            .as_ref()
            .and_then(|s| s.progress.lock().ok().map(|g| g.clone()))
            .filter(|t| !t.is_empty())
    }

    // ------------------- the picker ("Add to live channel") -------------------

    /// Open the picker for an item on `server_id` and ask for that server's channels.
    pub fn open_picker(&mut self, room: &mut Room, picker: Picker) {
        room.channel_list(&picker.server_id);
        self.picker = Some(picker);
    }

    /// Draw the picker when it's open.
    pub fn picker_ui(&mut self, ctx: &egui::Context, room: &mut Room, s: &Session) -> ChannelAct {
        let mut act = ChannelAct::None;
        let Some(pk) = self.picker.as_mut() else {
            return act;
        };
        let rows: Vec<ChannelRow> = room
            .channels
            .list(&pk.server_id)
            .iter()
            .filter(|c| c.can_admin)
            .cloned()
            .collect();
        let loaded = room.channels.lists.contains_key(&pk.server_id);
        let mut picked: Option<ChannelRow> = None;
        let title = format!("Add {} to a live channel", widgets::plain(&pk.title));
        let res = feedback::modal(
            ctx,
            "channel-picker",
            "Live channels",
            &title,
            |ui| {
                if let Some(season) = &pk.season {
                    let mut v = pk.use_season;
                    let season_label = season.title.rsplit(" · ").next().unwrap_or("Season");
                    inputs::segmented(ui, &mut v, &[(false, "Whole show"), (true, season_label)]);
                    pk.use_season = v;
                    ui.add_space(theme::SP_3);
                }
                if !loaded {
                    ui.horizontal(|ui| {
                        feedback::spinner(ui, 16.0);
                        ui.label(text::meta("Loading channels…"));
                    });
                } else if rows.is_empty() {
                    ui.label(text::meta(
                        "You can't change any channel on this server yet. Make a new one.",
                    ));
                } else {
                    ui.label(text::label("Add to"));
                    ui.add_space(theme::SP_1);
                    egui::ScrollArea::vertical()
                        .max_height(260.0)
                        .show(ui, |ui| {
                            for c in &rows {
                                let label = format!(
                                    "{}  ·  {} items  ·  {}",
                                    widgets::plain(&c.name),
                                    c.item_count,
                                    fmt_duration(c.total_ms)
                                );
                                if buttons::Btn::new(
                                    buttons::Kind::Secondary,
                                    Some(icons::RADIO),
                                    &label,
                                )
                                .min_width(360.0)
                                .show(ui)
                                .clicked()
                                {
                                    picked = Some(c.clone());
                                }
                                ui.add_space(theme::SP_1);
                            }
                        });
                    ui.add_space(theme::SP_2);
                    ui.label(RichText::new(RESTART_NOTE).color(theme::MUTED));
                }
            },
            &["New channel…", "Cancel"],
        );
        if let Some(c) = picked {
            let pk = self.picker.take().expect("picker");
            let src = pk.chosen();
            let sources = with_source(&c.sources, src.clone());
            if sources.len() == c.sources.len() {
                self.toasts.push(format!(
                    "{} is already in {}",
                    widgets::plain(&src.title),
                    c.name
                ));
            } else if self.working() {
                self.toasts
                    .push("Another channel is being saved. Try again in a moment.".into());
            } else {
                self.toasts.push(format!(
                    "Adding {} to {}…",
                    widgets::plain(&src.title),
                    c.name
                ));
                self.start_save(
                    ctx,
                    room,
                    s,
                    &pk.server_id,
                    Some(c.id.clone()),
                    c.name.clone(),
                    c.group.clone(),
                    c.mode,
                    sources,
                    Purpose::AddTo {
                        title: widgets::plain(&src.title),
                        channel: c.name.clone(),
                    },
                );
            }
            return act;
        }
        match res {
            ModalResult::Button(0) => {
                let pk = self.picker.take().expect("picker");
                let src = pk.chosen();
                let mut e = Editor::new();
                e.name = widgets::plain(&src.title);
                e.sources.push(src);
                self.server_id = Some(pk.server_id);
                self.editor = Some(e);
                self.show_manager = true;
                act = ChannelAct::OpenManager;
            }
            ModalResult::Button(_) | ModalResult::Dismissed => self.picker = None,
            ModalResult::None => {}
        }
        act
    }

    // ------------------- the manager -------------------

    /// The Live channels view of the Watch party screen.
    pub fn ui(&mut self, ui: &mut egui::Ui, room: &mut Room, s: &Session) {
        let ctx = ui.ctx().clone();
        let servers = plex_servers(room, s);
        if !servers.iter().any(|x| x.2) {
            feedback::state_view(
                ui,
                StateKind::Empty,
                "No channels to manage",
                "Live channels can be made on Plex servers you own (or that are shared with you, when the sync server allows it).",
                None,
            );
            return;
        }
        // Keep the picked server while it can be managed; else the first one that can.
        if !self
            .server_id
            .as_ref()
            .is_some_and(|id| servers.iter().any(|x| &x.0 == id && x.2))
        {
            self.server_id = servers.iter().find(|x| x.2).map(|x| x.0.clone());
            self.editor = None;
            self.results.clear();
        }
        let server_id = self.server_id.clone().unwrap_or_default();
        if self.listed.as_deref() != Some(server_id.as_str()) && room.is_open() {
            self.listed = Some(server_id.clone());
            room.channel_list(&server_id);
        }
        if !room.is_open() {
            self.listed = None;
        }
        let limits = room.channels.limits;
        let list: Vec<ChannelRow> = room.channels.list(&server_id).to_vec();
        let max = limits.channels_per_server.max(0) as usize;

        // Server picker (Plex only; servers we can't manage greyed out with the reason).
        ui.horizontal(|ui| {
            ui.label(text::label_colored("Server", theme::MUTED));
            let opts: Vec<String> = servers
                .iter()
                .map(|(_, name, can)| {
                    if *can {
                        name.clone()
                    } else {
                        format!("{name} (owner only)")
                    }
                })
                .collect();
            let cur = servers.iter().position(|x| x.0 == server_id);
            if let Some(i) = inputs::select(ui, "ch-server", &opts, cur, "Plex server", 300.0)
                && Some(i) != cur
            {
                if servers[i].2 {
                    self.server_id = Some(servers[i].0.clone());
                    self.editor = None;
                    self.results.clear();
                    self.listed = None;
                } else {
                    self.toasts
                        .push(format!("{NOT_MANAGER_REASON} on {}.", servers[i].1));
                }
            }
            if buttons::secondary(ui, Some(icons::REFRESH), "Refresh").clicked() {
                self.listed = None;
            }
        });
        for (_, name, can) in &servers {
            if !can {
                ui.label(
                    RichText::new(format!("{NOT_MANAGER_REASON} on {name}.")).color(theme::MUTED),
                );
            }
        }
        ui.add_space(theme::SP_2);
        ui.horizontal(|ui| {
            ui.label(text::meta(&format!(
                "Up to {} channels per server, {} items each.",
                limits.channels_per_server, limits.items_per_channel
            )));
            inputs::badge(ui, &format!("{} / {}", list.len(), max), Tone::Outline);
        });
        ui.add_space(theme::SP_3);

        if let Some(err) = &room.channels.error
            && self.editor.is_none()
        {
            notice(ui, &err.text);
            ui.add_space(theme::SP_3);
        }

        egui::ScrollArea::vertical()
            .id_salt("channels-manager")
            .auto_shrink([false, false])
            .show(ui, |ui| {
                if self.editor.is_some() {
                    self.editor_ui(ui, &ctx, room, s, &server_id);
                    ui.add_space(theme::SP_5);
                } else if buttons::primary(ui, Some(icons::PLUS), "New channel")
                    .on_hover_text(if list.len() >= max {
                        "This server has the most channels it may have"
                    } else {
                        "Make a live channel from shows, seasons, movies, collections or playlists"
                    })
                    .clicked()
                {
                    if list.len() >= max {
                        self.toasts.push(format!(
                            "A Plex server can have up to {max} channels. Delete one first."
                        ));
                    } else {
                        self.editor = Some(Editor::new());
                    }
                }
                ui.add_space(theme::SP_4);
                layout::section_header(ui, None, "Channels on this server");
                ui.add_space(theme::SP_2);
                if !room.channels.lists.contains_key(&server_id) {
                    ui.horizontal(|ui| {
                        feedback::spinner(ui, 16.0);
                        ui.label(text::meta("Loading channels…"));
                    });
                } else if list.is_empty() {
                    ui.label(text::meta(
                        "No channels on this server yet. A channel plays shows, seasons, movies, a collection or a playlist around the clock, and everyone with access to this server can tune in.",
                    ));
                }
                for (i, c) in list.iter().enumerate() {
                    self.row_ui(ui, room, &server_id, &list, i, c);
                }
            });

        if let Some((id, name)) = self.confirm_delete.clone() {
            let res = feedback::modal(
                &ctx,
                "channel-delete",
                "Live channels",
                &format!("Delete the channel {name}?"),
                |ui| {
                    ui.label(text::body(
                        "Anyone watching it is dropped. This can't be undone.",
                    ));
                },
                &["Delete", "Cancel"],
            );
            match res {
                ModalResult::Button(0) => {
                    self.confirm_delete = None;
                    self.busy_rev = Some(room.channels.rev);
                    room.channel_delete(&server_id, &id);
                }
                ModalResult::Button(_) | ModalResult::Dismissed => self.confirm_delete = None,
                ModalResult::None => {}
            }
        }
    }

    fn row_ui(
        &mut self,
        ui: &mut egui::Ui,
        room: &mut Room,
        server_id: &str,
        list: &[ChannelRow],
        i: usize,
        c: &ChannelRow,
    ) {
        let busy = self.busy_rev.is_some();
        egui::Frame::new()
            .fill(theme::SURFACE)
            .stroke(theme::HAIRLINE)
            .corner_radius(theme::RADIUS)
            .inner_margin(egui::Margin::symmetric(16, 12))
            .show(ui, |ui| {
                ui.set_width(ui.available_width().min(900.0));
                ui.horizontal_wrapped(|ui| {
                    ui.label(text::strong(&widgets::plain(&c.name)));
                    inputs::badge(
                        ui,
                        if c.group.trim().is_empty() {
                            "Channels"
                        } else {
                            c.group.as_str()
                        },
                        Tone::Outline,
                    );
                    inputs::badge(ui, c.mode.label(), Tone::Outline);
                    if c.paused {
                        inputs::badge(ui, "Paused", Tone::Amber);
                    }
                });
                let now = c
                    .now
                    .as_ref()
                    .map(|n| {
                        format!(
                            "{} ({} in)",
                            widgets::plain(&n.label()),
                            widgets::clock(n.offset_ms)
                        )
                    })
                    .unwrap_or_else(|| "—".into());
                ui.label(text::body(&format!(
                    "{}: {now}",
                    if c.paused { "Paused on" } else { "On now" }
                )));
                ui.label(text::meta(&format!(
                    "{}  ·  {} items  ·  {} loop  ·  {} watching{}",
                    creator_label(c),
                    c.item_count,
                    fmt_duration(c.total_ms),
                    c.viewers,
                    c.room_key
                        .as_ref()
                        .map(|k| format!("  ·  room {k}"))
                        .unwrap_or_default()
                )));
                ui.add_space(theme::SP_2);
                ui.add_enabled_ui(!busy, |ui| {
                    ui.horizontal_wrapped(|ui| {
                        if c.can_admin {
                            let (icon, label, action) = if c.paused {
                                (icons::PLAY, "Play", "play")
                            } else {
                                (icons::PAUSE, "Pause", "pause")
                            };
                            if buttons::Btn::new(buttons::Kind::Secondary, Some(icon), label)
                                .small()
                                .tooltip(if c.paused {
                                    "Resume the channel for everyone"
                                } else {
                                    "Pause the channel for everyone"
                                })
                                .show(ui)
                                .clicked()
                            {
                                self.busy_rev = Some(room.channels.rev);
                                room.channel_control_out(
                                    server_id,
                                    &c.id,
                                    action,
                                    c.now.as_ref().and_then(|n| n.rating_key.as_deref()),
                                );
                            }
                            if buttons::Btn::new(
                                buttons::Kind::Secondary,
                                Some(icons::SKIP_FORWARD),
                                "Skip",
                            )
                            .small()
                            .tooltip("Skip to the next item for everyone")
                            .show(ui)
                            .clicked()
                            {
                                self.busy_rev = Some(room.channels.rev);
                                room.channel_control_out(
                                    server_id,
                                    &c.id,
                                    "skip",
                                    c.now.as_ref().and_then(|n| n.rating_key.as_deref()),
                                );
                            }
                        }
                        for (up, icon, tip) in [
                            (true, icons::CHEVRON_UP, "Move up"),
                            (false, icons::CHEVRON_DOWN, "Move down"),
                        ] {
                            let ids = reorder_ids(list, i, up);
                            let r = ui.add_enabled_ui(ids.is_some(), |ui| {
                                buttons::Btn::new(buttons::Kind::Ghost, Some(icon), "")
                                    .small()
                                    .tooltip(tip)
                                    .show(ui)
                            });
                            if r.inner.clicked()
                                && let Some(ids) = ids
                            {
                                self.busy_rev = Some(room.channels.rev);
                                room.channel_reorder(server_id, &ids);
                            }
                        }
                        // ✅ Only the creator and the server owner may change or remove a channel
                        // (the sync server checks too).
                        if c.can_admin {
                            if buttons::Btn::new(
                                buttons::Kind::Secondary,
                                Some(icons::SLIDERS),
                                "Edit",
                            )
                            .small()
                            .show(ui)
                            .clicked()
                                && !self.working()
                            {
                                self.editor = Some(Editor::of(c));
                                self.results.clear();
                            }
                            if buttons::Btn::new(
                                buttons::Kind::Danger,
                                Some(icons::TRASH),
                                "Delete",
                            )
                            .small()
                            .show(ui)
                            .clicked()
                            {
                                self.confirm_delete = Some((c.id.clone(), c.name.clone()));
                            }
                        }
                    });
                });
            });
        ui.add_space(6.0);
    }

    fn editor_ui(
        &mut self,
        ui: &mut egui::Ui,
        ctx: &egui::Context,
        room: &mut Room,
        s: &Session,
        server_id: &str,
    ) {
        // Search results arriving.
        if let Some(r) = rt::ready(&mut self.results_task) {
            match r {
                Ok(list) => {
                    self.results_note = if list.is_empty() {
                        "Nothing found.".into()
                    } else {
                        String::new()
                    };
                    self.results = list;
                }
                Err(e) => {
                    self.results.clear();
                    self.results_note = e;
                }
            }
        }
        let working = self.working();
        let progress = self.progress_text();
        let sections: Vec<(String, String)> = s
            .sections
            .iter()
            .filter(|x| x.server_id.as_deref().is_none_or(|id| id == server_id))
            .filter(|x| x.kind == "movie" || x.kind == "show")
            .map(|x| (x.key.clone(), x.title.clone()))
            .collect();
        let mut add: Option<ChannelSource> = None;
        let mut seasons_of: Option<ChannelSource> = None;
        let mut list_collections = false;
        let mut list_playlists = false;
        let mut do_search = false;
        let mut save = false;
        let mut cancel = false;

        // Taken out while drawn: the closures below also use the search state.
        let Some(mut e) = self.editor.take() else {
            return;
        };
        layout::card_frame().show(ui, |ui| {
            ui.set_width(ui.available_width().min(900.0));
            ui.label(text::section(if e.id.is_some() {
                "Edit channel"
            } else {
                "New channel"
            }));
            ui.add_space(theme::SP_3);
            ui.horizontal(|ui| {
                ui.label(text::label_colored("Name", theme::MUTED));
                inputs::text_field(ui, &mut e.name, "Saturday cartoons", 280.0);
                ui.add_space(theme::SP_3);
                ui.label(text::label_colored("Group", theme::MUTED));
                inputs::text_field(ui, &mut e.group, "Channels", 200.0);
            });
            ui.add_space(theme::SP_2);
            ui.horizontal(|ui| {
                ui.label(text::label_colored("Order", theme::MUTED));
                inputs::segmented(
                    ui,
                    &mut e.mode,
                    &[
                        (ChannelMode::InOrder, "In order"),
                        (ChannelMode::Shuffle, "Shuffle"),
                    ],
                );
            });
            ui.add_space(theme::SP_3);
            ui.label(text::label("What it plays"));
            ui.add_space(theme::SP_1);
            if e.sources.is_empty() {
                ui.label(text::meta(
                    "Nothing added yet. Search your library below and add shows, seasons, movies, collections or playlists.",
                ));
            }
            let mut remove: Option<usize> = None;
            for (i, src) in e.sources.iter().enumerate() {
                ui.horizontal(|ui| {
                    inputs::badge(ui, kind_label(&src.kind), Tone::Blue);
                    ui.label(text::body(&widgets::plain(&src.title)));
                    if buttons::icon_button(ui, icons::CLOSE, &format!("Remove {}", src.title))
                        .clicked()
                    {
                        remove = Some(i);
                    }
                });
            }
            if let Some(i) = remove {
                e.sources.remove(i);
            }
            if e.id.is_some() {
                ui.add_space(theme::SP_1);
                ui.label(RichText::new(RESTART_NOTE).color(theme::MUTED));
            }

            // Picking from the library.
            ui.add_space(theme::SP_4);
            ui.label(text::label("Add from the library"));
            ui.add_space(theme::SP_1);
            ui.horizontal_wrapped(|ui| {
                let r = inputs::text_field(ui, &mut self.search, "Search titles", 260.0);
                if r.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter)) {
                    do_search = true;
                }
                let mut opts = vec!["All libraries".to_string()];
                opts.extend(sections.iter().map(|x| x.1.clone()));
                let cur = Some(self.section.map(|i| i + 1).unwrap_or(0));
                if let Some(i) = inputs::select(ui, "ch-section", &opts, cur, "All libraries", 200.0)
                {
                    self.section = i.checked_sub(1);
                }
                if buttons::secondary(ui, Some(icons::SEARCH), "Search").clicked() {
                    do_search = true;
                }
                if buttons::ghost(ui, Some(icons::LAYERS), "Collections…").clicked() {
                    list_collections = true;
                }
                if buttons::ghost(ui, Some(icons::LIST), "Playlists…").clicked() {
                    list_playlists = true;
                }
            });
            ui.add_space(theme::SP_2);
            if self.results_task.is_some() {
                ui.horizontal(|ui| {
                    feedback::spinner(ui, 16.0);
                    ui.label(text::meta("Searching…"));
                });
            } else if !self.results_note.is_empty() {
                ui.label(text::meta(&self.results_note));
            }
            for p in &self.results {
                ui.horizontal(|ui| {
                    ui.vertical(|ui| {
                        ui.label(text::strong(&widgets::plain(&p.source.title)));
                        ui.label(text::meta(&p.detail));
                    });
                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        let added = e
                            .sources
                            .iter()
                            .any(|x| x.kind == p.source.kind && x.rating_key == p.source.rating_key);
                        let label = if added {
                            "Added".to_string()
                        } else {
                            format!("Add {}", p.source.kind)
                        };
                        let r = ui.add_enabled_ui(!added, |ui| {
                            buttons::Btn::new(buttons::Kind::Secondary, Some(icons::PLUS), &label)
                                .small()
                                .show(ui)
                        });
                        if r.inner.clicked() {
                            add = Some(p.source.clone());
                        }
                        if p.has_seasons
                            && buttons::Btn::new(buttons::Kind::Ghost, None, "Seasons…")
                                .small()
                                .show(ui)
                                .clicked()
                        {
                            seasons_of = Some(p.source.clone());
                        }
                    });
                });
                layout::hairline(ui);
            }

            ui.add_space(theme::SP_4);
            if let Some(p) = &progress {
                ui.horizontal(|ui| {
                    feedback::spinner(ui, 16.0);
                    ui.label(text::meta(p));
                });
            } else if !e.status.is_empty() {
                ui.label(RichText::new(&e.status).color(if e.status_bad {
                    theme::CORAL
                } else {
                    theme::TEXT_SECONDARY
                }));
            }
            ui.add_space(theme::SP_2);
            ui.horizontal(|ui| {
                let can_save = !e.sources.is_empty() && !working;
                let r = ui.add_enabled_ui(can_save, |ui| {
                    buttons::primary(ui, Some(icons::CHECK), "Save")
                });
                if r.inner.clicked() {
                    save = true;
                }
                if buttons::secondary(ui, None, "Cancel").clicked() {
                    cancel = true;
                }
            });
        });

        if let Some(src) = add {
            if e.name.trim().is_empty() {
                e.name = widgets::plain(&src.title);
            }
            e.sources = with_source(&e.sources, src);
        }
        if cancel {
            self.results.clear();
            self.results_note.clear();
            return;
        }
        let name = e.name.trim().to_string();
        if save && name.is_empty() {
            e.status = "Give the channel a name.".into();
            e.status_bad = true;
        } else if save {
            e.status.clear();
        }
        let job = (save && !name.is_empty()).then(|| {
            (
                e.id.clone(),
                e.group.trim().to_string(),
                e.mode,
                e.sources.clone(),
            )
        });
        self.editor = Some(e);
        if let Some((id, group, mode, sources)) = job {
            {
                self.start_save(
                    ctx,
                    room,
                    s,
                    server_id,
                    id,
                    name,
                    group,
                    mode,
                    sources,
                    Purpose::Editor,
                );
            }
        }

        // Library reads.
        let section_key = self
            .section
            .and_then(|i| sections.get(i))
            .map(|x| x.0.clone());
        let started = if do_search && !self.search.trim().is_empty() {
            plex_ctx(s, server_id).map(|(api, base, token)| {
                let q = self.search.clone();
                rt::task(ctx, async move {
                    api.channel_search(&base, &token, &q, section_key.as_deref())
                        .await
                        .map_err(|e| format!("Search failed: {e}"))
                })
            })
        } else if let Some(show) = seasons_of {
            plex_ctx(s, server_id).map(|(api, base, token)| {
                rt::task(ctx, async move {
                    api.channel_seasons(&base, &token, &show.rating_key, &show.title)
                        .await
                        .map_err(|e| format!("Couldn't load seasons: {e}"))
                })
            })
        } else if list_collections {
            let keys: Vec<String> = match section_key {
                Some(k) => vec![k],
                None => sections.iter().map(|x| x.0.clone()).collect(),
            };
            plex_ctx(s, server_id).map(|(api, base, token)| {
                rt::task(ctx, async move {
                    api.channel_collections(&base, &token, &keys)
                        .await
                        .map_err(|e| format!("Couldn't load collections: {e}"))
                })
            })
        } else if list_playlists {
            plex_ctx(s, server_id).map(|(api, base, token)| {
                rt::task(ctx, async move {
                    api.channel_playlists(&base, &token)
                        .await
                        .map_err(|e| format!("Couldn't load playlists: {e}"))
                })
            })
        } else {
            None
        };
        if let Some(task) = started {
            self.results_task = task;
            self.results_note.clear();
        }
    }
}

/// A coral notice line (the sync server's refusals, in plain words).
fn notice(ui: &mut egui::Ui, msg: &str) {
    egui::Frame::new()
        .fill(theme::CORAL.gamma_multiply(0.10))
        .stroke(egui::Stroke::new(1.0, theme::CORAL.gamma_multiply(0.6)))
        .corner_radius(theme::RADIUS)
        .inner_margin(egui::Margin::symmetric(14, 10))
        .show(ui, |ui| {
            ui.horizontal(|ui| {
                ui.label(text::icon(icons::ALERT, 16.0).color(theme::CORAL));
                ui.add(
                    egui::Label::new(RichText::new(msg).font(theme::body()).color(theme::TEXT))
                        .wrap(),
                );
            });
        });
}

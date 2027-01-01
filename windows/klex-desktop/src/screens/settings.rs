//! Settings: categories on the left, the selected category's titled cards on the right, a search
//! field that filters rows across categories. Every row is a label, a one-line description and
//! its control (toggle, segmented control or dropdown) right-aligned. Every 1.0.0 setting keeps
//! its `settings.json` key and meaning; `ROWS` lists which keys each row shows, and a test checks
//! that every key is shown somewhere or named in `NO_UI`.

use egui::{RichText, Ui, vec2};
use klex_core::downloads as dl;
use klex_core::settings::{self, Settings};
use klex_core::sync as ks;

use crate::app::{Session, SettingsAction};
use crate::theme;
use crate::ui::feedback::{self, ModalResult};
use crate::ui::inputs::{self, Tone};
use crate::ui::{buttons, focus, icons, layout, motion, text};

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Cat {
    Account,
    Playback,
    SubsAudio,
    Downloads,
    WatchParty,
    Services,
    Appearance,
    Updates,
    About,
}

pub const CATS: [(Cat, &str, &str); 9] = [
    (Cat::Account, icons::USER, "Account & sources"),
    (Cat::Playback, icons::PLAY_CIRCLE, "Playback"),
    (Cat::SubsAudio, icons::CAPTIONS, "Subtitles & audio"),
    (Cat::Downloads, icons::DOWNLOAD, "Downloads"),
    (Cat::WatchParty, icons::USERS, "Watch party"),
    (Cat::Services, icons::LINK, "Connected services"),
    (Cat::Appearance, icons::PALETTE, "Appearance"),
    (Cat::Updates, icons::UPDATE, "Updates"),
    (Cat::About, icons::INFO, "About"),
];

/// One settings row: where it lives, what it says, which `settings.json` keys it shows.
pub struct RowDef {
    pub id: &'static str,
    pub cat: Cat,
    /// The card it sits in.
    pub group: &'static str,
    pub title: &'static str,
    pub desc: &'static str,
    pub keys: &'static [&'static str],
}

macro_rules! row {
    ($id:literal, $cat:ident, $group:literal, $title:literal, $desc:literal, [$($k:literal),*]) => {
        RowDef { id: $id, cat: Cat::$cat, group: $group, title: $title, desc: $desc, keys: &[$($k),*] }
    };
}

pub const ROWS: &[RowDef] = &[
    row!(
        "sources",
        Account,
        "Sources",
        "Signed-in servers",
        "Plex, Jellyfin and Emby servers you're signed in to",
        ["sources"]
    ),
    row!(
        "add_source",
        Account,
        "Sources",
        "Add a source",
        "Sign in to another Plex, Jellyfin or Emby server",
        []
    ),
    row!(
        "merge",
        Account,
        "Libraries",
        "Merge libraries",
        "One Home, Movies and TV Shows for every source",
        ["mergeLibraries"]
    ),
    row!(
        "preferred",
        Account,
        "Libraries",
        "Preferred source",
        "Which copy plays when a title is on several sources",
        ["preferredSources"]
    ),
    row!(
        "plex_server",
        Account,
        "Plex user",
        "Plex server",
        "The Plex server you watch from (when your account has several)",
        ["lastServerId"]
    ),
    row!(
        "plex_user",
        Account,
        "Plex user",
        "Who's watching",
        "The Plex Home user signed in on this PC",
        ["homeUserTitle", "homeUserId"]
    ),
    row!(
        "secure",
        Account,
        "Server connection",
        "Secure connections only",
        "Reach Plex servers over https only",
        ["secureConnectionsOnly"]
    ),
    row!(
        "endpoints",
        Account,
        "Server connection",
        "Connection",
        "Automatic, or pin one address per Plex server",
        ["serverEndpoints"]
    ),
    row!(
        "sign_out_all",
        Account,
        "Account",
        "Sign out of everything",
        "Removes every source and its sign-in from this PC",
        []
    ),
    row!(
        "quality",
        Playback,
        "Video",
        "Quality",
        "Original plays the file as it is; lower tiers convert it",
        ["qualityId"]
    ),
    row!(
        "direct",
        Playback,
        "Video",
        "Allow direct play",
        "Play files as they are when this PC can",
        ["allowDirectPlay"]
    ),
    row!(
        "hdr",
        Playback,
        "Video",
        "HDR",
        "Off converts HDR titles to SDR",
        ["hdrEnabled"]
    ),
    row!(
        "output",
        Playback,
        "Video",
        "Video output",
        "HDR-capable output is experimental (Windows)",
        ["hdrVideoOutput"]
    ),
    row!(
        "buffer",
        Playback,
        "Video",
        "Large buffer",
        "Buffer further ahead (more memory)",
        ["largePlaybackBuffer"]
    ),
    row!(
        "fit",
        Playback,
        "Video",
        "Picture fit",
        "Fit keeps the whole picture; Zoom fills the screen, trimming the edges",
        ["pictureFit"]
    ),
    row!(
        "night",
        Playback,
        "Video",
        "Night mode",
        "Dims the picture",
        ["nightDimPercent"]
    ),
    row!(
        "resume",
        Playback,
        "Behaviour",
        "Partly watched",
        "Default: Continue Watching resumes, episodes ask",
        ["resumeMode"]
    ),
    row!(
        "autonext",
        Playback,
        "Behaviour",
        "Play next episode",
        "Roll into the next episode when one ends",
        ["autoPlayNext"]
    ),
    row!(
        "skip_intro",
        Playback,
        "Behaviour",
        "Skip intros",
        "Skip intros by themselves (5 s countdown)",
        ["autoSkipIntro"]
    ),
    row!(
        "skip_credits",
        Playback,
        "Behaviour",
        "Skip credits",
        "Skip credits by themselves (5 s countdown)",
        ["autoSkipCredits"]
    ),
    row!(
        "skip_back",
        Playback,
        "Controls",
        "Skip back",
        "What ← and J skip",
        ["skipBackSec"]
    ),
    row!(
        "skip_fwd",
        Playback,
        "Controls",
        "Skip forward",
        "What → and L skip",
        ["skipForwardSec"]
    ),
    row!(
        "hide",
        Playback,
        "Controls",
        "Hide controls after",
        "Without mouse or keyboard while playing",
        ["controlsHideSec"]
    ),
    row!(
        "subs_on",
        SubsAudio,
        "Subtitles",
        "Subtitles on",
        "Start titles with subtitles",
        ["subtitlesOn"]
    ),
    row!(
        "sub_lang",
        SubsAudio,
        "Subtitles",
        "Subtitle language",
        "Tried first when a title starts",
        ["subtitleLanguage"]
    ),
    row!(
        "sub_size",
        SubsAudio,
        "Subtitles",
        "Subtitle size",
        "",
        ["subtitleSize"]
    ),
    row!(
        "sub_style",
        SubsAudio,
        "Subtitles",
        "Subtitle style",
        "",
        ["subtitleStyle"]
    ),
    row!(
        "sub_color",
        SubsAudio,
        "Subtitles",
        "Subtitle colour",
        "",
        ["subtitleColor"]
    ),
    row!(
        "audio_lang",
        SubsAudio,
        "Audio",
        "Audio language",
        "Tried first when a title starts",
        ["audioLanguage"]
    ),
    row!(
        "passthrough",
        SubsAudio,
        "Audio",
        "Audio passthrough",
        "Bitstream Dolby / DTS to a receiver",
        ["audioPassthrough"]
    ),
    row!(
        "volume_boost",
        SubsAudio,
        "Audio",
        "Volume boost",
        "Start louder than 100 % (quiet titles)",
        ["volumeBoostDb"]
    ),
    row!(
        "vocal",
        SubsAudio,
        "Audio",
        "Vocal boost",
        "Clearer dialogue",
        ["vocalBoost"]
    ),
    row!(
        "downmix",
        SubsAudio,
        "Audio",
        "Stereo downmix",
        "Fold surround into two speakers",
        ["stereoDownmix"]
    ),
    row!(
        "audio_delay",
        SubsAudio,
        "Audio",
        "Audio sync",
        "Default delay for every title",
        ["defaultAudioDelayMs"]
    ),
    row!(
        "limit",
        Downloads,
        "Downloads",
        "Storage limit",
        "The most downloads may take",
        ["downloadLimitGb"]
    ),
    row!(
        "parallel",
        Downloads,
        "Downloads",
        "Downloads at once",
        "",
        ["downloadParallel"]
    ),
    row!(
        "folder",
        Downloads,
        "Downloads",
        "Folder",
        "Where new downloads go (after a restart)",
        ["downloadRoot"]
    ),
    row!(
        "total",
        Downloads,
        "Downloads",
        "Downloaded to date",
        "Everything this PC has downloaded",
        ["downloadedBytesTotal"]
    ),
    row!(
        "sync_server",
        WatchParty,
        "Watch party",
        "Sync server",
        "Leave it empty to turn watch parties off",
        ["syncServerUrl"]
    ),
    row!(
        "room_name",
        WatchParty,
        "Watch party",
        "Your name in rooms",
        "What other viewers see",
        ["roomName"]
    ),
    row!(
        "room_timeline",
        WatchParty,
        "Watch party",
        "Room on the timeline",
        "Show other viewers on the player's time bar",
        ["showRoomTimeline"]
    ),
    row!(
        "seerr",
        Services,
        "Connected services",
        "Seerr (Discover)",
        "Requests and trending titles",
        ["seerrUrl", "seerrAuth", "seerrLinkedAs"]
    ),
    row!(
        "tautulli",
        Services,
        "Connected services",
        "Tautulli (Activity)",
        "Who's watching on your Plex server",
        ["tautulliUrl", "tautulliMode", "tautulliLinkedAs"]
    ),
    row!(
        "reduce_motion",
        Appearance,
        "Motion",
        "Reduce motion",
        "No slides or scaling; short fades only",
        ["reduceMotion"]
    ),
    row!(
        "sidebar",
        Appearance,
        "Layout",
        "Sidebar",
        "Automatic: expanded in windows 1280 pt or wider",
        ["sidebarMode"]
    ),
    row!(
        "card_size",
        Appearance,
        "Layout",
        "Card size",
        "Library posters (each library can change it)",
        ["cardSize"]
    ),
    row!(
        "version",
        Updates,
        "Updates",
        "Installed version",
        "Klex for Windows",
        []
    ),
    row!(
        "auto_update",
        Updates,
        "Updates",
        "Check for updates automatically",
        "Once a day; never during playback or in a room",
        ["autoUpdateCheck"]
    ),
    row!(
        "check",
        Updates,
        "Updates",
        "Check now",
        "Looks for a new version",
        []
    ),
    row!(
        "update_state",
        Updates,
        "Updates",
        "Update channel",
        "Signed releases from klex.kruxsys.com",
        ["lastUpdateCheckMs", "skippedUpdateVersion"]
    ),
    row!(
        "about",
        About,
        "Klex",
        "Klex for Windows",
        "A Plex, Jellyfin and Emby player by KruxSYS",
        []
    ),
    row!(
        "folders",
        About,
        "Folders",
        "Folders",
        "Settings, data, downloads and cache",
        []
    ),
    row!(
        "licences",
        About,
        "Licences",
        "Licences",
        "Open-source parts inside Klex",
        []
    ),
    row!(
        "shortcuts",
        About,
        "Keyboard",
        "Keyboard shortcuts",
        "In the player",
        []
    ),
    row!(
        "clear_cache",
        About,
        "Maintenance",
        "Clear cache",
        "Artwork and temporary files (downloads stay)",
        []
    ),
    row!(
        "reset",
        About,
        "Maintenance",
        "Reset viewer settings",
        "Playback, subtitle and audio choices back to defaults",
        []
    ),
];

/// `settings.json` keys with no row, and why (as in 1.0.0, or shown elsewhere).
pub const NO_UI: &[&str] = &[
    "clientIdentifier",     // device id
    "updateFromVersion",    // "Klex updated to …" on the next start
    "menuHintsLeft",        // state
    "libraryCardSizes",     // the Library toolbar's Size
    "subtitleDelayMs",      // per title, from the player
    "audioDelayMs",         // per title, from the player
    "showTracks",           // per show, from the player
    "showRemainingTime",    // the player's time toggle
    "imageCacheMb",         // unused on Windows (as 1.0.0)
    "allowScreensaver",     // unused on Windows (as 1.0.0)
    "showRoomChat",         // unused on Windows (as 1.0.0)
    "showStreamInfo",       // unused on Windows (as 1.0.0)
    "downloadMeteredPause", // engine hold, no UI (as 1.0.0)
];

/// ISO 639-2 codes (Plex `languageCode`) for the language dropdowns.
pub const LANGUAGES: &[(&str, &str)] = &[
    ("eng", "English"),
    ("spa", "Spanish"),
    ("fre", "French"),
    ("ger", "German"),
    ("ita", "Italian"),
    ("por", "Portuguese"),
    ("dut", "Dutch"),
    ("swe", "Swedish"),
    ("nor", "Norwegian"),
    ("dan", "Danish"),
    ("fin", "Finnish"),
    ("pol", "Polish"),
    ("cze", "Czech"),
    ("hun", "Hungarian"),
    ("rum", "Romanian"),
    ("gre", "Greek"),
    ("tur", "Turkish"),
    ("rus", "Russian"),
    ("ukr", "Ukrainian"),
    ("ara", "Arabic"),
    ("heb", "Hebrew"),
    ("hin", "Hindi"),
    ("jpn", "Japanese"),
    ("kor", "Korean"),
    ("chi", "Chinese"),
    ("tha", "Thai"),
    ("vie", "Vietnamese"),
    ("ind", "Indonesian"),
    ("may", "Malay"),
    ("fil", "Filipino"),
    ("cat", "Catalan"),
    ("bul", "Bulgarian"),
    ("hrv", "Croatian"),
    ("srp", "Serbian"),
    ("slv", "Slovenian"),
    ("ice", "Icelandic"),
];

/// The language dropdown's options for a stored value: "Not set", the list, and the stored value
/// as "<value> (custom)" when it isn't in the list (it is kept as it is). Returns the options and
/// the selected index.
pub fn language_options(stored: Option<&str>) -> (Vec<String>, Vec<Option<String>>, usize) {
    let mut labels = vec!["Not set".to_string()];
    let mut values: Vec<Option<String>> = vec![None];
    for (code, name) in LANGUAGES {
        labels.push(format!("{name} ({code})"));
        values.push(Some(code.to_string()));
    }
    let sel = match stored {
        None => 0,
        Some(v) => match LANGUAGES
            .iter()
            .position(|(c, n)| c.eq_ignore_ascii_case(v) || n.eq_ignore_ascii_case(v))
        {
            Some(i) => i + 1,
            None => {
                labels.push(format!("{v} (custom)"));
                values.push(Some(v.to_string()));
                labels.len() - 1
            }
        },
    };
    (labels, values, sel)
}

/// Rows matching a search (title, description, group, category name), case-insensitive.
pub fn matching(query: &str) -> Vec<&'static RowDef> {
    let q = query.trim().to_lowercase();
    ROWS.iter()
        .filter(|r| {
            if q.is_empty() {
                return true;
            }
            let cat = CATS
                .iter()
                .find(|c| c.0 == r.cat)
                .map(|c| c.2)
                .unwrap_or("");
            [r.title, r.desc, r.group, cat]
                .iter()
                .any(|t| t.to_lowercase().contains(&q))
        })
        .collect()
}

type Getter = fn(&Settings) -> bool;
type Setter = fn(&mut Settings, bool);

pub struct SettingsState {
    pub cat: Cat,
    pub query: String,
    /// "Other…" language being typed: (row id, text).
    lang_other: Option<(&'static str, String)>,
    confirm: Option<&'static str>,
}

impl Default for SettingsState {
    fn default() -> Self {
        SettingsState {
            cat: Cat::Account,
            query: String::new(),
            lang_other: None,
            confirm: None,
        }
    }
}

pub fn settings_ui(
    ui: &mut Ui,
    s: &Session,
    form: &mut (String, String),
    dl_folder: &mut String,
    update_status: &str,
    state: &mut SettingsState,
) -> SettingsAction {
    let mut action = SettingsAction::None;
    let full = ui.max_rect();
    let compact = full.width() < 900.0;
    // Header: title + search.
    egui::Sides::new().show(
        ui,
        |ui| {
            ui.vertical(|ui| {
                ui.label(text::label("Preferences"));
                ui.label(text::title("Settings"));
            });
        },
        |ui| {
            ui.horizontal(|ui| {
                let r = inputs::text_field(
                    ui,
                    &mut state.query,
                    "Search settings",
                    if compact { 200.0 } else { 280.0 },
                );
                if !state.query.is_empty()
                    && buttons::icon_button(ui, icons::CLOSE, "Clear the search").clicked()
                {
                    state.query.clear();
                }
                let _ = r;
                ui.label(text::icon(icons::SEARCH, 16.0).color(theme::MUTED));
            });
        },
    );
    ui.add_space(theme::SP_4);
    layout::hairline(ui);
    ui.add_space(theme::SP_3);
    // Only rows that show: Watch party goes without a Plex source.
    let hits: Vec<&'static RowDef> = matching(&state.query)
        .into_iter()
        .filter(|r| row_visible(r.id, s))
        .collect();
    let searching = !state.query.trim().is_empty();
    let nav_w = if compact { 52.0 } else { 220.0 };
    ui.horizontal_top(|ui| {
        // Categories.
        ui.vertical(|ui| {
            ui.set_width(nav_w);
            ui.spacing_mut().item_spacing.y = 2.0;
            for (cat, icon, name) in CATS {
                let n = hits.iter().filter(|r| r.cat == cat).count();
                let empty = if searching {
                    n == 0
                } else {
                    !ROWS.iter().any(|r| r.cat == cat && row_visible(r.id, s))
                };
                if empty {
                    continue;
                }
                if cat_row(
                    ui,
                    icon,
                    name,
                    !searching && state.cat == cat,
                    if searching { Some(n) } else { None },
                    compact,
                )
                .clicked()
                {
                    state.cat = cat;
                    state.query.clear();
                }
            }
        });
        ui.add_space(theme::SP_5);
        let rows_w = ui.available_width().min(860.0);
        // Rows.
        egui::ScrollArea::vertical()
            .id_salt("settings-rows")
            .auto_shrink([false, false])
            .show(ui, |ui| {
                ui.vertical(|ui| {
                    ui.set_width(rows_w - 14.0);
                    let rows: Vec<&RowDef> = if searching {
                        hits.clone()
                    } else {
                        ROWS.iter().filter(|r| r.cat == state.cat).collect()
                    };
                    if rows.is_empty() {
                        feedback::state_view(
                            ui,
                            feedback::StateKind::Empty,
                            "No settings match",
                            "Try another word.",
                            None,
                        );
                    }
                    if !searching && let Some((_, _, name)) = CATS.iter().find(|c| c.0 == state.cat)
                    {
                        ui.label(text::section(name));
                        ui.add_space(theme::SP_3);
                    }
                    // Every card the same width, whatever one row asks for.
                    let card_w = (ui.available_width() - 40.0 - 2.0).max(100.0);
                    let mut i = 0;
                    let mut idx = 0;
                    while i < rows.len() {
                        let (cat, group) = (rows[i].cat, rows[i].group);
                        let mut j = i;
                        while j < rows.len() && rows[j].cat == cat && rows[j].group == group {
                            j += 1;
                        }
                        let visible: Vec<&RowDef> = rows[i..j]
                            .iter()
                            .copied()
                            .filter(|r| row_visible(r.id, s))
                            .collect();
                        if !visible.is_empty() {
                            idx += 1;
                            let label = if searching {
                                format!(
                                    "{} · {group}",
                                    CATS.iter().find(|c| c.0 == cat).map(|c| c.2).unwrap_or("")
                                )
                            } else {
                                group.to_string()
                            };
                            layout::section_header(ui, Some(&format!("{idx:02}")), &label);
                            layout::card_frame().show(ui, |ui| {
                                ui.set_width(card_w);
                                for (k, r) in visible.iter().enumerate() {
                                    let a = row_ui(
                                        ui,
                                        k == 0,
                                        r,
                                        s,
                                        form,
                                        dl_folder,
                                        update_status,
                                        state,
                                    );
                                    if !matches!(a, SettingsAction::None) {
                                        action = a;
                                    }
                                }
                            });
                            ui.add_space(theme::SP_5);
                        }
                        i = j;
                    }
                });
            });
    });
    // Confirmations.
    if let Some(what) = state.confirm {
        let (title, body, ok) = match what {
            "reset" => (
                "Reset viewer settings?",
                "Playback, subtitle and audio choices go back to their defaults. Sign-ins, sources and connections stay.",
                "Reset",
            ),
            _ => (
                "Sign out of everything?",
                "Every source and its sign-in is removed from this PC. Downloads stay on disk.",
                "Sign out",
            ),
        };
        match feedback::modal(
            ui.ctx(),
            "klex-settings-confirm",
            "Settings",
            title,
            |ui| {
                ui.add(egui::Label::new(text::body(body)).wrap());
            },
            &[ok, "Cancel"],
        ) {
            ModalResult::Button(0) => {
                action = if what == "reset" {
                    SettingsAction::ResetViewer
                } else {
                    SettingsAction::SignOutAll
                };
                state.confirm = None;
            }
            ModalResult::Button(_) | ModalResult::Dismissed => state.confirm = None,
            ModalResult::None => {}
        }
    }
    action
}

fn cat_row(
    ui: &mut Ui,
    icon: &str,
    name: &str,
    selected: bool,
    count: Option<usize>,
    compact: bool,
) -> egui::Response {
    let (rect, resp) =
        ui.allocate_exact_size(vec2(ui.available_width(), 40.0), egui::Sense::click());
    let st = focus::State::of(ui, &resp);
    let lit = motion::fade(ui.ctx(), resp.id.with("lit"), st.lit(), theme::FAST);
    let on = motion::fade(ui.ctx(), resp.id.with("on"), selected, theme::FAST);
    let p = ui.painter();
    p.rect_filled(
        rect,
        theme::RADIUS,
        theme::mix(theme::white_alpha(0.06 * lit), theme::SURFACE_RAISED, on),
    );
    if on > 0.01 {
        p.rect_filled(
            egui::Rect::from_min_size(rect.min, vec2(2.0, rect.height())),
            0.0,
            theme::ACCENT.gamma_multiply(on),
        );
    }
    let fg = theme::mix(
        theme::mix(theme::TEXT_SECONDARY, theme::TEXT, lit),
        theme::ACCENT,
        on,
    );
    p.text(
        egui::pos2(rect.min.x + 24.0, rect.center().y),
        egui::Align2::CENTER_CENTER,
        icon,
        theme::icon(17.0),
        fg,
    );
    if !compact {
        p.text(
            egui::pos2(rect.min.x + 46.0, rect.center().y),
            egui::Align2::LEFT_CENTER,
            name,
            theme::strong_sized(14.0),
            fg,
        );
        if let Some(n) = count {
            let pp = p.clone();
            inputs::paint_badge(
                ui,
                &pp,
                egui::pos2(rect.max.x - 10.0, rect.center().y),
                egui::Align2::RIGHT_CENTER,
                &n.to_string(),
                Tone::Outline,
            );
        }
    }
    focus::ring(ui, st, rect);
    let resp = resp.on_hover_cursor(egui::CursorIcon::PointingHand);
    if compact {
        resp.on_hover_text(name)
    } else {
        resp
    }
}

/// Rows that only make sense with some sources (as 1.0.0 showed them).
fn row_visible(id: &str, s: &Session) -> bool {
    let plex_source = s.settings.sources.iter().any(|x| x.is_plex());
    let plex_server = s.servers.iter().any(|(x, _)| x.is_plex());
    match id {
        "merge" | "preferred" => s.servers.len() > 1,
        "plex_user" | "sync_server" | "room_name" | "room_timeline" => plex_source,
        "secure" | "endpoints" => plex_server,
        "output" => cfg!(windows) || cfg!(debug_assertions),
        _ => true,
    }
}

#[allow(clippy::too_many_arguments)]
fn row_ui(
    ui: &mut Ui,
    first: bool,
    r: &RowDef,
    s: &Session,
    form: &mut (String, String),
    dl_folder: &mut String,
    update_status: &str,
    state: &mut SettingsState,
) -> SettingsAction {
    use klex_core::playback::quality;
    let st = &s.settings;
    let mut action = SettingsAction::None;
    let edit = |f: &dyn Fn(&mut Settings)| {
        let mut n = st.clone();
        f(&mut n);
        SettingsAction::Apply(Box::new(n))
    };
    let edit_toast = |f: &dyn Fn(&mut Settings), t: &str| {
        let mut n = st.clone();
        f(&mut n);
        SettingsAction::ApplyToast(Box::new(n), t.to_string())
    };
    let w = 220.0;
    match r.id {
        "sources" => {
            layout::setting_row(ui, first, r.title, r.desc, |_| {});
            for src in &st.sources {
                let loaded = s
                    .servers
                    .iter()
                    .any(|(x, _)| x.client_identifier == src.id || (src.is_plex() && x.is_plex()));
                let name = if src.is_plex() {
                    s.servers
                        .iter()
                        .find(|(x, _)| x.is_plex())
                        .map(|(x, _)| x.name.clone())
                        .unwrap_or_else(|| "Plex".into())
                } else {
                    src.server_name.clone()
                };
                let mut desc = String::new();
                if !src.user_name.is_empty() {
                    desc = src.user_name.clone();
                }
                desc = format!(
                    "{desc}{}{}",
                    if desc.is_empty() { "" } else { " · " },
                    if loaded { "connected" } else { "not reachable" }
                );
                ui.horizontal(|ui| {
                    ui.add_space(theme::SP_2);
                    inputs::badge(
                        ui,
                        src.tag(),
                        if src.is_plex() {
                            Tone::Amber
                        } else if src.tag() == "EMBY" {
                            Tone::Green
                        } else {
                            Tone::Blue
                        },
                    );
                    ui.label(text::strong(&name));
                    ui.label(RichText::new(desc).font(theme::meta()).color(if loaded {
                        theme::MUTED
                    } else {
                        theme::CORAL
                    }));
                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        if buttons::Btn::new(
                            buttons::Kind::Danger,
                            Some(icons::LOG_OUT),
                            "Sign out",
                        )
                        .small()
                        .show(ui)
                        .clicked()
                        {
                            action = SettingsAction::Remove(src.id.clone());
                        }
                    });
                });
                ui.add_space(theme::SP_1);
            }
        }
        "add_source" => {
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                ui.horizontal(|ui| {
                    if buttons::Btn::new(buttons::Kind::Secondary, Some(icons::PLUS), "Emby")
                        .small()
                        .show(ui)
                        .clicked()
                    {
                        action = SettingsAction::Add(klex_core::mb::MbDialect::Emby);
                    }
                    if buttons::Btn::new(buttons::Kind::Secondary, Some(icons::PLUS), "Jellyfin")
                        .small()
                        .show(ui)
                        .clicked()
                    {
                        action = SettingsAction::Add(klex_core::mb::MbDialect::Jellyfin);
                    }
                    if !st.sources.iter().any(|x| x.is_plex())
                        && buttons::Btn::new(buttons::Kind::Secondary, Some(icons::PLUS), "Plex")
                            .small()
                            .show(ui)
                            .clicked()
                    {
                        action = SettingsAction::AddPlex;
                    }
                });
            });
        }
        "merge" => {
            let mut on = st.merge_libraries.unwrap_or(true);
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                if inputs::toggle(ui, &mut on).changed() {
                    action = SettingsAction::Merge(on);
                }
            });
        }
        "preferred" => {
            let mut labels = vec!["Best quality".to_string()];
            let mut ids = vec![None];
            for (srv, _) in &s.servers {
                labels.push(srv.name.clone());
                ids.push(Some(klex_core::merge::source_id_of(Some(
                    &srv.client_identifier,
                ))));
            }
            let cur = st
                .preferred_sources
                .first()
                .and_then(|p| ids.iter().position(|i| i.as_ref() == Some(p)))
                .unwrap_or(0);
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                if let Some(i) = inputs::select(ui, "set-preferred", &labels, Some(cur), "", w) {
                    action = SettingsAction::Prefer(ids[i].clone().into_iter().collect());
                }
            });
        }
        "plex_user" => {
            let who = st
                .home_user_title
                .clone()
                .unwrap_or_else(|| "Account owner".into());
            layout::setting_row(ui, first, r.title, &format!("{} · {who}", r.desc), |ui| {
                if buttons::Btn::new(buttons::Kind::Secondary, Some(icons::SWITCH), "Switch user")
                    .small()
                    .show(ui)
                    .clicked()
                {
                    action = SettingsAction::SwitchUser;
                }
            });
        }
        "plex_server" => {
            let current = s
                .servers
                .iter()
                .find(|(x, _)| x.is_plex())
                .map(|(x, _)| x.client_identifier.clone());
            let labels: Vec<String> = s
                .plex_choices
                .iter()
                .map(|x| {
                    if x.owned {
                        x.name.clone()
                    } else {
                        format!("{} (shared)", x.name)
                    }
                })
                .collect();
            let cur = s
                .plex_choices
                .iter()
                .position(|x| Some(&x.client_identifier) == current.as_ref());
            let desc = match labels.len() {
                0 => "Not signed in to Plex".to_string(),
                1 => format!("{} · the only server on this account", labels[0]),
                _ => r.desc.to_string(),
            };
            layout::setting_row(ui, first, r.title, &desc, |ui| {
                if labels.len() > 1
                    && let Some(i) =
                        inputs::select(ui, "set-plex-server", &labels, cur, "Plex server", w)
                    && Some(i) != cur
                {
                    action =
                        SettingsAction::PlexServer(s.plex_choices[i].client_identifier.clone());
                }
            });
        }
        "secure" => {
            let mut on = st.secure_connections_only;
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                if inputs::toggle(ui, &mut on).changed() {
                    action = SettingsAction::SecureOnly(on);
                }
            });
        }
        "endpoints" => {
            for (k, (srv, _)) in s.servers.iter().filter(|(x, _)| x.is_plex()).enumerate() {
                let pinned = st.server_endpoints.get(&srv.client_identifier);
                let allowed = klex_core::plex::connections::allowed(
                    &srv.connections,
                    st.secure_connections_only,
                );
                let mut labels = vec!["Automatic".to_string()];
                labels.extend(allowed.iter().map(klex_core::plex::connections::label));
                let cur = pinned
                    .and_then(|p| allowed.iter().position(|c| &c.uri == p).map(|i| i + 1))
                    .unwrap_or(0);
                let desc = format!("{} · now {}", srv.name, srv.base_url);
                layout::setting_row(ui, first && k == 0, r.title, &desc, |ui| {
                    if let Some(i) = inputs::select(
                        ui,
                        ("set-endpoint", &srv.client_identifier),
                        &labels,
                        Some(cur),
                        "",
                        w,
                    ) {
                        action = SettingsAction::Endpoint(
                            srv.client_identifier.clone(),
                            (i > 0).then(|| allowed[i - 1].uri.clone()),
                        );
                    }
                });
            }
        }
        "sign_out_all" => {
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                if buttons::Btn::new(buttons::Kind::Danger, Some(icons::LOG_OUT), "Sign out")
                    .small()
                    .show(ui)
                    .clicked()
                {
                    state.confirm = Some("sign_out");
                }
            });
        }
        "quality" => {
            let labels: Vec<String> = quality::TIERS.iter().map(|q| q.label.to_string()).collect();
            let cur = quality::TIERS.iter().position(|q| q.id == st.quality_id);
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                if let Some(i) = inputs::select(ui, "set-quality", &labels, cur, "Auto", w) {
                    let id = quality::TIERS[i].id.to_string();
                    action = edit(&move |n| n.quality_id = id.clone());
                }
            });
        }
        "resume" => {
            let opts = [
                (settings::resume_mode::DEFAULT, "Default"),
                (settings::resume_mode::ASK, "Ask"),
                (settings::resume_mode::RESUME, "Resume"),
                (settings::resume_mode::START, "From start"),
            ];
            let mut idx = opts.iter().position(|o| o.0 == st.resume_mode).unwrap_or(0);
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                let o: Vec<(usize, &str)> =
                    opts.iter().enumerate().map(|(i, x)| (i, x.1)).collect();
                if inputs::segmented(ui, &mut idx, &o).changed() {
                    let v = opts[idx].0.to_string();
                    action = edit(&move |n| n.resume_mode = v.clone());
                }
            });
        }
        "skip_back" | "skip_fwd" => {
            let back = r.id == "skip_back";
            let mut v = if back {
                st.skip_back_sec
            } else {
                st.skip_forward_sec
            };
            let opts: Vec<(i32, String)> = if back {
                [5, 10, 15, 30]
            } else {
                [10, 15, 30, 60]
            }
            .iter()
            .map(|x| (*x, format!("{x}s")))
            .collect();
            let o: Vec<(i32, &str)> = opts.iter().map(|(x, l)| (*x, l.as_str())).collect();
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                if inputs::segmented(ui, &mut v, &o).changed() {
                    action = edit(&move |n| {
                        if back {
                            n.skip_back_sec = v
                        } else {
                            n.skip_forward_sec = v
                        }
                    });
                }
            });
        }
        "hide" => {
            let mut v = st.controls_hide_sec();
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                if inputs::segmented(ui, &mut v, &[(3, "3s"), (5, "5s"), (10, "10s")]).changed() {
                    action = edit(&move |n| n.controls_hide_sec = Some(v));
                }
            });
        }
        "output" => {
            let mut v = st.hdr_video_output;
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                if inputs::segmented(
                    ui,
                    &mut v,
                    &[(false, "Compatibility"), (true, "HDR-capable")],
                )
                .changed()
                {
                    action = edit_toast(
                        &move |n| n.hdr_video_output = v,
                        "Applies to the next video",
                    );
                }
            });
        }
        "fit" => {
            let mut v = st.picture_fit.clamp(0, 2);
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                if inputs::segmented(ui, &mut v, &crate::player::PICTURE_FITS).changed() {
                    action = edit(&move |n| n.picture_fit = v);
                }
            });
        }
        "night" => {
            let mut v = st.night_dim_percent;
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                if inputs::segmented(
                    ui,
                    &mut v,
                    &[(0, "Off"), (30, "30%"), (50, "50%"), (70, "70%")],
                )
                .changed()
                {
                    action = edit(&move |n| n.night_dim_percent = v);
                }
            });
        }
        "sub_lang" | "audio_lang" => {
            let sub = r.id == "sub_lang";
            let stored = if sub {
                st.subtitle_language.clone()
            } else {
                st.audio_language.clone()
            };
            let (mut labels, mut values, sel) = language_options(stored.as_deref());
            labels.push("Other code…".into());
            values.push(None);
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                if let Some(i) = inputs::select(ui, ("set-lang", r.id), &labels, Some(sel), "", w) {
                    if i == labels.len() - 1 {
                        state.lang_other = Some((r.id, stored.clone().unwrap_or_default()));
                    } else {
                        let v = values[i].clone();
                        action = edit(&move |n| {
                            if sub {
                                n.subtitle_language = v.clone()
                            } else {
                                n.audio_language = v.clone()
                            }
                        });
                    }
                }
            });
            let mut other = state.lang_other.take();
            if let Some((id, t)) = other.as_mut()
                && *id == r.id
            {
                let mut saved = false;
                ui.horizontal(|ui| {
                    ui.label(text::meta(
                        "Language code (as your server names it, e.g. eng)",
                    ));
                    inputs::text_field(ui, t, "eng", 120.0);
                    if buttons::Btn::new(buttons::Kind::Primary, None, "Save")
                        .small()
                        .show(ui)
                        .clicked()
                    {
                        let v = t.trim().to_string();
                        let v = (!v.is_empty()).then_some(v);
                        action = edit_toast(
                            &move |n| {
                                if sub {
                                    n.subtitle_language = v.clone()
                                } else {
                                    n.audio_language = v.clone()
                                }
                            },
                            "Saved",
                        );
                        saved = true;
                    }
                });
                if saved {
                    other = None;
                }
            }
            if state.lang_other.is_none() {
                state.lang_other = other;
            }
        }
        "sub_size" => {
            let labels: Vec<String> = crate::player::SUBTITLE_SIZES
                .iter()
                .map(|(l, _)| l.to_string())
                .collect();
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                if let Some(i) = inputs::select(
                    ui,
                    "set-sub-size",
                    &labels,
                    Some(st.subtitle_size.clamp(0, 4) as usize),
                    "",
                    w,
                ) {
                    action = edit(&move |n| n.subtitle_size = i as i32);
                }
            });
        }
        "sub_style" | "sub_color" | "vocal" => {
            let (mut v, names): (i32, Vec<&str>) = match r.id {
                "sub_style" => (st.subtitle_style, crate::player::SUBTITLE_STYLES.to_vec()),
                "sub_color" => (
                    st.subtitle_color,
                    crate::player::SUBTITLE_COLORS.iter().map(|c| c.0).collect(),
                ),
                _ => (st.vocal_boost, crate::player::VOCAL.to_vec()),
            };
            let o: Vec<(i32, &str)> = names
                .iter()
                .enumerate()
                .map(|(i, l)| (i as i32, *l))
                .collect();
            let id = r.id;
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                if inputs::segmented(ui, &mut v, &o).changed() {
                    action = edit(&move |n| match id {
                        "sub_style" => n.subtitle_style = v,
                        "sub_color" => n.subtitle_color = v,
                        _ => n.vocal_boost = v,
                    });
                }
            });
        }
        "volume_boost" => {
            let mut v = st.volume_boost_db.clamp(0, 100);
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                let resp = inputs::slider(ui, &mut v, 0..=100, 5, "%", 160.0);
                if resp.changed() {
                    action = edit(&move |n| n.volume_boost_db = v);
                }
            });
        }
        "audio_delay" => {
            let mut v = st.default_audio_delay_ms;
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                if inputs::slider(ui, &mut v, -500..=500, 50, "ms", 160.0).changed() {
                    action = edit(&move |n| n.default_audio_delay_ms = v);
                }
            });
        }
        "limit" => {
            let labels: Vec<String> = dl::LIMIT_OPTIONS_GB
                .iter()
                .map(|g| dl::limit_label(*g))
                .collect();
            let cur = dl::LIMIT_OPTIONS_GB
                .iter()
                .position(|g| *g == st.download_limit_gb as i64);
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                if let Some(i) = inputs::select(ui, "set-dl-limit", &labels, cur, "", w) {
                    action = SettingsAction::DlLimit(dl::LIMIT_OPTIONS_GB[i]);
                }
            });
        }
        "parallel" => {
            let mut v = st.download_parallel;
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                if inputs::segmented(ui, &mut v, &[(1, "1"), (2, "2"), (3, "3")]).changed() {
                    action = SettingsAction::DlParallel(v);
                }
            });
        }
        "folder" => {
            layout::setting_row(ui, first, r.title, r.desc, |_| {});
            ui.horizontal(|ui| {
                let fw = (ui.available_width() - 220.0).max(200.0);
                inputs::text_field(ui, dl_folder, "Folder", fw);
                if buttons::Btn::new(buttons::Kind::Primary, None, "Save")
                    .small()
                    .show(ui)
                    .clicked()
                {
                    action = SettingsAction::DlFolder(dl_folder.clone());
                }
                if buttons::Btn::new(buttons::Kind::Ghost, Some(icons::FOLDER), "Open")
                    .small()
                    .show(ui)
                    .clicked()
                {
                    action = SettingsAction::OpenFolder(dl_folder.clone().into());
                }
            });
            ui.add_space(theme::SP_2);
        }
        "total" => {
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                ui.label(
                    RichText::new(dl::size(st.downloaded_bytes_total))
                        .font(egui::FontId::new(14.0, theme::family(theme::F_MONO_BOLD)))
                        .color(theme::TEXT),
                );
            });
        }
        "sync_server" | "room_name" => {
            let sync = r.id == "sync_server";
            layout::setting_row(ui, first, r.title, r.desc, |_| {});
            ui.horizontal(|ui| {
                let fw = (ui.available_width() - 220.0).max(200.0);
                if sync {
                    inputs::text_field(ui, &mut form.0, "wss://…", fw);
                } else {
                    inputs::text_field(ui, &mut form.1, &crate::app::device_name(), fw);
                }
                if buttons::Btn::new(buttons::Kind::Primary, None, "Save")
                    .small()
                    .show(ui)
                    .clicked()
                {
                    action = if sync {
                        SettingsAction::SyncServer(form.0.clone())
                    } else {
                        SettingsAction::RoomName(form.1.clone())
                    };
                }
                if sync
                    && buttons::Btn::new(buttons::Kind::Ghost, Some(icons::RESET), "Default")
                        .small()
                        .show(ui)
                        .clicked()
                {
                    action = SettingsAction::SyncServer(ks::errors::DEFAULT_SYNC_URL.into());
                }
            });
            ui.add_space(theme::SP_2);
        }
        "seerr" | "tautulli" => {
            let (id, linked, url): (&'static str, _, _) = if r.id == "seerr" {
                ("seerr", st.seerr_linked_as.clone(), st.seerr_url.clone())
            } else {
                (
                    "tautulli",
                    st.tautulli_linked_as.clone(),
                    st.tautulli_url.clone(),
                )
            };
            let desc = match (&linked, &url) {
                (Some(who), Some(u)) => format!("Linked as {who} · {u}"),
                _ => format!("{} · not linked", r.desc),
            };
            layout::setting_row(ui, first, r.title, &desc, |ui| {
                ui.horizontal(|ui| match (&linked, &url) {
                    (Some(_), Some(_)) => {
                        if buttons::Btn::new(buttons::Kind::Danger, None, "Unlink")
                            .small()
                            .show(ui)
                            .clicked()
                        {
                            action = SettingsAction::Unlink(id);
                        }
                        if buttons::Btn::new(buttons::Kind::Secondary, Some(icons::LINK), "Relink")
                            .small()
                            .show(ui)
                            .clicked()
                        {
                            action = SettingsAction::Relink(id);
                        }
                    }
                    _ => {
                        if buttons::Btn::new(buttons::Kind::Primary, Some(icons::LINK), "Link")
                            .small()
                            .show(ui)
                            .clicked()
                        {
                            action = SettingsAction::Relink(id);
                        }
                    }
                });
            });
        }
        "sidebar" => {
            let mut v = match st.sidebar_mode.as_str() {
                settings::sidebar_mode::EXPANDED => 1,
                settings::sidebar_mode::COLLAPSED => 2,
                _ => 0,
            };
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                if inputs::segmented(
                    ui,
                    &mut v,
                    &[(0, "Automatic"), (1, "Expanded"), (2, "Collapsed")],
                )
                .changed()
                {
                    let m = [
                        settings::sidebar_mode::AUTO,
                        settings::sidebar_mode::EXPANDED,
                        settings::sidebar_mode::COLLAPSED,
                    ][v];
                    action = edit(&move |n| n.sidebar_mode = m.into());
                }
            });
        }
        "card_size" => {
            let labels: Vec<String> = crate::widgets::CARD_LABELS
                .iter()
                .map(|l| l.to_string())
                .collect();
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                if let Some(i) = inputs::select(
                    ui,
                    "set-card-size",
                    &labels,
                    Some(st.card_size.clamp(0, 4) as usize),
                    "",
                    w,
                ) {
                    action = edit(&move |n| n.card_size = i as i32);
                }
            });
        }
        "version" | "about" => {
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                inputs::badge(ui, &format!("v{}", crate::update::VERSION), Tone::Accent);
            });
        }
        "check" => {
            let desc = if update_status.is_empty() {
                r.desc
            } else {
                update_status
            };
            layout::setting_row(ui, first, r.title, desc, |ui| {
                if buttons::Btn::new(buttons::Kind::Primary, Some(icons::REFRESH), "Check now")
                    .small()
                    .show(ui)
                    .clicked()
                {
                    action = SettingsAction::CheckUpdates;
                }
            });
        }
        "update_state" => {
            let feed = klex_core::update::feed_url()
                .map(|f| f.0)
                .unwrap_or_else(|| "none (this build has no updater)".into());
            let last = if st.last_update_check_ms > 0 {
                "checked before"
            } else {
                "never checked"
            };
            let desc = format!("{} · {last}", feed.replace("https://", ""));
            layout::setting_row(ui, first, r.title, &desc, |ui| {
                if let Some(v) = &st.skipped_update_version {
                    ui.horizontal(|ui| {
                        ui.label(text::meta(&format!("Skipped {v}")));
                        if buttons::Btn::new(buttons::Kind::Ghost, None, "Offer again")
                            .small()
                            .show(ui)
                            .clicked()
                        {
                            action = edit(&|n| n.skipped_update_version = None);
                        }
                    });
                } else {
                    inputs::badge(ui, "Stable", Tone::Outline);
                }
            });
        }
        "folders" => {
            layout::setting_row(ui, first, r.title, r.desc, |_| {});
            for (name, path) in [
                ("Settings", settings::config_dir()),
                ("Data", settings::data_dir()),
                ("Downloads", std::path::PathBuf::from(dl_folder.as_str())),
                ("Cache", settings::data_dir().join("cache")),
            ] {
                ui.horizontal(|ui| {
                    ui.add_sized(
                        [96.0, 28.0],
                        egui::Label::new(text::label_colored(name, theme::MUTED)),
                    );
                    ui.label(
                        RichText::new(path.display().to_string())
                            .font(egui::FontId::new(12.5, egui::FontFamily::Monospace))
                            .color(theme::TEXT_SECONDARY),
                    );
                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        if buttons::Btn::new(buttons::Kind::Ghost, Some(icons::FOLDER), "Open")
                            .small()
                            .show(ui)
                            .clicked()
                        {
                            action = SettingsAction::OpenFolder(path.clone());
                        }
                    });
                });
            }
            ui.add_space(theme::SP_2);
        }
        "licences" => {
            layout::setting_row(ui, first, r.title, r.desc, |_| {});
            for (what, lic) in [
                ("Inter (fonts)", "SIL Open Font License 1.1"),
                ("JetBrains Mono (fonts)", "SIL Open Font License 1.1"),
                ("Lucide (icons)", "ISC"),
                ("libmpv / FFmpeg", "GPL-2.0+ / LGPL (libmpv-2.dll)"),
                ("Rust crates", "see licenses/rust-crates.txt"),
                ("Klex", "MIT"),
            ] {
                ui.horizontal(|ui| {
                    ui.add_sized([220.0, 24.0], egui::Label::new(text::strong(what)));
                    ui.label(text::meta(lic));
                });
            }
            ui.label(text::meta(
                "The full texts are in the licenses folder next to klex.exe.",
            ));
            ui.add_space(theme::SP_2);
        }
        "shortcuts" => {
            layout::setting_row(ui, first, r.title, r.desc, |_| {});
            egui::Grid::new("settings-shortcuts")
                .num_columns(4)
                .spacing(vec2(16.0, 6.0))
                .show(ui, |ui| {
                    for (i, (k, what)) in crate::player::chrome::SHORTCUTS.iter().enumerate() {
                        ui.label(
                            RichText::new(*k)
                                .font(egui::FontId::new(12.0, theme::family(theme::F_MONO_BOLD)))
                                .color(theme::TEXT),
                        );
                        ui.label(text::meta(what));
                        if i % 2 == 1 {
                            ui.end_row();
                        }
                    }
                });
            ui.label(text::meta(
                "Anywhere: Ctrl+K or / searches · Alt+← or the mouse back button goes back.",
            ));
            ui.add_space(theme::SP_2);
        }
        "clear_cache" => {
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                if buttons::Btn::new(buttons::Kind::Secondary, Some(icons::TRASH), "Clear cache")
                    .small()
                    .show(ui)
                    .clicked()
                {
                    action = SettingsAction::ClearCache;
                }
            });
        }
        "reset" => {
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                if buttons::Btn::new(buttons::Kind::Danger, Some(icons::RESET), "Reset")
                    .small()
                    .show(ui)
                    .clicked()
                {
                    state.confirm = Some("reset");
                }
            });
        }
        // Plain booleans: a toggle.
        id => {
            let (get, set): (Getter, Setter) = match id {
                "direct" => (|s| s.allow_direct_play, |s, v| s.allow_direct_play = v),
                "hdr" => (|s| s.hdr_enabled, |s, v| s.hdr_enabled = v),
                "buffer" => (
                    |s| s.large_playback_buffer,
                    |s, v| s.large_playback_buffer = v,
                ),
                "autonext" => (|s| s.auto_play_next, |s, v| s.auto_play_next = v),
                "skip_intro" => (|s| s.auto_skip_intro, |s, v| s.auto_skip_intro = v),
                "skip_credits" => (|s| s.auto_skip_credits, |s, v| s.auto_skip_credits = v),
                "subs_on" => (|s| s.subtitles_on, |s, v| s.subtitles_on = v),
                "passthrough" => (|s| s.audio_passthrough, |s, v| s.audio_passthrough = v),
                "downmix" => (|s| s.stereo_downmix, |s, v| s.stereo_downmix = v),
                "room_timeline" => (|s| s.show_room_timeline, |s, v| s.show_room_timeline = v),
                "reduce_motion" => (|s| s.reduce_motion, |s, v| s.reduce_motion = v),
                "auto_update" => (|s| s.auto_update_check, |s, v| s.auto_update_check = v),
                _ => return action,
            };
            let mut v = get(st);
            layout::setting_row(ui, first, r.title, r.desc, |ui| {
                if inputs::toggle(ui, &mut v).changed() {
                    action = edit(&move |n| set(n, v));
                }
            });
        }
    }
    action
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Every `settings.json` key is shown by a row or named in `NO_UI`: no setting is dropped.
    #[test]
    fn every_settings_key_has_a_home() {
        let v = serde_json::to_value(Settings::default()).unwrap();
        let shown: std::collections::BTreeSet<&str> = ROWS
            .iter()
            .flat_map(|r| r.keys.iter().copied())
            .chain(NO_UI.iter().copied())
            .collect();
        for k in v.as_object().unwrap().keys() {
            assert!(
                shown.contains(k.as_str()),
                "settings key {k} has no row and isn't in NO_UI"
            );
        }
        for k in &shown {
            assert!(
                v.get(*k).is_some(),
                "{k} is listed but isn't a settings key"
            );
        }
    }

    #[test]
    fn every_1_0_0_key_has_a_home() {
        let old: serde_json::Value = serde_json::from_str(include_str!(
            "../../../klex-core/tests/fixtures/settings-1.0.0.json"
        ))
        .unwrap();
        let shown: Vec<&str> = ROWS
            .iter()
            .flat_map(|r| r.keys.iter().copied())
            .chain(NO_UI.iter().copied())
            .collect();
        for k in old.as_object().unwrap().keys() {
            assert!(shown.contains(&k.as_str()), "1.0.0 key {k} lost its home");
        }
    }

    #[test]
    fn language_dropdown_keeps_custom_values() {
        let (labels, values, sel) = language_options(Some("en"));
        assert_eq!(labels[sel], "en (custom)");
        assert_eq!(values[sel].as_deref(), Some("en"));
        let (labels, _, sel) = language_options(Some("JPN"));
        assert_eq!(labels[sel], "Japanese (jpn)");
        let (_, values, sel) = language_options(None);
        assert_eq!((sel, values[sel].clone()), (0, None));
    }

    #[test]
    fn search_finds_rows_across_categories() {
        let ids: Vec<&str> = matching("subtitle").iter().map(|r| r.id).collect();
        assert!(ids.contains(&"sub_lang") && ids.contains(&"subs_on"));
        assert!(matching("zzzz").is_empty());
        assert!(matching("motion").iter().any(|r| r.id == "reduce_motion"));
        assert_eq!(matching("").len(), ROWS.len());
    }

    #[test]
    fn row_ids_are_unique() {
        let mut ids: Vec<&str> = ROWS.iter().map(|r| r.id).collect();
        ids.sort();
        let n = ids.len();
        ids.dedup();
        assert_eq!(ids.len(), n);
    }
}

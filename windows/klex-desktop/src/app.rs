//! The app shell: start-up (saved token → servers), Plex PIN sign-in, the nav rail, the screen
//! stack, the player and its reports, and BACK in the Android order (Esc / Backspace).

use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, Instant};

use egui::{RichText, vec2};
use klex_core::error::describe;
use klex_core::http::Http;
use klex_core::model::{PlexItem, PlexSection, PlexServer};
use klex_core::plex::api::PlexApi;
use klex_core::plex::pin::{Pin, PlexAuth, TokenCheck};
use klex_core::plex::playback::{self as pb, StableSessionIds, TimelineState, TimelineThrottle};
use klex_core::secrets::{self, SecretStore};
use klex_core::settings::{self, Settings};
use klex_core::sources::Lib;

use crate::images::Images;
use crate::mpv::MpvLib;
use crate::player::{
    LoadRequest, Player, PlayerAction, PlayerPrefs, RoomAct, RoomView, UserEvent, VideoMode,
};
use crate::rt::{self, Pending, ready};
use crate::screens::downloads::{DownloadsAct, DownloadsScreen};
use crate::screens::sync::{SyncAct, SyncScreen};
use crate::screens::{details::Details, home::Home, library::Library, search::Search};
use crate::{theme, widgets};
use klex_core::downloads::{self as dl, engine::Engine};
use klex_core::sync::room::{HostItem, PlayerPhase, Room, RoomOut, RoomPlayer};
use klex_core::sync::{self as ks, SyncMode};

/// Every loaded source: `api`/`server` are the one a screen works on (`on(server_id)` gives
/// the session for an item's or library's own server); `sections` are every library.
#[derive(Clone)]
pub struct Session {
    pub api: Lib,
    pub server: PlexServer,
    pub sections: Vec<PlexSection>,
    pub settings: Settings,
    pub servers: Vec<(PlexServer, Lib)>,
    /// Sources that didn't answer: (name, reason).
    pub errors: Vec<(String, String)>,
}

impl Session {
    pub fn base(&self) -> String {
        self.server.base_url.clone()
    }
    pub fn token(&self) -> String {
        self.server.access_token.clone()
    }
    /// The session for `server_id`'s server (this one when unknown).
    pub fn on(&self, server_id: Option<&str>) -> Session {
        match server_id.and_then(|id| self.servers.iter().find(|(s, _)| s.client_identifier == id))
        {
            Some((srv, lib)) => Session {
                api: lib.clone(),
                server: srv.clone(),
                ..self.clone()
            },
            None => self.clone(),
        }
    }
    pub fn plex_api(&self) -> Option<&PlexApi> {
        self.api.as_plex()
    }
    /// Merged Home and libraries: two or more sources, unless turned off.
    pub fn merging(&self) -> bool {
        self.servers.len() > 1 && self.settings.merge_libraries.unwrap_or(true)
    }
    pub fn server_name(&self, id: Option<&str>) -> String {
        self.on(id).server.name
    }
    /// The source ids in the user's order.
    pub fn source_order(&self) -> Vec<String> {
        self.servers
            .iter()
            .map(|(s, _)| klex_core::merge::source_id_of(Some(&s.client_identifier)))
            .collect()
    }
    /// Which copy a merged card shows: the preferred source, else the first.
    pub fn pick(&self) -> impl Fn(&[PlexItem]) -> PlexItem + '_ {
        move |g: &[PlexItem]| {
            klex_core::merge::choose_copy(
                g,
                &self.settings.preferred_sources,
                &self.source_order(),
                &|_| None,
            )
            .clone()
        }
    }
}

/// One source loading: its server, client and libraries.
type SourceLoad = std::pin::Pin<
    Box<
        dyn std::future::Future<Output = Result<(PlexServer, Lib, Vec<PlexSection>), String>>
            + Send,
    >,
>;

/// What connecting produced: every source that loaded, and the ones that didn't.
pub struct Connected {
    servers: Vec<(PlexServer, Lib, Vec<PlexSection>)>,
    errors: Vec<(String, String)>,
}

/// What a screen asks the shell to do.
pub enum Action {
    None,
    Open(Box<PlexItem>),
    Play {
        rating_key: String,
        from_start: bool,
        /// The item's server (None = the current one).
        server: Option<String>,
    },
    Toast(String),
    /// A cast card: that person's titles.
    Person {
        name: String,
        id: Option<String>,
    },
    /// Something was marked watched: other screens refresh.
    Changed,
    /// Download these titles (a movie, or a season's episodes) from `server`.
    Download {
        keys: Vec<String>,
        server: Option<String>,
    },
}

enum Screen {
    Home(Box<Home>),
    Library(Box<Library>),
    Details(Box<Details>),
    Search(Box<Search>),
    Sync(Box<SyncScreen>),
    Downloads(Box<DownloadsScreen>),
    /// Made on first draw (it needs the Seerr client).
    Discover(Option<Box<crate::screens::discover::Discover>>),
    Activity(Box<crate::screens::activity::Activity>),
    Settings,
}

impl Screen {
    /// Screens whose artwork runs to the edges, under the top bar.
    fn full_bleed(&self) -> bool {
        matches!(self, Screen::Home(_) | Screen::Details(_))
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub(crate) enum Root {
    Search,
    Home,
    Library(usize),
    /// The merged Movies (0) / TV Shows (1).
    Merged(usize),
    Sync,
    Downloads,
    Discover,
    Activity,
    Settings,
}

struct SignIn {
    pins: Pending<Result<(Pin, Option<Pin>), String>>,
    shown: Option<(Pin, Option<Pin>)>,
    token: Pending<Option<String>>,
    status: String,
}

/// What starting playback produces.
struct Started {
    req: LoadRequest,
    rating_key: String,
    transcode: bool,
    dur: Option<i64>,
    meta: klex_core::model::PlexPlaybackMeta,
    lib: Lib,
    base: String,
    token: String,
    mb: Option<MbPlay>,
    /// A downloaded copy: its id (progress goes to its record, not the server's timeline).
    local: Option<String>,
}

/// A Jellyfin/Emby play session (PlaybackInfo's ids, for the reports and the encoding stop).
#[derive(Clone)]
struct MbPlay {
    source: Option<String>,
    session: Option<String>,
    started: bool,
}
type PlayStart = Result<Started, String>;

struct PlaybackSession {
    player: Player,
    rating_key: String,
    base: String,
    token: String,
    session_id: String,
    transcode: bool,
    throttle: TimelineThrottle,
    last_state: Option<TimelineState>,
    last_report: Instant,
    last_ping: Instant,
    dur_ms: Option<i64>,
    next: Pending<Option<(String, String)>>,
    prev: Pending<Option<(String, String)>>,
    bif: Pending<Option<Vec<u8>>>,
    lib: Lib,
    mb: Option<MbPlay>,
    /// What plays, for a room host's `state` frames.
    meta: klex_core::model::PlexPlaybackMeta,
    /// A downloaded copy playing: the engine and its id.
    local: Option<(Engine, String)>,
}

struct Main {
    session: Session,
    root: Root,
    stack: Vec<Screen>,
    /// Screens left behind, for Back (top bar ←, mouse back, Alt+←, Backspace, Esc).
    history: crate::shell::nav::History<(Root, Vec<Screen>)>,
    transition: crate::shell::transition::Transition,
    sidebar: crate::shell::sidebar::SidebarState,
    loading_play: Pending<PlayStart>,
    playback: Option<PlaybackSession>,
    /// Started without any server: only downloads.
    offline: bool,
}

enum Stage {
    /// `klex --play <file>`: a local file straight in the player (no sign-in), for checking video
    /// output (HDR, passthrough) with one's own files.
    Local(String, Option<Box<Player>>),
    Boot(Pending<TokenCheck>),
    SignIn(SignIn),
    Connecting(Pending<Result<Connected, String>>, String),
    AddSource(Box<crate::screens::add_source::AddSource>),
    Who(Box<crate::screens::who::Who>),
    Main(Box<Main>),
}

pub struct KlexApp {
    http: Http,
    settings: Settings,
    secrets: Arc<dyn SecretStore>,
    images: Images,
    mpv: Result<Arc<MpvLib>, String>,
    stage: Stage,
    toast: Option<(String, Instant)>,
    poll_gen: Arc<AtomicU64>,
    sessions: Arc<StableSessionIds>,
    /// The watch-party connection (made on first use; dropped when the sources change).
    room: Option<Room>,
    /// A room client presses Esc twice to leave (a single stop would be undone by the next sync).
    last_client_back: Option<Instant>,
    /// Settings › Watch party fields: sync server, room name.
    sync_form: (String, String),
    downloads: Engine,
    /// Server id → (address, token) for the download engine, fed on every connect.
    dl_servers: Arc<std::sync::Mutex<std::collections::HashMap<String, (String, String)>>>,
    /// Titles being prepared for download (metadata, subtitles, checks).
    dl_preparing: Pending<Result<Prepared, String>>,
    /// Prepared titles waiting for "Download anyway": (question, titles).
    dl_confirm: Option<(String, Prepared)>,
    /// Settings › Downloads › Folder field.
    dl_folder: String,
    /// The linked Seerr server (Discover), if any.
    seerr: Option<klex_core::seerr::SeerrClient>,
    /// The linked Tautulli (Activity), if any.
    tautulli: Option<klex_core::tautulli::TautulliClient>,
    updater: crate::update::Updater,
    /// TEST ONLY (debug builds): `KLEX_FRAME_STATS` frame log and the `KLEX_UI_GALLERY` screen.
    #[cfg(debug_assertions)]
    frame_stats: Option<crate::ui::motion::FrameStats>,
    #[cfg(debug_assertions)]
    gallery: Option<crate::ui::gallery::Gallery>,
}

/// Titles ready to queue: (record, metadata reply, subtitle files), and the warnings.
/// A title to queue: record, metadata reply, subtitle files (relative path, bytes).
type PreparedItem = (dl::DownloadRecord, String, Vec<(String, Vec<u8>)>);
type Prepared = (Vec<PreparedItem>, Vec<String>);

const CONNECT_TIMEOUT: Duration = Duration::from_secs(30);

impl KlexApp {
    pub fn new(cc: &eframe::CreationContext<'_>, mpv: Result<Arc<MpvLib>, String>) -> KlexApp {
        theme::apply(&cc.egui_ctx);
        let http = Http::new().expect("HTTP client");
        let dir = settings::config_dir();
        let settings = settings::load(&dir);
        let _ = settings::save(&dir, &settings); // keeps the generated client id
        #[cfg(debug_assertions)]
        let (secrets, why): (Arc<dyn SecretStore>, Option<String>) =
            match std::env::var("KLEX_TEST_SECRETS") {
                // TEST ONLY (debug builds): tokens in a file, so rig runs survive a restart.
                Ok(path) => (Arc::new(TestFileStore(path.into())), None),
                Err(_) => secrets::open_default(),
            };
        #[cfg(not(debug_assertions))]
        let (secrets, why) = secrets::open_default();
        if let Some(w) = why {
            eprintln!("klex: no OS credential store ({w}); sign-in is kept for this run only");
        }
        #[cfg(debug_assertions)]
        if let Ok(t) = std::env::var("KLEX_TEST_TOKEN") {
            // TEST ONLY (debug builds): seed the mock rig's token without a browser sign-in.
            let _ = secrets.set(secrets::PLEX_ACCOUNT_TOKEN, &t);
        }
        // A Plex token without a Plex source (the debug test token, or an older settings file).
        if secrets.get(secrets::PLEX_ACCOUNT_TOKEN).is_some()
            && !settings.sources.iter().any(|x| x.is_plex())
        {
            let mut settings = settings.clone();
            klex_core::sources::upsert(&mut settings.sources, plex_source());
            let _ = settings::save(&dir, &settings);
        }
        let settings = settings::load(&dir);
        let settings_for_dl = settings.clone();
        let dl_servers = Arc::new(std::sync::Mutex::new(std::collections::HashMap::new()));
        let mut app = KlexApp {
            images: Images::new(http.clone()),
            http,
            settings,
            secrets,
            mpv,
            stage: Stage::SignIn(SignIn {
                pins: None,
                shown: None,
                token: None,
                status: String::new(),
            }),
            toast: None,
            poll_gen: Arc::new(AtomicU64::new(0)),
            sessions: Arc::new(StableSessionIds::new(256, |k| {
                format!("klexwin_{k}_{}", now_ms())
            })),
            room: None,
            last_client_back: None,
            sync_form: (String::new(), String::new()),
            downloads: open_downloads(&cc.egui_ctx, &settings_for_dl, dl_servers.clone()),
            dl_servers,
            dl_preparing: None,
            dl_confirm: None,
            dl_folder: String::new(),
            seerr: None,
            tautulli: None,
            updater: crate::update::Updater::default(),
            #[cfg(debug_assertions)]
            frame_stats: crate::ui::motion::FrameStats::from_env(),
            #[cfg(debug_assertions)]
            gallery: std::env::var_os("KLEX_UI_GALLERY").map(|_| Default::default()),
        };
        crate::ui::motion::set_reduce(app.settings.reduce_motion);
        #[cfg(debug_assertions)]
        if let Some(z) = std::env::var("KLEX_ZOOM")
            .ok()
            .and_then(|z| z.parse::<f32>().ok())
        {
            // TEST ONLY: lay out as at 125–200 % display scaling on a 100 % screen.
            cc.egui_ctx.set_zoom_factor(z);
        }
        if let Some(t) = crate::update::after_update(&mut app.settings) {
            app.save_settings();
            app.toast = Some((t, Instant::now()));
        }
        app.tautulli = tautulli_client(&app.settings, app.secrets.as_ref());
        app.seerr = seerr_client(&app.settings, app.secrets.as_ref());
        app.dl_folder = app.downloads.root().display().to_string();
        app.sync_form = (
            app.settings.sync_server_url(),
            app.settings.room_name.clone().unwrap_or_default(),
        );
        let args: Vec<String> = std::env::args().collect();
        match args
            .iter()
            .position(|a| a == "--play")
            .and_then(|i| args.get(i + 1))
        {
            Some(path) => app.stage = Stage::Local(path.clone(), None),
            None => app.boot(&cc.egui_ctx),
        }
        app
    }

    fn auth(&self) -> PlexAuth {
        PlexAuth::new(
            self.http.clone(),
            &self.settings.client_identifier,
            &device_name(),
        )
    }

    fn boot(&mut self, ctx: &egui::Context) {
        match self.secrets.get(secrets::PLEX_ACCOUNT_TOKEN) {
            Some(token) => {
                let auth = self.auth();
                self.stage =
                    Stage::Boot(rt::task(
                        ctx,
                        async move { auth.validate_token(&token).await },
                    ));
            }
            None if !self.settings.sources.iter().all(|x| x.is_plex()) => self.connect(ctx),
            None => self.sign_in_screen(),
        }
    }

    fn sign_in_screen(&mut self) {
        self.stage = Stage::SignIn(SignIn {
            pins: None,
            shown: None,
            token: None,
            status: String::new(),
        });
    }

    fn connect(&mut self, ctx: &egui::Context) {
        // New sign-ins: the next room connection sends a new `auth`.
        self.room = None;
        // The Home user watching (after a switch), else the account.
        let plex_token = self
            .secrets
            .get(secrets::PLEX_ACTIVE_TOKEN)
            .or_else(|| self.secrets.get(secrets::PLEX_ACCOUNT_TOKEN));
        let api = PlexApi::new(
            self.http.clone(),
            plex_token.as_deref().unwrap_or(""),
            &self.settings.client_identifier,
        );
        let policy = self.settings.connection_policy();
        let last = self.settings.last_server_id.clone();
        let plex = plex_token.is_some().then_some(async move {
            let list = api.fetch_servers(&policy).await.map_err(|e| format!("Can't reach plex.tv: {}", describe(&e)))?;
            if list.servers.is_empty() {
                return Err(if list.blocked.is_empty() {
                    "No Plex server found for this account.".to_string()
                } else {
                    format!("{} only offers unencrypted connections. Turn off Settings › Secure connections only to use it.", list.blocked.join(", "))
                });
            }
            let server = list
                .servers
                .iter()
                .find(|s| Some(&s.client_identifier) == last.as_ref())
                .or_else(|| list.servers.iter().find(|s| s.owned))
                .unwrap_or(&list.servers[0])
                .clone();
            let (srv, sections) = api.fetch_sections_with_fallback(&server).await.map_err(|e| format!("Can't reach {}: {}", server.name, describe(&e)))?;
            Ok((srv.clone(), Lib::plex(api, &srv.client_identifier), sections))
        });
        // Jellyfin / Emby sources, each with its token from the OS store.
        let mb: Vec<_> = self
            .settings
            .sources
            .iter()
            .filter(|x| !x.is_plex())
            .map(|src| {
                let token = self
                    .secrets
                    .get(&secrets::source_token_key(&src.id))
                    .unwrap_or_default();
                let client = klex_core::mb::api::MbClient::new(
                    self.http.clone(),
                    src.dialect().unwrap_or(klex_core::mb::MbDialect::Jellyfin),
                    &device_name(),
                    &self.settings.client_identifier,
                );
                let api = klex_core::mb::api::MbApi::new(client, &src.user_id);
                let server = PlexServer {
                    name: src.server_name.clone(),
                    client_identifier: src.id.clone(),
                    base_url: src.url.clone(),
                    candidates: vec![],
                    access_token: token,
                    connections: vec![],
                    kind: src.kind,
                    owned: false,
                };
                async move {
                    let sections = api
                        .fetch_sections(&server.base_url, &server.access_token)
                        .await
                        .map_err(|e| format!("Can't reach {}: {}", server.name, describe(&e)))?;
                    Ok::<_, String>((
                        server.clone(),
                        Lib::mb(api, &server.client_identifier),
                        sections,
                    ))
                }
            })
            .collect();
        let names: Vec<String> = self
            .settings
            .sources
            .iter()
            .filter(|x| !x.is_plex())
            .map(|x| x.server_name.clone())
            .collect();
        let fut = async move {
            let timed = |name: String, f: SourceLoad| async move {
                tokio::time::timeout(CONNECT_TIMEOUT, f)
                    .await
                    .unwrap_or_else(|_| Err(format!("Can't reach {name} (timed out).")))
            };
            let mut futs: Vec<_> = vec![];
            if let Some(p) = plex {
                futs.push(timed("your Plex server".into(), Box::pin(p)));
            }
            for (f, n) in mb.into_iter().zip(names) {
                futs.push(timed(n, Box::pin(f)));
            }
            let mut c = Connected {
                servers: vec![],
                errors: vec![],
            };
            for r in futures_util::future::join_all(futs).await {
                match r {
                    Ok(x) => c.servers.push(x),
                    Err(e) => c.errors.push((String::new(), e)),
                }
            }
            if c.servers.is_empty() {
                return Err(c
                    .errors
                    .first()
                    .map(|e| e.1.clone())
                    .unwrap_or_else(|| "No sources are signed in.".into()));
            }
            Ok(c)
        };
        self.stage = Stage::Connecting(rt::task(ctx, fut), "Connecting…".into());
    }

    /// Signs out of one source (Plex: the account; Jellyfin/Emby: that server).
    fn remove_source(&mut self, id: &str) {
        if id == klex_core::sources::PLEX_ID {
            self.secrets.delete(secrets::PLEX_ACCOUNT_TOKEN);
            self.secrets.delete(secrets::PLEX_ACTIVE_TOKEN);
            self.settings.last_server_id = None;
        } else {
            self.secrets.delete(&secrets::source_token_key(id));
        }
        self.settings.sources.retain(|x| x.id != id);
        self.save_settings();
    }

    fn sign_out(&mut self) {
        for id in self
            .settings
            .sources
            .iter()
            .map(|x| x.id.clone())
            .collect::<Vec<_>>()
        {
            self.remove_source(&id);
        }
        self.remove_source(klex_core::sources::PLEX_ID);
        self.sign_in_screen();
    }

    /// The download engine reaches each Plex server at its current address with its token.
    fn feed_download_servers(&self, s: &Session) {
        let mut map = self.dl_servers.lock().unwrap();
        for (srv, _) in &s.servers {
            if srv.is_plex() {
                map.insert(
                    srv.client_identifier.clone(),
                    (srv.base_url.clone(), srv.access_token.clone()),
                );
            }
        }
        drop(map);
        self.downloads.set_waiting(None);
    }

    fn flush_progress(&self, s: &Session) {
        flush_progress(s, &self.downloads);
    }

    fn plain_plex_api(&self) -> PlexApi {
        PlexApi::new(self.http.clone(), "", &self.settings.client_identifier)
    }

    /// "Who's watching?" when the account has Home users (asked at every start, as on Android).
    fn who_or_connect(&mut self, ctx: &egui::Context, from_settings: bool) {
        match self.secrets.get(secrets::PLEX_ACCOUNT_TOKEN) {
            Some(tok) => {
                let w =
                    crate::screens::who::Who::new(ctx, self.plain_plex_api(), tok, from_settings);
                self.stage = Stage::Who(Box::new(w));
            }
            None => self.connect(ctx),
        }
    }

    fn save_settings(&self) {
        let _ = settings::save(&settings::config_dir(), &self.settings);
    }

    // ---- sign-in ----------------------------------------------------------------------------

    fn sign_in_ui(&mut self, ui: &mut egui::Ui) {
        let ctx = ui.ctx().clone();
        let Stage::SignIn(si) = &mut self.stage else {
            return;
        };
        if let Some(r) = ready(&mut si.pins) {
            match r {
                Ok(p) => {
                    let auth = PlexAuth::new(
                        self.http.clone(),
                        &self.settings.client_identifier,
                        &device_name(),
                    );
                    let pins: Vec<Pin> = std::iter::once(p.0.clone()).chain(p.1.clone()).collect();
                    let gen_now = self.poll_gen.fetch_add(1, Ordering::SeqCst) + 1;
                    let gen_ref = self.poll_gen.clone();
                    si.token = rt::task(&ctx, async move {
                        // ✅ Five minutes: a browser sign-in can include a password and a 2FA code.
                        let deadline = Instant::now() + Duration::from_secs(300);
                        while Instant::now() < deadline && gen_ref.load(Ordering::SeqCst) == gen_now
                        {
                            for pin in &pins {
                                if let Some(t) = auth.check_pin(pin).await {
                                    return Some(t);
                                }
                            }
                            tokio::time::sleep(Duration::from_secs(1)).await;
                        }
                        None
                    });
                    si.status = "Waiting for authorization…".into();
                    si.shown = Some(p);
                }
                Err(e) => si.status = e,
            }
        }
        if let Some(t) = ready(&mut si.token) {
            match t {
                Some(token) => {
                    let _ = self.secrets.set(secrets::PLEX_ACCOUNT_TOKEN, &token);
                    klex_core::sources::upsert(&mut self.settings.sources, plex_source());
                    let _ = settings::save(&settings::config_dir(), &self.settings);
                    self.connect(&ctx);
                    return;
                }
                None => {
                    si.shown = None;
                    si.status = "Sign-in timed out.".into();
                }
            }
        }
        let mut start = false;
        let mut add: Option<klex_core::mb::MbDialect> = None;
        let mut open: Option<String> = None;
        ui.vertical_centered(|ui| {
            ui.add_space(ui.available_height() * 0.16);
            ui.label(RichText::new("Klex").size(72.0).strong());
            ui.label(RichText::new("by KruxSYS").size(18.0).color(theme::MUTED));
            ui.add_space(36.0);
            match &si.shown {
                None => {
                    ui.label(RichText::new("Add a server").size(20.0));
                    ui.add_space(16.0);
                    let b = widgets::primary(ui, "Sign in with Plex");
                    if si.pins.is_none() && !b.has_focus() && ctx.memory(|m| m.focused().is_none())
                    {
                        b.request_focus();
                    }
                    if b.clicked() && si.pins.is_none() {
                        start = true;
                    }
                    ui.add_space(8.0);
                    ui.horizontal(|ui| {
                        ui.add_space((ui.available_width() - 240.0).max(0.0) / 2.0);
                        if widgets::button(ui, "Jellyfin").clicked() {
                            add = Some(klex_core::mb::MbDialect::Jellyfin);
                        }
                        if widgets::button(ui, "Emby").clicked() {
                            add = Some(klex_core::mb::MbDialect::Emby);
                        }
                    });
                }
                Some((strong, short)) => {
                    match short {
                        Some(s) => {
                            ui.label(RichText::new("Go to plex.tv/link and enter").size(20.0));
                            ui.add_space(8.0);
                            ui.label(
                                RichText::new(&s.code)
                                    .size(64.0)
                                    .strong()
                                    .color(theme::ACCENT),
                            );
                        }
                        None => {
                            ui.label(RichText::new("Sign in in your browser").size(20.0));
                        }
                    }
                    ui.add_space(16.0);
                    let b = widgets::primary(ui, "Open plex.tv in your browser");
                    if ctx.memory(|m| m.focused().is_none()) {
                        b.request_focus();
                    }
                    if b.clicked() {
                        open = Some(klex_core::plex::pin::auth_url(
                            &self.settings.client_identifier,
                            &strong.code,
                        ));
                    }
                }
            }
            ui.add_space(16.0);
            ui.label(RichText::new(&si.status).color(theme::TEXT_SECONDARY));
        });
        if let Some(url) = open
            && webbrowser::open(&url).is_err()
        {
            si.status = "No browser to open. Use plex.tv/link with the code above.".into();
        }
        if start {
            let auth = PlexAuth::new(
                self.http.clone(),
                &self.settings.client_identifier,
                &device_name(),
            );
            si.status = "Getting a code…".into();
            si.pins = rt::task(&ctx, async move {
                let strong = auth
                    .create_pin(true)
                    .await
                    .map_err(|e| format!("Can't reach plex.tv: {}", describe(&e)))?;
                // The 4-character code plex.tv/link takes comes from a non-strong PIN.
                let short = auth.create_pin(false).await.ok();
                Ok((strong, short))
            });
        }
    }

    // ---- main ---------------------------------------------------------------------------------

    fn open_root(m: &mut Main, root: Root, ctx: &egui::Context) {
        m.root = root;
        let s = &m.session;
        m.stack = vec![match root {
            Root::Home => Screen::Home(Box::new(Home::new(ctx, s))),
            Root::Search => Screen::Search(Box::new(Search::new())),
            Root::Library(i) => {
                let sec = s.sections[i].clone();
                Screen::Library(Box::new(Library::new(
                    ctx,
                    &s.on(sec.server_id.as_deref()),
                    sec,
                )))
            }
            Root::Merged(k) => Screen::Library(Box::new(Library::merged(
                ctx,
                s,
                if k == 0 { "movie" } else { "show" },
            ))),
            Root::Sync => Screen::Sync(Box::default()),
            Root::Downloads => Screen::Downloads(Box::default()),
            Root::Discover => Screen::Discover(None),
            Root::Activity => Screen::Activity(Box::new(crate::screens::activity::Activity::new(
                s.settings.tautulli_url.is_some(),
                s.settings.tautulli_url.clone(),
            ))),
            Root::Settings => Screen::Settings,
        }];
    }

    /// Goes to a top-level screen, remembering the current one for Back. Picking the screen
    /// that is already showing returns to its top (closing Details over it).
    fn navigate(m: &mut Main, root: Root, ctx: &egui::Context) {
        if m.root == root && !m.stack.is_empty() {
            if m.stack.len() > 1 {
                m.stack.truncate(1);
                m.transition = crate::shell::transition::Transition::back();
            }
            return;
        }
        let prev = (m.root, std::mem::take(&mut m.stack));
        if !prev.1.is_empty() {
            m.history.push(prev);
        }
        Self::open_root(m, root, ctx);
        m.transition = crate::shell::transition::Transition::forward();
    }

    /// Back: the in-screen stack (Details), then the previous screen, then Home.
    fn go_back(m: &mut Main, ctx: &egui::Context) {
        if m.stack.len() > 1 {
            m.stack.pop();
        } else if let Some((root, stack)) = m.history.back() {
            m.root = root;
            m.stack = stack;
        } else if m.root != Root::Home {
            Self::open_root(m, Root::Home, ctx);
        } else {
            return;
        }
        m.transition = crate::shell::transition::Transition::back();
    }

    /// What the sidebar shows: primary items, libraries grouped by source, Settings, the user.
    fn sidebar_model(
        settings: &Settings,
        room: Option<&Room>,
        downloads: &Engine,
        m: &Main,
    ) -> crate::shell::sidebar::Model<Root> {
        use crate::shell::sidebar::{LibGroup, Model, NavItem};
        use crate::ui::icons;
        use crate::ui::inputs::Tone;
        let item = |target, icon, label: &str, badge| NavItem {
            target,
            icon,
            label: label.to_string(),
            badge,
            hint: String::new(),
        };
        let room_badge = match room.map(|r| r.mode()) {
            Some(SyncMode::Host) => Some((
                format!("HOST {}", room.map(|r| r.session.client_count).unwrap_or(0)),
                Tone::Green,
            )),
            Some(SyncMode::Client) => Some(("IN ROOM".to_string(), Tone::Green)),
            _ => None,
        };
        let active = downloads
            .entries()
            .iter()
            .filter(|e| e.status.is_active())
            .count();
        let s = &m.session;
        let mut primary = vec![
            item(Root::Home, icons::HOME, "Home", None),
            item(Root::Search, icons::SEARCH, "Search", None),
            item(Root::Discover, icons::DISCOVER, "Discover", None),
            item(
                Root::Downloads,
                icons::DOWNLOAD,
                "Downloads",
                (active > 0).then(|| (active.to_string(), Tone::Accent)),
            ),
            item(Root::Sync, icons::USERS, "Watch party", room_badge),
        ];
        if s.servers.iter().any(|(x, _)| x.is_plex()) {
            primary.push(item(Root::Activity, icons::ACTIVITY, "Activity", None));
        }
        let kind_icon = |k: &str| match k {
            "movie" => icons::FILM,
            "show" => icons::TV,
            _ => icons::LIBRARY,
        };
        let mut groups = vec![];
        if s.merging() {
            groups.push(LibGroup {
                heading: None,
                items: vec![
                    NavItem {
                        hint: "All sources".into(),
                        ..item(Root::Merged(0), icons::FILM, "Movies", None)
                    },
                    NavItem {
                        hint: "All sources".into(),
                        ..item(Root::Merged(1), icons::TV, "TV Shows", None)
                    },
                ],
            });
        }
        let several = s.servers.len() > 1;
        for (srv, _) in &s.servers {
            let items: Vec<_> = s
                .sections
                .iter()
                .enumerate()
                .filter(|(_, sec)| sec.server_id.as_deref() == Some(srv.client_identifier.as_str()))
                .map(|(i, sec)| NavItem {
                    hint: srv.name.clone(),
                    ..item(Root::Library(i), kind_icon(&sec.kind), &sec.title, None)
                })
                .collect();
            if items.is_empty() {
                continue;
            }
            let kind = if srv.is_emby() {
                "EMBY"
            } else if srv.is_jellyfin() {
                "JELLYFIN"
            } else {
                "PLEX"
            };
            groups.push(LibGroup {
                heading: several.then(|| format!("{kind} · {}", srv.name)),
                items,
            });
        }
        let plex = settings.sources.iter().any(|x| x.is_plex());
        let user = settings
            .home_user_title
            .clone()
            .or_else(|| {
                settings
                    .sources
                    .iter()
                    .map(|x| x.user_name.clone())
                    .find(|n| !n.is_empty())
            })
            .unwrap_or_else(|| "Klex".into());
        let user_sub = match s.servers.len() {
            0 => "Offline".to_string(),
            1 => s.servers[0].0.name.clone(),
            n => format!("{n} sources"),
        };
        Model {
            selected: m.root,
            primary,
            groups,
            settings: item(Root::Settings, icons::SETTINGS, "Settings", None),
            user,
            user_sub,
            can_switch_user: plex && !m.offline,
        }
    }

    fn main_ui(&mut self, ui: &mut egui::Ui, parent: Option<isize>) {
        let ctx = ui.ctx().clone();
        let Stage::Main(m) = &mut self.stage else {
            return;
        };
        if self.room.is_none() {
            self.room = Some(new_room(&ctx, &self.settings, self.secrets.clone()));
        }
        // The room: socket events, the 1 s host/client loops, and what they ask of us.
        if let Some(room) = self.room.as_mut() {
            let item = m.playback.as_ref().map(|p| host_item(&m.session, p));
            let outs = room.tick(&mut RoomAdapter(m.playback.as_mut()), item.as_ref());
            for o in outs {
                match o {
                    RoomOut::Load {
                        server_id,
                        rating_key,
                        start_ms,
                        ..
                    } => {
                        let known = server_id.as_deref().is_none_or(|id| {
                            m.session
                                .servers
                                .iter()
                                .any(|(x, _)| x.client_identifier == id)
                        });
                        if !known {
                            self.toast = Some((
                                "Sync: You don't have access to the host's server".into(),
                                Instant::now(),
                            ));
                            continue;
                        }
                        if let Some(mut pbk) = m.playback.take() {
                            report(&m.session, &mut pbk, &self.sessions, true);
                        }
                        let on = m.session.on(server_id.as_deref());
                        m.loading_play = start_playback(
                            &ctx,
                            &on,
                            rating_key,
                            false,
                            Some(start_ms),
                            video_mode(&self.settings, parent),
                            &self.sessions,
                        );
                    }
                    RoomOut::StopPlayer => {
                        if let Some(mut pbk) = m.playback.take() {
                            report(&m.session, &mut pbk, &self.sessions, true);
                            ctx.send_viewport_cmd(egui::ViewportCommand::Fullscreen(false));
                        }
                    }
                    RoomOut::Toast(t) => self.toast = Some((t, Instant::now())),
                    RoomOut::Changed => ctx.request_repaint(),
                }
            }
        }

        // Downloads: titles prepared (metadata, checks) → confirm warnings → queue.
        if let Some(r) = ready(&mut self.dl_preparing) {
            match r {
                Err(e) => self.toast = Some((e, Instant::now())),
                Ok((items, warnings)) if items.is_empty() => {
                    self.toast = Some((
                        warnings
                            .first()
                            .cloned()
                            .unwrap_or_else(|| "Already in Downloads".into()),
                        Instant::now(),
                    ))
                }
                Ok((items, warnings)) => {
                    let entries = self.downloads.entries();
                    let committed: i64 = entries.iter().map(|e| e.record.size_bytes).sum();
                    let remaining: i64 = entries.iter().map(|e| e.remaining_bytes()).sum();
                    let new_bytes: i64 = items.iter().map(|i| i.0.size_bytes).sum();
                    let free = fs4::available_space(self.downloads.root())
                        .map(|b| b as i64)
                        .unwrap_or(i64::MAX / 4);
                    let check = dl::check_limit(
                        new_bytes,
                        committed,
                        remaining,
                        self.settings.download_limit_gb as i64,
                        free,
                    );
                    if let Some(msg) = dl::limit_message(check) {
                        self.toast = Some((msg, Instant::now()));
                    } else if !warnings.is_empty() || items.len() > 1 {
                        let q = format!(
                            "{}Download {} ({})?",
                            warnings
                                .first()
                                .map(|w| format!("{w} "))
                                .unwrap_or_default(),
                            dl::count(items.len(), "title", None),
                            dl::size(new_bytes)
                        );
                        self.dl_confirm = Some((q, (items, warnings)));
                    } else {
                        queue_downloads(&self.downloads, items);
                        self.toast = Some(("Downloading – see Downloads".into(), Instant::now()));
                    }
                }
            }
        }
        if let Some((q, _)) = &self.dl_confirm {
            let q = q.clone();
            use crate::ui::feedback::{ModalResult, modal};
            let answer = match modal(
                &ctx,
                "klex-dl-confirm",
                "Downloads",
                "Download for offline viewing?",
                |ui| {
                    ui.add(egui::Label::new(crate::ui::text::body(&q)).wrap());
                },
                &["Download", "Cancel"],
            ) {
                ModalResult::Button(0) => Some(true),
                ModalResult::Button(_) | ModalResult::Dismissed => Some(false),
                ModalResult::None => None,
            };
            if let Some(yes) = answer
                && let Some((_, (items, _))) = self.dl_confirm.take()
                && yes
            {
                queue_downloads(&self.downloads, items);
                self.toast = Some(("Downloading – see Downloads".into(), Instant::now()));
            }
        }
        // The lifetime "downloaded to date" counter (Android `counted`).
        for e in self.downloads.entries() {
            if e.status == dl::DownloadStatus::Done && !e.record.counted {
                self.settings.downloaded_bytes_total += e.record.size_bytes.max(e.bytes_downloaded);
                self.downloads.update_record(dl::DownloadRecord {
                    counted: true,
                    ..e.record
                });
                let _ = settings::save(&settings::config_dir(), &self.settings);
            }
        }

        // Playback: loading, then the player over everything.
        if let Some(r) = ready(&mut m.loading_play) {
            match (r, &self.mpv) {
                (Ok(st), Ok(lib)) => match Player::start(lib.clone(), &ctx, st.req) {
                    Ok(player) => {
                        let session_id = self.sessions.get_or_create(&st.rating_key);
                        let on = Session {
                            api: st.lib.clone(),
                            server: PlexServer {
                                base_url: st.base.clone(),
                                access_token: st.token.clone(),
                                ..m.session.server.clone()
                            },
                            ..m.session.clone()
                        };
                        let next = find_next(&ctx, &on, &st.meta);
                        let prev = find_prev(&ctx, &on, &st.meta);
                        let bif = fetch_bif(&ctx, &on, &st.meta);
                        m.playback = Some(PlaybackSession {
                            player,
                            rating_key: st.rating_key,
                            base: st.base.clone(),
                            token: st.token.clone(),
                            session_id,
                            transcode: st.transcode,
                            throttle: TimelineThrottle::default(),
                            last_state: None,
                            last_report: Instant::now(),
                            last_ping: Instant::now(),
                            dur_ms: st.dur,
                            next,
                            prev,
                            bif,
                            lib: st.lib.clone(),
                            mb: st.mb.clone(),
                            meta: st.meta.clone(),
                            local: st.local.clone().map(|id| (self.downloads.clone(), id)),
                        });
                        if let (Some(room), Some(pbk)) = (self.room.as_mut(), m.playback.as_mut()) {
                            pbk.player.follower = room.mode() == SyncMode::Client;
                            if room.mode() == SyncMode::Client {
                                room.prepare_for_synced_item();
                            }
                        }
                    }
                    Err(e) => {
                        self.toast = Some((format!("Can't start the player: {e}"), Instant::now()))
                    }
                },
                (Ok(_), Err(e)) => {
                    self.toast = Some((format!("The player is unavailable: {e}"), Instant::now()))
                }
                (Err(e), _) => self.toast = Some((e, Instant::now())),
            }
        }
        if let Some(pbk) = &mut m.playback {
            if let Some(n) = ready(&mut pbk.next) {
                pbk.player.set_next(n);
            }
            if let Some(n) = ready(&mut pbk.prev) {
                pbk.player.set_prev(n);
            }
            if let Some(Some(data)) = ready(&mut pbk.bif) {
                pbk.player.set_bif(data);
            }
            pbk.player.room = self.room.as_ref().and_then(room_view);
            let mut action = egui::CentralPanel::default()
                .frame(egui::Frame::NONE.fill(egui::Color32::BLACK))
                .show(ui, |ui| pbk.player.ui(ui))
                .inner;
            // The user's play / pause / seek and the room panel go to the room.
            if let Some(room) = self.room.as_mut() {
                let events = pbk.player.take_user_events();
                for e in events {
                    match (room.mode(), e) {
                        (SyncMode::Client, UserEvent::Play(p)) => room.local_play_intent(p, true),
                        (SyncMode::Client, UserEvent::Seek(ms)) => {
                            room.local_seek(ms);
                        }
                        (SyncMode::Host, _) => {
                            let item = host_item(&m.session, pbk);
                            room.host_state_now(&RoomAdapter(Some(pbk)), Some(&item));
                        }
                        _ => {}
                    }
                }
                for a in pbk.player.take_room_acts() {
                    match a {
                        RoomAct::Chat(t) => room.chat(&t),
                        RoomAct::Channel(c) => room.channel_control(c),
                    }
                }
                if action == PlayerAction::Close {
                    match room.mode() {
                        SyncMode::Client => {
                            if self
                                .last_client_back
                                .is_some_and(|t| t.elapsed() < Duration::from_secs(3))
                            {
                                self.last_client_back = None;
                                room.leave();
                                self.toast = Some(("Left the room".into(), Instant::now()));
                            } else {
                                self.last_client_back = Some(Instant::now());
                                self.toast = Some((
                                    "Press Esc again to leave the room".into(),
                                    Instant::now(),
                                ));
                                action = PlayerAction::None;
                            }
                        }
                        SyncMode::Host => {
                            let item = host_item(&m.session, pbk);
                            room.host_stopped(Some(&item.source));
                        }
                        SyncMode::None => {}
                    }
                }
            }
            report(&m.session, pbk, &self.sessions, false);
            let mut start_next: Option<(String, bool, Option<i64>)> = None;
            let mut next_server: Option<String> = None;
            let leaving = !matches!(action, PlayerAction::None | PlayerAction::Prefs(_));
            match action {
                PlayerAction::None => {}
                PlayerAction::Prefs(p) => {
                    store_prefs(&mut self.settings, &p);
                    m.session.settings = self.settings.clone();
                    let _ = settings::save(&settings::config_dir(), &self.settings);
                }
                PlayerAction::Restart => {
                    store_prefs(&mut self.settings, &pbk.player.prefs);
                    m.session.settings = self.settings.clone();
                    let _ = settings::save(&settings::config_dir(), &self.settings);
                    start_next = Some((
                        pbk.rating_key.clone(),
                        false,
                        Some(pbk.player.state().pos_ms),
                    ));
                }
                PlayerAction::PlayNext(key) | PlayerAction::PlayPrev(key) => {
                    start_next = Some((key, false, None));
                    next_server = Some(pbk.lib.server_id.clone());
                }
                PlayerAction::Close => {}
            }
            if leaving {
                report(&m.session, pbk, &self.sessions, true);
                if pbk.local.is_some() && !m.offline {
                    flush_progress(&m.session, &self.downloads);
                }
                m.playback = None;
                if start_next.is_none() {
                    ctx.send_viewport_cmd(egui::ViewportCommand::Fullscreen(false));
                }
                for s in &mut m.stack {
                    match s {
                        Screen::Details(d) => {
                            let on = m.session.on(d.server());
                            d.refresh(&ctx, &on)
                        }
                        Screen::Home(h) => h.refresh(&ctx, &m.session),
                        _ => {}
                    }
                }
                if let Some((key, from_start, at)) = start_next {
                    let on = m.session.on(next_server.as_deref());
                    m.loading_play = start_playback(
                        &ctx,
                        &on,
                        key,
                        from_start,
                        at,
                        video_mode(&self.settings, parent),
                        &self.sessions,
                    );
                }
            }
            return;
        }

        let model = Self::sidebar_model(&self.settings, self.room.as_ref(), &self.downloads, m);
        let mut settings_action = SettingsAction::None;
        match crate::shell::sidebar::show(ui, &model, &mut m.sidebar, &self.settings.sidebar_mode) {
            Some(crate::shell::sidebar::Pick::Go(root)) => Self::navigate(m, root, &ctx),
            Some(crate::shell::sidebar::Pick::SwitchUser) => {
                settings_action = SettingsAction::SwitchUser
            }
            None => {}
        }
        let mut action = Action::None;
        let sign_out = false;
        let mut sync_act = SyncAct::None;
        let mut dl_act = DownloadsAct::None;
        let mut disc_act = crate::screens::discover::DiscoverAct::None;
        let mut act_act = crate::screens::activity::ActivityAct::None;
        let plex_token = self
            .secrets
            .get(secrets::PLEX_ACTIVE_TOKEN)
            .or_else(|| self.secrets.get(secrets::PLEX_ACCOUNT_TOKEN))
            .unwrap_or_default();
        let mut top_back = false;
        let mut top_search = false;
        let can_back = m.stack.len() > 1 || m.history.can_go_back();
        let starting = m.loading_play.is_some();
        let tr = m.transition;
        egui::CentralPanel::default()
            .frame(egui::Frame::NONE.fill(theme::BG))
            .show(ui, |ui| {
                let full = ui.max_rect();
                let bleed = m.stack.last().is_some_and(Screen::full_bleed);
                let g = theme::gutter(full.width());
                let area = if bleed {
                    full
                } else {
                    egui::Rect::from_min_max(
                        egui::pos2(full.min.x + g, full.min.y + 60.0),
                        egui::pos2(full.max.x - g, full.max.y),
                    )
                };
                ui.scope_builder(egui::UiBuilder::new().max_rect(area), |ui| {
                    let r = tr.apply(ui, area);
                    ui.scope_builder(egui::UiBuilder::new().max_rect(r), |ui| {
                        let s = &m.session;
                        match m.stack.last_mut() {
                            Some(Screen::Home(h)) => action = h.ui(ui, &mut self.images, s),
                            Some(Screen::Library(l)) => {
                                let on = s.on(l.server());
                                action = l.ui(ui, &mut self.images, &on)
                            }
                            Some(Screen::Details(d)) => {
                                let on = s.on(d.server());
                                action = d.ui(ui, &mut self.images, &on)
                            }
                            Some(Screen::Search(se)) => action = se.ui(ui, &mut self.images, s),
                            Some(Screen::Discover(d)) => {
                                let d = d.get_or_insert_with(|| {
                                    Box::new(crate::screens::discover::Discover::new(
                                        ui.ctx(),
                                        self.seerr.as_ref(),
                                        self.settings.seerr_url.clone(),
                                    ))
                                });
                                disc_act =
                                    d.ui(ui, &mut self.images, self.seerr.as_ref(), &plex_token);
                            }
                            Some(Screen::Activity(a)) => {
                                act_act = a.ui(ui, self.tautulli.as_ref(), &plex_token);
                            }
                            Some(Screen::Downloads(d)) => {
                                dl_act = d.ui(
                                    ui,
                                    &self.downloads,
                                    self.settings.downloaded_bytes_total,
                                    self.settings.download_limit_gb as i64,
                                    m.offline,
                                );
                            }
                            Some(Screen::Sync(sy)) => {
                                if let Some(room) = self.room.as_mut() {
                                    sync_act = sy.ui(ui, room, s);
                                }
                            }
                            Some(Screen::Settings) => {
                                settings_action = settings_ui(
                                    ui,
                                    s,
                                    &mut self.sync_form,
                                    &mut self.dl_folder,
                                    &self.updater.last_status,
                                );
                            }
                            None => {}
                        }
                    });
                });
                // The top bar: Back and Search, over the screen (heroes run under it).
                let bar = egui::Rect::from_min_size(
                    egui::pos2(full.min.x + g - 8.0, full.min.y + 10.0),
                    vec2(full.width() - 2.0 * g + 16.0, 40.0),
                );
                ui.scope_builder(
                    egui::UiBuilder::new()
                        .max_rect(bar)
                        .layout(egui::Layout::left_to_right(egui::Align::Center)),
                    |ui| {
                        use crate::ui::{buttons, icons};
                        if can_back
                            && buttons::Btn::new(buttons::Kind::Ghost, Some(icons::BACK), "")
                                .tooltip("Back (Alt+←)")
                                .show(ui)
                                .clicked()
                        {
                            top_back = true;
                        }
                        if starting {
                            crate::ui::feedback::spinner(ui, 18.0);
                            ui.label(crate::ui::text::meta("Starting playback…"));
                        }
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            if m.root != Root::Search
                                && buttons::Btn::new(
                                    buttons::Kind::Ghost,
                                    Some(icons::SEARCH),
                                    "Search",
                                )
                                .small()
                                .tooltip("Search (Ctrl+K or /)")
                                .show(ui)
                                .clicked()
                            {
                                top_search = true;
                            }
                        });
                    },
                );
            });
        if sign_out {
            self.sign_out();
            return;
        }
        if let (Some(room), Stage::Main(m)) = (self.room.as_mut(), &mut self.stage) {
            match sync_act {
                SyncAct::None => {}
                SyncAct::Host { server_id } => {
                    room.host(&server_id, ks::is_media_browser_scope(Some(&server_id)));
                }
                SyncAct::Join {
                    key,
                    channel,
                    server_id,
                } => room.join(
                    &key,
                    channel,
                    ks::is_media_browser_scope(server_id.as_deref()),
                ),
                SyncAct::Leave => {
                    if room.mode() == SyncMode::Host
                        && let Some(pbk) = &m.playback
                    {
                        let item = host_item(&m.session, pbk);
                        room.host_stopped(Some(&item.source));
                    }
                    room.leave();
                }
                SyncAct::OpenSettings => Self::navigate(m, Root::Settings, &ctx),
            }
        }
        match act_act {
            crate::screens::activity::ActivityAct::None => {}
            crate::screens::activity::ActivityAct::Linked(url, proxy, key, name) => {
                use klex_core::tautulli as tt;
                self.secrets.delete(tt::SECRET_API_KEY);
                if !proxy {
                    let _ = self.secrets.set(tt::SECRET_API_KEY, &key);
                }
                self.settings.tautulli_url = Some(url);
                self.settings.tautulli_mode = Some(
                    if proxy {
                        tt::MODE_PROXY
                    } else {
                        tt::MODE_API_KEY
                    }
                    .into(),
                );
                self.settings.tautulli_linked_as = Some(name.clone());
                self.save_settings();
                self.tautulli = tautulli_client(&self.settings, self.secrets.as_ref());
                self.toast = Some((format!("Tautulli linked: {name}"), Instant::now()));
                if let Stage::Main(m) = &mut self.stage {
                    m.session.settings = self.settings.clone();
                    Self::open_root(m, Root::Activity, &ctx);
                }
            }
            crate::screens::activity::ActivityAct::Play {
                rating_key,
                server_id,
                at_ms,
            } => {
                if let Stage::Main(m) = &mut self.stage
                    && m.loading_play.is_none()
                {
                    // The Plex server Tautulli watches (by machine id), else the first Plex one.
                    let sid = server_id
                        .filter(|id| {
                            m.session
                                .servers
                                .iter()
                                .any(|(x, _)| &x.client_identifier == id)
                        })
                        .or_else(|| {
                            m.session
                                .servers
                                .iter()
                                .find(|(x, _)| x.is_plex())
                                .map(|(x, _)| x.client_identifier.clone())
                        });
                    let on = m.session.on(sid.as_deref());
                    m.loading_play = start_playback(
                        &ctx,
                        &on,
                        rating_key,
                        false,
                        Some(at_ms),
                        video_mode(&self.settings, parent),
                        &self.sessions,
                    );
                }
            }
        }
        match disc_act {
            crate::screens::discover::DiscoverAct::None => {}
            crate::screens::discover::DiscoverAct::Toast(t) => {
                self.toast = Some((t, Instant::now()))
            }
            crate::screens::discover::DiscoverAct::Linked(l) => {
                use klex_core::seerr as sr;
                let key = if l.auth == sr::SeerrAuth::ApiKey {
                    sr::SECRET_API_KEY
                } else {
                    sr::SECRET_SESSION
                };
                self.secrets.delete(sr::SECRET_API_KEY);
                self.secrets.delete(sr::SECRET_SESSION);
                let _ = self.secrets.set(key, &l.secret);
                self.settings.seerr_url = Some(l.url.clone());
                self.settings.seerr_auth = Some(l.auth.id().into());
                self.settings.seerr_linked_as = Some(l.user.display_name.clone());
                self.save_settings();
                self.seerr = seerr_client(&self.settings, self.secrets.as_ref());
                self.toast = Some((
                    format!("Seerr linked as {}", l.user.display_name),
                    Instant::now(),
                ));
                if let Stage::Main(m) = &mut self.stage {
                    m.session.settings = self.settings.clone();
                    Self::open_root(m, Root::Discover, &ctx);
                }
            }
            crate::screens::discover::DiscoverAct::Play(rk) => {
                if let Stage::Main(m) = &mut self.stage
                    && m.loading_play.is_none()
                    && let Some((srv, _)) = m.session.servers.iter().find(|(x, _)| x.is_plex())
                {
                    let on = m.session.on(Some(&srv.client_identifier.clone()));
                    m.loading_play = start_playback(
                        &ctx,
                        &on,
                        rk,
                        false,
                        None,
                        video_mode(&self.settings, parent),
                        &self.sessions,
                    );
                }
            }
        }
        if let Stage::Main(m) = &mut self.stage {
            match dl_act {
                DownloadsAct::None => {}
                DownloadsAct::OpenSettings => Self::navigate(m, Root::Settings, &ctx),
                DownloadsAct::Play { id, from_start } => {
                    if m.loading_play.is_none() {
                        m.loading_play = start_local(
                            &ctx,
                            &m.session,
                            &self.downloads,
                            &id,
                            from_start,
                            video_mode(&self.settings, parent),
                        );
                    }
                }
            }
        }
        match settings_action {
            SettingsAction::None => {}
            SettingsAction::Apply(new) => {
                self.settings = *new;
                self.save_settings();
                if let Stage::Main(m) = &mut self.stage {
                    m.session.settings = self.settings.clone();
                }
            }
            SettingsAction::Unlink(what) => {
                if what == "seerr" {
                    self.secrets.delete(klex_core::seerr::SECRET_API_KEY);
                    self.secrets.delete(klex_core::seerr::SECRET_SESSION);
                    (
                        self.settings.seerr_url,
                        self.settings.seerr_auth,
                        self.settings.seerr_linked_as,
                    ) = (None, None, None);
                    self.seerr = None;
                } else {
                    self.secrets.delete(klex_core::tautulli::SECRET_API_KEY);
                    (
                        self.settings.tautulli_url,
                        self.settings.tautulli_mode,
                        self.settings.tautulli_linked_as,
                    ) = (None, None, None);
                    self.tautulli = None;
                }
                self.save_settings();
                if let Stage::Main(m) = &mut self.stage {
                    m.session.settings = self.settings.clone();
                }
                self.toast = Some(("Unlinked".into(), Instant::now()));
            }
            SettingsAction::Relink(what) => {
                if let Stage::Main(m) = &mut self.stage {
                    if what == "seerr" {
                        let mut d = crate::screens::discover::Discover::new(
                            &ctx,
                            None,
                            self.settings.seerr_url.clone(),
                        );
                        d.form = Some(crate::screens::link::LinkForm::new(
                            crate::screens::link::Service::Seerr,
                            self.settings.seerr_url.clone(),
                        ));
                        m.root = Root::Discover;
                        m.stack = vec![Screen::Discover(Some(Box::new(d)))];
                    } else {
                        m.root = Root::Activity;
                        m.stack = vec![Screen::Activity(Box::new(
                            crate::screens::activity::Activity::new(
                                false,
                                self.settings.tautulli_url.clone(),
                            ),
                        ))];
                    }
                }
            }
            SettingsAction::CheckUpdates => self.updater.check_now(&ctx, true),
            SettingsAction::ResetViewer => {
                self.settings.reset_viewer_settings();
                self.save_settings();
                if let Stage::Main(m) = &mut self.stage {
                    m.session.settings = self.settings.clone();
                }
                self.toast = Some((
                    "Viewer settings reset (sign-in, servers and connections kept)".into(),
                    Instant::now(),
                ));
            }
            SettingsAction::ClearCache => {
                let cache = settings::data_dir().join("cache");
                let _ = std::fs::remove_dir_all(&cache);
                self.images = Images::new(self.http.clone());
                self.toast = Some(("Cache cleared (downloads kept)".into(), Instant::now()));
            }
            SettingsAction::SwitchUser => {
                self.who_or_connect(&ctx, true);
                return;
            }
            SettingsAction::SecureOnly(on) => {
                self.settings.secure_connections_only = on;
                self.save_settings();
                self.connect(&ctx);
                return;
            }
            SettingsAction::Endpoint(id, uri) => {
                match uri {
                    Some(u) => self.settings.server_endpoints.insert(id, u),
                    None => self.settings.server_endpoints.remove(&id),
                };
                self.save_settings();
                self.connect(&ctx);
                return;
            }
            SettingsAction::DlLimit(gb) => {
                self.settings.download_limit_gb = gb as i32;
                self.save_settings();
            }
            SettingsAction::DlParallel(n) => {
                self.settings.download_parallel = n;
                self.downloads.set_parallel(n as usize);
                self.save_settings();
            }
            SettingsAction::DlFolder(f) => {
                let f = f.trim().to_string();
                let path = std::path::PathBuf::from(&f);
                let caches = [settings::data_dir().join("cache")];
                if f.is_empty()
                    || dl::choose_root(Some(&path), &settings::data_dir(), &caches).as_deref()
                        != Some(path.as_path())
                {
                    self.toast = Some((
                        "That folder can't hold downloads (it is empty or inside a cache folder)"
                            .into(),
                        Instant::now(),
                    ));
                } else if std::fs::create_dir_all(&path).is_err() {
                    self.toast = Some(("Can't create that folder".into(), Instant::now()));
                } else {
                    self.settings.download_root = Some(f);
                    self.save_settings();
                    self.toast = Some(("New downloads go to the new folder after a restart; existing ones stay where they are".into(), Instant::now()));
                }
            }
            SettingsAction::SyncServer(raw) => match ks::errors::normalise_url(Some(&raw)) {
                Some(u) => {
                    self.settings.sync_server_url = Some(u.clone());
                    self.sync_form.0 = u.clone();
                    self.save_settings();
                    if let Some(room) = self.room.as_mut() {
                        room.set_url(u);
                    }
                    self.toast = Some(("Sync server saved".into(), Instant::now()));
                }
                None => {
                    self.toast = Some((
                        "That isn't a sync server address (wss://… or ws://…)".into(),
                        Instant::now(),
                    ))
                }
            },
            SettingsAction::RoomName(n) => {
                let n = n.trim().to_string();
                self.settings.room_name = (!n.is_empty()).then_some(n.clone());
                self.save_settings();
                if let Some(room) = self.room.as_mut() {
                    room.name = if n.is_empty() { device_name() } else { n };
                }
                self.toast = Some(("Room name saved".into(), Instant::now()));
            }
            SettingsAction::Add(d) => {
                self.stage = Stage::AddSource(Box::new(
                    crate::screens::add_source::AddSource::new(d, None),
                ));
                return;
            }
            SettingsAction::AddPlex => {
                self.sign_in_screen();
                return;
            }
            SettingsAction::Remove(id) => {
                self.remove_source(&id);
                if self.settings.sources.is_empty()
                    && self.secrets.get(secrets::PLEX_ACCOUNT_TOKEN).is_none()
                {
                    self.sign_in_screen();
                } else {
                    self.connect(&ctx);
                }
                return;
            }
            SettingsAction::Merge(on) => {
                self.settings.merge_libraries = Some(on);
                self.save_settings();
                if let Stage::Main(m) = &mut self.stage {
                    m.session.settings = self.settings.clone();
                    Self::open_root(m, Root::Settings, &ctx);
                }
            }
            SettingsAction::Prefer(list) => {
                self.settings.preferred_sources = list;
                self.save_settings();
                if let Stage::Main(m) = &mut self.stage {
                    m.session.settings = self.settings.clone();
                }
            }
            SettingsAction::SignOutAll => {
                self.sign_out();
                return;
            }
        }
        let Stage::Main(m) = &mut self.stage else {
            return;
        };
        match action {
            Action::Open(item) => {
                let on = m.session.on(item.server_id.as_deref());
                let d = Details::new(&ctx, &on, *item);
                m.stack.push(Screen::Details(Box::new(d)));
                m.transition = crate::shell::transition::Transition::forward();
            }
            Action::Play {
                rating_key,
                from_start,
                server,
            } => {
                let hosting_on = self
                    .room
                    .as_ref()
                    .filter(|r| r.mode() == SyncMode::Host)
                    .and_then(|r| r.room_server.clone());
                let target = server
                    .clone()
                    .unwrap_or_else(|| m.session.server.client_identifier.clone());
                if let Some(h) = hosting_on.filter(|h| *h != target) {
                    self.toast = Some((
                        format!(
                            "You're hosting on {}: only its titles play in the room",
                            m.session.server_name(Some(&h))
                        ),
                        Instant::now(),
                    ));
                } else if m.loading_play.is_none()
                    && self
                        .room
                        .as_ref()
                        .is_none_or(|r| r.mode() == SyncMode::None)
                    && self
                        .downloads
                        .media_path(&dl::id_for(&target, &rating_key))
                        .is_some()
                {
                    // A finished download of this title: play it from disk (never in a room).
                    m.loading_play = start_local(
                        &ctx,
                        &m.session,
                        &self.downloads,
                        &dl::id_for(&target, &rating_key),
                        from_start,
                        video_mode(&self.settings, parent),
                    );
                } else if m.loading_play.is_none() {
                    let on = m.session.on(server.as_deref());
                    m.loading_play = start_playback(
                        &ctx,
                        &on,
                        rating_key,
                        from_start,
                        None,
                        video_mode(&self.settings, parent),
                        &self.sessions,
                    );
                }
            }
            Action::Download { keys, server } => {
                let on = m.session.on(server.as_deref());
                if self.dl_preparing.is_none() {
                    self.dl_preparing = prepare_downloads(&ctx, &on, keys, &self.downloads);
                    self.toast = Some(("Getting ready to download…".into(), Instant::now()));
                }
            }
            Action::Toast(t) => self.toast = Some((t, Instant::now())),
            Action::Person { name, id } => {
                let se = Search::person(&ctx, &m.session, &name, id);
                m.stack.push(Screen::Search(Box::new(se)));
                m.transition = crate::shell::transition::Transition::forward();
            }
            Action::Changed => {
                for s in &mut m.stack {
                    if let Screen::Home(h) = s {
                        h.refresh(&ctx, &m.session);
                    }
                }
            }
            Action::None => {}
        }

        // BACK: the top bar's ←, the mouse back button, Alt+←, Backspace outside a text field,
        // Esc — never while a dropdown or dialog is open (Esc closes those first).
        let modal_open = egui::Popup::is_any_open(&ctx) || self.dl_confirm.is_some();
        let back = if top_back {
            Some(crate::shell::nav::BackKind::Navigate)
        } else {
            crate::shell::nav::back_request(&ctx)
        };
        if !modal_open && let Some(kind) = back {
            let consumed = kind == crate::shell::nav::BackKind::Key
                && match m.stack.last_mut() {
                    Some(Screen::Details(d)) => d.back(),
                    Some(Screen::Library(l)) => l.back(),
                    _ => false,
                };
            if !consumed {
                Self::go_back(m, &ctx);
            }
        }
        // Global search: Ctrl+K, or / outside a text field.
        if top_search || (!modal_open && crate::shell::nav::search_requested(&ctx)) {
            if let (Root::Search, Some(Screen::Search(se))) = (m.root, m.stack.last_mut()) {
                se.focus();
            } else {
                Self::navigate(m, Root::Search, &ctx);
            }
        }
    }
}

/// Timeline reports: on every state change and every 10 s, throttled to one per 1.2 s (a change
/// in the window is sent when it ends); `stopped` at the end, plus the transcode stop.
fn report(s: &Session, p: &mut PlaybackSession, sessions: &StableSessionIds, closing: bool) {
    let st = p.player.state();
    // A downloaded copy: progress goes to its record every 10 s and at the end, with a report
    // queued for its server (sent by flush_progress, at once when online).
    if let Some((engine, id)) = &p.local {
        if !(closing || p.last_report.elapsed() >= Duration::from_secs(10))
            || !st.loaded && !closing
        {
            return;
        }
        p.last_report = Instant::now();
        if let Some(e) = engine.entries().into_iter().find(|e| &e.record.id == id) {
            let dur = (st.dur_ms > 0).then_some(st.dur_ms);
            engine.update_record(dl::after_play(&e.record, st.pos_ms, dur, now_ms(), true));
        }
        let _ = (s, sessions);
        return;
    }
    if !st.loaded && !closing {
        return;
    }
    let state = if closing {
        TimelineState::Stopped
    } else if st.paused {
        TimelineState::Paused
    } else if st.buffering {
        TimelineState::Buffering
    } else {
        TimelineState::Playing
    };
    let due = closing
        || p.last_state != Some(state)
        || p.last_report.elapsed() >= Duration::from_secs(10);
    if !due || !p.throttle.admit(now_ms(), state) {
        return;
    }
    p.last_state = Some(state);
    p.last_report = Instant::now();
    let (base, token, key, sid) = (
        p.base.clone(),
        p.token.clone(),
        p.rating_key.clone(),
        p.session_id.clone(),
    );
    let dur = if st.dur_ms > 0 {
        Some(st.dur_ms)
    } else {
        p.dur_ms
    };
    let pos = st.pos_ms;
    #[cfg(debug_assertions)]
    eprintln!(
        "klex: timeline {} {} at {pos} ms",
        p.rating_key,
        state.as_str()
    );
    let _ = s;
    if let Some(mb) = p.lib.as_mb().cloned() {
        // Jellyfin/Emby: Playing once, then Progress, then Stopped (+ the encoding stop).
        let play = p.mb.clone().unwrap_or(MbPlay {
            source: None,
            session: None,
            started: false,
        });
        let kind = if closing {
            klex_core::mb::playback::ReportKind::Stopped
        } else if !play.started {
            klex_core::mb::playback::ReportKind::Start
        } else {
            klex_core::mb::playback::ReportKind::Progress
        };
        if let Some(m) = &mut p.mb {
            m.started = true;
        }
        let event = match state {
            TimelineState::Paused => Some("pause"),
            TimelineState::Playing if kind == klex_core::mb::playback::ReportKind::Progress => {
                Some("timeupdate")
            }
            _ => None,
        };
        let body = klex_core::mb::playback::report_body(
            &key,
            play.source.as_deref(),
            play.session.as_deref(),
            pos,
            st.paused,
            !p.transcode,
            None,
            None,
            event,
        );
        let transcode = p.transcode;
        let (base, token) = (base.clone(), token.clone());
        rt::fire(async move {
            let _ = mb.report(&base, &token, kind, body).await;
            if closing
                && transcode
                && let Some(sess) = play.session
            {
                mb.stop_encoding(&base, &token, &sess).await;
            }
        });
    } else if let Some(api) = p.lib.as_plex().cloned() {
        let (b2, t2, k2, s2) = (base.clone(), token.clone(), key.clone(), sid.clone());
        rt::fire(async move {
            let _ = api.send_timeline(&b2, &t2, &k2, state, pos, dur, &s2).await;
        });
        if p.transcode && st.paused && p.last_ping.elapsed() >= Duration::from_secs(20) {
            p.last_ping = Instant::now();
            let (api, b2, t2, s2) = (
                p.lib.as_plex().cloned().expect("plex"),
                base.clone(),
                token.clone(),
                sid.clone(),
            );
            rt::fire(async move { api.transcode_action(&b2, &t2, "ping", &s2).await });
        }
        if closing && p.transcode {
            let (api, b2, t2, s2) = (
                p.lib.as_plex().cloned().expect("plex"),
                base.clone(),
                token.clone(),
                sid.clone(),
            );
            rt::fire(async move { api.transcode_action(&b2, &t2, "stop", &s2).await });
        }
    }
    if closing {
        // Watched at the end: past 90 %, or played out.
        if st.ended || (st.dur_ms > 0 && st.pos_ms * 10 >= st.dur_ms * 9) {
            #[cfg(debug_assertions)]
            eprintln!("klex: marking {} watched", p.rating_key);
            let lib = p.lib.clone();
            rt::fire(async move {
                let _ = lib.set_watched(&base, &token, &key, true).await;
            });
        }
        sessions.remove(&p.rating_key);
    }
}

/// Fetches the item, decides direct play or the server's conversion (quality, HDR, Dolby
/// Vision; `klex_core::playback::direct_play`) and builds what mpv opens.
fn start_playback(
    ctx: &egui::Context,
    s: &Session,
    rating_key: String,
    from_start: bool,
    at_ms: Option<i64>,
    mode: VideoMode,
    sessions: &Arc<StableSessionIds>,
) -> Pending<PlayStart> {
    use klex_core::playback::{direct_play as dp, quality};
    if s.api.as_mb().is_some() {
        return start_mb(ctx, s, rating_key, from_start, at_ms, mode);
    }
    let lib = s.api.clone();
    let api = s.plex_api().cloned()?;
    let (base, token, settings) = (s.base(), s.token(), s.settings.clone());
    let session_id = sessions.get_or_create(&rating_key);
    let prefs = player_prefs(&settings);
    rt::task(ctx, async move {
        let meta = api
            .fetch_playback_meta(&base, &token, &rating_key)
            .await
            .map_err(|e| format!("Can't load this title: {}", describe(&e)))?;
        let start_ms = at_ms.unwrap_or(if from_start {
            0
        } else {
            meta.view_offset_ms.unwrap_or(0)
        });
        let q = quality::by_id(Some(&prefs.quality_id));
        let path = dp::decide(&meta, q, prefs.hdr_enabled, settings.allow_direct_play);
        let direct_url = |note: &str| {
            (
                pb::direct_play_url(&base, meta.part_key.as_deref().unwrap_or_default()),
                note.to_string(),
            )
        };
        let (url, note, transcode) = match path {
            dp::PlayPath::Direct { note } => {
                let (u, n) = direct_url(note.unwrap_or("Direct play"));
                (u, n, false)
            }
            dp::PlayPath::Convert { reason, to_sdr } => {
                let pass: Vec<&str> = if prefs.audio_passthrough {
                    vec!["ac3", "eac3", "dca", "truehd"]
                } else {
                    vec![]
                };
                let req = pb::TranscodeRequest {
                    rating_key: rating_key.clone(),
                    session_id: session_id.clone(),
                    client_id: api.client_id().to_string(),
                    video_resolution: q.video_resolution.map(str::to_string),
                    max_video_bitrate_kbps: q.max_video_bitrate_kbps,
                    audio_stream_id: None,
                    subtitle_stream_id: "0".into(),
                    subtitles: "none".into(),
                    subtitle_size: 100,
                    profile_extra: Some(dp::profile_extra(&pass, to_sdr)),
                    platform_version: "10.0".into(),
                };
                let start = pb::hls_transcode_url(&base, None, &req);
                // ✅ Plex answers start.m3u8 with 400 unless the session's decision was asked first;
                // the decision's codes say whether it can convert at all (DecisionCheck).
                let reply = api.get_text(&pb::decision_url(&start), Some(&token)).await;
                let (http, body) = match &reply {
                    Ok(b) => (200, b.as_str()),
                    Err(e) => (e.http_status().map(i32::from).unwrap_or(-1), ""),
                };
                let (g, t, why) = dp::parse_decision(body);
                let direct_ok =
                    settings.allow_direct_play && meta.part_key.is_some() && reason == "HDR off";
                match dp::decision_outcome(http, g, t, why.as_deref(), direct_ok) {
                    dp::DecisionOutcome::Transcode => {
                        (start, format!("Converted by Plex ({reason})"), true)
                    }
                    dp::DecisionOutcome::DirectPlayInstead => {
                        let (u, n) = direct_url("Playing original – conversion unavailable");
                        (u, n, false)
                    }
                    dp::DecisionOutcome::Fail(msg) => return Err(msg),
                }
            }
        };
        let subtitle = match (
            meta.grandparent_title.as_ref(),
            meta.parent_index,
            meta.index,
        ) {
            (Some(show), Some(se), Some(ep)) => format!("{show} · S{se} E{ep}"),
            _ => meta.year.map(|y| y.to_string()).unwrap_or_default(),
        };
        // Text subtitles the server serves as files: sidecars (the token in the header, like the
        // video's). The remembered language is picked when subtitles are on.
        let sidecars = meta
            .streams
            .iter()
            .filter(|st| st.stream_type == klex_core::model::STREAM_SUBTITLE && st.key.is_some())
            .filter(|st| {
                matches!(
                    st.codec.as_deref(),
                    Some("srt" | "subrip" | "vtt" | "webvtt" | "ass" | "ssa")
                )
            })
            .map(|st| {
                let on = settings.subtitles_on
                    && settings
                        .subtitle_language
                        .as_deref()
                        .is_none_or(|l| st.matches_language(l));
                (
                    format!(
                        "{}{}",
                        base.trim_end_matches('/'),
                        st.key.clone().unwrap_or_default()
                    ),
                    st.label(),
                    st.language_key().unwrap_or("").to_string(),
                    on,
                )
            })
            .collect();
        let headers = api
            .headers(&token)
            .into_iter()
            .filter(|(k, _)| *k != "Accept")
            .map(|(k, v)| (k.to_string(), v))
            .collect();
        let mode = if prefs.compatibility_video {
            VideoMode::Software
        } else {
            mode
        };
        Ok(Started {
            req: LoadRequest {
                url,
                headers,
                start_ms,
                title: meta.title.clone(),
                subtitle,
                sidecars,
                markers: meta.markers.clone(),
                chapters: meta.chapters.clone(),
                prefs,
                mode,
                stream_note: note,
                hdr_format: meta.hdr_format().map(str::to_string),
                source_tier: quality::source_tier(meta.source_width, meta.source_height),
            },
            rating_key,
            transcode,
            dur: meta.duration_ms,
            meta,
            lib,
            base,
            token,
            mb: None,
            local: None,
        })
    })
}

/// Jellyfin / Emby: the PC direct-play rule decides whether to ask for the file or a conversion
/// (quality, HDR off → SDR), then PlaybackInfo with the device profile picks the stream.
fn start_mb(
    ctx: &egui::Context,
    s: &Session,
    rating_key: String,
    from_start: bool,
    at_ms: Option<i64>,
    mode: VideoMode,
) -> Pending<PlayStart> {
    use klex_core::mb::playback::{Caps, Decision, choose, device_profile, playback_info_body};
    use klex_core::playback::{direct_play as dp, quality};
    let lib = s.api.clone();
    let mb = lib.as_mb().cloned().expect("a Jellyfin/Emby source");
    let (base, token, settings) = (s.base(), s.token(), s.settings.clone());
    let prefs = player_prefs(&settings);
    rt::task(ctx, async move {
        let d = mb.dialect();
        let meta = mb
            .fetch_playback_meta(&base, &token, &rating_key)
            .await
            .map_err(|e| format!("Can't load this title: {}", describe(&e)))?;
        let start_ms = at_ms.unwrap_or(if from_start {
            0
        } else {
            meta.view_offset_ms.unwrap_or(0)
        });
        let q = quality::by_id(Some(&prefs.quality_id));
        let path = dp::decide(&meta, q, prefs.hdr_enabled, settings.allow_direct_play);
        let want_direct = matches!(path, dp::PlayPath::Direct { .. });
        let to_sdr = matches!(path, dp::PlayPath::Convert { to_sdr: true, .. });
        let caps = Caps::pc(
            prefs.audio_passthrough,
            q.max_video_bitrate_kbps.map(|k| k as i64 * 1000),
            q.height,
            !to_sdr,
        );
        let direct = want_direct.then(|| {
            (
                meta.media_container.clone().unwrap_or_default(),
                meta.video_codec.clone(),
                meta.audio_codec.clone(),
            )
        });
        let profile = device_profile(
            &caps,
            direct
                .as_ref()
                .map(|(c, v, a)| (c.as_str(), v.as_deref(), a.as_deref())),
            d,
        );
        let body = playback_info_body(
            &mb.user_id,
            meta.part_id.as_deref(),
            profile,
            start_ms,
            None,
            None,
            want_direct,
            caps.max_bitrate,
            d,
        );
        let reply = mb
            .playback_info(&base, &token, &rating_key, body)
            .await
            .map_err(|e| format!("Can't start this title: {}", describe(&e)))?;
        let (url, note, transcode, source, session) =
            match choose(&reply, &rating_key, want_direct, d) {
                Decision::Direct {
                    path,
                    session,
                    source,
                } => (
                    d.url(&base, &path),
                    "Direct play".to_string(),
                    false,
                    source,
                    session,
                ),
                Decision::Transcode {
                    path,
                    session,
                    source,
                    reasons,
                } => (
                    d.url(&base, &path),
                    format!(
                        "Converted by {}{}",
                        d.product(),
                        reasons.map(|r| format!(" ({r})")).unwrap_or_default()
                    ),
                    true,
                    source,
                    session,
                ),
                Decision::Fail { reason, .. } => return Err(reason),
            };
        let subtitle = match (
            meta.grandparent_title.as_ref(),
            meta.parent_index,
            meta.index,
        ) {
            (Some(show), Some(se), Some(ep)) => format!("{show} · S{se} E{ep}"),
            _ => meta.year.map(|y| y.to_string()).unwrap_or_default(),
        };
        let sidecars = meta
            .streams
            .iter()
            .filter(|st| st.stream_type == klex_core::model::STREAM_SUBTITLE && st.key.is_some())
            .map(|st| {
                let on = settings.subtitles_on
                    && settings
                        .subtitle_language
                        .as_deref()
                        .is_none_or(|l| st.matches_language(l));
                (
                    d.url(&base, st.key.as_deref().unwrap_or_default()),
                    st.label(),
                    st.language_key().unwrap_or("").to_string(),
                    on,
                )
            })
            .collect();
        let headers = mb
            .client
            .headers(Some(&token))
            .into_iter()
            .map(|(k, v)| (k.to_string(), v))
            .collect();
        let mode = if prefs.compatibility_video {
            VideoMode::Software
        } else {
            mode
        };
        Ok(Started {
            req: LoadRequest {
                url,
                headers,
                start_ms,
                title: meta.title.clone(),
                subtitle,
                sidecars,
                markers: meta.markers.clone(),
                chapters: meta.chapters.clone(),
                prefs,
                mode,
                stream_note: note,
                hdr_format: meta.hdr_format().map(str::to_string),
                source_tier: quality::source_tier(meta.source_width, meta.source_height),
            },
            rating_key,
            transcode,
            dur: meta.duration_ms,
            meta,
            lib,
            base,
            token,
            mb: Some(MbPlay {
                source,
                session,
                started: false,
            }),
            local: None,
        })
    })
}

/// The next episode for Up Next (NextEpisodeResolver's rule over prefetched lists).
fn find_next(
    ctx: &egui::Context,
    s: &Session,
    meta: &klex_core::model::PlexPlaybackMeta,
) -> Pending<Option<(String, String)>> {
    if meta.kind != "episode" {
        return None;
    }
    let (api, base, token, meta) = (s.api.clone(), s.base(), s.token(), meta.clone());
    rt::task(ctx, async move {
        let mut eps = std::collections::HashMap::new();
        let season = meta.parent_rating_key.clone()?;
        eps.insert(
            season.clone(),
            api.fetch_episodes(&base, &token, &season).await.ok()?,
        );
        let seasons = match &meta.grandparent_rating_key {
            Some(show) => api
                .fetch_seasons(&base, &token, show)
                .await
                .unwrap_or_default(),
            None => vec![],
        };
        for se in seasons
            .iter()
            .filter(|x| x.index.unwrap_or(0) > meta.parent_index.unwrap_or(0))
        {
            if let Ok(list) = api.fetch_episodes(&base, &token, &se.rating_key).await {
                let found = !list.is_empty();
                eps.insert(se.rating_key.clone(), list);
                if found {
                    break;
                }
            }
        }
        let key = klex_core::playback::markers::next_episode_key(
            &meta,
            |k| eps.get(k).cloned().unwrap_or_default(),
            |_| seasons.clone(),
        )?;
        let ep = eps.values().flatten().find(|e| e.rating_key == key)?;
        let se = ep.season_index.or_else(|| {
            seasons
                .iter()
                .find(|x| {
                    eps.get(&x.rating_key)
                        .is_some_and(|l| l.iter().any(|e| e.rating_key == key))
                })
                .and_then(|x| x.index)
        });
        let label = match (se, ep.episode_index) {
            (Some(a), Some(b)) => format!("S{a} E{b} · {}", ep.title),
            _ => ep.title.clone(),
        };
        Some((key, label))
    })
}

/// The previous episode (the player's ⏮): this season's episodes, then earlier seasons until one
/// has episodes.
fn find_prev(
    ctx: &egui::Context,
    s: &Session,
    meta: &klex_core::model::PlexPlaybackMeta,
) -> Pending<Option<(String, String)>> {
    if meta.kind != "episode" {
        return None;
    }
    let (api, base, token, meta) = (s.api.clone(), s.base(), s.token(), meta.clone());
    rt::task(ctx, async move {
        let mut eps = std::collections::HashMap::new();
        let season = meta.parent_rating_key.clone()?;
        eps.insert(
            season.clone(),
            api.fetch_episodes(&base, &token, &season).await.ok()?,
        );
        let first_here = eps
            .get(&season)
            .and_then(|l| l.first())
            .is_none_or(|e| e.rating_key == meta.rating_key);
        let seasons = match (&meta.grandparent_rating_key, first_here) {
            (Some(show), true) => api
                .fetch_seasons(&base, &token, show)
                .await
                .unwrap_or_default(),
            _ => vec![],
        };
        let mut earlier: Vec<_> = seasons
            .iter()
            .filter(|x| {
                x.index.unwrap_or(0) > 0 && x.index.unwrap_or(0) < meta.parent_index.unwrap_or(0)
            })
            .collect();
        earlier.sort_by_key(|x| std::cmp::Reverse(x.index));
        for se in earlier {
            if let Ok(list) = api.fetch_episodes(&base, &token, &se.rating_key).await {
                let found = !list.is_empty();
                eps.insert(se.rating_key.clone(), list);
                if found {
                    break;
                }
            }
        }
        let key = klex_core::playback::markers::prev_episode_key(
            &meta,
            |k| eps.get(k).cloned().unwrap_or_default(),
            |_| seasons.clone(),
        )?;
        let (sk, ep) = eps.iter().find_map(|(sk, l)| {
            l.iter()
                .find(|e| e.rating_key == key)
                .map(|e| (sk.clone(), e.clone()))
        })?;
        let se = ep
            .season_index
            .or_else(|| {
                seasons
                    .iter()
                    .find(|x| x.rating_key == sk)
                    .and_then(|x| x.index)
            })
            .or(meta.parent_index);
        let label = match (se, ep.episode_index) {
            (Some(a), Some(b)) => format!("S{a} E{b} · {}", ep.title),
            _ => ep.title.clone(),
        };
        Some((key, label))
    })
}

/// Plex preview thumbnails (BIF) for the part, when the server made them.
fn fetch_bif(
    ctx: &egui::Context,
    s: &Session,
    meta: &klex_core::model::PlexPlaybackMeta,
) -> Pending<Option<Vec<u8>>> {
    let part = meta.part_id.clone().filter(|_| meta.has_preview_thumbs)?;
    let http = s.plex_api().cloned()?;
    let (base, token) = (s.base(), s.token());
    rt::task(ctx, async move {
        let url = format!("{base}/library/parts/{part}/indexes/sd");
        http.get_bytes(&url, &token).await.ok()
    })
}

fn player_prefs(s: &Settings) -> PlayerPrefs {
    PlayerPrefs {
        subtitle_size: s.subtitle_size,
        subtitle_style: s.subtitle_style,
        subtitle_color: s.subtitle_color,
        subtitle_delay_ms: 0,
        audio_delay_ms: s.default_audio_delay_ms,
        volume: 100 + s.volume_boost_db.clamp(0, 100),
        vocal_boost: s.vocal_boost,
        stereo_downmix: s.stereo_downmix,
        night_dim_percent: s.night_dim_percent,
        audio_passthrough: s.audio_passthrough,
        hdr_enabled: s.hdr_enabled,
        quality_id: s.quality_id.clone(),
        auto_skip_intro: s.auto_skip_intro,
        auto_skip_credits: s.auto_skip_credits,
        auto_play_next: s.auto_play_next,
        skip_back_sec: s.skip_back_sec,
        skip_forward_sec: s.skip_forward_sec,
        compatibility_video: !s.hdr_video_output,
        controls_hide_sec: s.controls_hide_sec(),
        show_remaining: s.show_remaining_time,
        show_room_timeline: s.show_room_timeline,
    }
}

fn store_prefs(s: &mut Settings, p: &PlayerPrefs) {
    s.subtitle_size = p.subtitle_size;
    s.subtitle_style = p.subtitle_style;
    s.subtitle_color = p.subtitle_color;
    s.default_audio_delay_ms = p.audio_delay_ms;
    s.volume_boost_db = (p.volume - 100).max(0);
    s.vocal_boost = p.vocal_boost;
    s.stereo_downmix = p.stereo_downmix;
    s.night_dim_percent = p.night_dim_percent;
    s.audio_passthrough = p.audio_passthrough;
    s.hdr_enabled = p.hdr_enabled;
    s.quality_id = p.quality_id.clone();
    s.hdr_video_output = !p.compatibility_video;
    s.show_remaining_time = p.show_remaining;
}

/// Window (HDR-capable) on Windows when the main window's handle is known; else software.
fn video_mode(_s: &Settings, parent: Option<isize>) -> VideoMode {
    match parent {
        Some(h) if cfg!(windows) => VideoMode::Window(h),
        _ => VideoMode::Software,
    }
}

/// The main window's HWND (Windows).
fn main_hwnd(frame: &eframe::Frame) -> Option<isize> {
    use raw_window_handle::{HasWindowHandle, RawWindowHandle};
    match frame.window_handle().ok()?.as_raw() {
        RawWindowHandle::Win32(h) => Some(h.hwnd.get()),
        _ => None,
    }
}

fn now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

fn device_name() -> String {
    std::env::var("COMPUTERNAME")
        .or_else(|_| std::env::var("HOSTNAME"))
        .unwrap_or_else(|_| "Klex for Windows".into())
}

pub enum SettingsAction {
    None,
    Add(klex_core::mb::MbDialect),
    AddPlex,
    Remove(String),
    Merge(bool),
    Prefer(Vec<String>),
    SignOutAll,
    SyncServer(String),
    RoomName(String),
    DlLimit(i64),
    DlParallel(i32),
    DlFolder(String),
    SwitchUser,
    /// Playback defaults and the like: the edited settings.
    Apply(Box<Settings>),
    Unlink(&'static str),
    Relink(&'static str),
    ResetViewer,
    CheckUpdates,
    ClearCache,
    SecureOnly(bool),
    /// Server id, pinned address (None = Automatic).
    Endpoint(String, Option<String>),
}

/// TEST ONLY (debug builds, `KLEX_TEST_SECRETS=<file>`): a JSON file of secrets for rig runs.
#[cfg(debug_assertions)]
struct TestFileStore(std::path::PathBuf);

#[cfg(debug_assertions)]
impl TestFileStore {
    fn read(&self) -> std::collections::HashMap<String, String> {
        std::fs::read_to_string(&self.0)
            .ok()
            .and_then(|t| serde_json::from_str(&t).ok())
            .unwrap_or_default()
    }
}

#[cfg(debug_assertions)]
impl SecretStore for TestFileStore {
    fn get(&self, key: &str) -> Option<String> {
        self.read().get(key).cloned()
    }
    fn set(&self, key: &str, value: &str) -> Result<(), String> {
        let mut m = self.read();
        m.insert(key.into(), value.into());
        std::fs::write(
            &self.0,
            serde_json::to_string(&m).map_err(|e| e.to_string())?,
        )
        .map_err(|e| e.to_string())
    }
    fn delete(&self, key: &str) {
        let mut m = self.read();
        m.remove(key);
        let _ = std::fs::write(&self.0, serde_json::to_string(&m).unwrap_or_default());
    }
}

fn plex_source() -> klex_core::sources::Source {
    klex_core::sources::Source {
        id: klex_core::sources::PLEX_ID.into(),
        kind: klex_core::model::Backend::Plex,
        url: "https://plex.tv".into(),
        user_id: String::new(),
        user_name: String::new(),
        server_id: String::new(),
        server_name: "Plex".into(),
    }
}

/// "PLEX" / "JF" / "EMBY" for a server id.
pub(crate) fn source_tag(server_id: Option<&str>) -> &'static str {
    match server_id {
        Some(s) if s.starts_with("jf:") => "JF",
        Some(s) if s.starts_with("emby:") => "EMBY",
        _ => "PLEX",
    }
}

/// Settings › Sources, Merge libraries, Preferred source, account.
fn settings_ui(
    ui: &mut egui::Ui,
    s: &Session,
    form: &mut (String, String),
    dl_folder: &mut String,
    update_status: &str,
) -> SettingsAction {
    let mut action = SettingsAction::None;
    egui::ScrollArea::vertical()
        .id_salt("settings")
        .show(ui, |ui| {
            ui.heading("Settings");
            ui.add_space(10.0);
            widgets::row_title(ui, "Sources");
            for src in &s.settings.sources {
                ui.horizontal(|ui| {
                    let loaded = s.servers.iter().any(|(x, _)| {
                        x.client_identifier == src.id || (src.is_plex() && x.is_plex())
                    });
                    let name = if src.is_plex() {
                        s.servers
                            .iter()
                            .find(|(x, _)| x.is_plex())
                            .map(|(x, _)| x.name.clone())
                            .unwrap_or_else(|| "Plex".into())
                    } else {
                        src.server_name.clone()
                    };
                    ui.label(RichText::new(format!("{}  ·  {}", name, src.tag())).size(17.0));
                    if !src.user_name.is_empty() {
                        ui.label(RichText::new(&src.user_name).color(theme::MUTED));
                    }
                    if !loaded {
                        ui.label(RichText::new("not reachable").color(theme::CORAL));
                    }
                    if widgets::button(ui, "Sign out").clicked() {
                        action = SettingsAction::Remove(src.id.clone());
                    }
                });
            }
            ui.horizontal(|ui| {
                if !s.settings.sources.iter().any(|x| x.is_plex())
                    && widgets::button(ui, "Add Plex").clicked()
                {
                    action = SettingsAction::AddPlex;
                }
                if widgets::button(ui, "Add Jellyfin").clicked() {
                    action = SettingsAction::Add(klex_core::mb::MbDialect::Jellyfin);
                }
                if widgets::button(ui, "Add Emby").clicked() {
                    action = SettingsAction::Add(klex_core::mb::MbDialect::Emby);
                }
            });
            if s.servers.len() > 1 {
                widgets::row_title(ui, "Merge libraries");
                let on = s.settings.merge_libraries.unwrap_or(true);
                if widgets::chip(
                    ui,
                    if on {
                        "On: one Home, Movies and TV Shows"
                    } else {
                        "Off: each source on its own"
                    },
                    on,
                )
                .clicked()
                {
                    action = SettingsAction::Merge(!on);
                }
                widgets::row_title(ui, "Preferred source");
                ui.horizontal_wrapped(|ui| {
                    if widgets::chip(ui, "Best quality", s.settings.preferred_sources.is_empty())
                        .clicked()
                    {
                        action = SettingsAction::Prefer(vec![]);
                    }
                    for (srv, _) in &s.servers {
                        let id = klex_core::merge::source_id_of(Some(&srv.client_identifier));
                        if widgets::chip(
                            ui,
                            &srv.name,
                            s.settings.preferred_sources.first() == Some(&id),
                        )
                        .clicked()
                        {
                            action = SettingsAction::Prefer(vec![id]);
                        }
                    }
                });
            }
            if s.settings.sources.iter().any(|x| x.is_plex()) {
                widgets::row_title(ui, "Plex user");
                ui.horizontal(|ui| {
                    ui.label(
                        s.settings
                            .home_user_title
                            .clone()
                            .unwrap_or_else(|| "Account owner".into()),
                    );
                    if widgets::button(ui, "Switch user").clicked() {
                        action = SettingsAction::SwitchUser;
                    }
                });
            }
            if s.servers.iter().any(|(x, _)| x.is_plex()) {
                widgets::row_title(ui, "Server connection");
                let secure = s.settings.secure_connections_only;
                if widgets::chip(
                    ui,
                    if secure {
                        "Secure connections only: on"
                    } else {
                        "Secure connections only: off"
                    },
                    secure,
                )
                .clicked()
                {
                    action = SettingsAction::SecureOnly(!secure);
                }
                for (srv, _) in s.servers.iter().filter(|(x, _)| x.is_plex()) {
                    let pinned = s.settings.server_endpoints.get(&srv.client_identifier);
                    ui.label(
                        RichText::new(format!("{} · now {}", srv.name, srv.base_url))
                            .color(theme::MUTED),
                    );
                    ui.horizontal_wrapped(|ui| {
                        if widgets::chip(ui, "Automatic", pinned.is_none()).clicked() {
                            action = SettingsAction::Endpoint(srv.client_identifier.clone(), None);
                        }
                        for c in klex_core::plex::connections::allowed(&srv.connections, secure) {
                            let chosen = pinned == Some(&c.uri);
                            if widgets::chip(ui, &klex_core::plex::connections::label(&c), chosen)
                                .on_hover_text(klex_core::plex::connections::detail(&c))
                                .clicked()
                            {
                                action = SettingsAction::Endpoint(
                                    srv.client_identifier.clone(),
                                    Some(c.uri.clone()),
                                );
                            }
                        }
                    });
                }
            }
            widgets::row_title(ui, "Downloads");
            ui.horizontal_wrapped(|ui| {
                ui.label("Storage limit");
                for gb in dl::LIMIT_OPTIONS_GB {
                    if widgets::chip(
                        ui,
                        &dl::limit_label(gb),
                        s.settings.download_limit_gb as i64 == gb,
                    )
                    .clicked()
                    {
                        action = SettingsAction::DlLimit(gb);
                    }
                }
            });
            ui.horizontal(|ui| {
                ui.label("Downloads at once");
                for n in 1..=3 {
                    if widgets::chip(ui, &n.to_string(), s.settings.download_parallel == n)
                        .clicked()
                    {
                        action = SettingsAction::DlParallel(n);
                    }
                }
            });
            ui.horizontal(|ui| {
                ui.label("Folder");
                ui.add(egui::TextEdit::singleline(dl_folder).desired_width(420.0));
                if widgets::button(ui, "Save").clicked() {
                    action = SettingsAction::DlFolder(dl_folder.clone());
                }
            });
            playback_rows(ui, &s.settings, &mut action);
            widgets::row_title(ui, "Connected services");
            for (id, name, linked, url) in [
                (
                    "seerr",
                    "Seerr (Discover)",
                    s.settings.seerr_linked_as.clone(),
                    s.settings.seerr_url.clone(),
                ),
                (
                    "tautulli",
                    "Tautulli (Activity)",
                    s.settings.tautulli_linked_as.clone(),
                    s.settings.tautulli_url.clone(),
                ),
            ] {
                ui.horizontal(|ui| {
                    ui.label(RichText::new(name).size(16.0));
                    match (&linked, &url) {
                        (Some(who), Some(u)) => {
                            ui.label(
                                RichText::new(format!("linked as {who} · {u}")).color(theme::MUTED),
                            );
                            if widgets::button(ui, "Relink").clicked() {
                                action = SettingsAction::Relink(id);
                            }
                            if widgets::button(ui, "Unlink").clicked() {
                                action = SettingsAction::Unlink(id);
                            }
                        }
                        _ => {
                            ui.label(RichText::new("not linked").color(theme::MUTED));
                            if widgets::button(ui, "Link").clicked() {
                                action = SettingsAction::Relink(id);
                            }
                        }
                    }
                });
            }
            widgets::row_title(ui, "Watch party");
            ui.horizontal(|ui| {
                ui.label("Sync server");
                ui.add(egui::TextEdit::singleline(&mut form.0).desired_width(320.0));
                if widgets::button(ui, "Save").clicked() {
                    action = SettingsAction::SyncServer(form.0.clone());
                }
                if widgets::button(ui, "Default").clicked() {
                    action = SettingsAction::SyncServer(ks::errors::DEFAULT_SYNC_URL.into());
                }
            });
            ui.label(
                RichText::new("Leave it empty to turn watch parties off.").color(theme::MUTED),
            );
            ui.horizontal(|ui| {
                ui.label("Your name in rooms");
                ui.add(
                    egui::TextEdit::singleline(&mut form.1)
                        .hint_text(device_name())
                        .desired_width(240.0),
                );
                if widgets::button(ui, "Save").clicked() {
                    action = SettingsAction::RoomName(form.1.clone());
                }
            });
            widgets::row_title(ui, "Updates");
            ui.horizontal(|ui| {
                ui.label(format!("Klex for Windows {}", crate::update::VERSION));
                if widgets::chip(ui, "Check automatically", s.settings.auto_update_check).clicked()
                {
                    let mut n = s.settings.clone();
                    n.auto_update_check = !n.auto_update_check;
                    action = SettingsAction::Apply(Box::new(n));
                }
                if widgets::button(ui, "Check for updates").clicked() {
                    action = SettingsAction::CheckUpdates;
                }
            });
            if !update_status.is_empty() {
                ui.label(RichText::new(update_status).color(theme::MUTED));
            }
            widgets::row_title(ui, "Account");
            ui.label(
                RichText::new(format!("Klex for Windows {}", env!("CARGO_PKG_VERSION")))
                    .color(theme::MUTED),
            );
            ui.horizontal(|ui| {
                if widgets::button(ui, "Reset viewer settings").clicked() {
                    action = SettingsAction::ResetViewer;
                }
                if widgets::button(ui, "Clear cache").clicked() {
                    action = SettingsAction::ClearCache;
                }
            });
            if widgets::button(ui, "Sign out of everything").clicked() {
                action = SettingsAction::SignOutAll;
            }
        });
    action
}

/// The room connection: the server from Settings, and an `auth` for every signed-in source,
/// read at each connect (tokens never leave the credential store otherwise).
fn new_room(ctx: &egui::Context, settings: &Settings, secrets: Arc<dyn SecretStore>) -> Room {
    let sources = settings.sources.clone();
    let device_id = settings.client_identifier.clone();
    let opening: ks::socket::Opening = Arc::new(move || {
        let creds: Vec<ks::Cred> = sources
            .iter()
            .filter_map(|src| {
                if src.is_plex() {
                    let t = secrets
                        .get(secrets::PLEX_ACTIVE_TOKEN)
                        .or_else(|| secrets.get(secrets::PLEX_ACCOUNT_TOKEN))?;
                    return Some(ks::Cred::plex(&t));
                }
                let t = secrets.get(&secrets::source_token_key(&src.id))?;
                Some(match src.dialect()? {
                    klex_core::mb::MbDialect::Jellyfin => ks::Cred::jellyfin(&t, &src.url),
                    klex_core::mb::MbDialect::Emby => {
                        ks::Cred::emby(&t, &src.url, &src.user_id, &device_id)
                    }
                })
            })
            .collect();
        ks::auth_for(&creds)
    });
    let c = ctx.clone();
    Room::new(
        rt::rt().handle(),
        settings.sync_server_url(),
        opening,
        Arc::new(move || c.request_repaint()),
        settings
            .room_name
            .clone()
            .filter(|n| !n.trim().is_empty())
            .unwrap_or_else(device_name),
    )
}

/// What a host is playing, as its `state` frames name it.
fn host_item(s: &Session, p: &PlaybackSession) -> HostItem {
    let sid = p.lib.server_id.clone();
    let backend = if sid.starts_with("jf:") {
        ks::MediaBackend::Jellyfin
    } else if sid.starts_with("emby:") {
        ks::MediaBackend::Emby
    } else {
        ks::MediaBackend::Plex
    };
    let m = &p.meta;
    let info = ks::MediaInfo {
        rating_key: p.rating_key.clone(),
        kind: Some(m.kind.clone()),
        grandparent_title: m.grandparent_title.clone(),
        parent_title: m.parent_title.clone(),
        parent_index: m.parent_index.map(i64::from),
        index: m.index.map(i64::from),
        year: m.year.map(i64::from),
        guid: m.guid.clone(),
        duration_ms: m.duration_ms,
    };
    HostItem {
        media: ks::host_media(
            Some(&p.rating_key),
            Some(&m.kind),
            Some(&m.title),
            Some(&info),
            backend,
        ),
        rating_key: p.rating_key.clone(),
        source: ks::SourceRef {
            server_name: s.server_name(Some(&sid)),
            server_id: sid,
        },
    }
}

/// The room as the player shows it.
fn room_view(room: &Room) -> Option<RoomView> {
    if room.mode() == SyncMode::None {
        return None;
    }
    let me = room.session.self_id.clone();
    Some(RoomView {
        key: room.session.room_key.clone(),
        hosting: room.mode() == SyncMode::Host,
        live: room.is_open(),
        peers: room
            .session
            .peers
            .iter()
            .filter(|p| Some(&p.id) != me.as_ref())
            .map(|p| (widgets::plain(&p.name), p.pos_ms, p.role == "host"))
            .collect(),
        chat: room.session.chat.iter().cloned().collect(),
        channel: room
            .session
            .channel
            .as_ref()
            .map(|c| (c.name.clone(), c.can_control)),
    })
}

/// The mpv player as the room sees it.
struct RoomAdapter<'a>(Option<&'a mut PlaybackSession>);

impl RoomPlayer for RoomAdapter<'_> {
    fn loaded_key(&self) -> Option<String> {
        self.0.as_ref().map(|p| p.rating_key.clone())
    }
    fn position_ms(&self) -> i64 {
        self.0
            .as_ref()
            .map(|p| p.player.state().pos_ms)
            .unwrap_or(0)
    }
    fn buffered_ms(&self) -> i64 {
        self.0
            .as_ref()
            .map(|p| {
                let st = p.player.state();
                st.pos_ms + if st.buffering { 0 } else { 10_000 }
            })
            .unwrap_or(0)
    }
    fn duration_ms(&self) -> i64 {
        self.0
            .as_ref()
            .map(|p| p.player.state().dur_ms)
            .unwrap_or(0)
    }
    fn play_intent(&self) -> bool {
        self.0.as_ref().is_some_and(|p| !p.player.state().paused)
    }
    fn phase(&self) -> PlayerPhase {
        match &self.0 {
            None => PlayerPhase::Idle,
            Some(p) => {
                let st = p.player.state();
                if st.ended {
                    PlayerPhase::Ended
                } else if !st.loaded || st.buffering {
                    PlayerPhase::Buffering
                } else {
                    PlayerPhase::Ready
                }
            }
        }
    }
    fn set_play(&mut self, play: bool) {
        if let Some(p) = &self.0 {
            p.player.remote_pause(!play);
        }
    }
    fn seek(&mut self, ms: i64) {
        if let Some(p) = &self.0 {
            p.player.remote_seek(ms);
        }
    }
    fn set_speed(&mut self, speed: f32) {
        if let Some(p) = &self.0 {
            p.player.set_speed(speed);
        }
    }
}

impl eframe::App for KlexApp {
    /// Transparent: every main-window screen paints its own background, and the player's
    /// overlay viewport must let the video window show through.
    fn clear_color(&self, _visuals: &egui::Visuals) -> [f32; 4] {
        [0.0; 4]
    }

    fn ui(&mut self, ui: &mut egui::Ui, frame: &mut eframe::Frame) {
        let ctx = ui.ctx().clone();
        crate::ui::focus::track(&ctx);
        #[cfg(debug_assertions)]
        {
            if let Some(f) = self.frame_stats.as_mut() {
                f.tick(&ctx);
            }
            if let Some(g) = self.gallery.as_mut() {
                egui::CentralPanel::default()
                    .frame(egui::Frame::NONE.fill(theme::BG).inner_margin(32))
                    .show(ui, |ui| g.ui(ui));
                return;
            }
        }
        self.images.pump(&ctx);
        match &mut self.stage {
            Stage::Local(path, player) => {
                if player.is_none() {
                    let lib = match &self.mpv {
                        Ok(l) => l.clone(),
                        Err(e) => {
                            egui::CentralPanel::default().show(ui, |ui| {
                                widgets::status(
                                    ui,
                                    &format!("The player is unavailable: {e}"),
                                    false,
                                )
                            });
                            return;
                        }
                    };
                    let mut prefs = player_prefs(&self.settings);
                    prefs.auto_play_next = false;
                    let req = LoadRequest {
                        url: path.clone(),
                        headers: vec![],
                        start_ms: 0,
                        title: std::path::Path::new(path)
                            .file_name()
                            .map(|f| f.to_string_lossy().into_owned())
                            .unwrap_or_default(),
                        subtitle: String::new(),
                        sidecars: vec![],
                        markers: vec![],
                        chapters: vec![],
                        mode: if prefs.compatibility_video {
                            VideoMode::Software
                        } else {
                            video_mode(&self.settings, main_hwnd(frame))
                        },
                        prefs,
                        stream_note: "Local file".into(),
                        hdr_format: None,
                        source_tier: None,
                    };
                    match Player::start(lib, &ctx, req) {
                        Ok(p) => *player = Some(Box::new(p)),
                        Err(e) => {
                            eprintln!("klex: can't play {path}: {e}");
                            ctx.send_viewport_cmd(egui::ViewportCommand::Close);
                            return;
                        }
                    }
                }
                if let Some(p) = player {
                    let a = egui::CentralPanel::default()
                        .frame(egui::Frame::NONE.fill(egui::Color32::BLACK))
                        .show(ui, |ui| p.ui(ui))
                        .inner;
                    if matches!(a, PlayerAction::Close | PlayerAction::PlayNext(_)) {
                        ctx.send_viewport_cmd(egui::ViewportCommand::Close);
                    }
                }
            }
            Stage::Boot(p) => {
                if let Some(check) = ready(p) {
                    if check == TokenCheck::Rejected {
                        self.secrets.delete(secrets::PLEX_ACCOUNT_TOKEN);
                        self.sign_in_screen();
                    } else {
                        self.who_or_connect(&ctx, false);
                    }
                }
                egui::CentralPanel::default()
                    .show(ui, |ui| widgets::status(ui, "Checking sign-in…", false));
            }
            Stage::Who(w) => {
                let api = PlexApi::new(self.http.clone(), "", &self.settings.client_identifier);
                let tok = self
                    .secrets
                    .get(secrets::PLEX_ACCOUNT_TOKEN)
                    .unwrap_or_default();
                let r = egui::CentralPanel::default()
                    .show(ui, |ui| w.ui(ui, &api, &tok))
                    .inner;
                match r {
                    crate::screens::who::WhoResult::None => {}
                    crate::screens::who::WhoResult::Skip => self.connect(&ctx),
                    crate::screens::who::WhoResult::Picked(token, user) => {
                        let _ = self.secrets.set(secrets::PLEX_ACTIVE_TOKEN, &token);
                        self.settings.home_user_id = Some(user.id.clone());
                        self.settings.home_user_title = Some(user.title.clone());
                        self.save_settings();
                        self.toast = Some((format!("Watching as {}", user.title), Instant::now()));
                        self.connect(&ctx);
                    }
                }
            }
            Stage::AddSource(a) => {
                let (http, dev, id) = (
                    self.http.clone(),
                    device_name(),
                    self.settings.client_identifier.clone(),
                );
                let r = egui::CentralPanel::default()
                    .show(ui, |ui| a.ui(ui, &http, &dev, &id))
                    .inner;
                match r {
                    crate::screens::add_source::AddResult::None => {}
                    crate::screens::add_source::AddResult::Cancel => {
                        if self.settings.sources.is_empty() {
                            self.sign_in_screen();
                        } else {
                            self.connect(&ctx);
                        }
                    }
                    crate::screens::add_source::AddResult::Done {
                        dialect,
                        url,
                        info,
                        sign_in,
                    } => {
                        let id =
                            dialect.server_key(sign_in.server_id.as_deref().unwrap_or(&info.id));
                        let _ = self
                            .secrets
                            .set(&secrets::source_token_key(&id), &sign_in.token);
                        klex_core::sources::upsert(
                            &mut self.settings.sources,
                            klex_core::sources::Source {
                                id,
                                kind: if dialect == klex_core::mb::MbDialect::Emby {
                                    klex_core::model::Backend::Emby
                                } else {
                                    klex_core::model::Backend::Jellyfin
                                },
                                url,
                                user_id: sign_in.user_id,
                                user_name: sign_in.user_name,
                                server_id: info.id,
                                server_name: info.name,
                            },
                        );
                        self.save_settings();
                        self.connect(&ctx);
                    }
                }
            }
            Stage::SignIn(_) => {
                egui::CentralPanel::default().show(ui, |ui| self.sign_in_ui(ui));
            }
            Stage::Connecting(p, msg) => {
                if let Some(r) = ready(p) {
                    match r {
                        Ok(c) => {
                            let mut servers = vec![];
                            let mut sections = vec![];
                            for (server, lib, secs) in c.servers {
                                if server.is_plex() {
                                    self.settings.last_server_id =
                                        Some(server.client_identifier.clone());
                                }
                                for mut sec in secs {
                                    sec.server_id = Some(server.client_identifier.clone());
                                    sections.push(sec);
                                }
                                servers.push((server, lib));
                            }
                            self.save_settings();
                            let (server, api) = servers[0].clone();
                            let session = Session {
                                api,
                                server,
                                sections,
                                settings: self.settings.clone(),
                                servers,
                                errors: c.errors,
                            };
                            let mut m = Main {
                                session,
                                root: Root::Home,
                                stack: vec![],
                                history: Default::default(),
                                transition: Default::default(),
                                sidebar: Default::default(),
                                loading_play: None,
                                playback: None,
                                offline: false,
                            };
                            self.feed_download_servers(&m.session);
                            self.flush_progress(&m.session);
                            Self::open_root(&mut m, Root::Home, &ctx);
                            self.stage = Stage::Main(Box::new(m));
                            return;
                        }
                        Err(e) => {
                            // Offline with downloads: straight to them (Android EXTRA_OFFLINE).
                            if !self.downloads.entries().is_empty() {
                                let session = offline_session(&self.http, &self.settings);
                                let mut m = Main {
                                    session,
                                    root: Root::Downloads,
                                    stack: vec![],
                                    history: Default::default(),
                                    transition: Default::default(),
                                    sidebar: Default::default(),
                                    loading_play: None,
                                    playback: None,
                                    offline: true,
                                };
                                Self::open_root(&mut m, Root::Downloads, &ctx);
                                self.stage = Stage::Main(Box::new(m));
                                self.toast = Some((
                                    format!("Offline – only downloads are available ({e})"),
                                    Instant::now(),
                                ));
                                return;
                            }
                            *msg = e
                        }
                    }
                }
                let (msg, waiting) = (msg.clone(), p.is_some());
                let mut retry = false;
                let mut out = false;
                egui::CentralPanel::default().show(ui, |ui| {
                    retry = widgets::status(ui, &msg, !waiting);
                    if !waiting {
                        ui.vertical_centered(|ui| out = widgets::button(ui, "Sign out").clicked());
                    }
                });
                if retry {
                    self.connect(&ctx);
                }
                if out {
                    self.sign_out();
                }
            }
            Stage::Main(_) => self.main_ui(ui, main_hwnd(frame)),
        }
        // The updater, on every screen (a desktop that hasn't signed in still gets updates); it
        // never offers over playback or in a room, and not while a local file plays.
        if !matches!(self.stage, Stage::Local(..)) {
            let busy = matches!(&self.stage, Stage::Main(m) if m.playback.is_some() || m.loading_play.is_some())
                || self
                    .room
                    .as_ref()
                    .is_some_and(|r| r.mode() != SyncMode::None);
            if self.updater.ui(&ctx, &mut self.settings, busy) {
                self.save_settings();
            }
        }
        if let Some((t, at)) = &self.toast
            && !crate::ui::feedback::toast(&ctx, t, *at, Duration::from_secs(6))
        {
            self.toast = None;
        }
    }
}

/// The download engine, in Settings' folder or `%LOCALAPPDATA%\\Klex\\downloads`.
fn open_downloads(
    ctx: &egui::Context,
    settings: &Settings,
    servers: Arc<std::sync::Mutex<std::collections::HashMap<String, (String, String)>>>,
) -> Engine {
    let data = settings::data_dir();
    let chosen = settings
        .download_root
        .as_ref()
        .map(std::path::PathBuf::from);
    let root = dl::choose_root(chosen.as_deref(), &data, &[data.join("cache")])
        .unwrap_or_else(|| data.join(dl::DIR_NAME));
    let c = ctx.clone();
    let engine = Engine::open(
        rt::rt().handle(),
        root,
        klex_core::http::download_client(),
        Arc::new(move |sid: &str| servers.lock().ok()?.get(sid).cloned()),
        settings.download_parallel.max(1) as usize,
        Arc::new(move || c.request_repaint()),
    );
    // ✅ Nothing starts before the servers are known (their address and token come with the
    // connect): a download resumed at start-up used to fail with "Sign in again".
    engine.set_waiting(Some("Waiting for the server".into()));
    engine
}

/// No server reached: a session that only holds the settings (Downloads works without one).
fn offline_session(http: &Http, settings: &Settings) -> Session {
    let api = PlexApi::new(http.clone(), "", &settings.client_identifier);
    let server = PlexServer {
        name: "Offline".into(),
        client_identifier: String::new(),
        base_url: String::new(),
        candidates: vec![],
        access_token: String::new(),
        connections: vec![],
        kind: klex_core::model::Backend::Plex,
        owned: false,
    };
    Session {
        api: Lib::plex(api, ""),
        server,
        sections: vec![],
        settings: settings.clone(),
        servers: vec![],
        errors: vec![],
    }
}

/// Metadata, subtitles and the offline check for each title, skipping ones already downloaded.
fn prepare_downloads(
    ctx: &egui::Context,
    s: &Session,
    keys: Vec<String>,
    engine: &Engine,
) -> Pending<Result<Prepared, String>> {
    let api = s.plex_api().cloned()?;
    let (base, token, sid, name) = (
        s.base(),
        s.token(),
        s.server.client_identifier.clone(),
        s.server.name.clone(),
    );
    let keys: Vec<String> = keys
        .into_iter()
        .filter(|k| !engine.has(&dl::id_for(&sid, k)))
        .collect();
    rt::task(ctx, async move {
        if keys.is_empty() {
            return Ok((vec![], vec!["Already in Downloads".into()]));
        }
        let mut items = vec![];
        let mut warnings = vec![];
        for key in keys {
            let xml = api
                .fetch_playback_meta_xml(&base, &token, &key)
                .await
                .map_err(|e| describe(&e))?;
            let meta = klex_core::plex::playback_parser::parse_xml(&xml, &key)
                .map_err(|e| e.to_string())?;
            if let Some(w) = dl::offline_warning(&meta) {
                warnings.push(w);
            }
            let Some(mut rec) = dl::record_from_meta(&sid, Some(&name), &meta, now_ms()) else {
                continue;
            };
            let mut files = vec![];
            for (st, path, ext) in dl::sidecars(&meta) {
                let url = format!("{}{}", base.trim_end_matches('/'), path);
                if let Ok(bytes) = api.get_bytes(&url, &token).await {
                    let file = dl::subtitle_file_name(&st.id, ext);
                    rec.subtitles.push(dl::SubtitleFile {
                        stream_id: st.id.clone(),
                        language: st.language.clone(),
                        language_code: st.language_code.clone(),
                        codec: st.codec.clone(),
                        title: st.title.clone(),
                        file: file.clone(),
                    });
                    files.push((format!("{}/{file}", dl::SUBS_DIR), bytes));
                }
            }
            items.push((rec, dl::scrub(&xml, Some(&token)), files));
        }
        Ok((items, warnings))
    })
}

fn queue_downloads(engine: &Engine, items: Vec<PreparedItem>) {
    for (rec, xml, files) in items {
        let dir = dl::item_dir(engine.root(), &rec.id);
        for (rel, bytes) in files {
            let path = dir.join(rel);
            if let Some(p) = path.parent() {
                let _ = std::fs::create_dir_all(p);
            }
            let _ = std::fs::write(path, bytes);
        }
        let _ = engine.add(rec, Some(&xml), None);
    }
}

/// Play a finished download from disk with its stored metadata (markers, chapters) and subtitles.
fn start_local(
    ctx: &egui::Context,
    s: &Session,
    engine: &Engine,
    id: &str,
    from_start: bool,
    mode: VideoMode,
) -> Pending<PlayStart> {
    let entry = engine.entries().into_iter().find(|e| e.record.id == id)?;
    let path = engine.media_path(id)?;
    let dir = dl::item_dir(engine.root(), id);
    let (lib, settings, id) = (s.api.clone(), s.settings.clone(), id.to_string());
    let prefs = player_prefs(&settings);
    rt::task(ctx, async move {
        let r = entry.record;
        let xml = std::fs::read_to_string(dir.join(dl::META_FILE)).unwrap_or_default();
        let meta =
            klex_core::plex::playback_parser::parse_xml(&xml, &r.rating_key).unwrap_or_else(|_| {
                klex_core::model::PlexPlaybackMeta {
                    rating_key: r.rating_key.clone(),
                    title: r.title.clone(),
                    kind: r.kind.clone(),
                    duration_ms: r.duration_ms,
                    ..Default::default()
                }
            });
        let sidecars = r
            .subtitles
            .iter()
            .map(|sf| {
                let on = settings.subtitles_on
                    && settings.subtitle_language.as_deref().is_none_or(|l| {
                        sf.language_code.as_deref() == Some(l) || sf.language.as_deref() == Some(l)
                    });
                (
                    dir.join(dl::SUBS_DIR).join(&sf.file).display().to_string(),
                    sf.title
                        .clone()
                        .or(sf.language.clone())
                        .unwrap_or_else(|| sf.file.clone()),
                    sf.language_code.clone().unwrap_or_default(),
                    on,
                )
            })
            .collect();
        let subtitle = if r.is_episode() {
            [
                r.show_title.clone(),
                dl::episode_code(r.season_number, r.episode_number),
            ]
            .into_iter()
            .flatten()
            .collect::<Vec<_>>()
            .join(" · ")
        } else {
            r.year.map(|y| y.to_string()).unwrap_or_default()
        };
        let mode = if prefs.compatibility_video {
            VideoMode::Software
        } else {
            mode
        };
        Ok(Started {
            req: LoadRequest {
                url: path.display().to_string(),
                headers: vec![],
                start_ms: if from_start { 0 } else { r.resume_ms },
                title: r.title.clone(),
                subtitle,
                sidecars,
                markers: meta.markers.clone(),
                chapters: meta.chapters.clone(),
                prefs,
                mode,
                stream_note: "Downloaded".into(),
                hdr_format: meta.hdr_format().map(str::to_string),
                source_tier: klex_core::playback::quality::source_tier(
                    meta.source_width,
                    meta.source_height,
                ),
            },
            rating_key: r.rating_key.clone(),
            transcode: false,
            dur: r.duration_ms,
            meta,
            lib,
            base: String::new(),
            token: String::new(),
            mb: None,
            local: Some(id),
        })
    })
}

/// Progress made on downloads goes to each reachable server: a scrobble, or a `stopped`
/// timeline at the position; cleared only on success (Android `ProgressSync`).
fn flush_progress(s: &Session, engine: &Engine) {
    for rec in dl::pending(&engine.entries()) {
        let Some((srv, lib)) = s
            .servers
            .iter()
            .find(|(x, _)| x.client_identifier == rec.server_id)
        else {
            continue;
        };
        let Some(api) = lib.as_plex().cloned() else {
            continue;
        };
        let (base, token, engine) = (
            srv.base_url.clone(),
            srv.access_token.clone(),
            engine.clone(),
        );
        rt::fire(async move {
            let Some(p) = rec.pending_report else { return };
            let ok = if p.scrobble {
                api.set_watched(&base, &token, &rec.rating_key, true)
                    .await
                    .is_ok()
            } else {
                api.send_timeline(
                    &base,
                    &token,
                    &rec.rating_key,
                    TimelineState::Stopped,
                    p.pos_ms,
                    p.dur_ms,
                    &format!("klexdl_{}", rec.id),
                )
                .await
                .is_ok()
            };
            if ok && let Some(cur) = engine.entries().into_iter().find(|e| e.record.id == rec.id) {
                // Keep a report queued while this one was on its way.
                if cur.record.pending_report == Some(p) {
                    engine.update_record(dl::DownloadRecord {
                        pending_report: None,
                        ..cur.record
                    });
                }
            }
        });
    }
}

/// The Seerr client from Settings' URL and mode and the secret in the credential store.
fn seerr_client(
    settings: &Settings,
    secrets: &dyn SecretStore,
) -> Option<klex_core::seerr::SeerrClient> {
    use klex_core::seerr as sr;
    let url = settings.seerr_url.clone()?;
    let auth = sr::SeerrAuth::from_id(settings.seerr_auth.as_deref()?)?;
    let secret = secrets.get(if auth == sr::SeerrAuth::ApiKey {
        sr::SECRET_API_KEY
    } else {
        sr::SECRET_SESSION
    })?;
    Some(sr::SeerrClient::new(
        klex_core::http::download_client(),
        &url,
        auth,
        &secret,
    ))
}

/// The Tautulli client from Settings (proxy mode needs no key; direct mode's is in the store).
fn tautulli_client(
    settings: &Settings,
    secrets: &dyn SecretStore,
) -> Option<klex_core::tautulli::TautulliClient> {
    use klex_core::tautulli as tt;
    let url = settings.tautulli_url.clone()?;
    let proxy = settings.tautulli_mode.as_deref() == Some(tt::MODE_PROXY);
    let key = if proxy {
        String::new()
    } else {
        secrets.get(tt::SECRET_API_KEY)?
    };
    Some(tt::TautulliClient::new(
        klex_core::http::download_client(),
        &url,
        proxy,
        &key,
    ))
}

/// A Settings toggle chip: label, on, flip.
type Toggle = (&'static str, bool, fn(&mut Settings));

/// Settings › Playback: the defaults every title starts from (Android's Playback section).
fn playback_rows(ui: &mut egui::Ui, st: &Settings, action: &mut SettingsAction) {
    use klex_core::playback::quality;
    widgets::row_title(ui, "Playback");
    let mut edit = |f: &dyn Fn(&mut Settings)| {
        let mut n = st.clone();
        f(&mut n);
        *action = SettingsAction::Apply(Box::new(n));
    };
    ui.horizontal_wrapped(|ui| {
        ui.label("Quality");
        for q in quality::TIERS.iter() {
            if widgets::chip(ui, q.label, st.quality_id == q.id).clicked() {
                let id = q.id.to_string();
                edit(&move |n| n.quality_id = id.clone());
            }
        }
    });
    ui.horizontal_wrapped(|ui| {
        ui.label("Partly watched");
        for (id, label) in [
            (settings::resume_mode::DEFAULT, "Default"),
            (settings::resume_mode::ASK, "Ask"),
            (settings::resume_mode::RESUME, "Resume"),
            (settings::resume_mode::START, "From the start"),
        ] {
            if widgets::chip(ui, label, st.resume_mode == id).clicked() {
                edit(&move |n| n.resume_mode = id.into());
            }
        }
    });
    ui.horizontal_wrapped(|ui| {
        let toggles: [Toggle; 8] = [
            ("Subtitles on", st.subtitles_on, |n| {
                n.subtitles_on = !n.subtitles_on
            }),
            ("Skip intros", st.auto_skip_intro, |n| {
                n.auto_skip_intro = !n.auto_skip_intro
            }),
            ("Skip credits", st.auto_skip_credits, |n| {
                n.auto_skip_credits = !n.auto_skip_credits
            }),
            ("Play next episode", st.auto_play_next, |n| {
                n.auto_play_next = !n.auto_play_next
            }),
            ("HDR", st.hdr_enabled, |n| n.hdr_enabled = !n.hdr_enabled),
            ("Audio passthrough", st.audio_passthrough, |n| {
                n.audio_passthrough = !n.audio_passthrough
            }),
            ("Allow direct play", st.allow_direct_play, |n| {
                n.allow_direct_play = !n.allow_direct_play
            }),
            ("Large buffer", st.large_playback_buffer, |n| {
                n.large_playback_buffer = !n.large_playback_buffer
            }),
        ];
        for (label, on, f) in toggles {
            if widgets::chip(ui, label, on).clicked() {
                edit(&f);
            }
        }
    });
    ui.horizontal_wrapped(|ui| {
        ui.label("Skip back");
        for v in [5, 10, 15, 30] {
            if widgets::chip(ui, &format!("{v}s"), st.skip_back_sec == v).clicked() {
                edit(&move |n| n.skip_back_sec = v);
            }
        }
        ui.label("  forward");
        for v in [10, 15, 30, 60] {
            if widgets::chip(ui, &format!("{v}s"), st.skip_forward_sec == v).clicked() {
                edit(&move |n| n.skip_forward_sec = v);
            }
        }
    });
    ui.horizontal_wrapped(|ui| {
        ui.label("Video output");
        if widgets::chip(ui, "Compatibility", !st.hdr_video_output).clicked() {
            edit(&|n| n.hdr_video_output = false);
        }
        if widgets::chip(
            ui,
            "HDR-capable (experimental, Windows)",
            st.hdr_video_output,
        )
        .clicked()
        {
            edit(&|n| n.hdr_video_output = true);
        }
    });
    ui.horizontal(|ui| {
        ui.label("Subtitle language");
        let mut lang = st.subtitle_language.clone().unwrap_or_default();
        if ui
            .add(
                egui::TextEdit::singleline(&mut lang)
                    .hint_text("e.g. en")
                    .desired_width(60.0),
            )
            .lost_focus()
        {
            let l = lang.trim().to_string();
            edit(&move |n| n.subtitle_language = (!l.is_empty()).then(|| l.clone()));
        }
        ui.label("Audio language");
        let mut alang = st.audio_language.clone().unwrap_or_default();
        if ui
            .add(
                egui::TextEdit::singleline(&mut alang)
                    .hint_text("e.g. en")
                    .desired_width(60.0),
            )
            .lost_focus()
        {
            let l = alang.trim().to_string();
            edit(&move |n| n.audio_language = (!l.is_empty()).then(|| l.clone()));
        }
    });
}

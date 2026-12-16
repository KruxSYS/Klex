//! The app shell: start-up (saved token → servers), Plex PIN sign-in, the nav rail, the screen
//! stack, the player and its reports, and BACK in the Android order (Esc / Backspace).

use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, Instant};

use egui::{Key, RichText, vec2};
use klex_core::error::describe;
use klex_core::http::Http;
use klex_core::model::{PlexItem, PlexSection, PlexServer};
use klex_core::plex::api::PlexApi;
use klex_core::plex::pin::{Pin, PlexAuth, TokenCheck};
use klex_core::plex::playback::{self as pb, StableSessionIds, TimelineState, TimelineThrottle};
use klex_core::secrets::{self, SecretStore};
use klex_core::settings::{self, Settings};

use crate::images::Images;
use crate::mpv::MpvLib;
use crate::player::{LoadRequest, Player, PlayerAction};
use crate::rt::{self, Pending, ready};
use crate::screens::{details::Details, home::Home, library::Library, search::Search};
use crate::{theme, widgets};

/// The signed-in Plex server and its libraries.
#[derive(Clone)]
pub struct Session {
    pub api: PlexApi,
    pub server: PlexServer,
    pub sections: Vec<PlexSection>,
    pub settings: Settings,
}

impl Session {
    pub fn base(&self) -> String {
        self.server.base_url.clone()
    }
    pub fn token(&self) -> String {
        self.server.access_token.clone()
    }
}

/// What a screen asks the shell to do.
pub enum Action {
    None,
    Open(Box<PlexItem>),
    Play {
        rating_key: String,
        from_start: bool,
    },
    Toast(String),
    /// A cast card: that person's titles.
    Person {
        name: String,
        id: Option<String>,
    },
    /// Something was marked watched: other screens refresh.
    Changed,
}

enum Screen {
    Home(Box<Home>),
    Library(Box<Library>),
    Details(Box<Details>),
    Search(Box<Search>),
    Settings,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Root {
    Search,
    Home,
    Library(usize),
    Settings,
}

struct SignIn {
    pins: Pending<Result<(Pin, Option<Pin>), String>>,
    shown: Option<(Pin, Option<Pin>)>,
    token: Pending<Option<String>>,
    status: String,
}

/// What starting playback produces: the load request, the rating key, whether it is a
/// transcode, the duration.
type PlayStart = Result<(LoadRequest, String, bool, Option<i64>), String>;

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
}

struct Main {
    session: Session,
    root: Root,
    stack: Vec<Screen>,
    loading_play: Pending<PlayStart>,
    playback: Option<PlaybackSession>,
}

enum Stage {
    Boot(Pending<TokenCheck>),
    SignIn(SignIn),
    Connecting(
        Pending<Result<(PlexServer, Vec<PlexSection>), String>>,
        String,
    ),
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
}

const CONNECT_TIMEOUT: Duration = Duration::from_secs(30);

impl KlexApp {
    pub fn new(cc: &eframe::CreationContext<'_>, mpv: Result<Arc<MpvLib>, String>) -> KlexApp {
        theme::apply(&cc.egui_ctx);
        let http = Http::new().expect("HTTP client");
        let dir = settings::config_dir();
        let settings = settings::load(&dir);
        let _ = settings::save(&dir, &settings); // keeps the generated client id
        let (secrets, why) = secrets::open_default();
        if let Some(w) = why {
            eprintln!("klex: no OS credential store ({w}); sign-in is kept for this run only");
        }
        #[cfg(debug_assertions)]
        if let Ok(t) = std::env::var("KLEX_TEST_TOKEN") {
            // TEST ONLY (debug builds): seed the mock rig's token without a browser sign-in.
            let _ = secrets.set(secrets::PLEX_ACCOUNT_TOKEN, &t);
        }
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
        };
        app.boot(&cc.egui_ctx);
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
        let token = self
            .secrets
            .get(secrets::PLEX_ACCOUNT_TOKEN)
            .unwrap_or_default();
        let api = PlexApi::new(self.http.clone(), &token, &self.settings.client_identifier);
        let policy = self.settings.connection_policy();
        let last = self.settings.last_server_id.clone();
        let fut = async move {
            let list = api
                .fetch_servers(&policy)
                .await
                .map_err(|e| format!("Can't reach plex.tv: {}", describe(&e)))?;
            if list.servers.is_empty() {
                return Err(if list.blocked.is_empty() {
                    "No Plex server found for this account.".to_string()
                } else {
                    format!(
                        "{} only offers unencrypted connections. Turn off Settings › Secure connections only to use it.",
                        list.blocked.join(", ")
                    )
                });
            }
            let server = list
                .servers
                .iter()
                .find(|s| Some(&s.client_identifier) == last.as_ref())
                .or_else(|| list.servers.iter().find(|s| s.owned))
                .unwrap_or(&list.servers[0])
                .clone();
            api.fetch_sections_with_fallback(&server)
                .await
                .map_err(|e| format!("Can't reach {}: {}", server.name, describe(&e)))
        };
        let timed = async move {
            tokio::time::timeout(CONNECT_TIMEOUT, fut)
                .await
                .unwrap_or_else(|_| Err("Can't reach your Plex server (timed out).".into()))
        };
        self.stage = Stage::Connecting(rt::task(ctx, timed), "Connecting to Plex…".into());
    }

    fn sign_out(&mut self) {
        self.secrets.delete(secrets::PLEX_ACCOUNT_TOKEN);
        self.secrets.delete(secrets::PLEX_ACTIVE_TOKEN);
        self.settings.last_server_id = None;
        self.save_settings();
        self.sign_in_screen();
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
        let mut open: Option<String> = None;
        ui.vertical_centered(|ui| {
            ui.add_space(ui.available_height() * 0.16);
            ui.label(RichText::new("Klex").size(72.0).strong());
            ui.label(RichText::new("by KruxSYS").size(18.0).color(theme::MUTED));
            ui.add_space(36.0);
            match &si.shown {
                None => {
                    ui.label(RichText::new("Sign in with your Plex account").size(20.0));
                    ui.add_space(16.0);
                    let b = widgets::primary(ui, "Sign in with Plex");
                    if si.pins.is_none() && !b.has_focus() && ctx.memory(|m| m.focused().is_none())
                    {
                        b.request_focus();
                    }
                    if b.clicked() && si.pins.is_none() {
                        start = true;
                    }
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
                Screen::Library(Box::new(Library::new(ctx, s, s.sections[i].clone())))
            }
            Root::Settings => Screen::Settings,
        }];
    }

    fn rail(ui: &mut egui::Ui, m: &mut Main) -> Option<Root> {
        let mut pick = None;
        egui::Panel::left("rail")
            .exact_size(220.0)
            .resizable(false)
            .frame(egui::Frame::NONE.fill(theme::SURFACE).inner_margin(12.0))
            .show(ui, |ui| {
                ui.label(RichText::new("Klex").size(30.0).strong());
                ui.label(
                    RichText::new(&m.session.server.name)
                        .size(13.0)
                        .color(theme::MUTED),
                );
                ui.add_space(18.0);
                let mut item = |ui: &mut egui::Ui, label: &str, root: Root| {
                    let sel = m.root == root;
                    let r = ui.add_sized(
                        vec2(ui.available_width(), 38.0),
                        egui::Button::selectable(
                            sel,
                            RichText::new(label).size(17.0).color(if sel {
                                theme::ACCENT
                            } else {
                                theme::TEXT
                            }),
                        ),
                    );
                    if r.clicked() {
                        pick = Some(root);
                    }
                };
                item(ui, "Search", Root::Search);
                item(ui, "Home", Root::Home);
                for (i, s) in m.session.sections.clone().iter().enumerate() {
                    item(ui, &s.title, Root::Library(i));
                }
                item(ui, "Settings", Root::Settings);
            });
        pick
    }

    fn main_ui(&mut self, ui: &mut egui::Ui) {
        let ctx = ui.ctx().clone();
        let Stage::Main(m) = &mut self.stage else {
            return;
        };

        // Playback: loading, then the player over everything.
        if let Some(r) = ready(&mut m.loading_play) {
            match r {
                Ok((req, rating_key, transcode, dur)) => match &self.mpv {
                    Ok(lib) => match Player::start(lib.clone(), &ctx, req) {
                        Ok(player) => {
                            let session_id = self.sessions.get_or_create(&rating_key);
                            m.playback = Some(PlaybackSession {
                                player,
                                rating_key,
                                base: m.session.base(),
                                token: m.session.token(),
                                session_id,
                                transcode,
                                throttle: TimelineThrottle::default(),
                                last_state: None,
                                last_report: Instant::now(),
                                last_ping: Instant::now(),
                                dur_ms: dur,
                            });
                        }
                        Err(e) => {
                            self.toast =
                                Some((format!("Can't start the player: {e}"), Instant::now()))
                        }
                    },
                    Err(e) => {
                        self.toast =
                            Some((format!("The player is unavailable: {e}"), Instant::now()))
                    }
                },
                Err(e) => self.toast = Some((e, Instant::now())),
            }
        }
        if let Some(pbk) = &mut m.playback {
            let action = egui::CentralPanel::default()
                .frame(egui::Frame::NONE.fill(egui::Color32::BLACK))
                .show(ui, |ui| pbk.player.ui(ui))
                .inner;
            report(&m.session, pbk, &self.sessions, false);
            let ended = pbk.player.state().ended;
            if action == PlayerAction::Close || ended {
                report(&m.session, pbk, &self.sessions, true);
                m.playback = None;
                ctx.send_viewport_cmd(egui::ViewportCommand::Fullscreen(false));
                for s in &mut m.stack {
                    match s {
                        Screen::Details(d) => d.refresh(&ctx, &m.session),
                        Screen::Home(h) => h.refresh(&ctx, &m.session),
                        _ => {}
                    }
                }
            }
            return;
        }

        if let Some(root) = Self::rail(ui, m) {
            Self::open_root(m, root, &ctx);
        }
        let mut action = Action::None;
        let mut sign_out = false;
        egui::CentralPanel::default()
            .frame(
                egui::Frame::NONE
                    .fill(theme::BG)
                    .inner_margin(egui::Margin {
                        left: 24,
                        right: 16,
                        top: 12,
                        bottom: 0,
                    }),
            )
            .show(ui, |ui| {
                let s = &m.session;
                if m.loading_play.is_some() {
                    ui.label(RichText::new("Starting…").color(theme::MUTED));
                }
                match m.stack.last_mut() {
                    Some(Screen::Home(h)) => action = h.ui(ui, &mut self.images, s),
                    Some(Screen::Library(l)) => action = l.ui(ui, &mut self.images, s),
                    Some(Screen::Details(d)) => action = d.ui(ui, &mut self.images, s),
                    Some(Screen::Search(se)) => action = se.ui(ui, &mut self.images, s),
                    Some(Screen::Settings) => {
                        ui.heading("Settings");
                        ui.add_space(12.0);
                        ui.label(format!("Plex server: {}", s.server.name));
                        ui.label(
                            RichText::new(format!(
                                "Klex for Windows {}",
                                env!("CARGO_PKG_VERSION")
                            ))
                            .color(theme::MUTED),
                        );
                        ui.add_space(12.0);
                        if widgets::button(ui, "Sign out").clicked() {
                            sign_out = true;
                        }
                    }
                    None => {}
                }
            });
        if sign_out {
            self.sign_out();
            return;
        }
        let Stage::Main(m) = &mut self.stage else {
            return;
        };
        match action {
            Action::Open(item) => {
                let d = Details::new(&ctx, &m.session, *item);
                m.stack.push(Screen::Details(Box::new(d)));
            }
            Action::Play {
                rating_key,
                from_start,
            } => {
                if m.loading_play.is_none() {
                    m.loading_play =
                        start_playback(&ctx, &m.session, rating_key, from_start, &self.sessions);
                }
            }
            Action::Toast(t) => self.toast = Some((t, Instant::now())),
            Action::Person { name, id } => {
                let se = Search::person(&ctx, &m.session, &name, id);
                m.stack.push(Screen::Search(Box::new(se)));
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

        // BACK: Esc, or Backspace outside a text field.
        let back = ctx.input(|i| i.key_pressed(Key::Escape))
            || (!ctx.text_edit_focused() && ctx.input(|i| i.key_pressed(Key::Backspace)));
        if back {
            let consumed = match m.stack.last_mut() {
                Some(Screen::Details(d)) => d.back(),
                Some(Screen::Library(l)) => l.back(),
                _ => false,
            };
            if !consumed {
                if m.stack.len() > 1 {
                    m.stack.pop();
                } else if m.root != Root::Home {
                    Self::open_root(m, Root::Home, &ctx);
                }
            }
        }
    }
}

/// Timeline reports: on every state change and every 10 s, throttled to one per 1.2 s (a change
/// in the window is sent when it ends); `stopped` at the end, plus the transcode stop.
fn report(s: &Session, p: &mut PlaybackSession, sessions: &StableSessionIds, closing: bool) {
    let st = p.player.state();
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
    let (api, base, token, key, sid) = (
        s.api.clone(),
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
    rt::fire(async move {
        let _ = api
            .send_timeline(&base, &token, &key, state, pos, dur, &sid)
            .await;
    });
    if p.transcode && st.paused && p.last_ping.elapsed() >= Duration::from_secs(20) {
        p.last_ping = Instant::now();
        let (api, base, token, sid) = (
            s.api.clone(),
            p.base.clone(),
            p.token.clone(),
            p.session_id.clone(),
        );
        rt::fire(async move { api.transcode_action(&base, &token, "ping", &sid).await });
    }
    if closing {
        sessions.remove(&p.rating_key);
        if p.transcode {
            let (api, base, token, sid) = (
                s.api.clone(),
                p.base.clone(),
                p.token.clone(),
                p.session_id.clone(),
            );
            rt::fire(async move { api.transcode_action(&base, &token, "stop", &sid).await });
        }
    }
}

/// Fetches the item and builds what mpv opens: the file (direct play, default) or Plex's HLS
/// conversion when Settings › Allow direct play is off.
fn start_playback(
    ctx: &egui::Context,
    s: &Session,
    rating_key: String,
    from_start: bool,
    sessions: &Arc<StableSessionIds>,
) -> Pending<PlayStart> {
    let (api, base, token, settings) = (s.api.clone(), s.base(), s.token(), s.settings.clone());
    let session_id = sessions.get_or_create(&rating_key);
    rt::task(ctx, async move {
        let meta = api
            .fetch_playback_meta(&base, &token, &rating_key)
            .await
            .map_err(|e| format!("Can't load this title: {}", describe(&e)))?;
        let start_ms = if from_start {
            0
        } else {
            meta.view_offset_ms.unwrap_or(0)
        };
        let direct = settings.allow_direct_play && meta.part_key.is_some();
        let url = if direct {
            pb::direct_play_url(&base, meta.part_key.as_deref().unwrap_or_default())
        } else {
            let req = pb::TranscodeRequest {
                rating_key: rating_key.clone(),
                session_id: session_id.clone(),
                client_id: api.client_id().to_string(),
                video_resolution: None,
                max_video_bitrate_kbps: None,
                audio_stream_id: None,
                subtitle_stream_id: "0".into(),
                subtitles: "none".into(),
                subtitle_size: 100,
                profile_extra: None,
                platform_version: "10.0".into(),
            };
            let start = pb::hls_transcode_url(&base, None, &req);
            // ✅ Plex answers start.m3u8 with 400 unless the session's decision was asked first.
            let _ = api.get_text(&pb::decision_url(&start), Some(&token)).await;
            start
        };
        let subtitle = match (
            meta.grandparent_title.as_ref(),
            meta.parent_index,
            meta.index,
        ) {
            (Some(show), Some(se), Some(ep)) => format!("{show} · S{se} E{ep}"),
            _ => meta.year.map(|y| y.to_string()).unwrap_or_default(),
        };
        // Text subtitles the server serves as files: added to mpv as sidecars (the token goes in
        // the header like the video's). The remembered language is picked when subtitles are on.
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
                let lang = st.language_key().unwrap_or("").to_string();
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
                    lang,
                    on,
                )
            })
            .collect::<Vec<_>>();
        let headers = api
            .headers(&token)
            .into_iter()
            .filter(|(k, _)| *k != "Accept")
            .map(|(k, v)| (k.to_string(), v))
            .collect();
        Ok((
            LoadRequest {
                url,
                headers,
                start_ms,
                title: meta.title.clone(),
                subtitle,
                skip_back_sec: settings.skip_back_sec,
                skip_fwd_sec: settings.skip_forward_sec,
                sidecars,
            },
            rating_key,
            !direct,
            meta.duration_ms,
        ))
    })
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

impl eframe::App for KlexApp {
    fn ui(&mut self, ui: &mut egui::Ui, _frame: &mut eframe::Frame) {
        let ctx = ui.ctx().clone();
        self.images.pump(&ctx);
        match &mut self.stage {
            Stage::Boot(p) => {
                if let Some(check) = ready(p) {
                    if check == TokenCheck::Rejected {
                        self.secrets.delete(secrets::PLEX_ACCOUNT_TOKEN);
                        self.sign_in_screen();
                    } else {
                        self.connect(&ctx);
                    }
                }
                egui::CentralPanel::default()
                    .show(ui, |ui| widgets::status(ui, "Checking sign-in…", false));
            }
            Stage::SignIn(_) => {
                egui::CentralPanel::default().show(ui, |ui| self.sign_in_ui(ui));
            }
            Stage::Connecting(p, msg) => {
                if let Some(r) = ready(p) {
                    match r {
                        Ok((server, mut sections)) => {
                            for sec in &mut sections {
                                sec.server_id = Some(server.client_identifier.clone());
                            }
                            self.settings.last_server_id = Some(server.client_identifier.clone());
                            self.save_settings();
                            let api = PlexApi::new(
                                self.http.clone(),
                                &self
                                    .secrets
                                    .get(secrets::PLEX_ACCOUNT_TOKEN)
                                    .unwrap_or_default(),
                                &self.settings.client_identifier,
                            );
                            let session = Session {
                                api,
                                server,
                                sections,
                                settings: self.settings.clone(),
                            };
                            let mut m = Main {
                                session,
                                root: Root::Home,
                                stack: vec![],
                                loading_play: None,
                                playback: None,
                            };
                            Self::open_root(&mut m, Root::Home, &ctx);
                            self.stage = Stage::Main(Box::new(m));
                            return;
                        }
                        Err(e) => *msg = e,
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
            Stage::Main(_) => self.main_ui(ui),
        }
        if let Some((t, at)) = &self.toast {
            if at.elapsed() > Duration::from_secs(6) {
                self.toast = None;
            } else {
                egui::Area::new(egui::Id::unique("toast"))
                    .anchor(egui::Align2::CENTER_BOTTOM, vec2(0.0, -40.0))
                    .show(&ctx, |ui| {
                        egui::Frame::NONE
                            .fill(theme::SURFACE_RAISED)
                            .stroke(egui::Stroke::new(1.0, theme::STROKE))
                            .inner_margin(14.0)
                            .corner_radius(theme::RADIUS)
                            .show(ui, |ui| {
                                ui.label(RichText::new(t).size(16.0));
                            });
                    });
                ctx.request_repaint_after(Duration::from_millis(500));
            }
        }
    }
}

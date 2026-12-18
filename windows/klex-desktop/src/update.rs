//! The updater's UI and glue (Android `UpdateController`): the automatic check (8 s after the
//! library opens, if due and nothing plays), the manual one (Settings › Updates), the offer
//! (Update / Later / Skip this version), the download with progress and Cancel, the check
//! (size → SHA-256 → ed25519, `klex_core::update::verify`) and the silent install: the NSIS
//! installer runs with `/S /UPDATE` and restarts Klex. A portable (zip) copy can't update itself:
//! it offers the download page.

use std::path::PathBuf;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::time::Instant;

use futures_util::StreamExt;
use klex_core::update::{self as up, Availability, UpdateInfo};

use crate::rt::{self, Pending, ready};
use crate::theme;
use crate::ui::inputs::{self, Tone};
use crate::ui::{buttons, feedback, icons, text};

pub const VERSION: &str = env!("CARGO_PKG_VERSION");
pub const DOWNLOAD_PAGE: &str = "https://klex.kruxsys.com/download";

pub enum Phase {
    Idle,
    Checking {
        manual: bool,
    },
    Offer(UpdateInfo),
    Downloading {
        info: UpdateInfo,
        done: Arc<AtomicU64>,
        cancel: Arc<AtomicBool>,
    },
    Failed(String),
}

pub struct Updater {
    pub phase: Phase,
    check: Pending<Result<Option<UpdateInfo>, String>>,
    download: Pending<Result<PathBuf, String>>,
    started: Instant,
    last_attempt: i64,
    /// The last result, for Settings › Updates.
    pub last_status: String,
    pending_offer: Option<UpdateInfo>,
}

/// Installed by the NSIS installer (its uninstaller sits beside the exe), not a portable zip.
pub fn installed_copy() -> bool {
    std::env::current_exe()
        .ok()
        .and_then(|p| p.parent().map(|d| d.join("uninstall.exe").exists()))
        .unwrap_or(false)
}

fn windows_build() -> Option<u32> {
    if cfg!(windows) {
        // "Microsoft Windows [Version 10.0.22631.4602]"
        let mut cmd = std::process::Command::new("cmd");
        cmd.args(["/C", "ver"]);
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            // CREATE_NO_WINDOW: no console flash from a GUI app.
            cmd.creation_flags(0x0800_0000);
        }
        let out = cmd.output().ok()?;
        let t = String::from_utf8_lossy(&out.stdout).to_string();
        t.split("Version ")
            .nth(1)?
            .split('.')
            .nth(2)?
            .trim_end_matches(']')
            .trim()
            .parse()
            .ok()
    } else {
        None
    }
}

fn now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

impl Default for Updater {
    fn default() -> Self {
        Updater {
            phase: Phase::Idle,
            check: None,
            download: None,
            started: Instant::now(),
            last_attempt: 0,
            last_status: String::new(),
            pending_offer: None,
        }
    }
}

impl Updater {
    pub fn check_now(&mut self, ctx: &egui::Context, manual: bool) {
        let Some((feed, cleartext)) = up::feed_url() else {
            self.last_status = "This build doesn't update itself.".into();
            return;
        };
        self.last_attempt = now_ms();
        self.phase = Phase::Checking { manual };
        self.check = rt::task(ctx, async move {
            let http = klex_core::http::download_client();
            let resp = http
                .get(&feed)
                .timeout(std::time::Duration::from_secs(20))
                .send()
                .await
                .map_err(|e| format!("Can't reach the update feed: {e}"))?;
            if !resp.status().is_success() {
                return Err(format!(
                    "The update feed answered HTTP {}",
                    resp.status().as_u16()
                ));
            }
            let text = resp.text().await.map_err(|e| e.to_string())?;
            if text.len() > 64 * 1024 {
                return Err("The update feed is too large.".into());
            }
            let info = up::parse_feed(&text, &feed, cleartext)?;
            Ok(match up::availability(&info, VERSION, windows_build()) {
                Availability::Available => Some(info),
                Availability::UpToDate => None,
                Availability::Unsupported => {
                    return Err(format!("Klex {} needs a newer Windows.", info.version));
                }
            })
        });
    }

    /// Call every frame. `busy` = something plays or a room is on (an offer waits for it).
    /// Returns settings changes to save: (last successful check, skipped version, updating-from).
    pub fn ui(
        &mut self,
        ctx: &egui::Context,
        settings: &mut klex_core::settings::Settings,
        busy: bool,
    ) -> bool {
        let mut changed = false;
        // The automatic check, 8 s after start, when due.
        if matches!(self.phase, Phase::Idle)
            && self.check.is_none()
            && self.started.elapsed().as_secs() >= 8
            && !busy
            && up::should_auto_check(
                settings.auto_update_check,
                now_ms(),
                settings.last_update_check_ms,
                self.last_attempt,
            )
        {
            self.check_now(ctx, false);
        }
        // ✅ An idle screen isn't repainted: wake up when the start delay ends, or the automatic
        // check would wait for the next mouse move.
        if matches!(self.phase, Phase::Idle)
            && self.check.is_none()
            && self.started.elapsed().as_secs() < 8
        {
            ctx.request_repaint_after(
                std::time::Duration::from_secs(8).saturating_sub(self.started.elapsed()),
            );
        }
        if let Some(r) = ready(&mut self.check) {
            let manual = matches!(self.phase, Phase::Checking { manual: true });
            self.phase = Phase::Idle;
            match r {
                Ok(found) => {
                    settings.last_update_check_ms = now_ms();
                    changed = true;
                    match found {
                        Some(info)
                            if up::should_offer(
                                &info.version,
                                settings.skipped_update_version.as_deref(),
                                manual,
                            ) =>
                        {
                            self.last_status = format!("Klex {} is available.", info.version);
                            self.pending_offer = Some(info);
                        }
                        Some(info) => self.last_status = format!("Klex {} skipped.", info.version),
                        None => self.last_status = format!("Klex {VERSION} is up to date."),
                    }
                }
                Err(e) => {
                    eprintln!("klex: update check: {e}");
                    self.last_status = e.clone();
                    if manual {
                        self.phase = Phase::Failed(e);
                    }
                }
            }
        }
        if matches!(self.phase, Phase::Idle)
            && up::can_offer_now(busy, false)
            && let Some(info) = self.pending_offer.take()
        {
            self.phase = Phase::Offer(info);
        }
        if let Some(r) = ready(&mut self.download) {
            let info = match std::mem::replace(&mut self.phase, Phase::Idle) {
                Phase::Downloading { info, .. } => Some(info),
                _ => None,
            };
            match r {
                Ok(path) => {
                    settings.update_from_version = Some(VERSION.into());
                    changed = true;
                    let _ = klex_core::settings::save(&klex_core::settings::config_dir(), settings);
                    match std::process::Command::new(&path)
                        .args(["/S", "/UPDATE"])
                        .spawn()
                    {
                        Ok(_) => std::process::exit(0),
                        Err(e) => {
                            self.phase = Phase::Failed(format!("Can't start the installer: {e}"))
                        }
                    }
                    let _ = info;
                }
                Err(e) => self.phase = Phase::Failed(e),
            }
        }

        let mut next: Option<Phase> = None;
        match &self.phase {
            Phase::Offer(info) => {
                let info = info.clone();
                dialog(ctx, &format!("Klex {} is available", info.version), |ui| {
                    ui.horizontal(|ui| {
                        inputs::badge(ui, &format!("You have {VERSION}"), Tone::Outline);
                        inputs::badge(ui, &format!("New {}", info.version), Tone::Accent);
                        ui.label(text::meta(&klex_core::downloads::size(
                            info.size_bytes as i64,
                        )));
                    });
                    if let Some(n) = &info.notes {
                        ui.add_space(theme::SP_2);
                        ui.label(text::label_colored("What's new", theme::MUTED));
                        ui.add(egui::Label::new(text::body(n)).wrap());
                    }
                    if !installed_copy() {
                        ui.add_space(theme::SP_2);
                        ui.label(text::meta(
                            "This copy was unzipped by hand: download the new version.",
                        ));
                    }
                    ui.add_space(theme::SP_4);
                    ui.horizontal(|ui| {
                        if installed_copy() {
                            let b = buttons::primary(ui, Some(icons::DOWNLOAD), "Install");
                            if !ui.ctx().memory(|m| m.focused().is_some()) {
                                b.request_focus();
                            }
                            if b.clicked() {
                                next = Some(self.start_download(ctx, info.clone()));
                            }
                        } else if buttons::primary(ui, Some(icons::EXTERNAL), "Open download page")
                            .clicked()
                        {
                            ctx.open_url(egui::OpenUrl::new_tab(DOWNLOAD_PAGE));
                            next = Some(Phase::Idle);
                        }
                        if buttons::secondary(ui, None, "Later").clicked() {
                            next = Some(Phase::Idle);
                        }
                        if buttons::ghost(ui, None, "Skip this version").clicked() {
                            settings.skipped_update_version = Some(info.version.clone());
                            changed = true;
                            next = Some(Phase::Idle);
                        }
                    });
                });
            }
            Phase::Downloading { info, done, cancel } => {
                let (got, total) = (done.load(Ordering::Relaxed), info.size_bytes);
                let cancel = cancel.clone();
                dialog(ctx, &format!("Downloading Klex {}", info.version), |ui| {
                    let f = got as f32 / total.max(1) as f32;
                    let (r, _) = ui.allocate_exact_size(
                        egui::vec2(ui.available_width(), 6.0),
                        egui::Sense::hover(),
                    );
                    feedback::progress_bar(ui.painter(), r, f, theme::ACCENT);
                    ui.label(text::meta(&format!(
                        "{} of {} · {}%  ·  checked (size, SHA-256, signature) before it installs",
                        klex_core::downloads::size(got as i64),
                        klex_core::downloads::size(total as i64),
                        (f * 100.0) as i32
                    )));
                    ui.add_space(theme::SP_3);
                    if buttons::secondary(ui, None, "Cancel").clicked()
                        || ui.input(|i| i.key_pressed(egui::Key::Escape))
                    {
                        cancel.store(true, Ordering::SeqCst);
                    }
                });
                ctx.request_repaint_after(std::time::Duration::from_millis(200));
            }
            Phase::Failed(e) => {
                let e = e.clone();
                dialog(ctx, "Update", |ui| {
                    ui.horizontal(|ui| {
                        ui.label(text::icon(icons::ALERT, 16.0).color(theme::CORAL));
                        ui.add(egui::Label::new(text::body(&e)).wrap());
                    });
                    ui.add_space(theme::SP_3);
                    if buttons::primary(ui, None, "OK").clicked() {
                        next = Some(Phase::Idle);
                    }
                });
            }
            _ => {}
        }
        if let Some(p) = next {
            self.phase = p;
        }
        changed
    }

    fn start_download(&mut self, ctx: &egui::Context, info: UpdateInfo) -> Phase {
        let (done, cancel) = (
            Arc::new(AtomicU64::new(0)),
            Arc::new(AtomicBool::new(false)),
        );
        let (d2, c2, i2) = (done.clone(), cancel.clone(), info.clone());
        self.download = rt::task(ctx, async move {
            let dir = klex_core::settings::data_dir().join("updates");
            let _ = std::fs::remove_dir_all(&dir);
            std::fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
            let name = i2
                .url
                .rsplit('/')
                .next()
                .filter(|n| n.ends_with(".exe"))
                .unwrap_or("Klex-setup.exe")
                .to_string();
            let resp = klex_core::http::download_client()
                .get(&i2.url)
                .send()
                .await
                .map_err(|e| format!("Download failed: {e}"))?;
            if !resp.status().is_success() {
                return Err(format!("Download failed (HTTP {})", resp.status().as_u16()));
            }
            // ✅ https never follows a redirect to http (reqwest keeps the scheme policy of the URL).
            if !resp.url().as_str().starts_with("https://") && !i2.url.starts_with("http://") {
                return Err("The download was redirected to an insecure address.".into());
            }
            let mut bytes = Vec::with_capacity(i2.size_bytes as usize);
            let mut stream = resp.bytes_stream();
            while let Some(chunk) = stream.next().await {
                if c2.load(Ordering::SeqCst) {
                    return Err("Update cancelled.".into());
                }
                let chunk = chunk.map_err(|e| format!("Download failed: {e}"))?;
                bytes.extend_from_slice(&chunk);
                d2.store(bytes.len() as u64, Ordering::Relaxed);
                if bytes.len() as u64 > i2.size_bytes {
                    break;
                }
            }
            up::verify(&bytes, &i2, &up::public_key())?;
            let path = dir.join(name);
            std::fs::write(&path, &bytes).map_err(|e| e.to_string())?;
            Ok(path)
        });
        Phase::Downloading { info, done, cancel }
    }
}

/// A modal on a dimmed page: the Klex update label, a title, the body.
fn dialog(ctx: &egui::Context, title: &str, body: impl FnOnce(&mut egui::Ui)) {
    egui::Modal::new(egui::Id::unique("klex-update-dialog"))
        .backdrop_color(theme::bg_alpha(0.72))
        .frame(
            egui::Frame::new()
                .fill(theme::SURFACE_RAISED)
                .stroke(theme::HAIRLINE)
                .corner_radius(theme::RADIUS)
                .inner_margin(egui::Margin::same(28))
                .shadow(ctx.global_style().visuals.window_shadow),
        )
        .show(ctx, |ui| {
            ui.set_min_width(380.0);
            ui.set_max_width(480.0);
            ui.label(text::label("Klex for Windows · Update"));
            ui.add_space(theme::SP_1);
            ui.label(text::section(title));
            ui.add_space(theme::SP_3);
            body(ui);
        });
}

/// "Klex updated to …" once after an update; also empties the downloaded installer.
pub fn after_update(settings: &mut klex_core::settings::Settings) -> Option<String> {
    let from = settings.update_from_version.take()?;
    let _ = std::fs::remove_dir_all(klex_core::settings::data_dir().join("updates"));
    (from != VERSION).then(|| format!("Klex updated to {VERSION}"))
}

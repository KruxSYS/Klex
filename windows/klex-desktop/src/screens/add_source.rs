//! Add a Jellyfin or Emby server: the address (checked against /System/Info/Public and the
//! version minimum), then Quick Connect (Jellyfin, if the server has it on) or user + password.
//! The password is sent once and never stored; the token goes to the OS credential store.

use std::time::{Duration, Instant};

use klex_core::error::describe;
use klex_core::http::Http;
use klex_core::mb::MbDialect;
use klex_core::mb::api::MbClient;
use klex_core::mb::auth::{self, ServerInfo, SignIn};
use klex_core::mb::core::{normalise_emby_url, normalise_url, quick_connect_page};

use crate::rt::{self, Pending, ready};
use crate::theme;
use crate::ui::{buttons, icons, inputs, layout, text};

/// The checked address, the server, and Quick Connect's (secret, code) when it is on.
type Checked = Result<(String, ServerInfo, Option<(String, String)>), String>;

pub struct AddSource {
    pub dialect: MbDialect,
    url: String,
    user: String,
    password: String,
    status: String,
    /// The status line is an error (coral, with an alert icon).
    failed: bool,
    checked: Option<(String, ServerInfo)>,
    checking: Pending<Checked>,
    signing: Pending<Result<SignIn, String>>,
    quick: Option<(String, String)>,
    qc_poll: Pending<Result<SignIn, String>>,
    focus: bool,
}

/// What the form produced.
#[allow(clippy::large_enum_variant)] // one per frame, never stored
pub enum AddResult {
    None,
    Cancel,
    Done {
        dialect: MbDialect,
        url: String,
        info: ServerInfo,
        sign_in: SignIn,
    },
}

impl AddSource {
    pub fn new(dialect: MbDialect, url: Option<String>) -> AddSource {
        AddSource {
            dialect,
            url: url.unwrap_or_default(),
            user: String::new(),
            password: String::new(),
            status: String::new(),
            failed: false,
            checked: None,
            checking: None,
            signing: None,
            quick: None,
            qc_poll: None,
            focus: false,
        }
    }

    pub fn ui(
        &mut self,
        ui: &mut egui::Ui,
        http: &Http,
        device: &str,
        device_id: &str,
    ) -> AddResult {
        let ctx = ui.ctx().clone();
        let client = MbClient::new(http.clone(), self.dialect, device, device_id);
        if let Some(r) = ready(&mut self.checking) {
            match r {
                Ok((url, info, qc)) => {
                    self.failed = false;
                    self.status = format!(
                        "{} {} · {}",
                        self.dialect.product(),
                        info.version,
                        info.name
                    );
                    if let Some((secret, code)) = qc.clone() {
                        let (c, u, s) = (client.clone(), url.clone(), secret.clone());
                        self.qc_poll = rt::task(&ctx, async move {
                            let end = Instant::now() + Duration::from_secs(300);
                            while Instant::now() < end {
                                if auth::quick_connect_approved(&c, &u, &s).await {
                                    return auth::with_quick_connect(&c, &u, &s)
                                        .await
                                        .map_err(|e| describe(&e));
                                }
                                tokio::time::sleep(Duration::from_secs(3)).await;
                            }
                            Err("Quick Connect timed out. Get a new code.".into())
                        });
                        self.quick = Some((secret, code));
                    }
                    self.checked = Some((url, info));
                }
                Err(e) => {
                    self.status = e;
                    self.failed = true;
                }
            }
        }
        for slot in [&mut self.signing, &mut self.qc_poll] {
            if let Some(r) = ready(slot) {
                match r {
                    Ok(si) => {
                        if let Some((url, info)) = self.checked.clone() {
                            return AddResult::Done {
                                dialect: self.dialect,
                                url,
                                info,
                                sign_in: si,
                            };
                        }
                    }
                    Err(e) => {
                        self.status = e;
                        self.failed = true;
                    }
                }
            }
        }
        let mut result = AddResult::None;
        crate::shell::brand::split(ui, |ui| {
            ui.spacing_mut().item_spacing.y = theme::SP_2;
            let w = ui.available_width();
            ui.label(text::label(&format!(
                "Add a source · {}",
                self.dialect.product()
            )));
            ui.label(text::title(&format!(
                "Sign in to {}",
                self.dialect.product()
            )));
            let busy = self.checking.is_some() || self.signing.is_some();
            match &self.checked {
                None => {
                    ui.label(text::body(
                        "Your server's address: host:8096, or a full https:// address.",
                    ));
                    ui.add_space(theme::SP_2);
                    let r = inputs::text_field(ui, &mut self.url, "jellyfin.example.com:8096", w);
                    if !self.focus {
                        r.request_focus();
                        self.focus = true;
                    }
                    let enter = r.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
                    ui.add_space(theme::SP_2);
                    if (buttons::primary(ui, Some(icons::ARROW_RIGHT), "Continue").clicked()
                        || enter)
                        && !busy
                    {
                        let url = match self.dialect {
                            MbDialect::Jellyfin => normalise_url(&self.url),
                            MbDialect::Emby => normalise_emby_url(&self.url),
                        };
                        match url {
                            None => {
                                self.status = "That isn't a server address.".into();
                                self.failed = true;
                            }
                            Some(url) => {
                                self.status = "Checking the server…".into();
                                self.failed = false;
                                let (c, d) = (client.clone(), self.dialect);
                                self.checking = rt::task(&ctx, async move {
                                    let info =
                                        auth::check_server(&c, &url).await.map_err(
                                            |e| match e {
                                                klex_core::error::KlexError::Other(m) => m,
                                                e => format!(
                                                    "Can't reach that server: {}",
                                                    describe(&e)
                                                ),
                                            },
                                        )?;
                                    let qc = if d == MbDialect::Jellyfin {
                                        auth::quick_connect_initiate(&c, &url).await.ok().flatten()
                                    } else {
                                        None
                                    };
                                    Ok((url, info, qc))
                                });
                            }
                        }
                    }
                }
                Some((url, _)) => {
                    if let Some((_, code)) = &self.quick {
                        ui.label(text::body("Quick Connect: enter this code in Jellyfin (your profile › Quick Connect)."));
                        let g = ui.painter().layout_no_wrap(
                            code.clone(),
                            egui::FontId::new(44.0, theme::family(theme::F_MONO_BOLD)),
                            theme::ACCENT,
                        );
                        let (r, _) = ui.allocate_exact_size(
                            egui::vec2(w, g.size().y + 28.0),
                            egui::Sense::hover(),
                        );
                        ui.painter().rect(
                            r,
                            theme::RADIUS,
                            theme::SURFACE,
                            egui::Stroke::new(1.0, theme::STROKE),
                            egui::StrokeKind::Inside,
                        );
                        ui.painter().galley(
                            egui::pos2(
                                r.center().x - g.size().x / 2.0,
                                r.center().y - g.size().y / 2.0,
                            ),
                            g,
                            theme::ACCENT,
                        );
                        ui.label(text::meta(&quick_connect_page(url)));
                        ui.add_space(theme::SP_3);
                        layout::section_header(ui, None, "Or use your password");
                    }
                    inputs::text_field(ui, &mut self.user, "User name", w);
                    let pw = inputs::password_field(ui, &mut self.password, "Password", w);
                    let enter = pw.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
                    ui.add_space(theme::SP_2);
                    if (buttons::primary(ui, Some(icons::ARROW_RIGHT), "Sign in").clicked()
                        || enter)
                        && !busy
                    {
                        if self.user.trim().is_empty() {
                            self.status = "Enter your user name.".into();
                            self.failed = true;
                        } else {
                            self.status = "Signing in…".into();
                            self.failed = false;
                            let (c, u, user, pass) = (
                                client.clone(),
                                url.clone(),
                                self.user.trim().to_string(),
                                std::mem::take(&mut self.password),
                            );
                            self.signing = rt::task(&ctx, async move {
                                auth::by_name(&c, &u, &user, &pass)
                                    .await
                                    .map_err(|e| describe(&e))
                            });
                        }
                    }
                }
            }
            ui.add_space(theme::SP_3);
            if !self.status.is_empty() {
                status_line(
                    ui,
                    &self.status,
                    busy || self.qc_poll.is_some(),
                    self.failed,
                );
            }
            ui.add_space(theme::SP_3);
            if buttons::ghost(ui, Some(icons::BACK), "Cancel").clicked() {
                result = AddResult::Cancel;
            }
        });
        if self.qc_poll.is_some() {
            ctx.request_repaint_after(Duration::from_secs(1));
        }
        result
    }
}

/// A step's status: a spinner while busy, an alert in coral when it failed, else plain.
pub fn status_line(ui: &mut egui::Ui, msg: &str, busy: bool, failed: bool) {
    if failed {
        egui::Frame::new()
            .fill(theme::CORAL.gamma_multiply(0.10))
            .stroke(egui::Stroke::new(1.0, theme::CORAL.gamma_multiply(0.6)))
            .corner_radius(theme::RADIUS)
            .inner_margin(egui::Margin::symmetric(12, 8))
            .show(ui, |ui| {
                ui.horizontal(|ui| {
                    ui.label(text::icon(icons::ALERT, 15.0).color(theme::CORAL));
                    ui.add(
                        egui::Label::new(
                            egui::RichText::new(msg)
                                .font(theme::body())
                                .color(theme::TEXT),
                        )
                        .wrap(),
                    );
                });
            });
    } else {
        ui.horizontal(|ui| {
            if busy {
                crate::ui::feedback::spinner(ui, 16.0);
            }
            ui.add(egui::Label::new(text::meta(msg)).wrap());
        });
    }
}

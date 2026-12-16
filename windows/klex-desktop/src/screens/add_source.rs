//! Add a Jellyfin or Emby server: the address (checked against /System/Info/Public and the
//! version minimum), then Quick Connect (Jellyfin, if the server has it on) or user + password.
//! The password is sent once and never stored; the token goes to the OS credential store.

use std::time::{Duration, Instant};

use egui::RichText;
use klex_core::error::describe;
use klex_core::http::Http;
use klex_core::mb::MbDialect;
use klex_core::mb::api::MbClient;
use klex_core::mb::auth::{self, ServerInfo, SignIn};
use klex_core::mb::core::{normalise_emby_url, normalise_url, quick_connect_page};

use crate::rt::{self, Pending, ready};
use crate::{theme, widgets};

/// The checked address, the server, and Quick Connect's (secret, code) when it is on.
type Checked = Result<(String, ServerInfo, Option<(String, String)>), String>;

pub struct AddSource {
    pub dialect: MbDialect,
    url: String,
    user: String,
    password: String,
    status: String,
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
                Err(e) => self.status = e,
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
                    Err(e) => self.status = e,
                }
            }
        }
        let mut result = AddResult::None;
        ui.vertical_centered(|ui| {
            ui.add_space(60.0);
            ui.label(RichText::new(format!("Sign in to {}", self.dialect.product())).size(30.0).strong());
            ui.add_space(16.0);
            ui.set_max_width(520.0);
            let busy = self.checking.is_some() || self.signing.is_some();
            match &self.checked {
                None => {
                    ui.label("Server address (host:8096 or a full https:// address)");
                    let r = ui.add(egui::TextEdit::singleline(&mut self.url).desired_width(480.0).hint_text("jellyfin.example.com:8096"));
                    if !self.focus {
                        r.request_focus();
                        self.focus = true;
                    }
                    let enter = r.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
                    if (widgets::primary(ui, "Continue").clicked() || enter) && !busy {
                        let url = match self.dialect {
                            MbDialect::Jellyfin => normalise_url(&self.url),
                            MbDialect::Emby => normalise_emby_url(&self.url),
                        };
                        match url {
                            None => self.status = "That isn't a server address.".into(),
                            Some(url) => {
                                self.status = "Checking the server…".into();
                                let (c, d) = (client.clone(), self.dialect);
                                self.checking = rt::task(&ctx, async move {
                                    let info = auth::check_server(&c, &url).await.map_err(|e| match e {
                                        klex_core::error::KlexError::Other(m) => m,
                                        e => format!("Can't reach that server: {}", describe(&e)),
                                    })?;
                                    let qc = if d == MbDialect::Jellyfin { auth::quick_connect_initiate(&c, &url).await.ok().flatten() } else { None };
                                    Ok((url, info, qc))
                                });
                            }
                        }
                    }
                }
                Some((url, _)) => {
                    if let Some((_, code)) = &self.quick {
                        ui.label("Quick Connect: enter this code in Jellyfin (your profile › Quick Connect)");
                        ui.label(RichText::new(code).size(48.0).strong().color(theme::ACCENT));
                        ui.label(RichText::new(quick_connect_page(url)).color(theme::MUTED));
                        ui.add_space(12.0);
                        ui.label("Or sign in with your user name and password:");
                    }
                    ui.add(egui::TextEdit::singleline(&mut self.user).desired_width(480.0).hint_text("User name"));
                    let pw = ui.add(egui::TextEdit::singleline(&mut self.password).password(true).desired_width(480.0).hint_text("Password"));
                    let enter = pw.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
                    if (widgets::primary(ui, "Sign in").clicked() || enter) && !busy {
                        if self.user.trim().is_empty() {
                            self.status = "Enter your user name.".into();
                        } else {
                            self.status = "Signing in…".into();
                            let (c, u, user, pass) = (client.clone(), url.clone(), self.user.trim().to_string(), std::mem::take(&mut self.password));
                            self.signing = rt::task(&ctx, async move { auth::by_name(&c, &u, &user, &pass).await.map_err(|e| describe(&e)) });
                        }
                    }
                }
            }
            ui.add_space(10.0);
            ui.label(RichText::new(&self.status).color(theme::TEXT_SECONDARY));
            ui.add_space(10.0);
            if widgets::button(ui, "Cancel").clicked() {
                result = AddResult::Cancel;
            }
        });
        if self.qc_poll.is_some() {
            ctx.request_repaint_after(Duration::from_secs(1));
        }
        result
    }
}

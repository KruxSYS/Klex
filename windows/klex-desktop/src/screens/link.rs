//! One form for linking a service (Android `LinkServiceFragment` + `LinkSpec`): Seerr (Plex /
//! local / API key) or Tautulli (API key / proxy). A secret field is never prefilled or echoed.

use egui::RichText;

use crate::{theme, widgets};

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Service {
    Seerr,
    Tautulli,
}

pub struct LinkForm {
    pub service: Service,
    pub url: String,
    /// The chosen method's id ("plex" / "local" / "apikey" for Seerr, "apikey" / "proxy" for Tautulli).
    pub method: &'static str,
    pub email: String,
    pub password: String,
    pub api_key: String,
    pub status: String,
    pub busy: bool,
}

pub enum LinkAct {
    None,
    Submit,
}

impl LinkForm {
    pub fn new(service: Service, url: Option<String>) -> LinkForm {
        LinkForm {
            service,
            url: url.unwrap_or_default(),
            method: if service == Service::Seerr {
                "plex"
            } else {
                "apikey"
            },
            email: String::new(),
            password: String::new(),
            api_key: String::new(),
            status: String::new(),
            busy: false,
        }
    }

    pub fn ui(&mut self, ui: &mut egui::Ui) -> LinkAct {
        let mut act = LinkAct::None;
        let (name, methods): (&str, &[(&'static str, &str)]) = match self.service {
            Service::Seerr => (
                "Seerr",
                &[
                    ("plex", "Sign in with Plex"),
                    ("local", "Email and password"),
                    ("apikey", "API key"),
                ],
            ),
            Service::Tautulli => (
                "Tautulli",
                &[("apikey", "API key"), ("proxy", "Klex status proxy")],
            ),
        };
        ui.label(RichText::new(format!("Link {name}")).size(24.0).strong());
        ui.label(
            RichText::new("Your own server: nothing is shared with KruxSYS.").color(theme::MUTED),
        );
        ui.add_space(8.0);
        ui.horizontal(|ui| {
            for (id, label) in methods {
                if widgets::chip(ui, label, self.method == *id).clicked() {
                    self.method = id;
                }
            }
        });
        let row = |ui: &mut egui::Ui, label: &str, v: &mut String, secret: bool, hint: &str| {
            ui.horizontal(|ui| {
                ui.add_sized([140.0, 20.0], egui::Label::new(label));
                ui.add(
                    egui::TextEdit::singleline(v)
                        .password(secret)
                        .hint_text(hint)
                        .desired_width(360.0),
                );
            });
        };
        let url_hint = if self.service == Service::Seerr {
            "https://seerr.example.com"
        } else {
            "https://tautulli.example.com"
        };
        let url_label = if self.method == "proxy" {
            "Status script URL"
        } else {
            "Address"
        };
        row(ui, url_label, &mut self.url, false, url_hint);
        match self.method {
            "local" => {
                row(ui, "Email", &mut self.email, false, "you@example.com");
                row(ui, "Password", &mut self.password, true, "");
            }
            "apikey" => row(ui, "API key", &mut self.api_key, true, ""),
            _ => {}
        }
        if self.method == "plex" {
            ui.label(
                RichText::new("Uses the Plex account you're signed in with.").color(theme::MUTED),
            );
        }
        ui.add_space(6.0);
        if !self.busy && widgets::button(ui, "Link").clicked() {
            act = LinkAct::Submit;
        }
        if self.busy {
            ui.label(RichText::new("Checking…").color(theme::MUTED));
        }
        if !self.status.is_empty() {
            ui.label(RichText::new(&self.status).color(theme::CORAL));
        }
        act
    }
}

//! One form for linking a service (Android `LinkServiceFragment` + `LinkSpec`): Seerr (Plex /
//! local / API key) or Tautulli (API key / proxy). A secret field is never prefilled or echoed.

use egui::RichText;

use crate::theme;
use crate::ui::{buttons, feedback, icons, inputs, layout, text};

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
        layout::card_frame().show(ui, |ui| {
            ui.set_width(ui.available_width().min(640.0));
            ui.add_space(theme::SP_3);
            ui.spacing_mut().item_spacing.y = theme::SP_2;
            ui.label(text::label("Connected service"));
            ui.label(text::section(&format!("Link {name}")));
            ui.label(text::meta(
                "Your own server: nothing is shared with KruxSYS.",
            ));
            ui.add_space(theme::SP_2);
            let mut m = self.method;
            let opts: Vec<(&'static str, &str)> = methods.iter().map(|(id, l)| (*id, *l)).collect();
            inputs::segmented(ui, &mut m, &opts);
            self.method = m;
            ui.add_space(theme::SP_2);
            let w = ui.available_width().min(560.0);
            let field =
                |ui: &mut egui::Ui, label: &str, v: &mut String, secret: bool, hint: &str| {
                    ui.label(text::label_colored(label, theme::MUTED));
                    if secret {
                        inputs::password_field(ui, v, hint, w);
                    } else {
                        inputs::text_field(ui, v, hint, w);
                    }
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
            field(ui, url_label, &mut self.url, false, url_hint);
            match self.method {
                "local" => {
                    field(ui, "Email", &mut self.email, false, "you@example.com");
                    field(ui, "Password", &mut self.password, true, "");
                }
                "apikey" => field(ui, "API key", &mut self.api_key, true, ""),
                _ => {}
            }
            if self.method == "plex" {
                ui.label(text::meta("Uses the Plex account you're signed in with."));
            }
            ui.add_space(theme::SP_2);
            ui.horizontal(|ui| {
                if !self.busy && buttons::primary(ui, Some(icons::LINK), "Link").clicked() {
                    act = LinkAct::Submit;
                }
                if self.busy {
                    feedback::spinner(ui, 16.0);
                    ui.label(text::meta("Checking…"));
                }
            });
            if !self.status.is_empty() {
                ui.horizontal(|ui| {
                    ui.label(text::icon(icons::ALERT, 15.0).color(theme::CORAL));
                    ui.add(
                        egui::Label::new(
                            RichText::new(&self.status)
                                .font(theme::meta())
                                .color(theme::CORAL),
                        )
                        .wrap(),
                    );
                });
            }
            ui.add_space(theme::SP_3);
        });
        act
    }
}

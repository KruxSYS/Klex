//! "Who's watching?" (Android `ProfileAdapter` + `HomeUserSwitch`): the Plex Home users as
//! square tiles (initial on a colour, PIN users marked), a PIN field for protected ones.

use egui::{Color32, RichText, vec2};
use klex_core::plex::api::PlexApi;
use klex_core::plex::home::{self, HomeUser};

use crate::rt::{self, Pending, ready};
use crate::{theme, widgets};

pub enum WhoResult {
    None,
    /// Switched: the user's token and the user.
    Picked(String, HomeUser),
    /// plex.tv couldn't be reached or there is one user: carry on as before.
    Skip,
}

pub struct Who {
    users: Vec<HomeUser>,
    loading: Pending<Result<Vec<HomeUser>, String>>,
    pin_for: Option<HomeUser>,
    pin: String,
    switching: Pending<Result<(String, HomeUser), String>>,
    status: String,
    /// Opened from Settings: always show, even with one user.
    pub from_settings: bool,
}

const COLOURS: [Color32; 6] = [
    Color32::from_rgb(0x22, 0xD3, 0xEE),
    Color32::from_rgb(0x6F, 0xDC, 0x95),
    Color32::from_rgb(0xFF, 0xB5, 0x47),
    Color32::from_rgb(0xFF, 0x8A, 0x80),
    Color32::from_rgb(0x60, 0xA5, 0xFA),
    Color32::from_rgb(0xC4, 0xB5, 0xFD),
];

impl Who {
    pub fn new(
        ctx: &egui::Context,
        api: PlexApi,
        account_token: String,
        from_settings: bool,
    ) -> Who {
        Who {
            users: vec![],
            loading: rt::task(ctx, async move {
                api.home_users(&account_token)
                    .await
                    .map_err(|e| klex_core::error::describe(&e))
            }),
            pin_for: None,
            pin: String::new(),
            switching: None,
            status: String::new(),
            from_settings,
        }
    }

    pub fn ui(&mut self, ui: &mut egui::Ui, api: &PlexApi, account_token: &str) -> WhoResult {
        if let Some(r) = ready(&mut self.loading) {
            match r {
                Ok(u) if u.len() > 1 || (self.from_settings && !u.is_empty()) => self.users = u,
                Ok(_) => return WhoResult::Skip,
                // ✅ Can't reach plex.tv: carry on with the saved user (offline start, downloads).
                Err(_) => return WhoResult::Skip,
            }
        }
        if let Some(r) = ready(&mut self.switching) {
            match r {
                Ok((t, u)) => return WhoResult::Picked(t, u),
                Err(e) => {
                    self.status = e;
                    self.pin.clear();
                }
            }
        }
        ui.vertical_centered(|ui| {
            ui.add_space(60.0);
            ui.label(RichText::new("Who's watching?").size(32.0).strong());
            ui.add_space(24.0);
            if self.loading.is_some() {
                ui.label(RichText::new("Loading…").color(theme::MUTED));
            }
        });
        let n = self.users.len() as f32;
        let tile = 140.0;
        let width = n * (tile + 24.0);
        let mut pick = None;
        ui.horizontal(|ui| {
            ui.add_space(((ui.available_width() - width) / 2.0).max(0.0));
            for (i, u) in self.users.iter().enumerate() {
                ui.vertical(|ui| {
                    let (r, resp) = ui.allocate_exact_size(vec2(tile, tile), egui::Sense::click());
                    let c = COLOURS[i % COLOURS.len()];
                    ui.painter().rect_filled(
                        r,
                        theme::RADIUS,
                        if resp.hovered() {
                            c
                        } else {
                            c.gamma_multiply(0.8)
                        },
                    );
                    ui.painter().text(
                        r.center(),
                        egui::Align2::CENTER_CENTER,
                        u.title
                            .chars()
                            .next()
                            .unwrap_or('?')
                            .to_uppercase()
                            .to_string(),
                        egui::FontId::proportional(56.0),
                        theme::TEXT_ON_ACCENT,
                    );
                    if u.protected {
                        ui.painter().text(
                            r.right_bottom() - vec2(8.0, 8.0),
                            egui::Align2::RIGHT_BOTTOM,
                            "PIN",
                            egui::FontId::proportional(14.0),
                            theme::TEXT_ON_ACCENT,
                        );
                    }
                    ui.label(RichText::new(&u.title).size(18.0));
                    if let Some(b) = u.badge() {
                        ui.label(RichText::new(b).size(13.0).color(theme::MUTED));
                    }
                    if resp.clicked() {
                        pick = Some(u.clone());
                    }
                });
                ui.add_space(24.0);
            }
        });
        if let Some(u) = pick {
            self.status.clear();
            if u.protected {
                self.pin_for = Some(u);
                self.pin.clear();
            } else {
                self.switch(ui.ctx(), api, account_token, u, None);
            }
        }
        if let Some(u) = self.pin_for.clone() {
            ui.vertical_centered(|ui| {
                ui.add_space(24.0);
                ui.label(format!("PIN for {}", u.title));
                let r = ui.add(
                    egui::TextEdit::singleline(&mut self.pin)
                        .password(true)
                        .desired_width(120.0),
                );
                r.request_focus();
                let enter = (r.has_focus() || r.lost_focus())
                    && ui.input(|i| i.key_pressed(egui::Key::Enter));
                if (widgets::button(ui, "OK").clicked() || enter)
                    && !self.pin.is_empty()
                    && self.switching.is_none()
                {
                    let pin = self.pin.clone();
                    self.switch(ui.ctx(), api, account_token, u, Some(pin));
                }
            });
        }
        if !self.status.is_empty() {
            ui.vertical_centered(|ui| ui.label(RichText::new(&self.status).color(theme::CORAL)));
        }
        WhoResult::None
    }

    fn switch(
        &mut self,
        ctx: &egui::Context,
        api: &PlexApi,
        account_token: &str,
        u: HomeUser,
        pin: Option<String>,
    ) {
        let (api, tok) = (api.clone(), account_token.to_string());
        self.switching = rt::task(ctx, async move {
            match api.switch_home_user(&tok, &u, pin.as_deref()).await {
                Ok(t) => Ok((t, u)),
                Err(e) if e.to_string().contains(home::WRONG_PIN) => Err(home::WRONG_PIN.into()),
                Err(e) => Err(klex_core::error::describe(&e)),
            }
        });
    }
}

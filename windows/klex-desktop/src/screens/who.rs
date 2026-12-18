//! "Who's watching?" (Android `ProfileAdapter` + `HomeUserSwitch`): the Plex Home users as
//! square tiles (initial on a colour, PIN users marked), a PIN field for protected ones.

use egui::{RichText, vec2};
use klex_core::plex::api::PlexApi;
use klex_core::plex::home::{self, HomeUser};

use crate::rt::{self, Pending, ready};
use crate::theme;
use crate::ui::feedback::{self, ModalResult};
use crate::ui::{focus, icons, motion, text};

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
        let full = ui.max_rect();
        ui.painter().rect_filled(full, 0.0, theme::BG);
        let mut pick = None;
        ui.vertical_centered(|ui| {
            ui.add_space((full.height() * 0.16).max(24.0));
            ui.label(text::label("Plex Home"));
            ui.label(text::display(
                "Who's watching?",
                full.width() < theme::COMPACT_W,
            ));
            ui.add_space(theme::SP_6);
            if self.loading.is_some() {
                feedback::spinner(ui, 24.0);
            }
        });
        let tile = if full.width() < theme::COMPACT_W {
            112.0
        } else {
            136.0
        };
        let gap = theme::SP_5;
        let per_row = (((full.width() - 64.0) + gap) / (tile + gap))
            .floor()
            .max(1.0) as usize;
        for chunk in self.users.chunks(per_row) {
            let width = chunk.len() as f32 * (tile + gap) - gap;
            ui.horizontal(|ui| {
                ui.add_space(((ui.available_width() - width) / 2.0).max(0.0));
                ui.spacing_mut().item_spacing.x = gap;
                for u in chunk {
                    let (r, resp) =
                        ui.allocate_exact_size(vec2(tile, tile + 52.0), egui::Sense::click());
                    let st = focus::State::of(ui, &resp);
                    let lit = motion::fade(ui.ctx(), resp.id.with("lit"), st.lit(), theme::FAST);
                    let lift = motion::movement(
                        ui.ctx(),
                        resp.id.with("lift"),
                        st.lit(),
                        theme::FAST * 1.5,
                    );
                    let sq = egui::Rect::from_center_size(
                        egui::pos2(r.center().x, r.min.y + tile / 2.0),
                        vec2(tile, tile) * (1.0 + motion::scale(0.04) * lift),
                    );
                    let tone = theme::AVATAR_TONES[u
                        .title
                        .bytes()
                        .fold(0usize, |a, b| a.wrapping_mul(31).wrapping_add(b as usize))
                        % theme::AVATAR_TONES.len()];
                    let p = ui.painter();
                    p.rect_filled(sq, theme::RADIUS, tone.gamma_multiply(0.82 + 0.18 * lit));
                    p.text(
                        sq.center(),
                        egui::Align2::CENTER_CENTER,
                        u.title
                            .chars()
                            .next()
                            .unwrap_or('?')
                            .to_uppercase()
                            .to_string(),
                        egui::FontId::new(tile * 0.42, theme::family(theme::F_BLACK)),
                        theme::TEXT_ON_BADGE,
                    );
                    if u.protected {
                        let b = egui::Rect::from_min_size(
                            sq.right_bottom() - vec2(34.0, 34.0),
                            vec2(26.0, 26.0),
                        );
                        p.rect_filled(b, theme::RADIUS, theme::black_alpha(0.55));
                        p.text(
                            b.center(),
                            egui::Align2::CENTER_CENTER,
                            icons::LOCK,
                            theme::icon(14.0),
                            theme::TEXT,
                        );
                    }
                    if lit > 0.01 {
                        p.rect_stroke(
                            sq.expand(2.0),
                            theme::RADIUS,
                            egui::Stroke::new(2.0, theme::FOCUS.gamma_multiply(lit)),
                            egui::StrokeKind::Outside,
                        );
                    }
                    p.text(
                        egui::pos2(r.center().x, r.min.y + tile + 12.0),
                        egui::Align2::CENTER_TOP,
                        &u.title,
                        theme::strong_sized(16.0),
                        theme::TEXT,
                    );
                    if let Some(b) = u.badge() {
                        p.text(
                            egui::pos2(r.center().x, r.min.y + tile + 34.0),
                            egui::Align2::CENTER_TOP,
                            b.to_uppercase(),
                            theme::label(),
                            theme::MUTED,
                        );
                    }
                    focus::ring(ui, st, sq);
                    if resp
                        .on_hover_cursor(egui::CursorIcon::PointingHand)
                        .clicked()
                    {
                        pick = Some(u.clone());
                    }
                }
            });
            ui.add_space(theme::SP_4);
        }
        if let Some(u) = pick {
            self.status.clear();
            if u.protected {
                self.pin_for = Some(u);
                self.pin.clear();
            } else {
                self.switch(ui.ctx(), api, account_token, u, None);
            }
        }
        if !self.status.is_empty() && self.pin_for.is_none() {
            ui.vertical_centered(|ui| {
                ui.label(
                    RichText::new(&self.status)
                        .font(theme::body())
                        .color(theme::CORAL),
                )
            });
        }
        if let Some(u) = self.pin_for.clone() {
            let mut enter = false;
            let status = self.status.clone();
            let pin = &mut self.pin;
            let res = feedback::modal(
                ui.ctx(),
                "klex-who-pin",
                "Protected profile",
                &format!("PIN for {}", u.title),
                |ui| {
                    let r = ui.add(
                        egui::TextEdit::singleline(pin)
                            .password(true)
                            .char_limit(8)
                            .font(egui::FontId::new(28.0, theme::family(theme::F_MONO_BOLD)))
                            .align(egui::Align2::CENTER_CENTER)
                            .desired_width(ui.available_width()),
                    );
                    r.request_focus();
                    enter = ui.input(|i| i.key_pressed(egui::Key::Enter));
                    if !status.is_empty() {
                        ui.label(
                            RichText::new(&status)
                                .font(theme::meta())
                                .color(theme::CORAL),
                        );
                    }
                },
                &["Continue", "Cancel"],
            );
            match res {
                ModalResult::Button(0) => enter = true,
                ModalResult::Button(_) | ModalResult::Dismissed => {
                    self.pin_for = None;
                    self.status.clear();
                }
                ModalResult::None => {}
            }
            if enter && !self.pin.is_empty() && self.switching.is_none() {
                let pin = self.pin.clone();
                self.switch(ui.ctx(), api, account_token, u, Some(pin));
            }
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

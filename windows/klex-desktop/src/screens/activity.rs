//! Activity (Android `ActivityFragment`): who is watching on the Plex server now (progress,
//! player, direct play or conversion, bandwidth; click = watch it from where they are),
//! recent history and the most watched titles. Unlinked, it shows the link form.

use egui::{RichText, vec2};
use klex_core::tautulli::{self as tt, TautulliClient, TautulliReply};

use crate::rt::{self, Pending, ready};
use crate::screens::link::{LinkAct, LinkForm, Service};
use crate::ui::feedback::{self, StateKind};
use crate::ui::inputs::{self, Tone};
use crate::ui::{buttons, icons, layout, text};
use crate::{theme, widgets};

pub enum ActivityAct {
    None,
    /// Linked: (url, proxy mode, API key, "linked as").
    Linked(String, bool, String, String),
    /// Play this ratingKey on the Plex server `server_id` at a position.
    Play {
        rating_key: String,
        server_id: Option<String>,
        at_ms: i64,
    },
}

pub struct Activity {
    reply: Option<TautulliReply>,
    loading: Pending<Result<TautulliReply, String>>,
    error: Option<String>,
    last: Option<std::time::Instant>,
    pub form: Option<LinkForm>,
    linking: Pending<Result<(String, bool, String, String), String>>,
}

fn now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

impl Activity {
    pub fn new(linked: bool, url: Option<String>) -> Activity {
        Activity {
            reply: None,
            loading: None,
            error: None,
            last: None,
            form: (!linked).then(|| LinkForm::new(Service::Tautulli, url)),
            linking: None,
        }
    }

    pub fn ui(
        &mut self,
        ui: &mut egui::Ui,
        client: Option<&TautulliClient>,
        plex_token: &str,
    ) -> ActivityAct {
        let ctx = ui.ctx().clone();
        text::page_title(ui, "Tautulli", "Activity");
        ui.add_space(theme::SP_3);
        if let Some(r) = ready(&mut self.linking) {
            if let Some(f) = &mut self.form {
                f.busy = false;
            }
            match r {
                Ok((u, p, k, n)) => return ActivityAct::Linked(u, p, k, n),
                Err(e) => {
                    if let Some(f) = &mut self.form {
                        f.status = e;
                    }
                }
            }
        }
        if let Some(f) = &mut self.form {
            ui.label(text::body(
                "Link Tautulli to see who is watching on your Plex server.",
            ));
            ui.add_space(theme::SP_3);
            if let LinkAct::Submit = f.ui(ui) {
                f.busy = true;
                f.status.clear();
                let proxy = f.method == tt::MODE_PROXY;
                let (raw, key, tok) = (
                    f.url.clone(),
                    std::mem::take(&mut f.api_key),
                    plex_token.to_string(),
                );
                self.linking = rt::task(&ctx, async move {
                    let url = if proxy {
                        klex_core::seerr::normalise_url(&raw)
                    } else {
                        tt::normalise_url(&raw)
                    }
                    .ok_or_else(|| {
                        "Enter the Tautulli address, like https://tautulli.example.com".to_string()
                    })?;
                    let c =
                        TautulliClient::new(klex_core::http::download_client(), &url, proxy, &key);
                    let name = c.check(&tok).await.map_err(|e| e.message)?;
                    Ok((url, proxy, key, name))
                });
            }
            return ActivityAct::None;
        }
        let Some(c) = client else {
            return ActivityAct::None;
        };
        // Refreshed every 10 s while shown.
        if self.loading.is_none() && self.last.is_none_or(|t| t.elapsed().as_secs() >= 10) {
            self.last = Some(std::time::Instant::now());
            let (c, tok) = (c.clone(), plex_token.to_string());
            self.loading = rt::task(&ctx, async move {
                c.fetch(&tok, now_ms()).await.map_err(|e| e.message)
            });
        }
        ctx.request_repaint_after(std::time::Duration::from_secs(1));
        if let Some(r) = ready(&mut self.loading) {
            match r {
                Ok(r) => {
                    self.reply = Some(r);
                    self.error = None;
                }
                Err(e) => self.error = Some(e),
            }
        }
        if self.reply.is_none() {
            if let Some(e) = self.error.clone() {
                if feedback::state_view(
                    ui,
                    StateKind::Error,
                    "Can't reach Tautulli",
                    &e,
                    Some("Retry"),
                ) {
                    self.last = None;
                }
            } else {
                feedback::state_view(ui, StateKind::Loading, "", "Loading activity…", None);
            }
            return ActivityAct::None;
        }
        if let Some(e) = &self.error {
            ui.horizontal(|ui| {
                ui.label(text::icon(icons::ALERT, 15.0).color(theme::CORAL));
                ui.label(RichText::new(e).font(theme::meta()).color(theme::CORAL));
            });
        }
        let Some(r) = &self.reply else {
            return ActivityAct::None;
        };
        let mut act = ActivityAct::None;
        let now = now_ms();
        egui::ScrollArea::vertical()
            .id_salt("activity")
            .show(ui, |ui| {
                if let Some(a) = &r.activity {
                    layout::card_frame().show(ui, |ui| {
                        ui.set_width(ui.available_width());
                        ui.add_space(theme::SP_2);
                        ui.label(text::label_colored(
                            &r.server_name
                                .clone()
                                .unwrap_or_else(|| "Your server".into()),
                            theme::MUTED,
                        ));
                        ui.add_space(theme::SP_1);
                        ui.horizontal_wrapped(|ui| {
                            ui.spacing_mut().item_spacing.x = theme::SP_6;
                            let cell = |ui: &mut egui::Ui, n: String, what: &str| {
                                ui.vertical(|ui| {
                                    ui.spacing_mut().item_spacing.y = 2.0;
                                    ui.label(
                                        RichText::new(n)
                                            .font(egui::FontId::new(
                                                22.0,
                                                theme::family(theme::F_MONO_BOLD),
                                            ))
                                            .color(theme::TEXT),
                                    );
                                    ui.label(text::label_colored(what, theme::MUTED));
                                });
                            };
                            cell(ui, a.stream_count.max(0).to_string(), "streams");
                            cell(
                                ui,
                                (a.direct_play + a.direct_stream).to_string(),
                                "direct play",
                            );
                            cell(ui, a.transcode.to_string(), "converted");
                            cell(ui, tt::bandwidth(a.total_bandwidth_kbps), "bandwidth");
                        });
                        ui.add_space(theme::SP_2);
                    });
                    ui.add_space(theme::SP_4);
                    layout::section_header(ui, Some("01"), "Now playing");
                    if a.sessions.is_empty() {
                        ui.label(text::meta("Nobody is watching right now."));
                    }
                    for s in &a.sessions {
                        egui::Frame::new()
                            .fill(theme::SURFACE)
                            .stroke(theme::HAIRLINE)
                            .corner_radius(theme::RADIUS)
                            .inner_margin(egui::Margin::symmetric(16, 12))
                            .show(ui, |ui| {
                                ui.set_width(ui.available_width().min(960.0));
                                ui.horizontal(|ui| {
                                    layout::avatar(ui, &s.user, 40.0);
                                    ui.add_space(theme::SP_2);
                                    ui.vertical(|ui| {
                                        ui.spacing_mut().item_spacing.y = 3.0;
                                        let title =
                                            match (&s.grandparent_title, s.season, s.episode) {
                                                (Some(g), Some(se), Some(ep)) => format!(
                                                    "{g} · S{se} E{ep} · {}",
                                                    s.title.clone().unwrap_or_default()
                                                ),
                                                _ => s
                                                    .title
                                                    .clone()
                                                    .unwrap_or_else(|| "Something".into()),
                                            };
                                        ui.horizontal(|ui| {
                                            ui.label(text::strong(&title));
                                            if let Some(d) = &s.transcode_decision {
                                                let tone = if d.to_lowercase().contains("transcode")
                                                {
                                                    Tone::Amber
                                                } else {
                                                    Tone::Outline
                                                };
                                                inputs::badge(ui, d, tone);
                                            }
                                        });
                                        let state = if s.is_playing() {
                                            "Playing"
                                        } else {
                                            s.state.as_deref().unwrap_or("Paused")
                                        };
                                        let mut bits = vec![format!("{} · {state}", s.user)];
                                        if let Some(p) = &s.player {
                                            bits.push(p.clone());
                                        }
                                        if let Some(q) = &s.resolution {
                                            bits.push(q.clone());
                                        }
                                        if let Some(b) = s.bandwidth_kbps {
                                            bits.push(tt::bandwidth(b));
                                        }
                                        ui.label(text::meta(&bits.join("  ·  ")));
                                        if let Some(d) = s.duration_ms.filter(|d| *d > 0) {
                                            let pos = s.position_at(now);
                                            ui.horizontal(|ui| {
                                                let (rect, _) = ui.allocate_exact_size(
                                                    vec2(320.0, 4.0),
                                                    egui::Sense::hover(),
                                                );
                                                feedback::progress_bar(
                                                    ui.painter(),
                                                    rect,
                                                    pos as f32 / d as f32,
                                                    theme::ACCENT,
                                                );
                                                ui.label(
                                                    RichText::new(format!(
                                                        "{} / {}",
                                                        widgets::clock(pos),
                                                        widgets::clock(d)
                                                    ))
                                                    .font(egui::FontId::new(
                                                        12.0,
                                                        egui::FontFamily::Monospace,
                                                    ))
                                                    .color(theme::MUTED),
                                                );
                                            });
                                        }
                                    });
                                    ui.with_layout(
                                        egui::Layout::right_to_left(egui::Align::Center),
                                        |ui| {
                                            if let Some(rk) = &s.rating_key
                                                && buttons::Btn::new(
                                                    buttons::Kind::Primary,
                                                    Some(icons::PLAY),
                                                    "Watch from here",
                                                )
                                                .small()
                                                .show(ui)
                                                .clicked()
                                            {
                                                act = ActivityAct::Play {
                                                    rating_key: rk.clone(),
                                                    server_id: r.server_id.clone(),
                                                    at_ms: s.position_at(now),
                                                };
                                            }
                                        },
                                    );
                                });
                            });
                        ui.add_space(theme::SP_2);
                    }
                }
                if let Some(stats) = r.stats.as_ref().filter(|s| !s.is_empty()) {
                    ui.add_space(theme::SP_4);
                    layout::section_header(ui, Some("02"), "Most watched · 30 days");
                    ui.horizontal_wrapped(|ui| {
                        ui.spacing_mut().item_spacing = vec2(theme::SP_2, theme::SP_2);
                        for (i, st) in stats.iter().enumerate() {
                            egui::Frame::new()
                                .fill(theme::SURFACE)
                                .stroke(theme::HAIRLINE)
                                .corner_radius(theme::RADIUS)
                                .inner_margin(egui::Margin::symmetric(12, 8))
                                .show(ui, |ui| {
                                    ui.horizontal(|ui| {
                                        ui.label(text::label(&format!("{:02}", i + 1)));
                                        ui.label(text::strong(&st.title));
                                        ui.label(text::meta(&format!(
                                            "{} plays",
                                            st.plays.unwrap_or(0)
                                        )));
                                    });
                                });
                        }
                    });
                }
                if let Some(h) = r.history.as_ref().filter(|h| !h.is_empty()) {
                    ui.add_space(theme::SP_4);
                    layout::section_header(ui, Some("03"), "Recently watched");
                    for p in h.iter().take(12) {
                        let title = match (&p.grandparent_title, p.season, p.episode) {
                            (Some(g), Some(se), Some(ep)) => format!("{g} · S{se} E{ep}"),
                            _ => p.title.clone().unwrap_or_default(),
                        };
                        ui.horizontal(|ui| {
                            layout::avatar(ui, &p.user, 24.0);
                            ui.label(text::strong(&p.user));
                            ui.label(text::body(&title));
                            ui.with_layout(
                                egui::Layout::right_to_left(egui::Align::Center),
                                |ui| {
                                    if p.watched {
                                        inputs::badge(ui, "Watched", Tone::Green);
                                    } else {
                                        ui.label(
                                            RichText::new(format!(
                                                "{}%",
                                                p.percent_complete.unwrap_or(0)
                                            ))
                                            .font(egui::FontId::new(
                                                12.0,
                                                egui::FontFamily::Monospace,
                                            ))
                                            .color(theme::MUTED),
                                        );
                                    }
                                },
                            );
                        });
                        layout::hairline(ui);
                    }
                }
            });
        act
    }
}

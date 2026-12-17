//! Activity (Android `ActivityFragment`): who is watching on the Plex server now (progress,
//! player, direct play or conversion, bandwidth; click = watch it from where they are),
//! recent history and the most watched titles. Unlinked, it shows the link form.

use egui::{RichText, vec2};
use klex_core::tautulli::{self as tt, TautulliClient, TautulliReply};

use crate::rt::{self, Pending, ready};
use crate::screens::link::{LinkAct, LinkForm, Service};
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
        ui.label(RichText::new("Activity").size(28.0).strong());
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
            ui.label(
                RichText::new("Link Tautulli to see who is watching on your Plex server.")
                    .color(theme::MUTED),
            );
            ui.add_space(10.0);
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
        if let Some(e) = &self.error {
            ui.label(RichText::new(e).color(theme::CORAL));
        }
        let Some(r) = &self.reply else {
            widgets::status(ui, "Loading…", false);
            return ActivityAct::None;
        };
        let mut act = ActivityAct::None;
        let now = now_ms();
        egui::ScrollArea::vertical()
            .id_salt("activity")
            .show(ui, |ui| {
                if let Some(a) = &r.activity {
                    ui.label(
                        RichText::new(format!(
                            "{} on {} · {} direct play · {} converted · {}",
                            klex_core::downloads::count(
                                a.stream_count.max(0) as usize,
                                "stream",
                                None
                            ),
                            r.server_name
                                .clone()
                                .unwrap_or_else(|| "your server".into()),
                            a.direct_play + a.direct_stream,
                            a.transcode,
                            tt::bandwidth(a.total_bandwidth_kbps)
                        ))
                        .color(theme::TEXT_SECONDARY),
                    );
                    widgets::row_title(ui, "Now playing");
                    if a.sessions.is_empty() {
                        ui.label(
                            RichText::new("Nobody is watching right now.").color(theme::MUTED),
                        );
                    }
                    for s in &a.sessions {
                        egui::Frame::NONE
                            .fill(theme::SURFACE_RAISED)
                            .corner_radius(theme::RADIUS)
                            .inner_margin(10.0)
                            .show(ui, |ui| {
                                ui.set_width(ui.available_width().min(900.0));
                                ui.horizontal(|ui| {
                                    ui.vertical(|ui| {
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
                                        ui.label(RichText::new(title).size(16.0).strong());
                                        let state = if s.is_playing() {
                                            "Playing"
                                        } else {
                                            s.state.as_deref().unwrap_or("Paused")
                                        };
                                        let mut bits = vec![format!("{} · {state}", s.user)];
                                        if let Some(p) = &s.player {
                                            bits.push(p.clone());
                                        }
                                        if let Some(d) = &s.transcode_decision {
                                            bits.push(d.clone());
                                        }
                                        if let Some(q) = &s.resolution {
                                            bits.push(q.clone());
                                        }
                                        if let Some(b) = s.bandwidth_kbps {
                                            bits.push(tt::bandwidth(b));
                                        }
                                        ui.label(
                                            RichText::new(bits.join(" · "))
                                                .color(theme::TEXT_SECONDARY),
                                        );
                                        if let Some(d) = s.duration_ms.filter(|d| *d > 0) {
                                            let pos = s.position_at(now);
                                            let (rect, _) = ui.allocate_exact_size(
                                                vec2(360.0, 4.0),
                                                egui::Sense::hover(),
                                            );
                                            ui.painter().rect_filled(rect, 0.0, theme::STROKE);
                                            ui.painter().rect_filled(
                                                egui::Rect::from_min_size(
                                                    rect.min,
                                                    vec2(
                                                        360.0
                                                            * (pos as f32 / d as f32)
                                                                .clamp(0.0, 1.0),
                                                        4.0,
                                                    ),
                                                ),
                                                0.0,
                                                theme::ACCENT,
                                            );
                                            ui.label(
                                                RichText::new(format!(
                                                    "{} / {}",
                                                    widgets::clock(pos),
                                                    widgets::clock(d)
                                                ))
                                                .size(12.0)
                                                .color(theme::MUTED),
                                            );
                                        }
                                    });
                                    ui.with_layout(
                                        egui::Layout::right_to_left(egui::Align::Center),
                                        |ui| {
                                            if let Some(rk) = &s.rating_key
                                                && widgets::button(ui, "Watch from here").clicked()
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
                        ui.add_space(4.0);
                    }
                }
                if let Some(stats) = r.stats.as_ref().filter(|s| !s.is_empty()) {
                    widgets::row_title(ui, "Most watched (30 days)");
                    ui.horizontal_wrapped(|ui| {
                        for st in stats {
                            let label = format!("{} · {} plays", st.title, st.plays.unwrap_or(0));
                            ui.label(RichText::new(label).color(theme::TEXT_SECONDARY));
                            ui.add_space(14.0);
                        }
                    });
                }
                if let Some(h) = r.history.as_ref().filter(|h| !h.is_empty()) {
                    widgets::row_title(ui, "Recently watched");
                    for p in h.iter().take(12) {
                        let title = match (&p.grandparent_title, p.season, p.episode) {
                            (Some(g), Some(se), Some(ep)) => format!("{g} · S{se} E{ep}"),
                            _ => p.title.clone().unwrap_or_default(),
                        };
                        let done = if p.watched {
                            "watched".to_string()
                        } else {
                            format!("{}%", p.percent_complete.unwrap_or(0))
                        };
                        ui.label(format!("{} · {title} · {done}", p.user));
                    }
                }
            });
        act
    }
}

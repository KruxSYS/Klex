//! Watch together (Android `SyncFragment`): rooms and live channels on the current Plex
//! server, Start hosting, Join / Leave, and the connection's problems in plain words.

use egui::RichText;
use klex_core::sync::room::Room;
use klex_core::sync::{HostRow, SyncMode, hosts_for_server};

use crate::app::Session;
use crate::screens::channels::{self, ChannelManager};
use crate::ui::feedback::{self, StateKind};
use crate::ui::inputs::{self, Tone};
use crate::ui::{buttons, icons, layout, text};
use crate::{theme, widgets};

pub enum SyncAct {
    None,
    Host {
        server_id: String,
    },
    Join {
        key: String,
        channel: Option<String>,
    },
    Leave,
    OpenSettings,
}

#[derive(Default)]
pub struct SyncScreen {
    code: String,
    last_refresh: Option<std::time::Instant>,
}

impl SyncScreen {
    pub fn ui(
        &mut self,
        ui: &mut egui::Ui,
        room: &mut Room,
        s: &Session,
        manager: &mut ChannelManager,
    ) -> SyncAct {
        let mut act = SyncAct::None;
        // The list as the server last sent it; ask again every 10 s while browsing.
        if room.mode() == SyncMode::None
            && room.has_server()
            && self
                .last_refresh
                .is_none_or(|t| t.elapsed().as_secs() >= 10)
        {
            self.last_refresh = Some(std::time::Instant::now());
            room.refresh_list();
        }
        ui.ctx()
            .request_repaint_after(std::time::Duration::from_secs(1));

        // Watch parties are for Plex: rooms are on the current Plex server.
        let plex = s.servers.iter().map(|(x, _)| x).find(|x| x.is_plex());
        text::page_title(ui, "Watch party", "Watch together");
        if let Some(srv) = plex {
            ui.label(text::meta(&format!("Rooms on {}", srv.name)));
        }
        ui.add_space(theme::SP_4);

        if !room.has_server() {
            if feedback::state_view(
                ui,
                StateKind::Empty,
                "No sync server",
                "Set a sync server in Settings to host or join rooms.",
                Some("Open Settings"),
            ) {
                act = SyncAct::OpenSettings;
            }
            return act;
        }

        if plex.is_none() && room.mode() == SyncMode::None {
            feedback::state_view(
                ui,
                StateKind::Empty,
                "No Plex server",
                "Watch together works with Plex. Sign in to Plex in Settings, or check that your server is on.",
                None,
            );
            return act;
        }

        // Rooms | Live channels (only with a Plex server we may make channels on).
        if channels::available(room, s) {
            inputs::segmented(
                ui,
                &mut manager.show_manager,
                &[(false, "Rooms"), (true, "Live channels")],
            );
            ui.add_space(theme::SP_4);
            if manager.show_manager {
                manager.ui(ui, room, s);
                return act;
            }
        } else {
            manager.show_manager = false;
        }

        // Our own session first.
        match room.mode() {
            SyncMode::Host => {
                let key = room.session.room_key.clone().unwrap_or_else(|| "…".into());
                let server = s.server_name(room.room_server.as_deref());
                ui.horizontal(|ui| {
                    inputs::badge(ui, "Live", Tone::Green);
                    ui.label(text::section(&format!("Hosting room {key}")));
                });
                ui.label(format!(
                    "on {server} · {} watching{}",
                    room.session.client_count,
                    if room.is_reconnecting() {
                        " · reconnecting…"
                    } else {
                        ""
                    }
                ));
                ui.label(
                    RichText::new(
                        "Play anything from this server: everyone in the room follows you.",
                    )
                    .color(theme::MUTED),
                );
                ui.add_space(theme::SP_3);
                if buttons::danger(ui, Some(icons::CLOSE), "Stop hosting").clicked() {
                    act = SyncAct::Leave;
                }
                return act;
            }
            SyncMode::Client => {
                let key = room.session.room_key.clone().unwrap_or_default();
                let what = room
                    .session
                    .channel
                    .as_ref()
                    .map(|c| widgets::plain(&c.name))
                    .unwrap_or_else(|| format!("room {key}"));
                ui.horizontal(|ui| {
                    inputs::badge(ui, "In room", Tone::Green);
                    ui.label(text::section(&format!("Watching {what}")));
                });
                ui.add_space(theme::SP_3);
                if buttons::danger(ui, Some(icons::LOG_OUT), "Leave room").clicked() {
                    act = SyncAct::Leave;
                }
                return act;
            }
            SyncMode::None => {}
        }

        if let Some(e) = &room.auth_error {
            notice(ui, e);
            ui.add_space(theme::SP_3);
        }
        ui.horizontal(|ui| {
            if buttons::primary(ui, Some(icons::RADIO), "Start hosting").clicked()
                && let Some(srv) = plex
            {
                act = SyncAct::Host {
                    server_id: srv.client_identifier.clone(),
                };
            }
            if buttons::secondary(ui, Some(icons::REFRESH), "Refresh").clicked() {
                self.last_refresh = None;
            }
            ui.label(
                RichText::new(if room.is_open() {
                    "Connected"
                } else {
                    "Not connected"
                })
                .color(if room.is_open() {
                    theme::GREEN
                } else {
                    theme::MUTED
                }),
            );
        });
        // A friend's room code (as the web player shows it).
        ui.add_space(6.0);
        ui.horizontal(|ui| {
            ui.label(text::label_colored("Room code", theme::MUTED));
            let r = inputs::text_field(ui, &mut self.code, "ABCD-EFGH", 180.0);
            let enter = r.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
            if (buttons::secondary(ui, Some(icons::ARROW_RIGHT), "Join").clicked() || enter)
                && !self.code.trim().is_empty()
            {
                let key = self.code.trim().to_uppercase();
                let row = room.hosts.iter().find(|h| h.key == key);
                act = SyncAct::Join {
                    channel: row
                        .filter(|h| h.is_channel)
                        .map(|h| widgets::plain(&h.host_name)),
                    key,
                };
            }
        });
        ui.add_space(14.0);

        let rows = hosts_for_server(&room.hosts, plex.map(|x| x.client_identifier.as_str()));
        if rows.is_empty() && room.auth_error.is_none() {
            feedback::state_view(
                ui,
                StateKind::Empty,
                "No rooms right now",
                "Start hosting, or ask a friend for their room code.",
                None,
            );
            return act;
        }
        egui::ScrollArea::vertical().show(ui, |ui| {
            ui.add_space(theme::SP_3);
            if let Some(srv) = plex {
                layout::section_header(ui, None, &format!("Rooms on {}", srv.name));
            }
            for r in rows.iter().filter(|r| !r.is_channel) {
                row(ui, r, &mut act);
            }
            // Live channels by group, in the server's order.
            let mut ch: Vec<&HostRow> = rows.iter().filter(|r| r.is_channel).collect();
            ch.sort_by_key(|r| (r.channel_group.clone().unwrap_or_default(), r.channel_order));
            let mut group: Option<String> = None;
            for r in ch {
                let g = r
                    .channel_group
                    .clone()
                    .unwrap_or_else(|| "Live channels".into());
                if group.as_ref() != Some(&g) {
                    ui.add_space(theme::SP_2);
                    ui.horizontal(|ui| {
                        inputs::badge(ui, "Live", Tone::Coral);
                        ui.label(text::label(&g));
                    });
                    group = Some(g);
                }
                row(ui, r, &mut act);
            }
            ui.add_space(12.0);
        });
        act
    }
}

fn row(ui: &mut egui::Ui, r: &HostRow, act: &mut SyncAct) {
    egui::Frame::new()
        .fill(theme::SURFACE)
        .stroke(theme::HAIRLINE)
        .corner_radius(theme::RADIUS)
        .inner_margin(egui::Margin::symmetric(16, 12))
        .show(ui, |ui| {
            ui.set_width(ui.available_width().min(760.0));
            ui.horizontal(|ui| {
                ui.vertical(|ui| {
                    let name = widgets::plain(&r.host_name);
                    let title = if r.is_channel {
                        name
                    } else {
                        format!("{name}'s room")
                    };
                    ui.label(text::strong(&title));
                    let mut bits = Vec::new();
                    if let Some(t) = &r.media_title {
                        bits.push(format!(
                            "{}: {}",
                            if r.playing { "Playing" } else { "Paused" },
                            widgets::plain(t)
                        ));
                    } else {
                        bits.push("Nothing playing".into());
                    }
                    if let Some(left) = r.remaining_ms {
                        bits.push(format!("{} left", widgets::clock(left)));
                    }
                    if !r.is_channel {
                        bits.push(format!("{} watching", r.client_count));
                        bits.push(r.key.clone());
                    }
                    ui.label(text::meta(&bits.join("  ·  ")));
                });
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if buttons::Btn::new(
                        buttons::Kind::Primary,
                        Some(icons::PLAY),
                        if r.is_channel { "Watch" } else { "Join" },
                    )
                    .small()
                    .show(ui)
                    .clicked()
                    {
                        *act = SyncAct::Join {
                            key: r.key.clone(),
                            channel: r.is_channel.then(|| widgets::plain(&r.host_name)),
                        };
                    }
                });
            });
        });
    ui.add_space(6.0);
}

/// A coral notice line with an alert icon (the sync server's refusals, in plain words).
fn notice(ui: &mut egui::Ui, msg: &str) {
    egui::Frame::new()
        .fill(theme::CORAL.gamma_multiply(0.10))
        .stroke(egui::Stroke::new(1.0, theme::CORAL.gamma_multiply(0.6)))
        .corner_radius(theme::RADIUS)
        .inner_margin(egui::Margin::symmetric(14, 10))
        .show(ui, |ui| {
            ui.horizontal(|ui| {
                ui.label(text::icon(icons::ALERT, 16.0).color(theme::CORAL));
                ui.add(
                    egui::Label::new(RichText::new(msg).font(theme::body()).color(theme::TEXT))
                        .wrap(),
                );
            });
        });
}

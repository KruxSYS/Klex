//! Watch together (Android `SyncFragment`): rooms and live channels on every signed-in server,
//! Start hosting (asks which server when there are several), Join / Leave, and the connection's
//! problems in plain words.

use egui::{RichText, vec2};
use klex_core::sync::room::Room;
use klex_core::sync::{HostRow, SyncMode, hosts_for_servers, is_media_browser_scope};

use crate::app::Session;
use crate::{theme, widgets};

pub enum SyncAct {
    None,
    Host {
        server_id: String,
    },
    Join {
        key: String,
        channel: Option<String>,
        server_id: Option<String>,
    },
    Leave,
    OpenSettings,
}

#[derive(Default)]
pub struct SyncScreen {
    picking_server: bool,
    code: String,
    last_refresh: Option<std::time::Instant>,
}

impl SyncScreen {
    pub fn ui(&mut self, ui: &mut egui::Ui, room: &mut Room, s: &Session) -> SyncAct {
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

        ui.label(RichText::new("Watch together").size(28.0).strong());
        let names: Vec<String> = s.servers.iter().map(|(x, _)| x.name.clone()).collect();
        ui.label(RichText::new(format!("Rooms on {}", names.join(", "))).color(theme::MUTED));
        ui.add_space(10.0);

        if !room.has_server() {
            ui.label("Set a sync server in Settings to host or join rooms.");
            if ui.button("Open Settings").clicked() {
                act = SyncAct::OpenSettings;
            }
            return act;
        }

        // Our own session first.
        match room.mode() {
            SyncMode::Host => {
                let key = room.session.room_key.clone().unwrap_or_else(|| "…".into());
                let server = s.server_name(room.room_server.as_deref());
                ui.label(
                    RichText::new(format!("Hosting room {key}"))
                        .size(20.0)
                        .color(theme::GREEN),
                );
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
                if ui.button("Stop hosting").clicked() {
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
                ui.label(
                    RichText::new(format!("Watching {what}"))
                        .size(20.0)
                        .color(theme::GREEN),
                );
                if ui.button("Leave room").clicked() {
                    act = SyncAct::Leave;
                }
                return act;
            }
            SyncMode::None => {}
        }

        if let Some(e) = &room.auth_error {
            ui.label(RichText::new(e).color(theme::CORAL));
            ui.add_space(6.0);
        }
        ui.horizontal(|ui| {
            if ui
                .add(
                    egui::Button::new(RichText::new("Start hosting").size(17.0))
                        .min_size(vec2(150.0, 38.0)),
                )
                .clicked()
            {
                if s.servers.len() > 1 {
                    self.picking_server = !self.picking_server;
                } else {
                    act = SyncAct::Host {
                        server_id: s.server.client_identifier.clone(),
                    };
                }
            }
            if ui
                .add(
                    egui::Button::new(RichText::new("Refresh").size(17.0))
                        .min_size(vec2(110.0, 38.0)),
                )
                .clicked()
            {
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
            ui.label("Room code");
            let r = ui.add(
                egui::TextEdit::singleline(&mut self.code)
                    .hint_text("ABCD-EFGH")
                    .desired_width(140.0),
            );
            let enter = r.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
            if (ui.button("Join").clicked() || enter) && !self.code.trim().is_empty() {
                let key = self.code.trim().to_uppercase();
                let row = room.hosts.iter().find(|h| h.key == key);
                act = SyncAct::Join {
                    channel: row
                        .filter(|h| h.is_channel)
                        .map(|h| widgets::plain(&h.host_name)),
                    server_id: row.and_then(|h| h.server_id.clone()),
                    key,
                };
            }
        });
        if self.picking_server {
            ui.add_space(6.0);
            ui.label("Host a room on which server?");
            for (srv, _) in &s.servers {
                if ui
                    .button(format!(
                        "{} · {}",
                        srv.name,
                        crate::app::source_tag(Some(&srv.client_identifier))
                    ))
                    .clicked()
                {
                    self.picking_server = false;
                    act = SyncAct::Host {
                        server_id: srv.client_identifier.clone(),
                    };
                }
            }
        }
        ui.add_space(14.0);

        let ids: Vec<&str> = s
            .servers
            .iter()
            .map(|(x, _)| x.client_identifier.as_str())
            .collect();
        let rows = hosts_for_servers(&room.hosts, &ids);
        if rows.is_empty() && room.auth_error.is_none() {
            ui.label(
                RichText::new("No rooms right now. Start hosting, or ask a friend for theirs.")
                    .color(theme::MUTED),
            );
            return act;
        }
        egui::ScrollArea::vertical().show(ui, |ui| {
            for (srv, _) in &s.servers {
                let id = srv.client_identifier.as_str();
                let mine: Vec<&HostRow> = rows
                    .iter()
                    .filter(|r| r.server_id.as_deref() == Some(id) || r.server_id.is_none())
                    .collect();
                if mine.is_empty() {
                    continue;
                }
                ui.label(
                    RichText::new(format!("Rooms on {}", srv.name))
                        .size(20.0)
                        .strong(),
                );
                for r in mine.iter().filter(|r| !r.is_channel) {
                    row(ui, r, &mut act);
                }
                // Live channels by group, in the server's order (Plex only).
                if !is_media_browser_scope(Some(id)) {
                    let mut ch: Vec<&&HostRow> = mine.iter().filter(|r| r.is_channel).collect();
                    ch.sort_by_key(|r| {
                        (r.channel_group.clone().unwrap_or_default(), r.channel_order)
                    });
                    let mut group: Option<String> = None;
                    for r in ch {
                        let g = r
                            .channel_group
                            .clone()
                            .unwrap_or_else(|| "Live channels".into());
                        if group.as_ref() != Some(&g) {
                            ui.add_space(6.0);
                            ui.label(RichText::new(&g).color(theme::ACCENT));
                            group = Some(g);
                        }
                        row(ui, r, &mut act);
                    }
                }
                ui.add_space(12.0);
            }
        });
        act
    }
}

fn row(ui: &mut egui::Ui, r: &HostRow, act: &mut SyncAct) {
    egui::Frame::NONE
        .fill(theme::SURFACE_RAISED)
        .corner_radius(theme::RADIUS)
        .inner_margin(10.0)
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
                    ui.label(RichText::new(title).size(17.0).strong());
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
                    ui.label(RichText::new(bits.join(" · ")).color(theme::TEXT_SECONDARY));
                });
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if ui
                        .add(
                            egui::Button::new(if r.is_channel { "Watch" } else { "Join" })
                                .min_size(vec2(90.0, 34.0)),
                        )
                        .clicked()
                    {
                        *act = SyncAct::Join {
                            key: r.key.clone(),
                            channel: r.is_channel.then(|| widgets::plain(&r.host_name)),
                            server_id: r.server_id.clone(),
                        };
                    }
                });
            });
        });
    ui.add_space(6.0);
}

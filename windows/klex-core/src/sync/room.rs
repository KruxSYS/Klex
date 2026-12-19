//! A watch-party room over a [`RoomPlayer`]: the Android `HostSyncController`,
//! `ClientSyncController` and the activity's socket handling (`onSocketMessage`, `onWelcome`,
//! `onServerError`, reconnects) in one UI-free state machine. The desktop drives it from its frame
//! loop with the mpv player; `examples/sync_peer.rs` drives it with a simulated one, so the
//! interop check runs headless.
//!
//! Echo suppression: every player change made because of a network message runs inside an
//! "applying remote" window, so the player events it causes aren't sent back as local actions.

use std::sync::OnceLock;
use std::time::Instant;

use serde_json::Value;
use tokio::sync::mpsc::UnboundedReceiver;

use super::channels::{self as ch, ChannelItem, ChannelMode, ChannelSource, ChannelState};
use super::errors;
use super::frame::{Obj, Val};
use super::logic::{SyncSession, drift, pacing};
use super::protocol::{self as p, HostRow, SourceRef, SyncMode};
use super::socket::{Opening, SyncEvent, SyncSocket, Wake, now_ms};

/// Monotonic milliseconds (Android's `SystemClock.uptimeMillis`).
pub fn mono_ms() -> i64 {
    static START: OnceLock<Instant> = OnceLock::new();
    START.get_or_init(Instant::now).elapsed().as_millis() as i64 + 1_000_000
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PlayerPhase {
    Idle,
    Buffering,
    Ready,
    Ended,
}

/// What the room needs from a player. `loaded_key` is None when no player is up.
pub trait RoomPlayer {
    fn loaded_key(&self) -> Option<String>;
    fn position_ms(&self) -> i64;
    fn buffered_ms(&self) -> i64;
    fn duration_ms(&self) -> i64;
    /// Play intent (ExoPlayer's playWhenReady), not "is the picture moving".
    fn play_intent(&self) -> bool;
    fn phase(&self) -> PlayerPhase;
    fn set_play(&mut self, play: bool);
    fn seek(&mut self, ms: i64);
    fn set_speed(&mut self, speed: f32);
}

/// What a host is playing, for its `state` frames.
#[derive(Debug, Clone)]
pub struct HostItem {
    pub rating_key: String,
    pub source: SourceRef,
    pub media: Val,
}

/// Things only the owner can do, or should show.
#[derive(Debug, Clone, PartialEq)]
pub enum RoomOut {
    /// Load the host's item (on `server_id`, else the owner's guess) at `start_ms`.
    Load {
        server_id: Option<String>,
        rating_key: String,
        kind: Option<String>,
        start_ms: i64,
        playing: bool,
    },
    /// Close the player without telling the room.
    StopPlayer,
    /// A short message over the screen.
    Toast(String),
    /// Something on the Sync screen / room panel changed.
    Changed,
}

pub struct Room {
    rt: tokio::runtime::Handle,
    url: String,
    opening: Opening,
    wake: Wake,
    socket: SyncSocket,
    events: UnboundedReceiver<SyncEvent>,
    pub session: SyncSession,
    /// The name others see.
    pub name: String,
    /// HOST: the server the room is on (asked for with several sources).
    pub room_server: Option<String>,
    /// The room list as the server sent it (filter with `hosts_for_servers`).
    pub hosts: Vec<HostRow>,
    /// Browsing: why the list is empty (sign-in refused, server unreachable).
    pub auth_error: Option<String>,
    /// Wording for Jellyfin/Emby rooms.
    pub media_browser: bool,
    /// Live channel management: verified servers, limits, lists, the last refusal.
    pub channels: ChannelState,
    // echo guards
    applying_until: i64,
    suppress_playing_until: i64,
    last_playing: Option<bool>,
    // drift
    last_hard_seek_at: i64,
    ignore_drift_until: i64,
    speed: f32,
    pending_load: Option<(String, i64)>,
    // host
    last_sent: (Option<String>, Option<bool>, i64),
    paused_for_catchup: bool,
    next_tick: i64,
}

impl Room {
    pub fn new(
        rt: &tokio::runtime::Handle,
        url: String,
        opening: Opening,
        wake: Wake,
        name: String,
    ) -> Room {
        let (socket, events) = SyncSocket::start(rt, url.clone(), opening.clone(), wake.clone());
        Room {
            rt: rt.clone(),
            url,
            opening,
            wake,
            socket,
            events,
            session: SyncSession::new(),
            name,
            room_server: None,
            hosts: Vec::new(),
            auth_error: None,
            media_browser: false,
            channels: ChannelState::default(),
            applying_until: 0,
            suppress_playing_until: 0,
            last_playing: None,
            last_hard_seek_at: 0,
            ignore_drift_until: 0,
            speed: 1.0,
            pending_load: None,
            last_sent: (None, None, -1),
            paused_for_catchup: false,
            next_tick: 0,
        }
    }

    pub fn url(&self) -> &str {
        &self.url
    }

    pub fn has_server(&self) -> bool {
        !self.url.trim().is_empty()
    }

    pub fn is_open(&self) -> bool {
        self.socket.is_open()
    }

    pub fn is_reconnecting(&self) -> bool {
        self.socket.is_reconnecting()
    }

    pub fn mode(&self) -> SyncMode {
        self.session.mode
    }

    pub fn clock_offset_ms(&self) -> i64 {
        self.socket.clock.lock().map(|c| c.offset_ms).unwrap_or(0)
    }

    /// A new address (or a new sign-in): leave the room and start a fresh connection.
    pub fn set_url(&mut self, url: String) {
        self.url = url;
        self.reconnect_fresh();
    }

    /// New sign-ins: the next connection sends the new `auth`.
    pub fn set_opening(&mut self, opening: Opening) {
        self.opening = opening;
        self.reconnect_fresh();
    }

    fn reconnect_fresh(&mut self) {
        self.socket.close();
        let (socket, events) = SyncSocket::start(
            &self.rt,
            self.url.clone(),
            self.opening.clone(),
            self.wake.clone(),
        );
        self.socket = socket;
        self.events = events;
        self.session.reset();
        self.session.peers.clear();
        self.room_server = None;
        self.paused_for_catchup = false;
        self.pending_load = None;
        self.hosts.clear();
        // The next connection's `auth` reply fills it again.
        self.channels.clear();
    }

    fn send(&self, f: &Obj) {
        self.socket.send(f);
    }

    // ------------------- owner actions -------------------

    pub fn refresh_list(&mut self) {
        if self.session.mode != SyncMode::Host {
            self.send(&p::list_hosts());
        }
    }

    /// Start hosting a room on `server_id` (the welcome makes it real).
    pub fn host(&mut self, server_id: &str, media_browser: bool) {
        self.room_server = Some(server_id.to_string());
        self.media_browser = media_browser;
        self.send(&p::hello_host(&self.name, Some(server_id)));
    }

    /// Join `key`; `channel` names a live channel's room.
    pub fn join(&mut self, key: &str, channel: Option<String>, media_browser: bool) {
        self.media_browser = media_browser;
        self.session.room_key = Some(key.to_string());
        self.session.channel = channel.map(|name| p::ChannelInfo {
            id: String::new(),
            name,
            can_control: false,
            paused: false,
        });
        self.send(&p::hello_client(key, &self.name));
    }

    /// Leave the room (a host's room closes with its socket).
    pub fn leave(&mut self) {
        self.socket.set_retry(false);
        self.reconnect_fresh();
        self.speed = 1.0;
    }

    pub fn chat(&mut self, text: &str) {
        if !text.trim().is_empty() {
            self.send(&p::notify(text.trim()));
        }
    }

    /// Pause / play / skip a live channel (creator or server owner; the server checks).
    pub fn channel_control(&mut self, action: &str) {
        self.send(&p::control(action, None, self.session.last_state_v));
    }

    // ------------------- live channel management -------------------

    /// Ask for `server_id`'s channels (answered with `channels`).
    pub fn channel_list(&mut self, server_id: &str) {
        self.send(&ch::channel_list(server_id));
    }

    /// Create (`id` None) or update a channel with its expanded items.
    #[allow(clippy::too_many_arguments)]
    pub fn channel_save(
        &mut self,
        server_id: &str,
        id: Option<&str>,
        name: &str,
        group: &str,
        mode: ChannelMode,
        sources: &[ChannelSource],
        items: &[ChannelItem],
    ) {
        self.send(&ch::channel_save(
            server_id, id, name, group, mode, sources, items,
        ));
    }

    pub fn channel_delete(&mut self, server_id: &str, id: &str) {
        self.send(&ch::channel_delete(server_id, id));
    }

    pub fn channel_reorder(&mut self, server_id: &str, ids: &[String]) {
        self.send(&ch::channel_reorder(server_id, ids));
    }

    /// Pause / play / skip a channel from the manager (outside its room).
    pub fn channel_control_out(
        &mut self,
        server_id: &str,
        id: &str,
        action: &str,
        rating_key: Option<&str>,
    ) {
        self.channels.control_pending = Some(server_id.to_string());
        self.send(&ch::channel_control(server_id, id, action, rating_key));
    }

    pub fn can_control_channel(&self) -> bool {
        self.session.channel.as_ref().is_some_and(|c| c.can_control)
    }

    /// The host stopped on purpose: stop the room and report that nothing is playing.
    pub fn host_stopped(&mut self, source: Option<&SourceRef>) {
        if self.session.mode != SyncMode::Host || !self.socket.is_open() {
            return;
        }
        self.send(&p::control("stop", None, -1));
        self.send(&p::host_stopped(source));
        self.last_sent = (None, None, -1);
        self.paused_for_catchup = false;
    }

    /// CLIENT: the user changed the play intent.
    pub fn local_play_intent(&mut self, playing: bool, player_up: bool) {
        let prev = self.last_playing;
        self.last_playing = Some(playing);
        if self.session.mode != SyncMode::Client || !player_up {
            return;
        }
        let now = mono_ms();
        if now < self.applying_until || now < self.suppress_playing_until || prev == Some(playing) {
            return;
        }
        self.suppress_playing_until = now + 500;
        self.send(&p::control(
            if playing { "play" } else { "pause" },
            None,
            self.session.last_state_v,
        ));
    }

    /// CLIENT: the user seeked. True when it went to the room.
    pub fn local_seek(&mut self, pos_ms: i64) -> bool {
        if self.session.mode != SyncMode::Client || mono_ms() < self.applying_until {
            return false;
        }
        self.send(&p::control(
            "seek",
            Some(pos_ms.max(0)),
            self.session.last_state_v,
        ));
        true
    }

    /// A synced item started playing (after a [`RoomOut::Load`]).
    pub fn prepare_for_synced_item(&mut self) {
        self.last_playing = None;
        self.speed = 1.0;
        self.ignore_drift_until = mono_ms() + drift::IGNORE_AFTER_LOAD_MS;
        self.applying_remote_for(2500);
    }

    pub fn applying_remote_for(&mut self, ms: i64) {
        self.applying_until = mono_ms() + ms;
    }

    pub fn is_applying_remote(&self) -> bool {
        mono_ms() < self.applying_until
    }

    /// The current speed nudge (1.0 = none).
    pub fn speed(&self) -> f32 {
        self.speed
    }

    /// Projected host position now, from the latest host state (client).
    pub fn host_position_now(&self) -> Option<i64> {
        let st = self.session.last_host_state.as_ref()?;
        let pos = p::jlong(st, "posMs", -1);
        (pos >= 0).then(|| {
            self.socket
                .project_host_pos(now_ms(), pos, p::jbool(st, "playing", false))
        })
    }

    // ------------------- the loop -------------------

    /// Handle socket events and run the 1 s loops. Call every frame (cheap when idle).
    pub fn tick(
        &mut self,
        player: &mut dyn RoomPlayer,
        host_item: Option<&HostItem>,
    ) -> Vec<RoomOut> {
        let mut out = Vec::new();
        while let Ok(ev) = self.events.try_recv() {
            self.on_event(ev, player, host_item, &mut out);
        }
        let now = mono_ms();
        if now >= self.next_tick {
            self.next_tick = now + 1000;
            match self.session.mode {
                SyncMode::Host if self.socket.is_open() && player.loaded_key().is_some() => {
                    self.send_state(player, host_item, false);
                    self.apply_pacing(player);
                }
                SyncMode::Client if self.socket.is_open() && player.loaded_key().is_some() => {
                    let state = match player.phase() {
                        PlayerPhase::Buffering => "buffering",
                        PlayerPhase::Ended => "ended",
                        PlayerPhase::Ready if player.play_intent() => "playing",
                        _ => "paused",
                    };
                    let playing = player.play_intent() && player.phase() == PlayerPhase::Ready;
                    self.send(&p::client_state(
                        player.position_ms(),
                        player.buffered_ms(),
                        playing,
                        state,
                    ));
                }
                _ => {}
            }
        }
        out
    }

    /// HOST: announce now (playback started, a local change).
    pub fn host_state_now(&mut self, player: &dyn RoomPlayer, host_item: Option<&HostItem>) {
        if self.session.mode == SyncMode::Host && self.socket.is_open() {
            self.send_state(player, host_item, true);
        }
    }

    fn send_state(&mut self, player: &dyn RoomPlayer, item: Option<&HostItem>, force: bool) {
        let Some(item) = item else { return };
        let playing = player.play_intent() && player.phase() != PlayerPhase::Ended;
        let pos = player.position_ms();
        let key = (Some(item.rating_key.clone()), Some(playing), pos / 1000);
        if !force && key == self.last_sent {
            return;
        }
        self.last_sent = key;
        self.send(&p::host_state(
            &item.source,
            item.media.clone(),
            playing,
            pos,
            player.duration_ms(),
        ));
    }

    fn apply_pacing(&mut self, player: &mut dyn RoomPlayer) {
        let clients: Vec<_> = self
            .session
            .peers
            .iter()
            .filter(|c| c.role == "client")
            .cloned()
            .collect();
        let host_playing = player.play_intent() && player.phase() == PlayerPhase::Ready;
        match pacing::decide(
            host_playing,
            self.paused_for_catchup,
            player.position_ms(),
            &clients,
        ) {
            pacing::Action::Pause => {
                self.paused_for_catchup = true;
                player.set_play(false);
                eprintln!("klex: sync pacing: pausing host");
            }
            pacing::Action::Resume => {
                self.paused_for_catchup = false;
                player.set_play(true);
                eprintln!("klex: sync pacing: resuming host");
            }
            pacing::Action::None => {}
        }
    }

    fn set_speed(&mut self, player: &mut dyn RoomPlayer, s: f32) {
        let s = drift::clamp_speed(s);
        if (s - self.speed).abs() > 1e-4 {
            self.speed = s;
            player.set_speed(s);
        }
    }

    fn on_event(
        &mut self,
        ev: SyncEvent,
        player: &mut dyn RoomPlayer,
        item: Option<&HostItem>,
        out: &mut Vec<RoomOut>,
    ) {
        match ev {
            SyncEvent::Open => out.push(RoomOut::Changed),
            SyncEvent::Lost {
                reason, retrying, ..
            } => {
                if retrying {
                    out.push(RoomOut::Changed);
                    return;
                }
                let browsing =
                    self.session.mode == SyncMode::None && self.session.room_key.is_none();
                if self.session.mode == SyncMode::Client {
                    self.applying_remote_for(1200);
                    self.set_speed(player, 1.0);
                    out.push(RoomOut::StopPlayer);
                    out.push(RoomOut::Toast(format!("Sync disconnected ({reason})")));
                }
                self.end_session();
                if browsing {
                    self.auth_error = Some(errors::unreachable(&self.url, Some(&reason)));
                    self.hosts.clear();
                }
                out.push(RoomOut::Changed);
            }
            SyncEvent::ReconnectDue => {
                match self.session.mode {
                    SyncMode::Host => {
                        // The server closes a host's room with its socket: ask for a new one.
                        self.session.room_key = None;
                        self.session.client_count = 0;
                        self.session.peers.clear();
                        let sid = self.room_server.clone();
                        self.send(&p::hello_host(&self.name, sid.as_deref()));
                    }
                    SyncMode::Client => {
                        if let Some(k) = self.session.room_key.clone() {
                            self.send(&p::hello_client(&k, &self.name));
                        }
                    }
                    SyncMode::None => {}
                }
                out.push(RoomOut::Changed);
            }
            SyncEvent::Message(m) => self.on_message(m, player, item, out),
        }
    }

    /// Leave the session after the server or the network ended it (the socket task stays).
    fn end_session(&mut self) {
        self.socket.set_retry(false);
        self.session.reset();
        self.room_server = None;
        self.paused_for_catchup = false;
        self.pending_load = None;
        self.speed = 1.0;
    }

    fn on_message(
        &mut self,
        m: Value,
        player: &mut dyn RoomPlayer,
        item: Option<&HostItem>,
        out: &mut Vec<RoomOut>,
    ) {
        let t = m.get("t").and_then(Value::as_str).unwrap_or("");
        match t {
            "welcome" => self.on_welcome(&m, player, item, out),
            "notify" => {
                let text = p::jstr(&m, "text")
                    .or_else(|| p::jstr(&m, "message"))
                    .unwrap_or_else(|| "(message)".into());
                let name = m
                    .get("from")
                    .or_else(|| m.get("by"))
                    .and_then(|f| p::jstr(f, "name"));
                self.session.add_chat(match &name {
                    Some(n) => format!("{n}: {text}"),
                    None => text,
                });
                out.push(RoomOut::Changed);
            }
            "peer" => {
                let event = p::jstr(&m, "event").unwrap_or_default();
                let peer = m.get("peer").cloned().unwrap_or(Value::Null);
                let role = p::jstr(&peer, "role").unwrap_or_default();
                let is_self =
                    p::jstr(&peer, "id").is_some() && p::jstr(&peer, "id") == self.session.self_id;
                if self.session.mode != SyncMode::None
                    && !is_self
                    && !(self.session.mode == SyncMode::Client
                        && role == "host"
                        && event == "leave")
                {
                    let verb = match event.as_str() {
                        "join" => Some("joined"),
                        "leave" => Some("left"),
                        _ => None,
                    };
                    if let Some(verb) = verb {
                        let name = p::jstr(&peer, "name").unwrap_or_else(|| {
                            if role == "host" {
                                "The host".into()
                            } else {
                                "Someone".into()
                            }
                        });
                        out.push(RoomOut::Toast(format!("{name} {verb}")));
                    }
                }
                if self.session.mode == SyncMode::Host && role == "client" {
                    match event.as_str() {
                        "join" => self.session.client_count += 1,
                        "leave" => {
                            self.session.client_count = (self.session.client_count - 1).max(0)
                        }
                        _ => {}
                    }
                    out.push(RoomOut::Changed);
                } else if self.session.mode == SyncMode::Client
                    && role == "host"
                    && event == "leave"
                {
                    self.client_force_end("host disconnected", player, out);
                }
            }
            "hosts" => {
                if self.session.mode != SyncMode::Host {
                    self.hosts = p::parse_hosts(&m);
                    self.auth_error = None;
                    out.push(RoomOut::Changed);
                }
            }
            "auth" => {
                if p::parse_auth(&m).ok {
                    self.auth_error = None;
                }
                self.channels.on_auth(&m);
                out.push(RoomOut::Changed);
            }
            "channels" => {
                if self.channels.on_channels(&m) {
                    out.push(RoomOut::Changed);
                }
            }
            "sync" => {
                if self.session.mode == SyncMode::Client {
                    if m.get("stateV").is_some() {
                        self.session.last_state_v =
                            p::jlong(&m, "stateV", self.session.last_state_v);
                    }
                    if let Some(state) = m.get("state").filter(|s| s.is_object()).cloned() {
                        let host_clock = p::jlong(&m, "hostClock", p::jlong(&m, "serverTime", 0));
                        self.on_host_state(state, host_clock, player, out);
                    }
                }
            }
            "state" => {
                if self.session.mode == SyncMode::Client {
                    self.on_host_state(m.clone(), 0, player, out);
                }
            }
            "control" => {
                let by = m.get("by").and_then(|b| p::jstr(b, "id"));
                if by.is_some() && by == self.session.self_id {
                    return;
                }
                let action = p::jstr(&m, "action").unwrap_or_default();
                let pos = if m.get("posMs").is_some() {
                    p::jlong(&m, "posMs", -1)
                } else {
                    -1
                };
                match self.session.mode {
                    SyncMode::Host => {
                        match action.as_str() {
                            "pause" => {
                                if player.play_intent() {
                                    player.set_play(false)
                                }
                            }
                            "play" => {
                                if !player.play_intent() {
                                    player.set_play(true)
                                }
                            }
                            "seek" if pos >= 0 => player.seek(pos),
                            "stop" => out.push(RoomOut::StopPlayer),
                            _ => {}
                        }
                        if player.loaded_key().is_some() {
                            self.send_state(player, item, true);
                        }
                    }
                    SyncMode::Client => self.on_remote_control(&action, pos, player, out),
                    SyncMode::None => {}
                }
            }
            "clients" => {
                if self.session.mode != SyncMode::None {
                    self.session.peers = p::parse_peers(&m);
                    out.push(RoomOut::Changed);
                }
            }
            "error" => self.on_error(&m, player, out),
            _ => {}
        }
    }

    fn on_welcome(
        &mut self,
        m: &Value,
        player: &mut dyn RoomPlayer,
        item: Option<&HostItem>,
        out: &mut Vec<RoomOut>,
    ) {
        if let Some(id) = p::jstr(m, "id") {
            self.session.self_id = Some(id);
        }
        let Some(role) = p::jstr(m, "role") else {
            return;
        };
        self.session.last_state_v = -1;
        let was_reconnect = self.socket.consume_reconnect();
        let key = p::jstr(m, "key");
        let k = key.clone().unwrap_or_default();
        match role.as_str() {
            "host" => {
                self.session.mode = SyncMode::Host;
                self.session.room_key = key;
                self.socket.set_retry(true);
                self.last_sent = (None, None, -1);
                if self.paused_for_catchup {
                    self.paused_for_catchup = false;
                    if player.loaded_key().is_some() && !player.play_intent() {
                        player.set_play(true);
                    }
                }
                if player.loaded_key().is_some() {
                    self.send_state(player, item, true);
                }
                out.push(RoomOut::Toast(if was_reconnect {
                    format!("Reconnected • new room {k}")
                } else {
                    format!("Hosting room {k}")
                }));
            }
            "client" => {
                self.session.mode = SyncMode::Client;
                self.session.room_key = key;
                if let Some(c) = p::parse_welcome_channel(m) {
                    self.session.channel = Some(c);
                }
                self.socket.set_retry(true);
                out.push(RoomOut::Toast(if was_reconnect {
                    format!("Reconnected to room {k}")
                } else {
                    format!("Joined room {k}")
                }));
            }
            _ => {}
        }
        out.push(RoomOut::Changed);
    }

    fn on_error(&mut self, m: &Value, player: &mut dyn RoomPlayer, out: &mut Vec<RoomOut>) {
        let code = p::jstr(m, "code").unwrap_or_default();
        // ✅ Channel refusals never end a room or the session: the manager shows them.
        let max = m.get("max").map(|_| p::jlong(m, "max", 0));
        let (handled, relist) =
            self.channels
                .on_error(&code, p::jstr(m, "message").as_deref(), max);
        if handled {
            if let Some(server) = relist {
                self.channel_list(&server);
            }
            out.push(RoomOut::Changed);
            return;
        }
        if code == "STALE_CONTROL" {
            return;
        }
        let msg = errors::message(&code, p::jstr(m, "message").as_deref(), self.media_browser);
        if self.session.mode == SyncMode::None && p::AUTH_CODES.contains(&code.as_str()) {
            self.auth_error = Some(msg);
            self.hosts.clear();
            out.push(RoomOut::Changed);
            return;
        }
        if self.session.mode == SyncMode::Client
            && p::CLIENT_ROOM_END_CODES.contains(&code.as_str())
        {
            out.push(RoomOut::Toast(msg));
            self.client_force_end(&code, player, out);
            return;
        }
        out.push(RoomOut::Toast(msg));
        if p::SESSION_REFUSED_CODES.contains(&code.as_str()) {
            self.leave();
            out.push(RoomOut::Changed);
        }
    }

    fn client_force_end(
        &mut self,
        reason: &str,
        player: &mut dyn RoomPlayer,
        out: &mut Vec<RoomOut>,
    ) {
        self.applying_remote_for(1200);
        self.set_speed(player, 1.0);
        out.push(RoomOut::StopPlayer);
        out.push(RoomOut::Toast(format!("Sync disconnected ({reason})")));
        self.leave();
        out.push(RoomOut::Changed);
    }

    fn on_remote_control(
        &mut self,
        action: &str,
        pos: i64,
        player: &mut dyn RoomPlayer,
        out: &mut Vec<RoomOut>,
    ) {
        match action {
            "pause" => {
                self.applying_remote_for(600);
                if player.play_intent() {
                    player.set_play(false);
                }
            }
            "play" => {
                self.applying_remote_for(600);
                if !player.play_intent() {
                    player.set_play(true);
                }
            }
            "seek" if pos >= 0 => {
                self.applying_remote_for(1200);
                self.set_speed(player, 1.0);
                player.seek(pos);
            }
            "stop" => {
                self.applying_remote_for(1200);
                if player.loaded_key().is_some() {
                    out.push(RoomOut::StopPlayer);
                }
            }
            _ => {}
        }
    }

    fn on_host_state(
        &mut self,
        state: Value,
        host_clock: i64,
        player: &mut dyn RoomPlayer,
        out: &mut Vec<RoomOut>,
    ) {
        if let Ok(mut c) = self.socket.clock.lock() {
            c.last_host_clock = host_clock;
        }
        self.session.last_host_state = Some(state.clone());
        let Some(rk) = p::extract_rating_key(&state) else {
            self.pending_load = None;
            if player.loaded_key().is_some() {
                self.applying_remote_for(1200);
                out.push(RoomOut::StopPlayer);
            }
            return;
        };
        let playing = p::jbool(&state, "playing", false);
        let pos = p::jlong(&state, "posMs", -1);
        let now = mono_ms();

        // The host changed item (or nothing is loaded): load it instead of seeking the old one.
        if player.loaded_key().as_deref() != Some(rk.as_str()) {
            // Single-flight per item; a load that never arrives is asked for again after 20 s.
            if let Some((k, at)) = &self.pending_load
                && *k == rk
                && now - at < 20_000
            {
                return;
            }
            self.pending_load = Some((rk.clone(), now));
            self.applying_remote_for(2500);
            if player.loaded_key().is_some() {
                self.set_speed(player, 1.0);
                player.set_play(false);
            }
            let start = self.socket.project_host_pos(now_ms(), pos.max(0), playing);
            out.push(RoomOut::Load {
                server_id: p::extract_server_id(&state),
                rating_key: rk,
                kind: p::extract_type(&state),
                start_ms: start,
                playing,
            });
            return;
        }
        if self.pending_load.as_ref().is_some_and(|(k, _)| *k == rk) {
            self.pending_load = None;
        }
        if now < self.applying_until {
            return;
        }
        // Compare intent, not "is playing": a buffering player must not be re-played.
        if playing != player.play_intent() {
            self.applying_remote_for(600);
            player.set_play(playing);
        }
        if pos < 0 || player.phase() != PlayerPhase::Ready || now < self.ignore_drift_until {
            self.set_speed(player, 1.0);
            return;
        }
        let target = self.socket.project_host_pos(now_ms(), pos, playing);
        match drift::decide(
            target,
            player.position_ms(),
            playing,
            now,
            self.last_hard_seek_at,
        ) {
            drift::Decision::Seek(to) => {
                self.last_hard_seek_at = now;
                self.ignore_drift_until = now + drift::IGNORE_AFTER_SEEK_MS;
                self.set_speed(player, 1.0);
                self.applying_remote_for(600);
                player.seek(to);
            }
            drift::Decision::Rate(s) => self.set_speed(player, s),
            drift::Decision::Hold => self.set_speed(player, 1.0),
        }
    }
}

impl Drop for Room {
    fn drop(&mut self) {
        self.socket.close();
    }
}

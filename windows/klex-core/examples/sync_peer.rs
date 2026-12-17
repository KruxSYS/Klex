//! TEST ONLY: the desktop's watch-party side without a window. Runs the real `Room` + socket
//! (the code the desktop app uses) over a simulated player, so `service/test/desktop-interop.mjs`
//! can check host and client behaviour against a sync server, headless and repeatable.
//!
//!   cargo run -p klex-core --example sync_peer -- host   <ws-url> <plex-token> <serverId> <ratingKey>
//!   cargo run -p klex-core --example sync_peer -- client <ws-url> <plex-token> <roomKey>
//!
//! stdin commands: `pause`, `play`, `seek <ms>`, `chat <text>`, `quit`.
//! stdout: one JSON line per event and a `tick` line every 250 ms with `wall` (ms since epoch),
//! `pos`, `playing`, `speed`, `loaded`, `mode`, `key`. The token is never printed.

use std::io::BufRead;
use std::sync::Arc;
use std::time::{Duration, Instant};

use klex_core::sync::room::{HostItem, PlayerPhase, Room, RoomOut, RoomPlayer, mono_ms};
use klex_core::sync::socket::now_ms;
use klex_core::sync::{MediaBackend, SourceRef, SyncMode, auth, host_media};
use serde_json::json;

/// A player whose clock runs while it plays: a load buffers 800 ms, a seek 300 ms.
struct SimPlayer {
    loaded: Option<String>,
    pos: f64,
    intent: bool,
    speed: f32,
    ready_at: i64,
    last: Instant,
    dur: i64,
}

impl SimPlayer {
    fn advance(&mut self) {
        let now = Instant::now();
        let dt = now.duration_since(self.last).as_secs_f64() * 1000.0;
        self.last = now;
        if self.loaded.is_some() && self.intent && self.phase() == PlayerPhase::Ready {
            self.pos = (self.pos + dt * self.speed as f64).min(self.dur as f64);
        }
    }
    fn load(&mut self, key: &str, start: i64, playing: bool) {
        self.loaded = Some(key.to_string());
        self.pos = start as f64;
        self.intent = playing;
        self.speed = 1.0;
        self.ready_at = mono_ms() + 800;
    }
}

impl RoomPlayer for SimPlayer {
    fn loaded_key(&self) -> Option<String> {
        self.loaded.clone()
    }
    fn position_ms(&self) -> i64 {
        self.pos as i64
    }
    fn buffered_ms(&self) -> i64 {
        self.pos as i64 + 30_000
    }
    fn duration_ms(&self) -> i64 {
        self.dur
    }
    fn play_intent(&self) -> bool {
        self.intent
    }
    fn phase(&self) -> PlayerPhase {
        match self.loaded {
            None => PlayerPhase::Idle,
            Some(_) if mono_ms() < self.ready_at => PlayerPhase::Buffering,
            Some(_) if self.pos as i64 >= self.dur => PlayerPhase::Ended,
            Some(_) => PlayerPhase::Ready,
        }
    }
    fn set_play(&mut self, play: bool) {
        self.intent = play;
    }
    fn seek(&mut self, ms: i64) {
        self.pos = ms.max(0) as f64;
        self.ready_at = mono_ms() + 300;
    }
    fn set_speed(&mut self, speed: f32) {
        self.speed = speed;
    }
}

fn emit(v: serde_json::Value) {
    println!("{v}");
}

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    if args.len() < 4 {
        eprintln!(
            "usage: sync_peer host <url> <token> <serverId> <ratingKey> | client <url> <token> <roomKey>"
        );
        std::process::exit(2);
    }
    let (role, url, token) = (args[0].clone(), args[1].clone(), args[2].clone());
    let rt = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
        .unwrap();
    let tok = token.clone();
    let opening = Arc::new(move || Some(auth(&tok)));
    let name = if role == "host" {
        "Klex desktop (host)"
    } else {
        "Klex desktop"
    };
    let mut room = Room::new(rt.handle(), url, opening, Arc::new(|| {}), name.into());

    let mut player = SimPlayer {
        loaded: None,
        pos: 0.0,
        intent: false,
        speed: 1.0,
        ready_at: 0,
        last: Instant::now(),
        dur: 3_600_000,
    };
    let item = if role == "host" {
        let server = SourceRef {
            server_id: args[3].clone(),
            server_name: "Alice's Plex".into(),
        };
        let rk = args[4].clone();
        player.load(&rk, 0, true);
        room.host(&server.server_id, false);
        Some(HostItem {
            media: host_media(
                Some(&rk),
                Some("movie"),
                Some("Test Pattern One"),
                None,
                MediaBackend::Plex,
            ),
            rating_key: rk,
            source: server,
        })
    } else {
        room.join(&args[3], None, false);
        None
    };

    let (tx, rx) = std::sync::mpsc::channel::<String>();
    std::thread::spawn(move || {
        for line in std::io::stdin().lock().lines().map_while(Result::ok) {
            if tx.send(line).is_err() {
                break;
            }
        }
    });

    let mut next_tick = 0i64;
    loop {
        player.advance();
        while let Ok(cmd) = rx.try_recv() {
            let mut parts = cmd.splitn(2, ' ');
            match (parts.next().unwrap_or(""), parts.next()) {
                ("quit", _) => {
                    room.leave();
                    std::thread::sleep(Duration::from_millis(200));
                    return;
                }
                ("pause", _) | ("play", _) => {
                    let play = cmd.starts_with("play");
                    player.set_play(play);
                    if room.mode() == SyncMode::Client {
                        room.local_play_intent(play, true);
                    } else {
                        room.host_state_now(&player, item.as_ref());
                    }
                }
                ("seek", Some(ms)) => {
                    let ms: i64 = ms.trim().parse().unwrap_or(0);
                    player.seek(ms);
                    if room.mode() == SyncMode::Client {
                        room.local_seek(ms);
                    } else {
                        room.host_state_now(&player, item.as_ref());
                    }
                }
                ("chat", Some(text)) => room.chat(text),
                _ => emit(json!({"t": "error", "message": format!("unknown command {cmd}")})),
            }
        }
        for out in room.tick(&mut player, item.as_ref()) {
            match out {
                RoomOut::Load {
                    rating_key,
                    start_ms,
                    playing,
                    server_id,
                    ..
                } => {
                    emit(
                        json!({"t": "load", "ratingKey": rating_key, "startMs": start_ms, "playing": playing, "serverId": server_id}),
                    );
                    player.load(&rating_key, start_ms, playing);
                    room.prepare_for_synced_item();
                }
                RoomOut::StopPlayer => {
                    player.loaded = None;
                    emit(json!({"t": "stopPlayer"}));
                }
                RoomOut::Toast(m) => emit(json!({"t": "toast", "text": m})),
                RoomOut::Changed => {}
            }
        }
        let now = mono_ms();
        if now >= next_tick {
            next_tick = now + 250;
            let mode = match room.mode() {
                SyncMode::Host => "host",
                SyncMode::Client => "client",
                SyncMode::None => "none",
            };
            emit(json!({
                "t": "tick", "wall": now_ms(), "mode": mode, "key": room.session.room_key,
                "loaded": player.loaded, "pos": player.position_ms(), "playing": player.intent,
                "phase": format!("{:?}", player.phase()), "speed": player.speed, "open": room.is_open(),
                "peers": room.session.peers.len(),
                "roster": room.session.peers.iter().map(|p| json!([p.name, p.role, p.pos_ms, p.playback_state])).collect::<Vec<_>>(), "chat": room.session.chat.back(),
                "hostNow": room.host_position_now(), "authError": room.auth_error,
            }));
        }
        std::thread::sleep(Duration::from_millis(20));
    }
}

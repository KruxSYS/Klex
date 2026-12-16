//! The pure sync decisions: ServerClock, DriftPolicy, HostPacing, the reconnect backoff and the
//! room session (ports of the Android classes; tuning matches `service/web/player/js/config.js`).

use std::collections::VecDeque;

use super::protocol::{PeerRow, SyncMode};

// ------------------- ServerClock -------------------

/// Server clock estimate (webui sync.js). Offset and RTT come from ping/pong, as a rolling median
/// of the low-RTT half of recent samples.
#[derive(Debug, Clone, Default)]
pub struct ServerClock {
    samples: VecDeque<(i64, i64)>, // (offset, rtt)
    pub offset_ms: i64,
    pub rtt_ms: i64,
    /// hostClock of the sync the current host state came from; 0 when unknown.
    pub last_host_clock: i64,
}

impl ServerClock {
    pub const SAMPLES_MAX: usize = 9;

    pub fn add_sample(&mut self, now: i64, sent_ts: i64, server_time: i64) {
        let rtt = (now - sent_ts).max(0);
        // Symmetric path: the server read serverTime at sentTs + rtt/2.
        let offset = server_time - (sent_ts + rtt / 2);
        self.samples.push_back((offset, rtt));
        while self.samples.len() > Self::SAMPLES_MAX {
            self.samples.pop_front();
        }
        let mut best: Vec<(i64, i64)> = self.samples.iter().copied().collect();
        best.sort_by_key(|s| s.1); // stable, as Kotlin's sortedBy
        best.truncate(1.max(self.samples.len().div_ceil(2)));
        self.offset_ms = median(best.iter().map(|s| s.0).collect());
        self.rtt_ms = median(best.iter().map(|s| s.1).collect());
    }

    pub fn has_samples(&self) -> bool {
        !self.samples.is_empty()
    }

    pub fn reset(&mut self) {
        self.samples.clear();
        self.offset_ms = 0;
        self.rtt_ms = 0;
        self.last_host_clock = 0;
    }

    /// Where the host is right now (webui projectedHostPos). Before the first pong the age is
    /// half the RTT, never a skewed device clock; clamped to 0..5 s.
    pub fn project_host_pos(&self, now: i64, pos_ms: i64, playing: bool) -> i64 {
        if !playing {
            return pos_ms;
        }
        let age = if self.last_host_clock > 0 && !self.samples.is_empty() {
            now - (self.last_host_clock - self.offset_ms)
        } else {
            self.rtt_ms / 2
        };
        pos_ms + age.clamp(0, 5000)
    }
}

fn median(mut xs: Vec<i64>) -> i64 {
    if xs.is_empty() {
        return 0;
    }
    xs.sort();
    let mid = xs.len() / 2;
    if xs.len() % 2 == 1 {
        xs[mid]
    } else {
        (xs[mid - 1] + xs[mid]) / 2
    }
}

// ------------------- DriftPolicy -------------------

pub mod drift {
    pub const DRIFT_SEEK_MS: i64 = 1200;
    pub const DRIFT_NUDGE_MS: i64 = 300;
    pub const NUDGE_MAX: f32 = 0.08;
    pub const SEEK_COOLDOWN_MS: i64 = 1500;
    /// After a load / a correcting seek the position settles before drift is judged.
    pub const IGNORE_AFTER_LOAD_MS: i64 = 1200;
    pub const IGNORE_AFTER_SEEK_MS: i64 = 1000;

    #[derive(Debug, Clone, Copy, PartialEq)]
    pub enum Decision {
        Seek(i64),
        Rate(f32),
        Hold,
    }

    /// Only a large gap justifies a seek, and seeks are rate-limited; a small drift gets a slight
    /// rate change, ramping to full strength at the seek threshold.
    pub fn decide(
        target_ms: i64,
        current_ms: i64,
        playing: bool,
        now_ms: i64,
        last_seek_at_ms: i64,
    ) -> Decision {
        let drift = target_ms - current_ms;
        let abs = drift.abs();
        if abs >= DRIFT_SEEK_MS && now_ms - last_seek_at_ms > SEEK_COOLDOWN_MS {
            return Decision::Seek(target_ms);
        }
        if playing && abs >= DRIFT_NUDGE_MS {
            let mag = (abs as f32 / DRIFT_SEEK_MS as f32).clamp(0.0, 1.0) * NUDGE_MAX;
            return Decision::Rate(if drift > 0 { 1.0 + mag } else { 1.0 - mag });
        }
        Decision::Hold
    }

    /// The player speed is never set outside 1 ± [`NUDGE_MAX`].
    pub fn clamp_speed(speed: f32) -> f32 {
        speed.clamp(1.0 - NUDGE_MAX, 1.0 + NUDGE_MAX)
    }
}

// ------------------- HostPacing -------------------

pub mod pacing {
    use super::PeerRow;

    pub const MAX_HOST_LEAD_MS: i64 = 8_000;
    pub const RESUME_LEAD_MS: i64 = 3_000;
    pub const MIN_CLIENT_BUFFER_MS: i64 = 4_000;

    #[derive(Debug, Clone, Copy, PartialEq, Eq)]
    pub enum Action {
        None,
        Pause,
        Resume,
    }

    /// Pause the host when the worst-lagging viewer is more than 8 s behind *and* struggling
    /// (buffering or under-buffered); resume once the lead is under 3 s and nobody buffers, or
    /// when nobody is left to wait for.
    pub fn decide(
        host_playing: bool,
        paused_for_catchup: bool,
        host_pos_ms: i64,
        clients: &[PeerRow],
    ) -> Action {
        if !host_playing && !paused_for_catchup {
            return Action::None;
        }
        if clients.is_empty() {
            return if paused_for_catchup && !host_playing {
                Action::Resume
            } else {
                Action::None
            };
        }
        // maxByOrNull keeps the first of equal leads.
        let mut worst = &clients[0];
        for c in &clients[1..] {
            if host_pos_ms - c.pos_ms > host_pos_ms - worst.pos_ms {
                worst = c;
            }
        }
        let worst_lead = host_pos_ms - worst.pos_ms;
        let buffer_ahead = (worst.buffered_ms - worst.pos_ms).max(0);
        let struggling = worst.playback_state == "buffering" || buffer_ahead < MIN_CLIENT_BUFFER_MS;
        if !paused_for_catchup && host_playing && worst_lead > MAX_HOST_LEAD_MS && struggling {
            return Action::Pause;
        }
        if paused_for_catchup && !host_playing {
            let any_buffering = clients.iter().any(|c| c.playback_state == "buffering");
            if !any_buffering && worst_lead < RESUME_LEAD_MS {
                return Action::Resume;
            }
        }
        Action::None
    }
}

// ------------------- reconnect backoff -------------------

pub const RECONNECT_BASE_MS: u64 = 1000;
pub const RECONNECT_MAX_MS: u64 = 30_000;
pub const CLOCK_PING_MS: u64 = 5000;
pub const PENDING_MAX: usize = 64;

/// Delay before reconnect attempt `attempts` (0-based): 1 s, 2 s, 4 s … capped at 30 s.
pub fn reconnect_delay_ms(attempts: u32) -> u64 {
    RECONNECT_MAX_MS.min(RECONNECT_BASE_MS << attempts.min(5))
}

// ------------------- SyncSession -------------------

/// Room membership and the latest room state.
#[derive(Debug, Clone, Default)]
pub struct SyncSession {
    pub mode: SyncMode,
    pub room_key: Option<String>,
    /// CLIENT: the live channel joined, else None.
    pub channel: Option<super::protocol::ChannelInfo>,
    pub client_count: i64,
    /// Our peer id, used to ignore our own echoed controls.
    pub self_id: Option<String>,
    /// Last stateV seen; sent back as a control's baseV.
    pub last_state_v: i64,
    /// CLIENT: the most recent host state.
    pub last_host_state: Option<serde_json::Value>,
    /// Latest `clients` snapshot, in server order.
    pub peers: Vec<PeerRow>,
    /// Recent room messages ("Name: text"), oldest first.
    pub chat: VecDeque<String>,
}

impl SyncSession {
    pub const CHAT_MAX: usize = 50;

    pub fn new() -> Self {
        SyncSession {
            last_state_v: -1,
            ..Default::default()
        }
    }

    pub fn add_chat(&mut self, line: String) {
        self.chat.push_back(line);
        while self.chat.len() > Self::CHAT_MAX {
            self.chat.pop_front();
        }
    }

    /// Leave the room. The peer id and roster are kept; the roster clears when playback stops.
    pub fn reset(&mut self) {
        self.mode = SyncMode::None;
        self.room_key = None;
        self.channel = None;
        self.client_count = 0;
        self.last_state_v = -1;
        self.last_host_state = None;
        self.chat.clear();
    }
}

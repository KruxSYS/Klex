//! Where a download stands and its words (Android `DownloadStatus`, `DownloadFormat`).

use super::record::DownloadRecord;

#[derive(Debug, Clone, PartialEq)]
pub enum DownloadStatus {
    Queued,
    /// Queued, but held (no network, metered connection, no space).
    Waiting(String),
    Downloading {
        percent: Option<f32>,
        bytes_per_sec: Option<i64>,
    },
    Paused(Option<f32>),
    Failed(String),
    Done,
    Removing,
}

impl DownloadStatus {
    /// Still to finish: queued, waiting, downloading or paused.
    pub fn is_unfinished(&self) -> bool {
        matches!(
            self,
            Self::Queued | Self::Waiting(_) | Self::Downloading { .. } | Self::Paused(_)
        )
    }
    pub fn is_active(&self) -> bool {
        matches!(
            self,
            Self::Queued | Self::Waiting(_) | Self::Downloading { .. }
        )
    }
}

/// The engine's stored state for an item (`state.json`), which survives a restart.
#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum EngineState {
    Queued,
    Downloading,
    Paused,
    Failed,
    Done,
    Removing,
}

/// The status a screen shows from the engine's state (Android `DownloadStatus.of`).
pub fn status_of(
    state: Option<EngineState>,
    percent: Option<f32>,
    waiting: Option<&str>,
    bytes_per_sec: Option<i64>,
    failure: Option<&str>,
) -> DownloadStatus {
    let pct = percent.filter(|p| *p >= 0.0);
    match state {
        Some(EngineState::Done) => DownloadStatus::Done,
        Some(EngineState::Failed) => {
            DownloadStatus::Failed(failure.unwrap_or("Download failed").into())
        }
        Some(EngineState::Removing) => DownloadStatus::Removing,
        Some(EngineState::Paused) => DownloadStatus::Paused(pct),
        Some(EngineState::Downloading) => DownloadStatus::Downloading {
            percent: pct,
            bytes_per_sec,
        },
        Some(EngineState::Queued) => match waiting {
            Some(w) => DownloadStatus::Waiting(w.into()),
            None => DownloadStatus::Queued,
        },
        None => DownloadStatus::Failed(
            failure
                .unwrap_or("Interrupted – retry to start again")
                .into(),
        ),
    }
}

pub const WAIT_UNMETERED: &str = "Waiting for Wi-Fi or Ethernet";
pub const WAIT_NETWORK: &str = "Waiting for a network";

/// 1 GB = 1000³ bytes. "0 B", "512 KB", "4.2 GB", "112 GB".
pub fn size(bytes: i64) -> String {
    let b = bytes.max(0);
    if b < 1000 {
        return format!("{b} B");
    }
    let units = ["KB", "MB", "GB", "TB"];
    let mut v = b as f64 / 1000.0;
    let mut u = 0;
    while v >= 999.95 && u < units.len() - 1 {
        v /= 1000.0;
        u += 1;
    }
    if v >= 100.0 {
        format!("{v:.0} {}", units[u])
    } else {
        format!("{v:.1} {}", units[u])
    }
}

pub fn speed(bps: i64) -> String {
    format!("{}/s", size(bps))
}

/// Floored, so 99.9 never shows as done.
pub fn percent(p: f32) -> String {
    format!("{}%", (p as i32).clamp(0, 100))
}

pub fn episode_code(season: Option<i32>, episode: Option<i32>) -> Option<String> {
    match (season, episode) {
        (Some(s), Some(e)) => Some(format!("S{s:02}E{e:02}")),
        (None, Some(e)) => Some(format!("E{e:02}")),
        (Some(s), None) => Some(format!("S{s:02}")),
        _ => None,
    }
}

pub fn display_title(r: &DownloadRecord) -> String {
    if r.is_episode() {
        [
            r.show_title.clone(),
            episode_code(r.season_number, r.episode_number),
            Some(r.title.clone()),
        ]
        .into_iter()
        .flatten()
        .collect::<Vec<_>>()
        .join(" · ")
    } else {
        match r.year {
            Some(y) => format!("{} ({y})", r.title),
            None => r.title.clone(),
        }
    }
}

fn codec_name(c: &str) -> String {
    match c.to_lowercase().as_str() {
        "h264" => "H.264".into(),
        "hevc" | "h265" => "HEVC".into(),
        _ => c.to_uppercase(),
    }
}

fn channels_name(n: i32) -> String {
    match n {
        1 => "Mono".into(),
        2 => "Stereo".into(),
        6 => "5.1".into(),
        8 => "7.1".into(),
        _ => format!("{n}ch"),
    }
}

/// "1080p HEVC · EAC3 5.1 · HDR10".
pub fn quality_summary(
    resolution: Option<&str>,
    video_codec: Option<&str>,
    audio_codec: Option<&str>,
    audio_channels: Option<i32>,
    hdr: Option<&str>,
) -> Option<String> {
    let res = resolution.map(|r| {
        let l = r.to_lowercase();
        if l == "4k" {
            "4K".to_string()
        } else if l == "sd" {
            "SD".into()
        } else if !l.is_empty() && l.chars().all(|c| c.is_ascii_digit()) {
            format!("{l}p")
        } else {
            l.to_uppercase()
        }
    });
    let join = |v: Vec<Option<String>>, sep: &str| {
        let s = v.into_iter().flatten().collect::<Vec<_>>().join(sep);
        (!s.trim().is_empty()).then_some(s)
    };
    let video = join(vec![res, video_codec.map(codec_name)], " ");
    let audio = join(
        vec![
            audio_codec.map(codec_name),
            audio_channels.map(channels_name),
        ],
        " ",
    );
    join(vec![video, audio, hdr.map(str::to_string)], " · ")
}

pub fn status_line(s: &DownloadStatus) -> String {
    match s {
        DownloadStatus::Queued => "Queued".into(),
        DownloadStatus::Waiting(r) => r.clone(),
        DownloadStatus::Downloading {
            percent: p,
            bytes_per_sec,
        } => {
            let mut parts = vec![format!(
                "Downloading{}",
                p.map(|p| format!(" {}", percent(p))).unwrap_or_default()
            )];
            if let Some(b) = bytes_per_sec.filter(|b| *b > 0) {
                parts.push(speed(b));
            }
            parts.join(" · ")
        }
        DownloadStatus::Paused(p) => format!(
            "Paused{}",
            p.map(|p| format!(" {}", percent(p))).unwrap_or_default()
        ),
        DownloadStatus::Failed(r) => format!("Failed: {r}"),
        DownloadStatus::Done => "Downloaded".into(),
        DownloadStatus::Removing => "Deleting…".into(),
    }
}

/// A Details button's label; None = not downloaded.
pub fn button_label(s: Option<&DownloadStatus>) -> String {
    match s {
        None => "Download".into(),
        Some(DownloadStatus::Queued | DownloadStatus::Waiting(_)) => "Queued".into(),
        Some(DownloadStatus::Downloading { percent: p, .. }) => {
            format!(
                "Downloading{}",
                p.map(|p| format!(" {}", percent(p))).unwrap_or_default()
            )
        }
        Some(DownloadStatus::Paused(p)) => format!(
            "Paused{}",
            p.map(|p| format!(" {}", percent(p))).unwrap_or_default()
        ),
        Some(DownloadStatus::Failed(_)) => "Download failed".into(),
        Some(DownloadStatus::Done) => "Downloaded ✓".into(),
        Some(DownloadStatus::Removing) => "Deleting…".into(),
    }
}

/// The short badge on an episode card.
pub fn badge(s: Option<&DownloadStatus>) -> Option<String> {
    match s? {
        DownloadStatus::Removing => None,
        DownloadStatus::Done => Some("Downloaded ✓".into()),
        DownloadStatus::Downloading { percent: p, .. } => Some(format!(
            "↓ {}",
            p.map(percent).unwrap_or_else(|| "…".into())
        )),
        DownloadStatus::Paused(_) => Some("↓ Paused".into()),
        DownloadStatus::Failed(_) => Some("↓ Failed".into()),
        DownloadStatus::Queued | DownloadStatus::Waiting(_) => Some("↓ Queued".into()),
    }
}

/// "3 episodes", "1 movie".
pub fn count(n: usize, one: &str, many: Option<&str>) -> String {
    if n == 1 {
        format!("{n} {one}")
    } else {
        format!(
            "{n} {}",
            many.map(str::to_string)
                .unwrap_or_else(|| format!("{one}s"))
        )
    }
}

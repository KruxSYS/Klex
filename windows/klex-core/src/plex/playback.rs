//! Plex playback URLs and reports (port of `PlexPlayback.kt` and `PlexThumbs.kt`). Pure builders;
//! the requests are sent by [`crate::plex::api::PlexApi`].
//!
//! The desktop player never puts the token in a URL it hands to mpv: the builders take
//! `token: Option<&str>` and mpv gets `X-Plex-Token` as an HTTP header instead.

use std::collections::HashMap;
use std::sync::Mutex;

use crate::plex::pin::enc;

/// Transcode session ids, one per ratingKey while it plays. ✅ Stable per item, or Plex restarts
/// the transcode and the player rebuffers. Capped by dropping the least recently used.
/// rating key → (session id, last use), plus the use counter.
type SessionMap = (HashMap<String, (String, u64)>, u64);

pub struct StableSessionIds {
    max: usize,
    ids: Mutex<SessionMap>,
    new_id: Box<dyn Fn(&str) -> String + Send + Sync>,
}

impl StableSessionIds {
    pub fn new(max: usize, new_id: impl Fn(&str) -> String + Send + Sync + 'static) -> Self {
        StableSessionIds {
            max,
            ids: Mutex::new((HashMap::new(), 0)),
            new_id: Box::new(new_id),
        }
    }

    pub fn get_or_create(&self, rating_key: &str) -> String {
        let mut g = self.ids.lock().expect("session ids");
        let (map, clock) = &mut *g;
        *clock += 1;
        let now = *clock;
        if let Some(e) = map.get_mut(rating_key) {
            e.1 = now;
            return e.0.clone();
        }
        let id = (self.new_id)(rating_key);
        map.insert(rating_key.to_string(), (id.clone(), now));
        while map.len() > self.max {
            let oldest = map
                .iter()
                .filter(|(k, _)| k.as_str() != rating_key)
                .min_by_key(|(_, v)| v.1)
                .map(|(k, _)| k.clone());
            match oldest {
                Some(k) => map.remove(&k),
                None => break,
            };
        }
        id
    }

    pub fn get(&self, rating_key: &str) -> Option<String> {
        self.ids
            .lock()
            .expect("session ids")
            .0
            .get(rating_key)
            .map(|v| v.0.clone())
    }

    pub fn remove(&self, rating_key: &str) -> Option<String> {
        self.ids
            .lock()
            .expect("session ids")
            .0
            .remove(rating_key)
            .map(|v| v.0)
    }

    pub fn len(&self) -> usize {
        self.ids.lock().expect("session ids").0.len()
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }
}

/// Server-resized artwork (`/photo/:/transcode`); absolute URLs (cast photos) go through as they are.
pub fn image_url(
    base: &str,
    token: Option<&str>,
    path: Option<&str>,
    width: u32,
    height: u32,
) -> Option<String> {
    let p = path.filter(|p| !p.trim().is_empty())?;
    let path = if p.starts_with('/') || p.starts_with("http") {
        p.to_string()
    } else {
        format!("/{p}")
    };
    let mut url = format!(
        "{}/photo/:/transcode?width={width}&height={height}&minSize=1&upscale=1&url={}",
        base.trim_end_matches('/'),
        enc(&path)
    );
    if let Some(t) = token {
        url.push_str(&format!("&X-Plex-Token={}", enc(t)));
    }
    Some(url)
}

/// The file itself (mpv reads it with range requests).
pub fn direct_play_url(base: &str, part_key: &str) -> String {
    let key = if part_key.starts_with('/') {
        part_key.to_string()
    } else {
        format!("/{part_key}")
    };
    format!("{}{key}", base.trim_end_matches('/'))
}

/// "lan" for a private IPv4 address, else "wan".
pub fn guess_location(base: &str) -> &'static str {
    let host = url::Url::parse(base)
        .ok()
        .and_then(|u| u.host_str().map(str::to_string));
    let Some(host) = host else { return "wan" };
    let parts: Vec<Option<u8>> = host.split('.').map(|p| p.parse().ok()).collect();
    if parts.len() != 4 {
        return "wan";
    }
    match (parts[0], parts[1]) {
        (Some(10), _) => "lan",
        (Some(192), Some(168)) => "lan",
        (Some(172), Some(b)) if (16..=31).contains(&b) => "lan",
        _ => "wan",
    }
}

/// What the universal transcoder is asked for (webui transcode.js / Android buildHlsTranscodeUrl).
#[derive(Debug, Clone, PartialEq)]
pub struct TranscodeRequest {
    pub rating_key: String,
    pub session_id: String,
    pub client_id: String,
    pub video_resolution: Option<String>,
    pub max_video_bitrate_kbps: Option<i32>,
    pub audio_stream_id: Option<String>,
    /// "0" = none.
    pub subtitle_stream_id: String,
    /// "none" | "burn"
    pub subtitles: String,
    pub subtitle_size: i32,
    pub profile_extra: Option<String>,
    pub platform_version: String,
}

/// `…/video/:/transcode/universal/start.m3u8?…` (HLS).
pub fn hls_transcode_url(base: &str, token: Option<&str>, r: &TranscodeRequest) -> String {
    let base = base.trim_end_matches('/');
    let mut u = format!(
        "{base}/video/:/transcode/universal/start.m3u8?hasMDE=1&protocol=hls&path={}&mediaIndex=0&partIndex=0&offset=0\
         &fastSeek=1&copyts=1&directPlay=0&directStream=1&location={}&autoAdjustQuality=0",
        enc(&format!("/library/metadata/{}", r.rating_key)),
        guess_location(base)
    );
    if let Some(v) = &r.video_resolution {
        u.push_str(&format!("&videoResolution={v}"));
    }
    if let Some(b) = r.max_video_bitrate_kbps {
        u.push_str(&format!("&maxVideoBitrate={b}"));
    }
    u.push_str(&format!(
        "&mediaBufferSize=102400&subtitleSize={}&subtitles={}&subtitleStreamID={}&autoAdjustSubtitle=0",
        r.subtitle_size, r.subtitles, r.subtitle_stream_id
    ));
    if let Some(a) = &r.audio_stream_id {
        u.push_str(&format!("&audioStreamID={a}"));
    }
    u.push_str("&audioBoost=100");
    if let Some(x) = &r.profile_extra {
        u.push_str(&format!("&X-Plex-Client-Profile-Extra={}", enc(x)));
    }
    u.push_str(&format!(
        "&session={s}&X-Plex-Session-Identifier={s}&X-Plex-Client-Identifier={c}&X-Plex-Product=Klex&X-Plex-Version={v}\
         &X-Plex-Platform={p}&X-Plex-Platform-Version={pv}&X-Plex-Device={p}&X-Plex-Model=PC",
        s = enc(&r.session_id),
        c = enc(&r.client_id),
        v = env!("CARGO_PKG_VERSION"),
        p = crate::http::platform_name(),
        pv = enc(&r.platform_version),
    ));
    if let Some(t) = token {
        u.push_str(&format!("&X-Plex-Token={}", enc(t)));
    }
    u
}

/// The decision URL for a universal transcode start URL (`start.m3u8` or `start.mpd`).
pub fn decision_url(start_url: &str) -> String {
    for ext in ["/start.m3u8?", "/start.mpd?"] {
        if let Some(i) = start_url.find(ext) {
            return format!(
                "{}/decision?{}",
                &start_url[..i],
                &start_url[i + ext.len()..]
            );
        }
    }
    start_url.to_string()
}

/// `/video/:/transcode/universal/{ping|stop}?session=…`.
pub fn transcode_action_url(base: &str, action: &str, session_id: &str, client_id: &str) -> String {
    format!(
        "{}/video/:/transcode/universal/{action}?session={}&X-Plex-Client-Identifier={}",
        base.trim_end_matches('/'),
        enc(session_id),
        enc(client_id)
    )
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TimelineState {
    Playing,
    Paused,
    Buffering,
    Stopped,
}

impl TimelineState {
    pub fn as_str(self) -> &'static str {
        match self {
            TimelineState::Playing => "playing",
            TimelineState::Paused => "paused",
            TimelineState::Buffering => "buffering",
            TimelineState::Stopped => "stopped",
        }
    }
}

/// `/:/timeline?…` (identifier first: some PMS versions ignore reports without it).
pub fn timeline_url(
    base: &str,
    rating_key: &str,
    state: TimelineState,
    time_ms: i64,
    duration_ms: Option<i64>,
    client_id: &str,
    session_id: &str,
) -> String {
    let t = time_ms.max(0);
    let mut q = format!(
        "identifier=com.plexapp.plugins.library&ratingKey={}",
        enc(rating_key)
    );
    if state == TimelineState::Stopped {
        q.push_str("&continuing=0");
    }
    q.push_str(&format!(
        "&key={}&state={}&time={t}",
        enc(&format!("/library/metadata/{rating_key}")),
        state.as_str()
    ));
    if let Some(d) = duration_ms {
        q.push_str(&format!("&duration={}", d.max(0)));
    }
    q.push_str(&format!(
        "&playbackTime={t}&playbackRate=1&volume=100&mute=0&X-Plex-Client-Identifier={}&X-Plex-Session-Identifier={}",
        enc(client_id),
        enc(session_id)
    ));
    format!("{}/:/timeline?{q}", base.trim_end_matches('/'))
}

/// Timeline pings at most one per 1.2 s; a change inside the window is sent when it ends, never
/// dropped; `stopped` is never throttled.
#[derive(Debug, Default)]
pub struct TimelineThrottle {
    last_sent_ms: Option<i64>,
}

pub const TIMELINE_MIN_INTERVAL_MS: i64 = 1200;

impl TimelineThrottle {
    /// Whether to send now (and records it). `false` = retry when the window ends.
    pub fn admit(&mut self, now_ms: i64, state: TimelineState) -> bool {
        if state != TimelineState::Stopped
            && let Some(last) = self.last_sent_ms
            && now_ms - last < TIMELINE_MIN_INTERVAL_MS
        {
            return false;
        }
        self.last_sent_ms = Some(now_ms);
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn session_ids_are_stable_and_capped_by_age() {
        let ids = StableSessionIds::new(2, |k| format!("s_{k}"));
        assert_eq!(ids.get_or_create("1"), "s_1");
        assert_eq!(ids.get_or_create("2"), "s_2");
        ids.get_or_create("1"); // 1 is now newer than 2
        ids.get_or_create("3");
        assert_eq!(ids.len(), 2);
        assert!(ids.get("2").is_none());
        assert_eq!(ids.get("1").as_deref(), Some("s_1"));
        assert_eq!(ids.remove("3").as_deref(), Some("s_3"));
    }

    #[test]
    fn images() {
        assert_eq!(
            image_url(
                "https://h:32400/",
                Some("t k"),
                Some("/library/metadata/1/thumb/2"),
                240,
                360
            )
            .unwrap(),
            "https://h:32400/photo/:/transcode?width=240&height=360&minSize=1&upscale=1&url=%2Flibrary%2Fmetadata%2F1%2Fthumb%2F2&X-Plex-Token=t+k"
        );
        assert!(
            image_url(
                "https://h",
                None,
                Some("https://metadata-static.plex.tv/a.jpg"),
                1,
                1
            )
            .unwrap()
            .contains("url=https%3A%2F%2F")
        );
        assert!(image_url("https://h", None, Some(" "), 1, 1).is_none());
        assert!(
            !image_url("https://h", None, Some("/x"), 1, 1)
                .unwrap()
                .contains("Token")
        );
    }

    #[test]
    fn locations() {
        assert_eq!(guess_location("https://192.168.1.2:32400"), "lan");
        assert_eq!(guess_location("http://172.20.0.1"), "lan");
        assert_eq!(guess_location("http://172.32.0.1"), "wan");
        assert_eq!(
            guess_location("https://1-2-3-4.abc.plex.direct:32400"),
            "wan"
        );
    }

    #[test]
    fn transcode_and_decision() {
        let r = TranscodeRequest {
            rating_key: "42".into(),
            session_id: "sess".into(),
            client_id: "cid".into(),
            video_resolution: Some("1920x1080".into()),
            max_video_bitrate_kbps: Some(8000),
            audio_stream_id: Some("7".into()),
            subtitle_stream_id: "0".into(),
            subtitles: "none".into(),
            subtitle_size: 100,
            profile_extra: Some("add-limitation(x=1)".into()),
            platform_version: "10.0".into(),
        };
        let u = hls_transcode_url("https://h/", None, &r);
        assert!(u.starts_with("https://h/video/:/transcode/universal/start.m3u8?hasMDE=1&protocol=hls&path=%2Flibrary%2Fmetadata%2F42"));
        for p in [
            "&videoResolution=1920x1080",
            "&maxVideoBitrate=8000",
            "&audioStreamID=7",
            "&subtitles=none",
            "&subtitleStreamID=0",
            "&session=sess",
            "&autoAdjustQuality=0",
            "X-Plex-Client-Profile-Extra=add-limitation%28x%3D1%29",
        ] {
            assert!(u.contains(p), "{p} in {u}");
        }
        assert!(!u.contains("X-Plex-Token"));
        assert!(hls_transcode_url("https://h", Some("tok"), &r).ends_with("&X-Plex-Token=tok"));
        assert_eq!(
            decision_url("https://h/video/:/transcode/universal/start.m3u8?a=1"),
            "https://h/video/:/transcode/universal/decision?a=1"
        );
        assert_eq!(
            decision_url("https://h/x/start.mpd?b=2"),
            "https://h/x/decision?b=2"
        );
    }

    #[test]
    fn timeline() {
        let u = timeline_url(
            "https://h",
            "42",
            TimelineState::Stopped,
            -5,
            Some(1000),
            "c",
            "s",
        );
        assert!(u.starts_with("https://h/:/timeline?identifier=com.plexapp.plugins.library&ratingKey=42&continuing=0&key=%2Flibrary%2Fmetadata%2F42&state=stopped&time=0&duration=1000"));
        assert!(
            !timeline_url("https://h", "42", TimelineState::Playing, 5, None, "c", "s")
                .contains("continuing")
        );
        let mut t = TimelineThrottle::default();
        assert!(t.admit(0, TimelineState::Playing));
        assert!(!t.admit(1000, TimelineState::Paused));
        assert!(t.admit(1100, TimelineState::Stopped));
        assert!(t.admit(2300, TimelineState::Playing));
    }
}

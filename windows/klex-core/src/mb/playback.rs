//! PlaybackInfo: the device profile, the request body, the decision, and progress reports (ports
//! of `JellyfinProfile`, `JellyfinDecision`, `JellyfinReports`).

use serde_json::{Value, json};

use super::core::{MbDialect, enc, ms_to_ticks};
use super::parse::s;

pub const UNLIMITED_BITRATE: i64 = 200_000_000;
const TEXT_SUBTITLES: [&str; 4] = ["srt", "subrip", "vtt", "webvtt"];
const BURNED_SUBTITLES: [&str; 10] = [
    "ass",
    "ssa",
    "pgssub",
    "pgs",
    "dvdsub",
    "dvd_subtitle",
    "dvbsub",
    "vobsub",
    "sub",
    "mov_text",
];

#[derive(Debug, Clone, PartialEq)]
pub struct Caps {
    pub video_codecs: Vec<String>,
    pub audio_codecs: Vec<String>,
    pub max_bitrate: Option<i64>,
    pub max_height: Option<i32>,
    pub hdr: bool,
    pub max_audio_channels: i32,
}

impl Caps {
    /// mpv on a PC: everything common decodes; passthrough adds the Dolby/DTS codecs.
    pub fn pc(
        passthrough: bool,
        max_bitrate: Option<i64>,
        max_height: Option<i32>,
        hdr: bool,
    ) -> Caps {
        let mut audio: Vec<String> = ["aac", "mp3", "opus", "flac", "vorbis", "ac3", "eac3"]
            .iter()
            .map(|x| x.to_string())
            .collect();
        if passthrough {
            audio.extend(["dts", "truehd"].iter().map(|x| x.to_string()));
        }
        Caps {
            video_codecs: ["h264", "hevc", "vp9", "av1", "mpeg2video"]
                .iter()
                .map(|x| x.to_string())
                .collect(),
            audio_codecs: audio,
            max_bitrate,
            max_height,
            hdr,
            max_audio_channels: 8,
        }
    }
}

fn condition(op: &str, prop: &str, value: &str) -> Value {
    json!({"Condition": op, "Property": prop, "Value": value, "IsRequired": true})
}

pub fn device_profile(
    caps: &Caps,
    direct: Option<(&str, Option<&str>, Option<&str>)>,
    d: MbDialect,
) -> Value {
    let video: Vec<&str> = caps
        .video_codecs
        .iter()
        .map(String::as_str)
        .filter(|c| *c == "hevc" || *c == "h264")
        .collect();
    let audio: Vec<&str> = caps
        .audio_codecs
        .iter()
        .map(String::as_str)
        .filter(|c| ["aac", "ac3", "eac3", "mp3", "opus", "flac"].contains(c))
        .collect();
    let mut direct_profiles = vec![];
    if let Some((container, v, a)) = direct {
        let mut p = json!({"Type": "Video", "Container": container});
        if let Some(v) = v {
            p["VideoCodec"] = json!(v);
        }
        if let Some(a) = a {
            p["AudioCodec"] = json!(a);
        }
        direct_profiles.push(p);
    }
    let mut conditions = vec![];
    if let Some(h) = caps.max_height {
        conditions.push(condition("LessThanEqual", "Height", &h.to_string()));
    }
    if !caps.hdr {
        conditions.push(match d {
            MbDialect::Emby => condition("Equals", "VideoRange", "SDR"),
            MbDialect::Jellyfin => condition("EqualsAny", "VideoRangeType", "SDR"),
        });
    }
    let codec_profiles = if conditions.is_empty() {
        vec![]
    } else {
        vec![json!({"Type": "Video", "Conditions": conditions})]
    };
    let subtitles: Vec<Value> = TEXT_SUBTITLES
        .iter()
        .map(|f| json!({"Format": f, "Method": "External"}))
        .chain(
            BURNED_SUBTITLES
                .iter()
                .map(|f| json!({"Format": f, "Method": "Encode"})),
        )
        .collect();
    json!({
        "Name": "Klex",
        "MaxStreamingBitrate": caps.max_bitrate.unwrap_or(UNLIMITED_BITRATE),
        "MaxStaticBitrate": UNLIMITED_BITRATE,
        "DirectPlayProfiles": direct_profiles,
        "TranscodingProfiles": [{
            "Type": "Video", "Container": "ts", "Protocol": "hls", "Context": "Streaming",
            "VideoCodec": if video.is_empty() { "h264".to_string() } else { video.join(",") },
            "AudioCodec": if audio.is_empty() { "aac".to_string() } else { audio.join(",") },
            "MaxAudioChannels": caps.max_audio_channels.to_string(),
            "BreakOnNonKeyFrames": true, "MinSegments": 1
        }],
        "CodecProfiles": codec_profiles,
        "ContainerProfiles": [],
        "SubtitleProfiles": subtitles,
    })
}

#[allow(clippy::too_many_arguments)]
pub fn playback_info_body(
    user_id: &str,
    source_id: Option<&str>,
    profile: Value,
    start_ms: i64,
    audio: Option<i64>,
    subtitle: Option<i64>,
    allow_direct: bool,
    max_bitrate: Option<i64>,
    d: MbDialect,
) -> Value {
    let mut b = json!({
        "UserId": user_id,
        "DeviceProfile": profile,
        "MaxStreamingBitrate": max_bitrate.unwrap_or(UNLIMITED_BITRATE),
        "StartTimeTicks": ms_to_ticks(start_ms),
        "SubtitleStreamIndex": subtitle.unwrap_or(-1),
        "EnableDirectPlay": allow_direct,
        "EnableDirectStream": allow_direct,
        "EnableTranscoding": true,
        "AllowVideoStreamCopy": true,
        "AllowAudioStreamCopy": true,
        "AutoOpenLiveStream": false,
    });
    if let Some(sid) = source_id {
        b["MediaSourceId"] = json!(sid);
    }
    if let Some(a) = audio {
        b["AudioStreamIndex"] = json!(a);
    }
    if d == MbDialect::Emby {
        b["IsPlayback"] = json!(true);
    }
    b
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Decision {
    Direct {
        path: String,
        session: Option<String>,
        source: Option<String>,
    },
    Transcode {
        path: String,
        session: Option<String>,
        source: Option<String>,
        reasons: Option<String>,
    },
    Fail {
        reason: String,
        session: Option<String>,
    },
}

impl Decision {
    pub fn session(&self) -> Option<&str> {
        match self {
            Decision::Direct { session, .. }
            | Decision::Transcode { session, .. }
            | Decision::Fail { session, .. } => session.as_deref(),
        }
    }
}

pub fn choose(reply: &Value, item_id: &str, want_direct: bool, d: MbDialect) -> Decision {
    let session = s(reply, "PlaySessionId").map(str::to_string);
    if let Some(code) = s(reply, "ErrorCode") {
        return Decision::Fail {
            reason: error_text(code, d),
            session,
        };
    }
    let Some(src) = reply.get("MediaSources").and_then(|a| a.get(0)) else {
        return Decision::Fail {
            reason: "The server sent nothing to play.".into(),
            session,
        };
    };
    let source = s(src, "Id").map(str::to_string);
    if want_direct
        && src
            .get("SupportsDirectPlay")
            .and_then(Value::as_bool)
            .unwrap_or(false)
    {
        let mut path = format!("/Videos/{item_id}/stream?static=true");
        if let Some(id) = &source {
            path.push_str(&format!("&MediaSourceId={}", enc(id)));
        }
        if let Some(sess) = &session {
            path.push_str(&format!("&PlaySessionId={}", enc(sess)));
        }
        if let Some(tag) = s(src, "ETag") {
            path.push_str(&format!("&Tag={}", enc(tag)));
        }
        return Decision::Direct {
            path,
            session,
            source,
        };
    }
    match s(src, "TranscodingUrl") {
        Some(url) => {
            let path = strip_token(url);
            let reasons = path
                .split(['?', '&'])
                .find_map(|p| p.strip_prefix("TranscodeReasons="))
                .map(str::to_string);
            Decision::Transcode {
                path,
                session,
                source,
                reasons,
            }
        }
        None => Decision::Fail {
            reason: if want_direct {
                "This file can't be played or converted.".into()
            } else {
                "The server can't convert this file.".into()
            },
            session,
        },
    }
}

pub fn error_text(code: &str, d: MbDialect) -> String {
    match code {
        "NotAllowed" => format!("Your {} account isn't allowed to play this.", d.product()),
        "NoCompatibleStream" => "The server can't make a stream this device plays.".into(),
        "RateLimitExceeded" => "The server's streaming limit is reached; try again later.".into(),
        c => format!("The server can't play this ({c})."),
    }
}

/// ✅ `TranscodingUrl` carries the token (`api_key` / `ApiKey`): removed; the player sends headers.
pub fn strip_token(url: &str) -> String {
    let Some((path, q)) = url.split_once('?') else {
        return url.to_string();
    };
    let kept: Vec<&str> = q
        .split('&')
        .filter(|p| {
            let name = p.split('=').next().unwrap_or("").to_lowercase();
            !p.is_empty() && name != "api_key" && name != "apikey"
        })
        .collect();
    if kept.is_empty() {
        path.to_string()
    } else {
        format!("{path}?{}", kept.join("&"))
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ReportKind {
    Start,
    Progress,
    Stopped,
}

impl ReportKind {
    pub fn path(self) -> &'static str {
        match self {
            ReportKind::Start => "/Sessions/Playing",
            ReportKind::Progress => "/Sessions/Playing/Progress",
            ReportKind::Stopped => "/Sessions/Playing/Stopped",
        }
    }
}

#[allow(clippy::too_many_arguments)]
pub fn report_body(
    item: &str,
    source: Option<&str>,
    session: Option<&str>,
    pos_ms: i64,
    paused: bool,
    direct: bool,
    audio: Option<i64>,
    subtitle: Option<i64>,
    event: Option<&str>,
) -> Value {
    let mut b = json!({
        "ItemId": item,
        "PositionTicks": ms_to_ticks(pos_ms),
        "IsPaused": paused,
        "IsMuted": false,
        "CanSeek": true,
        "PlayMethod": if direct { "DirectPlay" } else { "Transcode" },
        "SubtitleStreamIndex": subtitle.unwrap_or(-1),
    });
    if let Some(x) = source {
        b["MediaSourceId"] = json!(x);
    }
    if let Some(x) = session {
        b["PlaySessionId"] = json!(x);
    }
    if let Some(a) = audio {
        b["AudioStreamIndex"] = json!(a);
    }
    if let Some(e) = event {
        b["EventName"] = json!(e);
    }
    b
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn profile_and_body() {
        let p = device_profile(
            &Caps::pc(false, None, Some(720), false),
            Some(("mkv", Some("h264"), Some("aac"))),
            MbDialect::Jellyfin,
        );
        assert_eq!(p["DirectPlayProfiles"][0]["Container"], "mkv");
        assert_eq!(
            p["CodecProfiles"][0]["Conditions"][1]["Property"],
            "VideoRangeType"
        );
        assert_eq!(p["TranscodingProfiles"][0]["VideoCodec"], "h264,hevc");
        let e = device_profile(&Caps::pc(true, None, None, false), None, MbDialect::Emby);
        assert_eq!(
            e["CodecProfiles"][0]["Conditions"][0]["Property"],
            "VideoRange"
        );
        let b = playback_info_body(
            "u",
            Some("s"),
            p,
            1000,
            Some(2),
            None,
            true,
            None,
            MbDialect::Emby,
        );
        assert_eq!(b["StartTimeTicks"], 10_000_000);
        assert_eq!(b["SubtitleStreamIndex"], -1);
        assert_eq!(b["IsPlayback"], true);
    }

    #[test]
    fn decisions() {
        let direct = json!({"PlaySessionId":"ps","MediaSources":[{"Id":"src","SupportsDirectPlay":true,"ETag":"e"}]});
        assert_eq!(
            choose(&direct, "item", true, MbDialect::Jellyfin),
            Decision::Direct {
                path: "/Videos/item/stream?static=true&MediaSourceId=src&PlaySessionId=ps&Tag=e"
                    .into(),
                session: Some("ps".into()),
                source: Some("src".into())
            }
        );
        let tr = json!({"PlaySessionId":"ps","MediaSources":[{"Id":"src","SupportsDirectPlay":true,"TranscodingUrl":"/videos/item/master.m3u8?a=1&api_key=SECRET&TranscodeReasons=ContainerNotSupported&ApiKey=X"}]});
        match choose(&tr, "item", false, MbDialect::Jellyfin) {
            Decision::Transcode { path, reasons, .. } => {
                assert_eq!(
                    path,
                    "/videos/item/master.m3u8?a=1&TranscodeReasons=ContainerNotSupported"
                );
                assert_eq!(reasons.as_deref(), Some("ContainerNotSupported"));
            }
            d => panic!("{d:?}"),
        }
        assert!(
            matches!(choose(&json!({"ErrorCode":"NotAllowed"}), "i", true, MbDialect::Emby), Decision::Fail { reason, .. } if reason.contains("Emby account"))
        );
        assert_eq!(strip_token("/a?api_key=1"), "/a");
        let r = report_body(
            "i",
            Some("s"),
            Some("p"),
            2000,
            true,
            false,
            Some(1),
            None,
            Some("pause"),
        );
        assert_eq!(r["PlayMethod"], "Transcode");
        assert_eq!(r["PositionTicks"], 20_000_000);
        assert_eq!(r["EventName"], "pause");
    }
}

//! Direct play or the server's conversion, on a PC (mpv), and Dolby Vision / HDR as README
//! "Dolby Vision, HDR and Atmos" applies to Windows:
//!
//! * mpv decodes every common codec and container in software, so the codec never blocks.
//! * **HDR10, HLG, DV 8** play directly. With HDR off, the server converts them to SDR.
//! * **DV 5** (no HDR10 base layer) plays directly; mpv/libplacebo renders its RPU. With HDR off it
//!   still plays directly and mpv tone-maps it: Plex can't convert DV 5 (decision 2000/2003).
//! * **DV 7** plays directly: mpv shows the base layer with the RPU and ignores the enhancement
//!   layer, the same picture Android gets from the server's remux. With HDR off: SDR conversion.
//! * A quality tier below Original/Auto, or Settings › Allow direct play off, always converts.

use crate::model::PlexPlaybackMeta;
use crate::playback::quality::{QualityOption, allows_direct_play};

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PlayPath {
    Direct { note: Option<&'static str> },
    Convert { reason: &'static str, to_sdr: bool },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DvKind {
    None,
    P5,
    P7,
    P8,
    Other,
}

pub fn dv_kind(meta: &PlexPlaybackMeta) -> DvKind {
    match meta.dovi_profile {
        None => DvKind::None,
        Some(5) => DvKind::P5,
        Some(7) => DvKind::P7,
        Some(8) => DvKind::P8,
        Some(_) if meta.dovi_bl_compat_id == Some(0) => DvKind::P5,
        Some(_) => DvKind::Other,
    }
}

pub fn decide(
    meta: &PlexPlaybackMeta,
    quality: &QualityOption,
    hdr_allowed: bool,
    allow_direct_play: bool,
) -> PlayPath {
    let hdr = meta.is_hdr();
    let to_sdr = hdr && !hdr_allowed && dv_kind(meta) != DvKind::P5;
    if !allow_direct_play {
        return PlayPath::Convert {
            reason: "Direct play is off",
            to_sdr,
        };
    }
    if !allows_direct_play(quality) {
        return PlayPath::Convert {
            reason: "Quality limit",
            to_sdr,
        };
    }
    if meta.part_key.is_none() {
        return PlayPath::Convert {
            reason: "No file to play",
            to_sdr,
        };
    }
    if to_sdr {
        return PlayPath::Convert {
            reason: "HDR off",
            to_sdr: true,
        };
    }
    let note = match dv_kind(meta) {
        DvKind::P5 if !hdr_allowed => {
            Some("Dolby Vision 5 can't be converted: mpv tone-maps it to SDR")
        }
        DvKind::P5 => Some("Dolby Vision 5: rendered by mpv"),
        DvKind::P7 => {
            Some("Dolby Vision 7: base layer with the RPU (the enhancement layer is ignored)")
        }
        _ => None,
    };
    PlayPath::Direct { note }
}

/// `X-Plex-Client-Profile-Extra` for a conversion (DirectPlay.profileExtra on a PC: mpv decodes
/// HEVC and 4K, so Plex may copy them; passthrough codecs are kept; AAC up to 5.1; 8-bit for SDR).
pub fn profile_extra(pass_audio: &[&str], hdr_to_sdr: bool) -> String {
    let mut parts = vec!["append-transcode-target-codec(type=videoProfile&context=streaming&protocol=hls&videoCodec=hevc)".to_string()];
    if !pass_audio.is_empty() {
        parts.push(format!("append-transcode-target-codec(type=videoProfile&context=streaming&protocol=hls&audioCodec={})", pass_audio.join(",")));
    }
    parts.push("add-limitation(scope=audioCodec&scopeName=aac&type=upperBound&name=audio.channels&value=6&replace=true)".into());
    for (name, v) in [
        ("video.width", 3840),
        ("video.height", 2160),
        ("video.bitrate", 200000),
    ] {
        parts.push(format!("add-limitation(scope=videoCodec&scopeName=*&type=upperBound&name={name}&value={v}&replace=true)"));
    }
    if hdr_to_sdr {
        parts.push("add-limitation(scope=videoCodec&scopeName=*&type=upperBound&name=video.bitDepth&value=8&replace=true)".into());
    }
    parts.join("+")
}

/// Codecs passed to the receiver when Settings › Audio passthrough is on (mpv `audio-spdif`).
pub const PASSTHROUGH_CODECS: [&str; 5] = ["ac3", "eac3", "dts", "dts-hd", "truehd"];

/// The server's decision reply (DecisionCheck): HTTP 200 can still mean "can't convert".
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DecisionOutcome {
    Transcode,
    DirectPlayInstead,
    Fail(String),
}

pub fn cannot_convert(http: i32, general: Option<i32>, transcode: Option<i32>) -> bool {
    (200..300).contains(&http)
        && (general.is_some_and(|g| g >= 2000) || transcode.is_some_and(|t| t >= 2000))
}

pub fn decision_outcome(
    http: i32,
    general: Option<i32>,
    transcode: Option<i32>,
    reason: Option<&str>,
    direct_if_hdr_allowed: bool,
) -> DecisionOutcome {
    if !cannot_convert(http, general, transcode) {
        DecisionOutcome::Transcode
    } else if direct_if_hdr_allowed {
        DecisionOutcome::DirectPlayInstead
    } else {
        DecisionOutcome::Fail(decision_reason(reason))
    }
}

pub fn decision_reason(text: Option<&str>) -> String {
    let t = text.unwrap_or("").trim();
    let t = t.strip_prefix("File is unplayable.").unwrap_or(t).trim();
    let t = t.strip_suffix('.').unwrap_or(t);
    if t.is_empty() {
        "Plex can't convert this title for this device".into()
    } else {
        format!("Plex can't play this: {t}")
    }
}

/// Reads `generalDecisionCode` / `transcodeDecisionCode` / the reason from a decision reply.
pub fn parse_decision(xml: &str) -> (Option<i32>, Option<i32>, Option<String>) {
    let attr = |name: &str| {
        let key = format!("{name}=\"");
        xml.find(&key).map(|i| {
            xml[i + key.len()..]
                .split('"')
                .next()
                .unwrap_or("")
                .to_string()
        })
    };
    (
        attr("generalDecisionCode").and_then(|v| v.parse().ok()),
        attr("transcodeDecisionCode").and_then(|v| v.parse().ok()),
        attr("transcodeDecisionText").or_else(|| attr("generalDecisionText")),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::playback::quality::by_id;

    fn meta(dv: Option<i32>, trc: Option<&str>) -> PlexPlaybackMeta {
        PlexPlaybackMeta {
            part_key: Some("/library/parts/1/f.mkv".into()),
            dovi_profile: dv,
            video_color_trc: trc.map(str::to_string),
            ..Default::default()
        }
    }

    #[test]
    fn sdr_and_hdr_direct_play_with_hdr_on() {
        let orig = by_id(Some("original"));
        for m in [
            meta(None, None),
            meta(None, Some("smpte2084")),
            meta(None, Some("arib-std-b67")),
            meta(Some(8), Some("smpte2084")),
        ] {
            assert!(
                matches!(
                    decide(&m, orig, true, true),
                    PlayPath::Direct { note: None }
                ),
                "{m:?}"
            );
        }
    }

    #[test]
    fn hdr_off_converts_to_sdr_except_dv5() {
        let auto = by_id(Some("auto"));
        for m in [
            meta(None, Some("smpte2084")),
            meta(None, Some("arib-std-b67")),
            meta(Some(8), None),
            meta(Some(7), None),
        ] {
            assert_eq!(
                decide(&m, auto, false, true),
                PlayPath::Convert {
                    reason: "HDR off",
                    to_sdr: true
                }
            );
        }
        // Plex can't convert DV 5: mpv tone-maps it instead.
        assert!(matches!(
            decide(&meta(Some(5), None), auto, false, true),
            PlayPath::Direct { note: Some(_) }
        ));
        // SDR titles don't care about the HDR setting.
        assert!(matches!(
            decide(&meta(None, Some("bt709")), auto, false, true),
            PlayPath::Direct { .. }
        ));
    }

    #[test]
    fn dolby_vision_profiles_on_a_pc() {
        let orig = by_id(Some("original"));
        assert_eq!(
            decide(&meta(Some(5), None), orig, true, true),
            PlayPath::Direct {
                note: Some("Dolby Vision 5: rendered by mpv")
            }
        );
        assert!(
            matches!(decide(&meta(Some(7), None), orig, true, true), PlayPath::Direct { note: Some(n) } if n.contains("enhancement layer"))
        );
        let mut m = meta(Some(4), None);
        m.dovi_bl_compat_id = Some(0);
        assert_eq!(dv_kind(&m), DvKind::P5);
    }

    #[test]
    fn quality_and_settings_force_conversion() {
        let m = meta(None, Some("smpte2084"));
        assert_eq!(
            decide(&m, by_id(Some("t_1080")), true, true),
            PlayPath::Convert {
                reason: "Quality limit",
                to_sdr: false
            }
        );
        assert_eq!(
            decide(&m, by_id(Some("t_1080")), false, true),
            PlayPath::Convert {
                reason: "Quality limit",
                to_sdr: true
            }
        );
        assert_eq!(
            decide(&m, by_id(Some("original")), true, false),
            PlayPath::Convert {
                reason: "Direct play is off",
                to_sdr: false
            }
        );
        let mut no_file = m.clone();
        no_file.part_key = None;
        assert!(matches!(
            decide(&no_file, by_id(Some("original")), true, true),
            PlayPath::Convert { .. }
        ));
    }

    #[test]
    fn profile_extra_strings() {
        let e = profile_extra(&[], false);
        assert!(e.starts_with("append-transcode-target-codec(type=videoProfile&context=streaming&protocol=hls&videoCodec=hevc)+"));
        assert!(e.contains("name=audio.channels&value=6"));
        assert!(!e.contains("bitDepth"));
        let e = profile_extra(&["ac3", "eac3"], true);
        assert!(e.contains("audioCodec=ac3,eac3"));
        assert!(e.ends_with("add-limitation(scope=videoCodec&scopeName=*&type=upperBound&name=video.bitDepth&value=8&replace=true)"));
    }

    #[test]
    fn decision_check_port() {
        assert!(!cannot_convert(400, Some(2000), None));
        assert!(cannot_convert(200, Some(2000), Some(2003)));
        assert!(!cannot_convert(200, Some(1000), Some(1001)));
        assert_eq!(
            decision_outcome(200, Some(1001), None, None, false),
            DecisionOutcome::Transcode
        );
        assert_eq!(
            decision_outcome(200, None, Some(2003), None, true),
            DecisionOutcome::DirectPlayInstead
        );
        assert_eq!(
            decision_outcome(
                200,
                Some(2000),
                None,
                Some("File is unplayable. Dolby Vision 5."),
                false
            ),
            DecisionOutcome::Fail("Plex can't play this: Dolby Vision 5".into())
        );
        assert_eq!(
            decision_reason(Some("  ")),
            "Plex can't convert this title for this device"
        );
        let (g, t, r) = parse_decision(
            r#"<MediaContainer generalDecisionCode="2000" transcodeDecisionCode="2003" transcodeDecisionText="Cannot convert"/>"#,
        );
        assert_eq!(
            (g, t, r.as_deref()),
            (Some(2000), Some(2003), Some("Cannot convert"))
        );
    }
}

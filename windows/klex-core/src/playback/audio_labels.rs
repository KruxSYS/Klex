//! Dolby Atmos, as far as the server's text says (port of `AudioLabels.kt`). Atmos rides inside
//! E-AC-3 (JOC) or TrueHD; neither the codec nor the channel count tells it apart, so only the
//! server's labels count.

pub fn is_atmos(texts: &[Option<&str>]) -> bool {
    texts
        .iter()
        .flatten()
        .any(|t| t.to_lowercase().contains("atmos"))
}

fn same_codec(source_codec: Option<&str>, output: Option<&str>) -> bool {
    let Some(out) = output.map(str::to_lowercase) else {
        return false;
    };
    match source_codec.map(str::to_lowercase).as_deref() {
        Some("truehd") => out == "audio/true-hd" || out == "truehd",
        Some("eac3") => matches!(out.as_str(), "audio/eac3" | "audio/eac3-joc" | "eac3"),
        _ => false,
    }
}

/// Whether the stream info may say "Atmos": the source track is Atmos and what plays is that
/// track as it is (direct play, or a server stream that copied it). `output` is the codec that
/// plays: a mime type (Android) or mpv's codec name ("truehd", "eac3").
pub fn stream_info_atmos(
    source_atmos: bool,
    source_codec: Option<&str>,
    output: Option<&str>,
    direct_play: bool,
) -> bool {
    if !source_atmos || output.is_none_or(|o| o.trim().is_empty()) {
        return false;
    }
    direct_play || same_codec(source_codec, output)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn atmos_only_from_text() {
        assert!(is_atmos(&[None, Some("TrueHD Atmos 7.1"), None]));
        assert!(is_atmos(&[Some("dolby digital plus + dolby atmos")]));
        assert!(!is_atmos(&[Some("TrueHD 7.1"), None]));
        assert!(!is_atmos(&[]));
    }

    #[test]
    fn stream_info_needs_the_original_track() {
        assert!(stream_info_atmos(
            true,
            Some("truehd"),
            Some("audio/true-hd"),
            false
        ));
        assert!(stream_info_atmos(
            true,
            Some("truehd"),
            Some("truehd"),
            false
        ));
        assert!(stream_info_atmos(
            true,
            Some("eac3"),
            Some("audio/eac3-joc"),
            false
        ));
        assert!(!stream_info_atmos(
            true,
            Some("truehd"),
            Some("audio/eac3"),
            false
        ));
        assert!(!stream_info_atmos(true, Some("truehd"), Some("aac"), false));
        assert!(stream_info_atmos(
            true,
            Some("truehd"),
            Some("anything"),
            true
        ));
        assert!(!stream_info_atmos(
            false,
            Some("truehd"),
            Some("truehd"),
            true
        ));
        assert!(!stream_info_atmos(true, Some("truehd"), Some(" "), true));
    }
}

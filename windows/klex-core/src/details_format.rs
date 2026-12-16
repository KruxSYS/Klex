//! Words for the Details header (the parts of Android's `DetailsFormat` the desktop shows).

/// "TrueHD Atmos 7.1", "DD+ 5.1", "AAC Stereo".
pub fn audio_badge(codec: Option<&str>, channels: Option<i32>, atmos: bool) -> Option<String> {
    let c = codec?.to_lowercase();
    let name = match c.as_str() {
        "truehd" => "TrueHD",
        "eac3" => "DD+",
        "ac3" => "Dolby Digital",
        "dca" | "dts" => "DTS",
        "dts-hd" | "dtshd" => "DTS-HD",
        "aac" => "AAC",
        "flac" => "FLAC",
        "opus" => "Opus",
        "mp3" => "MP3",
        "pcm" => "PCM",
        _ => return Some(c.to_uppercase()),
    };
    let ch = match channels {
        Some(1) => Some("Mono".to_string()),
        Some(2) => Some("Stereo".to_string()),
        Some(6) => Some("5.1".to_string()),
        Some(8) => Some("7.1".to_string()),
        Some(n) if n > 0 => Some(format!("{n}ch")),
        _ => None,
    };
    let mut parts = vec![name.to_string()];
    if atmos {
        parts.push("Atmos".into());
    }
    parts.extend(ch);
    Some(parts.join(" "))
}

/// "4K", "1080p", "720p", "SD".
pub fn resolution(r: Option<&str>) -> Option<String> {
    let r = r?.to_lowercase();
    Some(match r.as_str() {
        "4k" | "2160" => "4K".into(),
        "sd" => "SD".into(),
        n if n.chars().all(|c| c.is_ascii_digit()) => format!("{n}p"),
        n => n.to_uppercase(),
    })
}

/// One rating for display: Rotten Tomatoes as a percentage, the rest out of 10.
pub fn rating(source: &str, kind: &str, value: f64) -> String {
    match source {
        "rottentomatoes" => format!(
            "{} {}%",
            if kind == "critic" {
                "Rotten Tomatoes"
            } else {
                "Audience"
            },
            (value * 10.0).round() as i64
        ),
        "imdb" => format!("IMDb {value:.1}"),
        "themoviedb" => format!("TMDB {}%", (value * 10.0).round() as i64),
        _ => format!("Rating {value:.1}"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn badges() {
        assert_eq!(
            audio_badge(Some("truehd"), Some(8), true).as_deref(),
            Some("TrueHD Atmos 7.1")
        );
        assert_eq!(
            audio_badge(Some("eac3"), Some(6), true).as_deref(),
            Some("DD+ Atmos 5.1")
        );
        assert_eq!(
            audio_badge(Some("aac"), Some(2), false).as_deref(),
            Some("AAC Stereo")
        );
        assert_eq!(audio_badge(None, Some(2), false), None);
        assert_eq!(resolution(Some("4k")).as_deref(), Some("4K"));
        assert_eq!(resolution(Some("1080")).as_deref(), Some("1080p"));
        assert_eq!(
            rating("rottentomatoes", "critic", 7.6),
            "Rotten Tomatoes 76%"
        );
        assert_eq!(rating("imdb", "audience", 6.5), "IMDb 6.5");
    }
}

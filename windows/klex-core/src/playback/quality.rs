//! Quality tiers (port of `Qualities`, same ids as the web player): Original/Auto send no limit;
//! the others a resolution and bitrate cap. Nothing above the source is offered.

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct QualityOption {
    pub id: &'static str,
    pub label: &'static str,
    pub note: &'static str,
    pub height: Option<i32>,
    pub video_resolution: Option<&'static str>,
    pub max_video_bitrate_kbps: Option<i32>,
}

pub const ORIGINAL: &str = "original";
pub const AUTO: &str = "auto";

const fn q(
    id: &'static str,
    label: &'static str,
    note: &'static str,
    h: i32,
    res: &'static str,
    kbps: i32,
) -> QualityOption {
    QualityOption {
        id,
        label,
        note,
        height: Some(h),
        video_resolution: Some(res),
        max_video_bitrate_kbps: Some(kbps),
    }
}

pub static TIERS: [QualityOption; 6] = [
    QualityOption {
        id: ORIGINAL,
        label: "Original",
        note: "Direct play when possible",
        height: None,
        video_resolution: None,
        max_video_bitrate_kbps: None,
    },
    QualityOption {
        id: AUTO,
        label: "Auto",
        note: "Plex decides",
        height: None,
        video_resolution: None,
        max_video_bitrate_kbps: None,
    },
    q("t_2160", "4K", "40 Mbps", 2160, "3840x2160", 40000),
    q("t_1080", "1080p", "20 Mbps", 1080, "1920x1080", 20000),
    q("t_720", "720p", "8 Mbps", 720, "1280x720", 8000),
    q("t_480", "480p", "3 Mbps", 480, "854x480", 3000),
];

pub fn by_id(id: Option<&str>) -> &'static QualityOption {
    TIERS.iter().find(|t| Some(t.id) == id).unwrap_or(&TIERS[1])
}

pub fn allows_direct_play(q: &QualityOption) -> bool {
    q.video_resolution.is_none() && q.max_video_bitrate_kbps.is_none()
}

pub fn fits_source(q: &QualityOption, source_tier: Option<i32>) -> bool {
    match (q.height, source_tier) {
        (Some(h), Some(t)) => h <= t,
        _ => true,
    }
}

const STANDARD: [(i32, i32); 7] = [
    (2160, 3840),
    (1440, 2560),
    (1080, 1920),
    (720, 1280),
    (480, 854),
    (360, 640),
    (240, 426),
];

/// The source's tier by width or height (a 3840x1600 scope film is 4K).
pub fn source_tier(width: Option<i32>, height: Option<i32>) -> Option<i32> {
    let by_w = width.and_then(|w| {
        STANDARD
            .iter()
            .find(|s| w as f64 >= s.1 as f64 * 0.9)
            .map(|s| s.0)
    });
    let by_h = height.and_then(|h| {
        STANDARD
            .iter()
            .find(|s| h as f64 >= s.0 as f64 * 0.9)
            .map(|s| s.0)
    });
    by_w.into_iter().chain(by_h).max().or(height)
}

/// The tiers offered for a source.
pub fn offered(source: Option<i32>) -> Vec<&'static QualityOption> {
    TIERS.iter().filter(|t| fits_source(t, source)).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tiers_and_sources() {
        assert_eq!(by_id(Some("t_720")).video_resolution, Some("1280x720"));
        assert_eq!(by_id(Some("nope")).id, AUTO);
        assert!(allows_direct_play(by_id(Some(ORIGINAL))) && allows_direct_play(by_id(Some(AUTO))));
        assert!(!allows_direct_play(by_id(Some("t_2160"))));
        assert_eq!(source_tier(Some(3840), Some(1600)), Some(2160));
        assert_eq!(source_tier(Some(1920), Some(800)), Some(1080));
        assert_eq!(source_tier(None, Some(576)), Some(480));
        assert_eq!(source_tier(None, None), None);
        let ids: Vec<_> = offered(Some(1080)).iter().map(|q| q.id).collect();
        assert_eq!(ids, [ORIGINAL, AUTO, "t_1080", "t_720", "t_480"]);
        assert_eq!(offered(None).len(), 6);
    }
}

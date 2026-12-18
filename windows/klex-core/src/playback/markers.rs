//! Skip Intro / Skip Credits and Up Next timing (MarkersController), the next episode
//! (NextEpisodeResolver) and Plex preview thumbnails (BIF).

use crate::model::{PlexEpisode, PlexMarker, PlexPlaybackMeta, PlexSeason};

/// Without a credits marker, the next episode is offered this close to the end.
pub const UP_NEXT_LEAD_MS: i64 = 30_000;
pub const AUTO_SKIP_DELAY_MS: i64 = 5_000;

/// Credits that run to the end, as opposed to a mid-show tag.
pub fn is_final_credits(m: &PlexMarker, dur: i64) -> bool {
    m.is_final || (dur > 0 && m.end_ms >= dur - 120_000)
}

#[derive(Debug, Clone, PartialEq)]
pub struct SkipPrompt {
    pub label: &'static str,
    pub target_ms: i64,
    pub credits: bool,
}

/// The Skip prompt for `pos`, if inside an intro or credits marker. Final credits with a next
/// episode give way to the Up Next card.
pub fn skip_prompt(
    pos: i64,
    dur: i64,
    markers: &[PlexMarker],
    has_next: bool,
) -> Option<SkipPrompt> {
    let m = markers.iter().find(|m| {
        (m.kind == "intro" || m.kind == "credits") && pos >= m.start_ms && pos < m.end_ms - 500
    })?;
    let credits = m.kind == "credits";
    if credits && has_next && is_final_credits(m, dur) {
        return None;
    }
    Some(SkipPrompt {
        label: if credits {
            "Skip Credits"
        } else {
            "Skip Intro"
        },
        target_ms: m.end_ms,
        credits,
    })
}

/// When the Up Next card appears: the final credits, else 30 s before the end.
pub fn up_next_start(dur: i64, markers: &[PlexMarker]) -> i64 {
    markers
        .iter()
        .filter(|m| m.kind == "credits")
        .find(|m| is_final_credits(m, dur))
        .map(|m| m.start_ms)
        .unwrap_or((dur - UP_NEXT_LEAD_MS).max(0))
}

/// The next episode's ratingKey (never into season 0; empty seasons skipped).
pub fn next_episode_key(
    meta: &PlexPlaybackMeta,
    episodes_of: impl Fn(&str) -> Vec<PlexEpisode>,
    seasons_of: impl Fn(&str) -> Vec<PlexSeason>,
) -> Option<String> {
    if meta.kind.to_lowercase() != "episode" {
        return None;
    }
    let season_key = meta.parent_rating_key.as_deref()?;
    let eps = episodes_of(season_key);
    let idx = eps.iter().position(|e| e.rating_key == meta.rating_key);
    if let Some(i) = idx
        && i + 1 < eps.len()
    {
        return Some(eps[i + 1].rating_key.clone());
    }
    if idx.is_none()
        && let Some(cur) = meta.index
        && let Some(e) = eps.iter().find(|e| e.episode_index.unwrap_or(-1) > cur)
    {
        return Some(e.rating_key.clone());
    }
    let show = meta.grandparent_rating_key.as_deref()?;
    let cur_season = meta.parent_index.unwrap_or(0);
    let mut later: Vec<PlexSeason> = seasons_of(show)
        .into_iter()
        .filter(|s| s.index.unwrap_or(0) > 0 && s.index.unwrap_or(0) > cur_season)
        .collect();
    later.sort_by_key(|s| s.index);
    later.iter().find_map(|s| {
        episodes_of(&s.rating_key)
            .first()
            .map(|e| e.rating_key.clone())
    })
}

/// The previous episode's ratingKey (the player's ⏮): the one before in the season, else the
/// last episode of the nearest earlier season (never season 0; empty seasons skipped).
pub fn prev_episode_key(
    meta: &PlexPlaybackMeta,
    episodes_of: impl Fn(&str) -> Vec<PlexEpisode>,
    seasons_of: impl Fn(&str) -> Vec<PlexSeason>,
) -> Option<String> {
    if meta.kind.to_lowercase() != "episode" {
        return None;
    }
    let season_key = meta.parent_rating_key.as_deref()?;
    let eps = episodes_of(season_key);
    match eps.iter().position(|e| e.rating_key == meta.rating_key) {
        Some(i) if i > 0 => return Some(eps[i - 1].rating_key.clone()),
        Some(_) => {}
        None => {
            if let Some(cur) = meta.index
                && let Some(e) = eps
                    .iter()
                    .rev()
                    .find(|e| e.episode_index.is_some_and(|x| x < cur))
            {
                return Some(e.rating_key.clone());
            }
        }
    }
    let show = meta.grandparent_rating_key.as_deref()?;
    let cur_season = meta.parent_index.unwrap_or(0);
    let mut earlier: Vec<PlexSeason> = seasons_of(show)
        .into_iter()
        .filter(|s| s.index.unwrap_or(0) > 0 && s.index.unwrap_or(0) < cur_season)
        .collect();
    earlier.sort_by_key(|s| std::cmp::Reverse(s.index));
    earlier.iter().find_map(|s| {
        episodes_of(&s.rating_key)
            .last()
            .map(|e| e.rating_key.clone())
    })
}

/// A Plex BIF (preview thumbnails): times and JPEG byte ranges.
#[derive(Debug, Clone)]
pub struct Bif {
    pub times_ms: Vec<i64>,
    offsets: Vec<usize>,
}

const BIF_MAGIC: [u8; 8] = [0x89, 0x42, 0x49, 0x46, 0x0d, 0x0a, 0x1a, 0x0a];

impl Bif {
    pub fn parse(data: &[u8]) -> Option<Bif> {
        if data.len() < 64 || data[..8] != BIF_MAGIC {
            return None;
        }
        let u32_at = |o: usize| {
            data.get(o..o + 4)
                .map(|b| u32::from_le_bytes([b[0], b[1], b[2], b[3]]))
        };
        let count = u32_at(12)? as usize;
        if count == 0 || count > 100_000 {
            return None;
        }
        let interval = match u32_at(16)? {
            0 => 1000,
            n => n as i64,
        };
        let mut times = Vec::with_capacity(count);
        let mut offsets = Vec::with_capacity(count + 1);
        for i in 0..=count {
            let t = u32_at(64 + i * 8)?;
            let off = u32_at(64 + i * 8 + 4)? as usize;
            if i < count {
                times.push(t as i64 * interval);
            }
            offsets.push(off);
        }
        if offsets.windows(2).any(|w| w[1] < w[0]) || *offsets.last()? > data.len() {
            return None;
        }
        Some(Bif {
            times_ms: times,
            offsets,
        })
    }

    /// The image for `pos` (the last one at or before it).
    pub fn image_for<'a>(&self, data: &'a [u8], pos_ms: i64) -> Option<&'a [u8]> {
        let i = match self.times_ms.binary_search(&pos_ms) {
            Ok(i) => i,
            Err(0) => 0,
            Err(i) => i - 1,
        };
        data.get(self.offsets[i]..self.offsets[i + 1])
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mk(kind: &str, s: i64, e: i64, fin: bool) -> PlexMarker {
        PlexMarker {
            kind: kind.into(),
            start_ms: s,
            end_ms: e,
            is_final: fin,
        }
    }

    #[test]
    fn prompts_and_up_next() {
        let m = vec![
            mk("intro", 10_000, 70_000, false),
            mk("credits", 2_500_000, 2_600_000, true),
        ];
        assert_eq!(
            skip_prompt(20_000, 2_600_000, &m, true).unwrap(),
            SkipPrompt {
                label: "Skip Intro",
                target_ms: 70_000,
                credits: false
            }
        );
        assert!(skip_prompt(5_000, 2_600_000, &m, true).is_none());
        assert!(skip_prompt(69_800, 2_600_000, &m, true).is_none());
        // Final credits: Up Next instead, unless there is no next episode.
        assert!(skip_prompt(2_510_000, 2_600_000, &m, true).is_none());
        assert_eq!(
            skip_prompt(2_510_000, 2_600_000, &m, false).unwrap().label,
            "Skip Credits"
        );
        assert_eq!(up_next_start(2_600_000, &m), 2_500_000);
        assert_eq!(up_next_start(600_000, &[]), 570_000);
        // A mid-show tag isn't final.
        assert!(!is_final_credits(
            &mk("credits", 100, 200, false),
            1_000_000
        ));
        assert!(is_final_credits(
            &mk("credits", 100, 950_000, false),
            1_000_000
        ));
    }

    fn ep(k: &str, i: i32) -> PlexEpisode {
        PlexEpisode {
            rating_key: k.into(),
            title: k.into(),
            season_index: None,
            episode_index: Some(i),
            thumb: None,
            is_watched: false,
            duration_ms: None,
            view_offset_ms: 0,
            summary: None,
            last_viewed_at: None,
        }
    }
    fn season(k: &str, i: i32) -> PlexSeason {
        PlexSeason {
            rating_key: k.into(),
            title: k.into(),
            index: Some(i),
            thumb: None,
            leaf_count: None,
            viewed_leaf_count: None,
        }
    }

    #[test]
    fn next_episode_rules() {
        let eps = |s: &str| match s {
            "s1" => vec![ep("e1", 1), ep("e2", 2)],
            "s2" => vec![],
            "s3" => vec![ep("e31", 1)],
            _ => vec![],
        };
        let seasons = |_: &str| {
            vec![
                season("s0", 0),
                season("s1", 1),
                season("s2", 2),
                season("s3", 3),
            ]
        };
        let meta = |k: &str, idx: i32| PlexPlaybackMeta {
            rating_key: k.into(),
            kind: "episode".into(),
            parent_rating_key: Some("s1".into()),
            grandparent_rating_key: Some("show".into()),
            parent_index: Some(1),
            index: Some(idx),
            ..Default::default()
        };
        assert_eq!(
            next_episode_key(&meta("e1", 1), eps, seasons).as_deref(),
            Some("e2")
        );
        // Last of the season: skips the empty season 2, never season 0.
        assert_eq!(
            next_episode_key(&meta("e2", 2), eps, seasons).as_deref(),
            Some("e31")
        );
        // Not in the list any more: the next by number.
        assert_eq!(
            next_episode_key(&meta("gone", 1), eps, seasons).as_deref(),
            Some("e2")
        );
        let mut movie = meta("m", 1);
        movie.kind = "movie".into();
        assert_eq!(next_episode_key(&movie, eps, seasons), None);
    }

    #[test]
    fn prev_episode_rules() {
        let eps = |s: &str| match s {
            "s0" => vec![ep("x0", 1)],
            "s1" => vec![ep("e11", 1), ep("e12", 2)],
            "s2" => vec![],
            "s3" => vec![ep("e31", 1), ep("e32", 2)],
            _ => vec![],
        };
        let seasons = |_: &str| {
            vec![
                season("s0", 0),
                season("s1", 1),
                season("s2", 2),
                season("s3", 3),
            ]
        };
        let meta = |k: &str, season: &str, si: i32, idx: i32| PlexPlaybackMeta {
            rating_key: k.into(),
            kind: "episode".into(),
            parent_rating_key: Some(season.into()),
            grandparent_rating_key: Some("show".into()),
            parent_index: Some(si),
            index: Some(idx),
            ..Default::default()
        };
        assert_eq!(
            prev_episode_key(&meta("e32", "s3", 3, 2), eps, seasons).as_deref(),
            Some("e31")
        );
        // First of a season: the last of the nearest earlier non-empty season.
        assert_eq!(
            prev_episode_key(&meta("e31", "s3", 3, 1), eps, seasons).as_deref(),
            Some("e12")
        );
        // First of season 1: never into season 0.
        assert_eq!(
            prev_episode_key(&meta("e11", "s1", 1, 1), eps, seasons),
            None
        );
        // Not in the list any more: the previous by number.
        assert_eq!(
            prev_episode_key(&meta("gone", "s3", 3, 2), eps, seasons).as_deref(),
            Some("e31")
        );
    }

    #[test]
    fn bif_parse_and_lookup() {
        let imgs: [&[u8]; 3] = [b"AAA", b"BB", b"C"];
        let mut d = Vec::from(BIF_MAGIC);
        d.extend_from_slice(&[0; 4]); // version
        d.extend_from_slice(&3u32.to_le_bytes());
        d.extend_from_slice(&10_000u32.to_le_bytes());
        d.resize(64, 0);
        let mut off = 64 + 4 * 8;
        for (i, img) in imgs.iter().enumerate() {
            d.extend_from_slice(&(i as u32).to_le_bytes());
            d.extend_from_slice(&(off as u32).to_le_bytes());
            off += img.len();
        }
        d.extend_from_slice(&u32::MAX.to_le_bytes());
        d.extend_from_slice(&(off as u32).to_le_bytes());
        for img in imgs {
            d.extend_from_slice(img);
        }
        let b = Bif::parse(&d).unwrap();
        assert_eq!(b.times_ms, [0, 10_000, 20_000]);
        assert_eq!(b.image_for(&d, 0), Some(&b"AAA"[..]));
        assert_eq!(b.image_for(&d, 15_000), Some(&b"BB"[..]));
        assert_eq!(b.image_for(&d, 99_000), Some(&b"C"[..]));
        assert!(Bif::parse(b"not a bif").is_none());
        let mut bad = d.clone();
        bad[0] = 0;
        assert!(Bif::parse(&bad).is_none());
    }

    /// The M4 screenshot question: "Skip Credits" at 0:10 of a long title only shows when the
    /// server's credits marker really starts there (the screenshot mock gave a 2-min title a
    /// marker from dur - 4 min = -2:00; fixed in the mock). Real end credits never prompt early.
    #[test]
    fn credits_prompt_only_inside_the_marker() {
        let dur = 7_200_000;
        let ms = [
            mk("intro", 15_000, 95_000, false),
            mk("credits", dur - 240_000, dur, true),
        ];
        assert_eq!(skip_prompt(10_000, dur, &ms, false), None);
        assert_eq!(
            skip_prompt(20_000, dur, &ms, false).map(|p| p.label),
            Some("Skip Intro")
        );
        assert_eq!(
            skip_prompt(dur - 100_000, dur, &ms, false).map(|p| p.label),
            Some("Skip Credits")
        );
        // The degenerate mock marker (negative start) did cover 0:10: the data, not the window logic.
        let bad = [mk("credits", 120_000 - 240_000, 120_000, true)];
        assert_eq!(
            skip_prompt(10_000, 120_000, &bad, false).map(|p| p.label),
            Some("Skip Credits")
        );
    }
}

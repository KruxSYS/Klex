//! Merging copies of a title across servers (ports of `MergeKeys`, `MediaMerge`, `CopyChooser`,
//! `CopyLines`, `HomeRows`). Pure.
//!
//! Matched by IMDb/TMDB/TVDB id (namespaced by kind), else normalised title + year (an episode
//! by show, season and number). Never two copies from one server; never when one provider's ids
//! differ.

use std::collections::{BTreeSet, HashMap, HashSet};

use unicode_normalization::UnicodeNormalization;

use crate::model::{PlexEpisode, PlexHub, PlexItem};

pub fn kind_of(item: &PlexItem) -> Option<&'static str> {
    match item.kind.as_str() {
        "movie" => Some("movie"),
        "show" => Some("show"),
        "episode" => Some("episode"),
        _ => None,
    }
}

pub fn normalise_title(title: Option<&str>) -> String {
    let t: String = title
        .unwrap_or("")
        .nfkd()
        .filter(|c| !unicode_normalization::char::is_combining_mark(*c))
        .collect();
    let t = t.to_lowercase().replace('&', " and ");
    let t: String = t
        .chars()
        .map(|c| if c.is_alphanumeric() { c } else { ' ' })
        .collect();
    t.split_whitespace().collect::<Vec<_>>().join(" ")
}

pub fn id_keys(item: &PlexItem) -> BTreeSet<String> {
    let Some(kind) = kind_of(item) else {
        return BTreeSet::new();
    };
    item.guids
        .iter()
        .filter_map(|(p, id)| {
            let v = id.trim().to_lowercase();
            (!v.is_empty() && v != "0").then(|| format!("{kind}|{p}:{v}"))
        })
        .collect()
}

pub fn title_key(item: &PlexItem) -> Option<String> {
    match kind_of(item)? {
        "movie" | "show" => {
            let t = normalise_title(Some(&item.title));
            (!t.is_empty()).then_some(())?;
            Some(format!("{}|t:{t}:{}", item.kind, item.year?))
        }
        _ => {
            let show = normalise_title(item.grandparent_title.as_deref());
            (!show.is_empty()).then_some(())?;
            Some(format!(
                "episode|s:{show}:{}:{}",
                item.parent_index?, item.index?
            ))
        }
    }
}

pub fn conflict(a: &PlexItem, b: &PlexItem) -> bool {
    a.guids
        .iter()
        .any(|(p, id)| b.guids.get(p).is_some_and(|o| !o.eq_ignore_ascii_case(id)))
}

pub fn same(a: &PlexItem, b: &PlexItem) -> bool {
    if kind_of(a).is_none() || kind_of(a) != kind_of(b) || conflict(a, b) {
        return false;
    }
    let ib = id_keys(b);
    if id_keys(a).iter().any(|k| ib.contains(k)) {
        return true;
    }
    title_key(a).is_some_and(|t| Some(t) == title_key(b))
}

fn identity(i: &PlexItem) -> String {
    format!("{:?}|{}|{}", i.server_id, i.kind, i.rating_key)
}

/// Groups copies (greedy, in order): the card is `pick(group)` with the others as `copies`,
/// state from the copy watched most recently. The same item twice counts once.
pub fn merge(items: &[PlexItem], pick: &dyn Fn(&[PlexItem]) -> PlexItem) -> Vec<PlexItem> {
    let mut groups: Vec<Vec<PlexItem>> = vec![];
    let mut by_key: HashMap<String, Vec<usize>> = HashMap::new();
    let mut seen = HashSet::new();
    for item in items {
        if !seen.insert(identity(item)) {
            continue;
        }
        let flat = item.copies.is_empty();
        let mut keys: Vec<String> = id_keys(item).into_iter().collect();
        keys.extend(title_key(item));
        let mut cands: Vec<usize> = keys
            .iter()
            .flat_map(|k| by_key.get(k).cloned().unwrap_or_default())
            .collect();
        cands.sort();
        cands.dedup();
        let target = if !flat || kind_of(item).is_none() {
            None
        } else {
            cands.into_iter().find(|g| {
                groups[*g]
                    .iter()
                    .all(|x| x.server_id != item.server_id && same(x, item))
            })
        };
        let index = target.unwrap_or_else(|| {
            groups.push(vec![]);
            groups.len() - 1
        });
        groups[index].push(item.clone());
        for k in keys {
            by_key.entry(k).or_default().push(index);
        }
    }
    groups
        .into_iter()
        .map(|g| {
            if g.len() == 1 {
                return g.into_iter().next().expect("one");
            }
            let chosen = pick(&g);
            let copies = g
                .iter()
                .filter(|x| identity(x) != identity(&chosen))
                .map(|x| PlexItem {
                    copies: vec![],
                    ..x.clone()
                })
                .collect();
            with_newest_state(PlexItem { copies, ..chosen }, &g)
        })
        .collect()
}

pub fn newest(group: &[PlexItem]) -> Option<&PlexItem> {
    group
        .iter()
        .filter(|x| x.last_viewed_at.unwrap_or(0) > 0)
        .max_by_key(|x| x.last_viewed_at.unwrap_or(0))
}

pub fn with_newest_state(card: PlexItem, group: &[PlexItem]) -> PlexItem {
    let Some(n) = newest(group) else { return card };
    if identity(n) == identity(&card) {
        return card;
    }
    PlexItem {
        view_offset_ms: n.view_offset_ms,
        view_count: n.view_count,
        viewed_leaf_count: if card.leaf_count.is_some() && n.leaf_count == card.leaf_count {
            n.viewed_leaf_count
        } else {
            card.viewed_leaf_count
        },
        last_viewed_at: n.last_viewed_at,
        ..card
    }
}

/// A merged show's episodes show the newest copy's state.
pub fn newest_episode_states(
    page: &[PlexEpisode],
    others: &[Vec<PlexEpisode>],
) -> Vec<PlexEpisode> {
    page.iter()
        .map(|ep| {
            let same: Vec<&PlexEpisode> = others
                .iter()
                .filter_map(|l| {
                    l.iter().find(|o| {
                        ep.episode_index.is_some()
                            && o.episode_index == ep.episode_index
                            && o.season_index == ep.season_index
                    })
                })
                .collect();
            let newest = std::iter::once(ep)
                .chain(same)
                .filter(|x| x.last_viewed_at.unwrap_or(0) > 0)
                .max_by_key(|x| x.last_viewed_at.unwrap_or(0));
            match newest {
                Some(n) if n.rating_key != ep.rating_key => PlexEpisode {
                    is_watched: n.is_watched,
                    view_offset_ms: n.view_offset_ms,
                    last_viewed_at: n.last_viewed_at,
                    ..ep.clone()
                },
                _ => ep.clone(),
            }
        })
        .collect()
}

pub fn all_copies(card: &PlexItem) -> Vec<PlexItem> {
    std::iter::once(PlexItem {
        copies: vec![],
        ..card.clone()
    })
    .chain(card.copies.iter().cloned())
    .collect()
}

/// The source a server belongs to (`plex`, `jf:<id>`, `emby:<id>`).
pub fn source_id_of(server_id: Option<&str>) -> String {
    match server_id {
        Some(s) if s.starts_with("jf:") || s.starts_with("emby:") => s.to_string(),
        _ => "plex".into(),
    }
}

#[derive(Debug, Clone, Default, PartialEq)]
pub struct CopyQuality {
    pub resolution: Option<String>,
    pub hdr: Option<String>,
    pub audio_channels: Option<i32>,
    pub atmos: bool,
    pub bitrate_kbps: Option<i32>,
}

/// Resolution, then Dolby Vision > HDR10 > HLG, then channels, Atmos, bitrate.
pub fn score(q: Option<&CopyQuality>) -> i64 {
    let Some(q) = q else { return -1 };
    let res = match q.resolution.as_deref().map(str::to_lowercase).as_deref() {
        Some("4k" | "2160") => 5,
        Some("1080") => 4,
        Some("720") => 3,
        Some("576" | "480") => 2,
        Some("sd") => 1,
        _ => 0,
    };
    let hdr = match q.hdr.as_deref().map(str::to_lowercase) {
        Some(h) if h.contains("vision") => 3,
        Some(h) if h.contains("hdr10") => 2,
        Some(h) if h.contains("hlg") => 1,
        _ => 0,
    };
    let ch = q.audio_channels.unwrap_or(0).clamp(0, 16) as i64;
    let br = q.bitrate_kbps.unwrap_or(0).clamp(0, 999_999) as i64;
    ((((res * 4 + hdr) * 17 + ch) * 2 + i64::from(q.atmos)) * 1_000_000) + br
}

/// Preferred sources in order; else the best quality; ties by the user's source order.
pub fn choose_copy<'a>(
    copies: &'a [PlexItem],
    preferred: &[String],
    order: &[String],
    quality: &dyn Fn(&PlexItem) -> Option<CopyQuality>,
) -> &'a PlexItem {
    for p in preferred {
        if let Some(c) = copies
            .iter()
            .find(|c| &source_id_of(c.server_id.as_deref()) == p)
        {
            return c;
        }
    }
    let pos = |c: &PlexItem| {
        order
            .iter()
            .position(|o| *o == source_id_of(c.server_id.as_deref()))
            .unwrap_or(usize::MAX)
    };
    copies
        .iter()
        .enumerate()
        .max_by(|(ia, a), (ib, b)| {
            score(quality(a).as_ref())
                .cmp(&score(quality(b).as_ref()))
                .then(pos(b).cmp(&pos(a)))
                .then(ib.cmp(ia))
        })
        .map(|(_, c)| c)
        .expect("at least one copy")
}

/// "4K · TrueHD Atmos 7.1", or "2 Seasons" for a show.
pub fn copy_line(
    is_show: bool,
    seasons: Option<i32>,
    resolution: Option<&str>,
    audio: Option<&str>,
) -> Option<String> {
    let parts: Vec<String> = if is_show {
        seasons
            .map(|n| {
                if n == 1 {
                    "1 Season".to_string()
                } else {
                    format!("{n} Seasons")
                }
            })
            .into_iter()
            .collect()
    } else {
        [resolution, audio]
            .into_iter()
            .flatten()
            .filter(|x| !x.trim().is_empty())
            .map(str::to_string)
            .collect()
    };
    (!parts.is_empty()).then(|| parts.join(" · "))
}

// ---- Home rows ---------------------------------------------------------------------------

#[derive(Debug, Clone)]
pub struct SourceHome {
    pub label: String,
    pub continue_watching: Vec<PlexItem>,
    pub hubs: Vec<PlexHub>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Row {
    pub id: String,
    pub title: String,
    pub items: Vec<PlexItem>,
}

pub const CONTINUE_ID: &str = "continueWatching";

fn browsable(i: &PlexItem) -> bool {
    matches!(i.kind.as_str(), "movie" | "show" | "season" | "episode")
}

fn hub_id(h: &PlexHub) -> String {
    if !h.identifier.trim().is_empty() {
        h.identifier.clone()
    } else {
        h.key.clone().unwrap_or_else(|| h.title.clone())
    }
}

fn has(id: &str, words: &[&str]) -> bool {
    let l = id.to_lowercase();
    words.iter().any(|w| l.contains(w))
}

/// Merged Home: Continue Watching (newest first, each title once), Next Up, Recently Added
/// Movies / TV, then each source's other rows under its name.
pub fn merged_home(
    sources: &[SourceHome],
    pick: &dyn Fn(&[PlexItem]) -> PlexItem,
    count: usize,
) -> Vec<Row> {
    let all: Vec<PlexItem> = sources
        .iter()
        .flat_map(|s| s.continue_watching.iter().cloned())
        .filter(browsable)
        .collect();
    let started: Vec<PlexItem> = all
        .iter()
        .filter(|i| i.view_offset_ms > 0)
        .cloned()
        .collect();
    let mut cw = merge(&started, &|g| newest(g).cloned().unwrap_or_else(|| pick(g)));
    cw.sort_by_key(|i| std::cmp::Reverse(i.last_viewed_at.unwrap_or(0)));
    cw.truncate(count);
    let mut next_raw: Vec<PlexItem> = all
        .iter()
        .filter(|i| i.view_offset_ms <= 0)
        .cloned()
        .collect();
    next_raw.extend(sources.iter().flat_map(|s| {
        s.hubs
            .iter()
            .filter(|h| has(&hub_id(h), &["nextup"]))
            .flat_map(|h| h.items.iter().cloned())
    }));
    next_raw.retain(browsable);
    let everything: Vec<PlexItem> = sources
        .iter()
        .flat_map(|s| {
            s.continue_watching
                .iter()
                .cloned()
                .chain(s.hubs.iter().flat_map(|h| h.items.iter().cloned()))
        })
        .collect();
    let mut next = next_up(&next_raw, &cw, &everything, pick);
    next.truncate(count);
    let recent: Vec<PlexItem> = sources
        .iter()
        .flat_map(|s| {
            s.hubs
                .iter()
                .filter(|h| has(&hub_id(h), &["recent"]))
                .flat_map(|h| h.items.iter().cloned())
        })
        .filter(browsable)
        .collect();
    let mut movies = merge(
        &recent
            .iter()
            .filter(|i| i.kind == "movie")
            .cloned()
            .collect::<Vec<_>>(),
        pick,
    );
    movies.sort_by_key(|i| std::cmp::Reverse(i.added_at.unwrap_or(0)));
    movies.truncate(count);
    let mut tv = merge(
        &recent
            .iter()
            .filter(|i| i.kind != "movie")
            .cloned()
            .collect::<Vec<_>>(),
        pick,
    );
    tv.sort_by_key(|i| std::cmp::Reverse(i.added_at.unwrap_or(0)));
    tv.truncate(count);
    let mut rows = vec![];
    for (id, title, items) in [
        (CONTINUE_ID, "Continue Watching", cw),
        ("merged.nextup", "Next Up", next),
        ("merged.recent.movies", "Recently Added Movies", movies),
        ("merged.recent.tv", "Recently Added TV", tv),
    ] {
        if !items.is_empty() {
            rows.push(Row {
                id: id.into(),
                title: title.into(),
                items,
            });
        }
    }
    for (i, s) in sources.iter().enumerate() {
        for h in &s.hubs {
            let id = hub_id(h);
            if has(
                &id,
                &["continue", "ondeck", "inprogress", "nextup", "recent"],
            ) {
                continue;
            }
            let items: Vec<PlexItem> = h.items.iter().filter(|x| browsable(x)).cloned().collect();
            if !items.is_empty() {
                rows.push(Row {
                    id: format!("src{i}.{id}"),
                    title: format!("{} · {}", h.title, s.label),
                    items,
                });
            }
        }
    }
    rows
}

pub fn show_key_of(item: &PlexItem) -> Option<String> {
    match item.kind.as_str() {
        "episode" | "season" => Some(normalise_title(item.grandparent_title.as_deref()))
            .filter(|t| !t.is_empty())
            .map(|t| format!("show|{t}")),
        "show" => Some(normalise_title(Some(&item.title)))
            .filter(|t| !t.is_empty())
            .map(|t| format!("show|{t}")),
        _ => id_keys(item).into_iter().next().or_else(|| title_key(item)),
    }
}

/// One entry per show, none for a show in Continue Watching; the source that watched the show
/// last wins (else `pick`), the other sources' same episode as copies.
pub fn next_up(
    candidates: &[PlexItem],
    continue_watching: &[PlexItem],
    everything: &[PlexItem],
    pick: &dyn Fn(&[PlexItem]) -> PlexItem,
) -> Vec<PlexItem> {
    let in_progress: HashSet<String> = continue_watching
        .iter()
        .flat_map(all_copies)
        .filter_map(|i| show_key_of(&i))
        .collect();
    let mut watched: HashMap<String, i64> = HashMap::new();
    for it in everything.iter().chain(candidates) {
        let (Some(show), Some(at)) = (show_key_of(it), it.last_viewed_at) else {
            continue;
        };
        let k = format!("{:?}|{show}", it.server_id);
        if at > *watched.get(&k).unwrap_or(&0) {
            watched.insert(k, at);
        }
    }
    let mut seen = HashSet::new();
    let mut groups: Vec<(String, Vec<PlexItem>)> = vec![];
    for c in candidates {
        let Some(show) = show_key_of(c) else { continue };
        if in_progress.contains(&show) || !seen.insert(identity(c)) {
            continue;
        }
        match groups.iter_mut().find(|g| g.0 == show) {
            Some(g) => g.1.push(c.clone()),
            None => groups.push((show, vec![c.clone()])),
        }
    }
    let mut out: Vec<(PlexItem, i64, usize)> = groups
        .into_iter()
        .enumerate()
        .map(|(n, (show, group))| {
            let at = |c: &PlexItem| {
                *watched
                    .get(&format!("{:?}|{show}", c.server_id))
                    .unwrap_or(&0)
            };
            let best = group.iter().map(at).max().unwrap_or(0);
            let top: Vec<PlexItem> = group.iter().filter(|c| at(c) == best).cloned().collect();
            let servers: HashSet<_> = top.iter().map(|c| c.server_id.clone()).collect();
            let chosen = if best > 0 && servers.len() == 1 {
                top[0].clone()
            } else {
                let mut seen_s = HashSet::new();
                let distinct: Vec<PlexItem> = top
                    .into_iter()
                    .filter(|c| seen_s.insert(c.server_id.clone()))
                    .collect();
                pick(&distinct)
            };
            let mut seen_c = HashSet::new();
            let copies = group
                .iter()
                .filter(|c| {
                    identity(c) != identity(&chosen)
                        && c.server_id != chosen.server_id
                        && same(c, &chosen)
                })
                .filter(|c| seen_c.insert(c.server_id.clone()))
                .map(|c| PlexItem {
                    copies: vec![],
                    ..c.clone()
                })
                .collect();
            (PlexItem { copies, ..chosen }, best, n)
        })
        .collect();
    out.sort_by(|a, b| b.1.cmp(&a.1).then(a.2.cmp(&b.2)));
    out.into_iter().map(|x| x.0).collect()
}

/// Merging off: each source's rows under its name.
pub fn by_source(sources: &[SourceHome], count: usize) -> Vec<Row> {
    let mut rows = vec![];
    for (i, s) in sources.iter().enumerate() {
        let cw: Vec<PlexItem> = s
            .continue_watching
            .iter()
            .filter(|x| browsable(x))
            .take(count)
            .cloned()
            .collect();
        let had_cw = !cw.is_empty();
        if had_cw {
            rows.push(Row {
                id: if i == 0 {
                    CONTINUE_ID.into()
                } else {
                    format!("src{i}.continue")
                },
                title: format!("Continue Watching · {}", s.label),
                items: cw,
            });
        }
        for h in &s.hubs {
            let id = hub_id(h);
            if had_cw && id.to_lowercase().contains("continue") {
                continue;
            }
            let items: Vec<PlexItem> = h.items.iter().filter(|x| browsable(x)).cloned().collect();
            if !items.is_empty() {
                rows.push(Row {
                    id: format!("src{i}.{id}"),
                    title: format!("{} · {}", h.title, s.label),
                    items,
                });
            }
        }
    }
    rows
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::BTreeMap;

    fn movie(key: &str, server: &str, title: &str, year: i32) -> PlexItem {
        PlexItem {
            server_id: Some(server.into()),
            year: Some(year),
            ..PlexItem::new(key, title, "movie")
        }
    }
    fn ids(p: &[(&str, &str)]) -> BTreeMap<String, String> {
        p.iter()
            .map(|(a, b)| (a.to_string(), b.to_string()))
            .collect()
    }
    fn ep(
        key: &str,
        server: &str,
        show: &str,
        s: i32,
        e: i32,
        offset: i64,
        viewed: Option<i64>,
    ) -> PlexItem {
        PlexItem {
            grandparent_title: Some(show.into()),
            parent_index: Some(s),
            index: Some(e),
            server_id: Some(server.into()),
            view_offset_ms: offset,
            last_viewed_at: viewed,
            duration_ms: Some(60_000),
            ..PlexItem::new(key, &format!("Episode {e}"), "episode")
        }
    }
    fn first(g: &[PlexItem]) -> PlexItem {
        g[0].clone()
    }
    fn last(g: &[PlexItem]) -> PlexItem {
        g[g.len() - 1].clone()
    }
    fn hub(id: &str, items: Vec<PlexItem>) -> PlexHub {
        PlexHub {
            identifier: id.into(),
            key: None,
            title: "Next Up".into(),
            kind: "episode".into(),
            more: false,
            items,
        }
    }

    #[test]
    fn titles_normalise() {
        assert_eq!(normalise_title(Some("Amélie!")), "amelie");
        assert_eq!(
            normalise_title(Some("Fast & Furious  6")),
            "fast and furious 6"
        );
        assert_eq!(
            normalise_title(Some("Star Wars: Episode IV – A New Hope")),
            "star wars episode iv a new hope"
        );
        assert_eq!(normalise_title(None), "");
    }

    #[test]
    fn ids_match_across_servers_but_not_across_kinds() {
        let a = PlexItem {
            guids: ids(&[("imdb", "tt1")]),
            ..movie("1", "p", "A", 2000)
        };
        let b = PlexItem {
            guids: ids(&[("imdb", "TT1")]),
            ..movie("2", "jf:s", "Different", 1999)
        };
        assert!(same(&a, &b));
        let show = PlexItem {
            kind: "show".into(),
            ..b.clone()
        };
        assert!(!same(&a, &show));
    }

    #[test]
    fn title_and_year_fallback_unless_ids_disagree() {
        let a = movie("1", "plexA", "Whiskey Signal 1", 2020);
        let b = movie("104", "emby:e", "whiskey signal 1", 2020);
        assert!(same(&a, &b));
        assert!(!same(
            &a,
            &PlexItem {
                year: Some(2021),
                ..b.clone()
            }
        ));
        assert!(!same(
            &PlexItem {
                year: None,
                ..a.clone()
            },
            &PlexItem {
                year: None,
                ..b.clone()
            }
        ));
        assert!(!same(
            &PlexItem {
                guids: ids(&[("tmdb", "1")]),
                ..a.clone()
            },
            &PlexItem {
                guids: ids(&[("tmdb", "2")]),
                ..b.clone()
            }
        ));
        assert!(same(
            &PlexItem {
                guids: ids(&[("tmdb", "1")]),
                ..a.clone()
            },
            &b
        ));
        assert!(
            title_key(&PlexItem {
                year: Some(2020),
                ..PlexItem::new("s", "Season 1", "season")
            })
            .is_none()
        );
    }

    #[test]
    fn episodes_match_by_show_season_and_number() {
        assert!(same(
            &ep("a", "p", "The Show", 1, 2, 0, None),
            &ep("b", "jf:s", "the show", 1, 2, 0, None)
        ));
        assert!(!same(
            &ep("a", "p", "The Show", 1, 2, 0, None),
            &ep("b", "jf:s", "the show", 1, 3, 0, None)
        ));
    }

    #[test]
    fn copies_collapse_in_first_seen_order_and_same_item_counts_once() {
        let items = vec![
            movie("1", "p", "Alpha", 2020),
            movie("x", "jf:s", "Alpha", 2020),
            movie("1", "p", "Alpha", 2020),
            movie("2", "p", "Beta", 2021),
        ];
        let m = merge(&items, &first);
        assert_eq!(
            m.iter().map(|i| i.rating_key.as_str()).collect::<Vec<_>>(),
            ["1", "2"]
        );
        assert_eq!(
            m[0].copies
                .iter()
                .map(|c| c.rating_key.as_str())
                .collect::<Vec<_>>(),
            ["x"]
        );
    }

    #[test]
    fn a_servers_own_duplicates_stay_separate() {
        let m = merge(
            &[
                movie("1", "plexA", "Alpha", 2020),
                movie("2", "plexA", "Alpha", 2020),
                movie("x", "jf:s", "Alpha", 2020),
            ],
            &first,
        );
        assert_eq!(m.len(), 2);
        assert_eq!(
            m[0].copies
                .iter()
                .map(|c| c.rating_key.as_str())
                .collect::<Vec<_>>(),
            ["x"]
        );
        assert!(m[1].copies.is_empty());
    }

    #[test]
    fn the_newest_copy_gives_the_state() {
        let a = PlexItem {
            view_offset_ms: 10,
            last_viewed_at: Some(100),
            ..movie("1", "p", "A", 2000)
        };
        let b = PlexItem {
            view_offset_ms: 50,
            last_viewed_at: Some(200),
            ..movie("2", "jf:s", "A", 2000)
        };
        let m = merge(&[a, b], &first);
        assert_eq!(m[0].rating_key, "1");
        assert_eq!(m[0].view_offset_ms, 50);
    }

    #[test]
    fn preferred_source_first_then_best_quality() {
        let copies = vec![
            movie("1", "4f2a-plex", "Alpha", 2020),
            movie("a", "jf:s", "Alpha", 2020),
            movie("104", "emby:e", "Alpha", 2020),
        ];
        let q = |i: &PlexItem| -> Option<CopyQuality> {
            match i.rating_key.as_str() {
                "1" => Some(CopyQuality {
                    resolution: Some("1080".into()),
                    audio_channels: Some(6),
                    ..Default::default()
                }),
                "a" => Some(CopyQuality {
                    resolution: Some("4k".into()),
                    hdr: Some("HDR10".into()),
                    audio_channels: Some(6),
                    ..Default::default()
                }),
                _ => Some(CopyQuality {
                    resolution: Some("4k".into()),
                    hdr: Some("Dolby Vision".into()),
                    audio_channels: Some(2),
                    ..Default::default()
                }),
            }
        };
        let order: Vec<String> = ["plex", "jf:s", "emby:e"]
            .iter()
            .map(|s| s.to_string())
            .collect();
        let s = |v: &[&str]| v.iter().map(|x| x.to_string()).collect::<Vec<_>>();
        assert_eq!(
            choose_copy(&copies, &s(&["jf:s"]), &order, &q).rating_key,
            "a"
        );
        assert_eq!(
            choose_copy(&copies, &s(&["plex"]), &order, &q).rating_key,
            "1"
        );
        assert_eq!(
            choose_copy(&copies, &s(&["emby:other"]), &order, &q).rating_key,
            "104"
        );
        assert_eq!(choose_copy(&copies, &[], &order, &q).rating_key, "104");
        let none = |_: &PlexItem| None;
        assert_eq!(
            choose_copy(&copies, &[], &s(&["jf:s", "plex", "emby:e"]), &none).rating_key,
            "a"
        );
        assert_eq!(choose_copy(&copies, &[], &order, &none).rating_key, "1");
    }

    #[test]
    fn next_up_is_one_per_show_and_skips_shows_in_continue_watching() {
        let jf = SourceHome {
            label: "Jellyfin".into(),
            continue_watching: vec![ep("j13", "jf:s", "Test Show", 1, 3, 20_000, Some(300))],
            hubs: vec![hub(
                "jf.nextup",
                vec![ep("j22", "jf:s", "Test Show", 2, 2, 0, None)],
            )],
        };
        let emby = SourceHome {
            label: "Emby".into(),
            continue_watching: vec![ep("e12", "emby:e", "Test Show", 1, 2, 0, None)],
            hubs: vec![hub(
                "jf.nextup",
                vec![ep("e12", "emby:e", "Test Show", 1, 2, 0, None)],
            )],
        };
        let rows = merged_home(&[jf, emby], &first, 30);
        assert_eq!(
            rows.iter()
                .find(|r| r.id == CONTINUE_ID)
                .unwrap()
                .items
                .iter()
                .map(|i| i.rating_key.as_str())
                .collect::<Vec<_>>(),
            ["j13"]
        );
        assert!(
            rows.iter().all(|r| r.id != "merged.nextup"),
            "Test Show is in Continue Watching: no Next Up for it"
        );

        let jf2 = SourceHome {
            label: "Jellyfin".into(),
            continue_watching: vec![],
            hubs: vec![hub(
                "jf.nextup",
                vec![
                    ep("j22", "jf:s", "Test Show", 2, 2, 0, Some(500)),
                    ep("jx", "jf:s", "Other Show", 1, 1, 0, None),
                ],
            )],
        };
        let emby2 = SourceHome {
            label: "Emby".into(),
            continue_watching: vec![],
            hubs: vec![hub(
                "jf.nextup",
                vec![
                    ep("e12", "emby:e", "Test Show", 1, 2, 0, Some(100)),
                    ep("e22", "emby:e", "Test Show", 2, 2, 0, None),
                ],
            )],
        };
        let rows = merged_home(&[emby2, jf2], &first, 30);
        let next = &rows.iter().find(|r| r.id == "merged.nextup").unwrap().items;
        assert_eq!(
            next.iter()
                .map(|i| i.rating_key.as_str())
                .collect::<Vec<_>>(),
            ["j22", "jx"]
        );
        assert_eq!(
            next[0]
                .copies
                .iter()
                .map(|i| i.rating_key.as_str())
                .collect::<Vec<_>>(),
            ["e22"]
        );
        let tie = next_up(
            &[
                ep("a", "jf:s", "S", 1, 1, 0, None),
                ep("b", "emby:e", "S", 1, 1, 0, None),
            ],
            &[],
            &[],
            &last,
        );
        assert_eq!(
            tie.iter()
                .map(|i| i.rating_key.as_str())
                .collect::<Vec<_>>(),
            ["b"]
        );
        assert_eq!(
            tie[0]
                .copies
                .iter()
                .map(|i| i.rating_key.as_str())
                .collect::<Vec<_>>(),
            ["a"]
        );
    }

    #[test]
    fn copy_lines() {
        assert_eq!(
            copy_line(false, None, Some("4K HDR10"), Some("TrueHD Atmos 7.1")).as_deref(),
            Some("4K HDR10 · TrueHD Atmos 7.1")
        );
        assert_eq!(
            copy_line(true, Some(1), None, None).as_deref(),
            Some("1 Season")
        );
        assert_eq!(copy_line(true, None, None, None), None);
    }
}

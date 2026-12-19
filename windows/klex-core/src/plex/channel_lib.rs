//! Reading a Plex library for live channels (the web player's `channels.js`): picking sources
//! (search, a show's seasons, collections, playlists) and `expandSources`, which turns the picked
//! sources into the item list the sync server stores.
//!
//! The rules are the web player's, exactly:
//! - a show gives every episode except season 0, in season then episode order (a collection's
//!   shows the same); a season gives its episodes in order; a movie itself; a playlist its items;
//! - only movies and episodes longer than 30 s are kept, each rating key once;
//! - lists are read in pages of 200, and reading stops once there are more than `cap` items.
//!
//! Everything is read here, from the user's own server; the sync server receives only item
//! metadata (never a token).

use roxmltree::Node;

use crate::error::Result;
use crate::plex::api::{PlexApi, container};
use crate::plex::pin::enc;
use crate::sync::channels::{ChannelItem, ChannelSource, fmt_duration};
use crate::xml::NodeExt;

/// Page size for list reads.
pub const PAGE: usize = 200;
/// No list is read past this many entries.
pub const HARD_LIMIT: usize = 20_000;
/// Items this short (or without a running time) are left out.
pub const MIN_DURATION_MS: i64 = 30_000;

/// One entry of a Plex list, as the web player's `normaliseMeta` keeps it.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct Meta {
    pub rating_key: String,
    /// Lower-case `type` (movie, show, season, episode, collection, playlist, clip, track …).
    pub kind: Option<String>,
    pub title: Option<String>,
    pub grandparent_title: Option<String>,
    pub parent_title: Option<String>,
    pub parent_index: Option<i64>,
    pub index: Option<i64>,
    pub year: Option<i64>,
    pub guid: Option<String>,
    pub duration_ms: Option<i64>,
    pub leaf_count: Option<i64>,
    pub child_count: Option<i64>,
}

impl Meta {
    fn is(&self, kind: &str) -> bool {
        self.kind.as_deref() == Some(kind)
    }
}

fn parse_meta(e: Node) -> Option<Meta> {
    Some(Meta {
        rating_key: e.attr("ratingKey")?,
        kind: e.attr("type").map(|t| t.to_lowercase()),
        title: e.attr("title"),
        grandparent_title: e.attr("grandparentTitle"),
        parent_title: e.attr("parentTitle"),
        parent_index: e.attr_i64("parentIndex"),
        index: e.attr_i64("index"),
        year: e.attr_i64("year"),
        guid: e.attr("guid"),
        duration_ms: e.attr_i64("duration"),
        leaf_count: e.attr_i64("leafCount"),
        child_count: e.attr_i64("childCount"),
    })
}

/// Every entry directly under a `MediaContainer` (Video, Directory, Playlist, Track …).
pub fn parse_list(root: Node) -> Vec<Meta> {
    root.kids(None).into_iter().filter_map(parse_meta).collect()
}

/// `totalSize`, else `size`, else 0 (the web player's `totalSize ?? size ?? 0`).
pub fn total_size(root: Node) -> usize {
    root.attr_i64("totalSize")
        .or_else(|| root.attr_i64("size"))
        .unwrap_or(0)
        .max(0) as usize
}

/// Something the user can add to a channel, from the editor's search and lists.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChannelPick {
    pub source: ChannelSource,
    /// "Show · 2009 · 62 episodes", "Movie · 2001 · 2 h 3 min", …
    pub detail: String,
    /// Shows can be opened for their seasons.
    pub has_seasons: bool,
}

/// What a list entry offers, as the web player's result rows; None for anything else.
/// `show_title` names a season's show when the entry doesn't (a show's children).
pub fn pick_of(m: &Meta, show_title: Option<&str>) -> Option<ChannelPick> {
    let title = m.title.clone().unwrap_or_default();
    let year = m.year.map(|y| format!(" · {y}")).unwrap_or_default();
    match m.kind.as_deref()? {
        "show" => Some(ChannelPick {
            source: ChannelSource::new("show", &m.rating_key, &title),
            detail: format!(
                "Show{year}{}",
                m.leaf_count
                    .filter(|n| *n > 0)
                    .map(|n| format!(" · {n} episodes"))
                    .unwrap_or_default()
            ),
            has_seasons: true,
        }),
        "season" => {
            let show = show_title
                .map(str::to_string)
                .or_else(|| m.parent_title.clone())
                .unwrap_or_default();
            Some(ChannelPick {
                source: ChannelSource::new("season", &m.rating_key, &format!("{show} · {title}")),
                detail: format!(
                    "{} episodes",
                    m.leaf_count
                        .map(|n| n.to_string())
                        .unwrap_or_else(|| "?".into())
                ),
                has_seasons: false,
            })
        }
        "movie" => Some(ChannelPick {
            source: ChannelSource::new(
                "movie",
                &m.rating_key,
                &match m.year {
                    Some(y) => format!("{title} ({y})"),
                    None => title.clone(),
                },
            ),
            detail: format!(
                "Movie{year}{}",
                m.duration_ms
                    .filter(|d| *d > 0)
                    .map(|d| format!(" · {}", fmt_duration(d)))
                    .unwrap_or_default()
            ),
            has_seasons: false,
        }),
        "collection" => Some(ChannelPick {
            source: ChannelSource::new("collection", &m.rating_key, &title),
            detail: format!(
                "Collection{}",
                m.child_count
                    .filter(|n| *n > 0)
                    .map(|n| format!(" · {n} items"))
                    .unwrap_or_default()
            ),
            has_seasons: false,
        }),
        "playlist" => Some(ChannelPick {
            source: ChannelSource::new("playlist", &m.rating_key, &title),
            detail: format!(
                "Playlist{}",
                m.leaf_count
                    .filter(|n| *n > 0)
                    .map(|n| format!(" · {n} items"))
                    .unwrap_or_default()
            ),
            has_seasons: false,
        }),
        _ => None,
    }
}

// ------------------- the pure part of expandSources -------------------

/// Season then episode (missing numbers count as 0); stable, like JS `sort`.
pub fn sort_by_episode(list: &mut [Meta]) {
    list.sort_by_key(|m| (m.parent_index.unwrap_or(0), m.index.unwrap_or(0)));
}

/// A whole show's episodes: specials (season 0) left out, a missing season counts as 1.
pub fn show_episodes(mut eps: Vec<Meta>) -> Vec<Meta> {
    eps.retain(|m| m.parent_index.unwrap_or(1) > 0);
    sort_by_episode(&mut eps);
    eps
}

/// Collects channel items: movies and episodes with a running time over 30 s, each once.
#[derive(Debug, Default)]
pub struct Expander {
    pub items: Vec<ChannelItem>,
    seen: std::collections::HashSet<String>,
}

impl Expander {
    pub fn push(&mut self, m: &Meta) {
        if self.seen.contains(&m.rating_key) {
            return;
        }
        let Some(kind) = m
            .kind
            .as_deref()
            .filter(|k| *k == "movie" || *k == "episode")
        else {
            return;
        };
        let Some(dur) = m.duration_ms.filter(|d| *d > MIN_DURATION_MS) else {
            return;
        };
        self.seen.insert(m.rating_key.clone());
        self.items.push(ChannelItem {
            rating_key: m.rating_key.clone(),
            kind: kind.to_string(),
            title: m
                .title
                .clone()
                .filter(|t| !t.is_empty())
                .unwrap_or_else(|| "Untitled".into()),
            grandparent_title: m.grandparent_title.clone(),
            parent_title: m.parent_title.clone(),
            parent_index: m.parent_index,
            index: m.index,
            year: m.year,
            guid: m.guid.clone(),
            duration_ms: dur,
        });
    }

    pub fn push_all<'a>(&mut self, list: impl IntoIterator<Item = &'a Meta>) {
        for m in list {
            self.push(m);
        }
    }

    pub fn len(&self) -> usize {
        self.items.len()
    }

    pub fn is_empty(&self) -> bool {
        self.items.is_empty()
    }
}

/// `allPages`' stop rule after a page: nothing came, everything is in, or past the cap.
pub fn last_page(page_len: usize, have: usize, total: usize, cap: usize) -> bool {
    page_len == 0 || have >= total || have > cap
}

/// Why a channel can't be saved as it is, in the web player's words.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ExpandProblem {
    Empty,
    OverCap(usize),
}

impl std::fmt::Display for ExpandProblem {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            ExpandProblem::Empty => {
                f.write_str("None of these has anything playable with a running time.")
            }
            ExpandProblem::OverCap(cap) => write!(
                f,
                "That's more than {cap} items. Remove something, or pick seasons instead of whole shows."
            ),
        }
    }
}

/// The expanded items, or why they can't be saved; with their total running time.
pub fn check_items(
    items: Vec<ChannelItem>,
    cap: usize,
) -> std::result::Result<(Vec<ChannelItem>, i64), ExpandProblem> {
    if items.is_empty() {
        return Err(ExpandProblem::Empty);
    }
    if items.len() > cap {
        return Err(ExpandProblem::OverCap(cap));
    }
    let total = items.iter().map(|i| i.duration_ms).sum();
    Ok((items, total))
}

/// The sources with `extra` added at the end, unless the same kind + key is already there.
pub fn with_source(sources: &[ChannelSource], extra: ChannelSource) -> Vec<ChannelSource> {
    let mut out = sources.to_vec();
    if !out
        .iter()
        .any(|s| s.kind == extra.kind && s.rating_key == extra.rating_key)
    {
        out.push(extra);
    }
    out
}

// ------------------- reading the server -------------------

impl PlexApi {
    async fn meta_page(&self, url: &str, token: &str) -> Result<(Vec<Meta>, usize)> {
        self.xml(url, token, |root| Ok((parse_list(root), total_size(root))))
            .await
    }

    /// Every page of a list endpoint (`path` may carry a query), the web player's `allPages`.
    async fn all_pages(
        &self,
        base: &str,
        token: &str,
        path: &str,
        cap: usize,
    ) -> Result<Vec<Meta>> {
        let sep = if path.contains('?') { '&' } else { '?' };
        let mut out = Vec::new();
        let mut start = 0;
        while start < HARD_LIMIT {
            let url = format!("{base}{path}{sep}{}", container(start, PAGE));
            let (items, total) = self.meta_page(&url, token).await?;
            let n = items.len();
            out.extend(items);
            if last_page(n, out.len(), total, cap) {
                break;
            }
            start += PAGE;
        }
        Ok(out)
    }

    async fn show_leaves(
        &self,
        base: &str,
        token: &str,
        key: &str,
        cap: usize,
    ) -> Result<Vec<Meta>> {
        let all = self
            .all_pages(
                base,
                token,
                &format!("/library/metadata/{}/allLeaves", enc(key)),
                cap,
            )
            .await?;
        Ok(show_episodes(all))
    }

    /// Turns the picked sources into channel items. `progress` gets "Reading <title>…" per
    /// source. The result may hold more than `cap` items (reading stops soon after); check it
    /// with [`check_items`].
    pub async fn expand_channel_sources(
        &self,
        base: &str,
        token: &str,
        sources: &[ChannelSource],
        cap: usize,
        progress: impl Fn(&str) + Send + Sync,
    ) -> Result<Vec<ChannelItem>> {
        let mut ex = Expander::default();
        for s in sources {
            progress(&format!("Reading {}…", s.title));
            let key = enc(&s.rating_key);
            match s.kind.as_str() {
                "show" => {
                    let eps = self.show_leaves(base, token, &s.rating_key, cap).await?;
                    ex.push_all(&eps);
                }
                "season" => {
                    let url = format!(
                        "{base}/library/metadata/{key}/children?{}",
                        container(0, 1000)
                    );
                    let (mut eps, _) = self.meta_page(&url, token).await?;
                    sort_by_episode(&mut eps);
                    ex.push_all(&eps);
                }
                "movie" => {
                    let url = format!("{base}/library/metadata/{key}");
                    let (list, _) = self.meta_page(&url, token).await?;
                    if let Some(m) = list.first() {
                        ex.push(m);
                    }
                }
                "collection" => {
                    let list = self
                        .all_pages(
                            base,
                            token,
                            &format!("/library/collections/{key}/children"),
                            cap,
                        )
                        .await?;
                    for m in &list {
                        if m.is("show") {
                            let eps = self.show_leaves(base, token, &m.rating_key, cap).await?;
                            ex.push_all(&eps);
                        } else {
                            ex.push(m);
                        }
                    }
                }
                "playlist" => {
                    let list = self
                        .all_pages(base, token, &format!("/playlists/{key}/items"), cap)
                        .await?;
                    ex.push_all(&list);
                }
                _ => {}
            }
            if ex.len() > cap {
                break;
            }
        }
        Ok(ex.items)
    }

    /// The editor's search: one library's titles (`section`), else the whole-library search;
    /// shows, seasons and movies only.
    pub async fn channel_search(
        &self,
        base: &str,
        token: &str,
        query: &str,
        section: Option<&str>,
    ) -> Result<Vec<ChannelPick>> {
        let q = query.trim();
        if q.is_empty() {
            return Ok(Vec::new());
        }
        let list: Vec<Meta> = match section {
            Some(k) => {
                let url = format!(
                    "{base}/library/sections/{}/all?title={}&{}",
                    enc(k),
                    enc(q),
                    container(0, 40)
                );
                self.meta_page(&url, token).await?.0
            }
            None => {
                let url = format!(
                    "{base}/library/search?query={}&searchTypes=movies,tv&limit=40&includeCollections=0",
                    enc(q)
                );
                self.xml(&url, token, |root| {
                    let results = root.all("SearchResult");
                    Ok(if results.is_empty() {
                        parse_list(root)
                    } else {
                        results
                            .iter()
                            .filter_map(|r| parse_list(*r).into_iter().next())
                            .collect()
                    })
                })
                .await?
            }
        };
        let mut seen = std::collections::HashSet::new();
        Ok(list
            .iter()
            .filter(|m| matches!(m.kind.as_deref(), Some("show" | "season" | "movie")))
            .filter(|m| seen.insert(m.rating_key.clone()))
            .filter_map(|m| pick_of(m, None))
            .collect())
    }

    /// A show's seasons, to add one.
    pub async fn channel_seasons(
        &self,
        base: &str,
        token: &str,
        show_key: &str,
        show_title: &str,
    ) -> Result<Vec<ChannelPick>> {
        let url = format!(
            "{base}/library/metadata/{}/children?{}",
            enc(show_key),
            container(0, PAGE)
        );
        let (list, _) = self.meta_page(&url, token).await?;
        Ok(list
            .iter()
            .filter(|m| m.is("season"))
            .filter_map(|m| pick_of(m, Some(show_title)))
            .collect())
    }

    /// The collections of these libraries.
    pub async fn channel_collections(
        &self,
        base: &str,
        token: &str,
        sections: &[String],
    ) -> Result<Vec<ChannelPick>> {
        let mut out = Vec::new();
        for k in sections {
            let url = format!(
                "{base}/library/sections/{}/collections?{}",
                enc(k),
                container(0, PAGE)
            );
            let (list, _) = self.meta_page(&url, token).await?;
            out.extend(list.into_iter().filter_map(|mut m| {
                m.kind = Some("collection".into());
                pick_of(&m, None)
            }));
        }
        Ok(out)
    }

    /// The server's video playlists.
    pub async fn channel_playlists(&self, base: &str, token: &str) -> Result<Vec<ChannelPick>> {
        let url = format!("{base}/playlists?playlistType=video&{}", container(0, PAGE));
        let (list, _) = self.meta_page(&url, token).await?;
        Ok(list
            .into_iter()
            .filter_map(|mut m| {
                m.kind = Some("playlist".into());
                pick_of(&m, None)
            })
            .collect())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ep(rk: &str, season: Option<i64>, index: Option<i64>, dur: Option<i64>) -> Meta {
        Meta {
            rating_key: rk.into(),
            kind: Some("episode".into()),
            title: Some(format!("Ep {rk}")),
            grandparent_title: Some("Show".into()),
            parent_index: season,
            index,
            duration_ms: dur,
            ..Default::default()
        }
    }

    fn keys(items: &[ChannelItem]) -> Vec<&str> {
        items.iter().map(|i| i.rating_key.as_str()).collect()
    }

    #[test]
    fn keeps_only_movies_and_episodes_over_thirty_seconds() {
        let mut ex = Expander::default();
        let mut movie = ep("m", None, None, Some(5_400_000));
        movie.kind = Some("movie".into());
        let mut clip = ep("c", None, None, Some(120_000));
        clip.kind = Some("clip".into());
        let mut track = ep("t", None, None, Some(200_000));
        track.kind = Some("track".into());
        let mut untitled = ep("u", Some(1), Some(1), Some(60_000));
        untitled.title = None;
        ex.push_all(&[
            movie,
            clip,
            track,
            ep("short", Some(1), Some(1), Some(30_000)),
            ep("nodur", Some(1), Some(2), None),
            ep("ok", Some(1), Some(3), Some(30_001)),
            untitled,
        ]);
        assert_eq!(keys(&ex.items), ["m", "ok", "u"]);
        assert_eq!(ex.items[2].title, "Untitled");
        assert_eq!(ex.items[0].kind, "movie");
    }

    #[test]
    fn dedups_by_rating_key_across_sources() {
        let mut ex = Expander::default();
        ex.push_all(&[ep("1", Some(1), Some(1), Some(60_000))]);
        ex.push_all(&[
            ep("1", Some(1), Some(1), Some(60_000)),
            ep("2", Some(1), Some(2), Some(60_000)),
        ]);
        assert_eq!(keys(&ex.items), ["1", "2"]);
    }

    #[test]
    fn shows_drop_specials_and_sort_by_season_then_episode() {
        let eps = show_episodes(vec![
            ep("s2e1", Some(2), Some(1), Some(60_000)),
            ep("sp", Some(0), Some(1), Some(60_000)),
            ep("s1e2", Some(1), Some(2), Some(60_000)),
            ep("noseason", None, Some(5), Some(60_000)),
            ep("s1e1", Some(1), Some(1), Some(60_000)),
        ]);
        let k: Vec<&str> = eps.iter().map(|m| m.rating_key.as_str()).collect();
        // A missing season survives the specials filter (counts as 1) but sorts as 0.
        assert_eq!(k, ["noseason", "s1e1", "s1e2", "s2e1"]);
    }

    #[test]
    fn season_sort_keeps_season_zero_and_is_stable() {
        let mut eps = vec![
            ep("b", Some(0), Some(2), None),
            ep("a", Some(0), Some(1), None),
            ep("a2", Some(0), Some(1), None),
        ];
        sort_by_episode(&mut eps);
        let k: Vec<&str> = eps.iter().map(|m| m.rating_key.as_str()).collect();
        assert_eq!(k, ["a", "a2", "b"]);
    }

    #[test]
    fn page_stop_rule() {
        assert!(last_page(0, 0, 500, 500));
        assert!(!last_page(200, 200, 500, 500));
        assert!(last_page(100, 500, 500, 500));
        // No totalSize: one page only (as the web player).
        assert!(last_page(200, 200, 0, 500));
        assert!(last_page(200, 501, 10_000, 500));
        assert!(!last_page(200, 500, 10_000, 500));
    }

    #[test]
    fn check_items_cap_and_empty() {
        let mut ex = Expander::default();
        for i in 0..3 {
            ex.push(&ep(&i.to_string(), Some(1), Some(i), Some(60_000)));
        }
        assert_eq!(check_items(vec![], 5).unwrap_err(), ExpandProblem::Empty);
        assert_eq!(
            check_items(ex.items.clone(), 2).unwrap_err().to_string(),
            "That's more than 2 items. Remove something, or pick seasons instead of whole shows."
        );
        let (items, total) = check_items(ex.items, 3).unwrap();
        assert_eq!((items.len(), total), (3, 180_000));
    }

    #[test]
    fn with_source_adds_once() {
        let a = ChannelSource::new("show", "1", "A");
        let s = with_source(std::slice::from_ref(&a), a.clone());
        assert_eq!(s.len(), 1);
        let s = with_source(&s, ChannelSource::new("season", "1", "A · S1"));
        assert_eq!(s.len(), 2);
    }

    #[test]
    fn picks_word_their_rows() {
        let m = Meta {
            rating_key: "9".into(),
            kind: Some("movie".into()),
            title: Some("Film".into()),
            year: Some(2001),
            duration_ms: Some(7_380_000),
            ..Default::default()
        };
        let p = pick_of(&m, None).unwrap();
        assert_eq!(p.source.title, "Film (2001)");
        assert_eq!(p.detail, "Movie · 2001 · 2 h 3 min");
        let s = Meta {
            rating_key: "3".into(),
            kind: Some("season".into()),
            title: Some("Season 1".into()),
            leaf_count: Some(10),
            ..Default::default()
        };
        let p = pick_of(&s, Some("Show")).unwrap();
        assert_eq!(p.source.title, "Show · Season 1");
        assert_eq!(p.detail, "10 episodes");
        let e = Meta {
            kind: Some("episode".into()),
            ..Default::default()
        };
        assert!(pick_of(&e, None).is_none());
    }
}

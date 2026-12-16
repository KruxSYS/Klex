//! Cards and hubs from Plex XML (`parsePlexItem`, `plexChildItems`, `parsePlexHubs`, `PlexGuids`).

use std::collections::BTreeMap;
use std::sync::LazyLock;

use regex_lite::Regex;
use roxmltree::Node;

use crate::model::{PlexHub, PlexItem};
use crate::xml::NodeExt;

const ITEM_TAGS: [&str; 3] = ["Video", "Directory", "Track"];

/// One library item (Video/Directory/Track) as a card.
pub fn parse_item(e: Node) -> Option<PlexItem> {
    let rating_key = e.attr("ratingKey")?;
    let mut guid_ids: Vec<String> = e
        .kids(Some("Guid"))
        .iter()
        .filter_map(|g| g.attr("id"))
        .collect();
    guid_ids.extend(e.attr("guid"));
    Some(PlexItem {
        rating_key,
        title: e.attr("title").unwrap_or_else(|| "(untitled)".into()),
        kind: e.attr("type").unwrap_or_else(|| e.tag().to_lowercase()),
        title_sort: e.attr("titleSort"),
        year: e.attr_i32("year"),
        thumb: e.attr("thumb"),
        art: e.attr("art"),
        summary: e.attr("summary"),
        duration_ms: e.attr_i64("duration"),
        view_offset_ms: e.attr_i64("viewOffset").unwrap_or(0),
        view_count: e.attr_i32("viewCount").unwrap_or(0),
        leaf_count: e.attr_i32("leafCount"),
        viewed_leaf_count: e.attr_i32("viewedLeafCount"),
        grandparent_title: e.attr("grandparentTitle"),
        grandparent_thumb: e.attr("grandparentThumb"),
        parent_index: e.attr_i32("parentIndex"),
        index: e.attr_i32("index"),
        parent_rating_key: e.attr("parentRatingKey"),
        grandparent_rating_key: e.attr("grandparentRatingKey"),
        added_at: e.attr_i64("addedAt"),
        content_rating: e.attr("contentRating"),
        rating: e
            .attr_f64("rating")
            .or_else(|| e.attr_f64("audienceRating")),
        guids: parse_guids(&guid_ids),
        last_viewed_at: e.attr_i64("lastViewedAt"),
        ..Default::default()
    })
}

/// Items directly under `parent`, in server order (not nested Media/Genre nodes).
pub fn child_items(parent: Node) -> Vec<PlexItem> {
    parent
        .kids(None)
        .into_iter()
        .filter(|e| ITEM_TAGS.contains(&e.tag()))
        .filter_map(parse_item)
        .collect()
}

/// Every non-empty `<Hub>` under `root`, in document order.
pub fn parse_hubs(root: Node) -> Vec<PlexHub> {
    root.all("Hub")
        .into_iter()
        .filter_map(|h| hub(h, usize::MAX))
        .collect()
}

pub(crate) fn hub(h: Node, cap: usize) -> Option<PlexHub> {
    let items: Vec<PlexItem> = child_items(h).into_iter().take(cap).collect();
    if items.is_empty() {
        return None;
    }
    Some(PlexHub {
        identifier: h.attr("hubIdentifier").unwrap_or_default(),
        key: h.attr("key"),
        title: h.attr("title").unwrap_or_default(),
        kind: h.attr("type").unwrap_or_default(),
        more: h.attr_bool("more"),
        items,
    })
}

static GUID_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"^(?:com\.plexapp\.agents\.)?([a-z]+)://([^?]+)").expect("valid regex")
});

/// Plex's ids as merge keys (`PlexGuids.parse`): the new agents' `imdb://tt…` / `tmdb://` /
/// `tvdb://` and the legacy `com.plexapp.agents.*` guid. `plex://` and an episode's path-like
/// legacy id are ignored; the first id per provider wins.
pub fn parse_guids(ids: &[String]) -> BTreeMap<String, String> {
    let mut out = BTreeMap::new();
    for raw in ids {
        let Some(m) = GUID_RE.captures(raw.trim()) else {
            continue;
        };
        let provider = match &m[1] {
            "imdb" => "imdb",
            "tmdb" | "themoviedb" => "tmdb",
            "tvdb" | "thetvdb" => "tvdb",
            _ => continue,
        };
        let id = &m[2];
        if id.contains('/') || id.trim().is_empty() || id == "0" {
            continue;
        }
        out.entry(provider.to_string())
            .or_insert_with(|| id.to_string());
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn guids_from_new_and_legacy_agents() {
        let ids = |v: &[&str]| v.iter().map(|s| s.to_string()).collect::<Vec<_>>();
        let g = parse_guids(&ids(&[
            "imdb://tt0133093",
            "tmdb://603",
            "plex://movie/5d77",
        ]));
        assert_eq!(g.get("imdb").unwrap(), "tt0133093");
        assert_eq!(g.get("tmdb").unwrap(), "603");
        assert_eq!(g.len(), 2);
        let g = parse_guids(&ids(&["com.plexapp.agents.imdb://tt0133093?lang=en"]));
        assert_eq!(g.get("imdb").unwrap(), "tt0133093");
        let g = parse_guids(&ids(&[
            "com.plexapp.agents.thetvdb://81189/1/2?lang=en",
            "tvdb://0",
        ]));
        assert!(g.is_empty());
        let g = parse_guids(&ids(&["tmdb://1", "com.plexapp.agents.themoviedb://2"]));
        assert_eq!(g.get("tmdb").unwrap(), "1");
    }

    #[test]
    fn items_and_hubs() {
        let doc = crate::xml::parse(
            r#"<MediaContainer><Hub hubIdentifier="home.ondeck" title="Continue Watching" type="mixed" more="1" key="/hubs/x">
                <Video ratingKey="7" type="episode" title="E" grandparentTitle="S" parentIndex="2" index="3" duration="1000" viewOffset="250"><Guid id="tvdb://99"/><Media/></Video>
                <Directory ratingKey="8" title="" titleSort="Show, The"/></Hub><Hub title="Empty"/></MediaContainer>"#,
        )
        .unwrap();
        let hubs = parse_hubs(doc.root_element());
        assert_eq!(hubs.len(), 1);
        let h = &hubs[0];
        assert!(h.more);
        assert_eq!(h.identifier, "home.ondeck");
        let e = &h.items[0];
        assert_eq!((e.parent_index, e.index), (Some(2), Some(3)));
        assert_eq!(e.progress(), Some(0.25));
        assert_eq!(e.guids.get("tvdb").unwrap(), "99");
        let d = &h.items[1];
        assert_eq!(d.title, "(untitled)");
        assert_eq!(d.kind, "directory");
        assert_eq!(d.title_sort.as_deref(), Some("Show, The"));
    }
}

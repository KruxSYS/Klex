//! The Details page's replies (port of `PlexDetailsParser`).

use roxmltree::Node;

use crate::model::{PlexDetails, PlexExtra, PlexHub, PlexItem, PlexPerson, PlexRating, hdr_format};
use crate::playback::audio_labels;
use crate::plex::parse::{child_items, hub, parse_item};
use crate::xml::NodeExt;

/// People kept per list: a long-running show lists close to a thousand.
pub const MAX_PEOPLE: usize = 30;
/// Items kept per related row.
pub const MAX_HUB_ITEMS: usize = 20;

fn is_item(n: &Node) -> bool {
    matches!(n.tag(), "Video" | "Directory")
}

/// The item in a `/library/metadata/{key}` reply.
pub fn parse_details(root: Node) -> Option<PlexDetails> {
    let item = root.kids(None).into_iter().find(is_item)?;
    let rating_key = item.attr("ratingKey")?;
    let media = item.kids(Some("Media")).into_iter().next();
    let streams = media
        .and_then(|m| m.kids(Some("Part")).into_iter().next())
        .map(|p| p.kids(Some("Stream")))
        .unwrap_or_default();
    let video = streams.iter().find(|s| s.attr_i32("streamType") == Some(1));
    let audio: Vec<Node> = streams
        .iter()
        .copied()
        .filter(|s| s.attr_i32("streamType") == Some(2))
        .collect();
    let subs: Vec<Node> = streams
        .iter()
        .copied()
        .filter(|s| s.attr_i32("streamType") == Some(3))
        .collect();
    let default_audio = audio
        .iter()
        .find(|s| s.attr_bool("selected"))
        .or_else(|| audio.iter().find(|s| s.attr_bool("default")))
        .or_else(|| audio.first());
    let hdr =
        video.and_then(|v| hdr_format(v.attr_i32("DOVIProfile"), v.attr("colorTrc").as_deref()));

    Some(PlexDetails {
        rating_key,
        kind: item
            .attr("type")
            .unwrap_or_else(|| item.tag().to_lowercase()),
        title: item.attr("title").unwrap_or_else(|| "(untitled)".into()),
        year: item.attr_i32("year"),
        originally_available_at: item.attr("originallyAvailableAt"),
        duration_ms: item.attr_i64("duration"),
        content_rating: item.attr("contentRating"),
        studio: item.attr("studio").or_else(|| item.attr("network")),
        tagline: item.attr("tagline"),
        summary: item.attr("summary"),
        thumb: item.attr("thumb"),
        art: item.attr("art"),
        library_section_id: item
            .attr("librarySectionID")
            .or_else(|| root.attr("librarySectionID")),
        ratings: parse_ratings(item),
        user_rating: item.attr_f64("userRating"),
        view_count: item.attr_i32("viewCount").unwrap_or(0),
        view_offset_ms: item.attr_i64("viewOffset").unwrap_or(0),
        leaf_count: item.attr_i32("leafCount"),
        viewed_leaf_count: item.attr_i32("viewedLeafCount"),
        child_count: item.attr_i32("childCount"),
        genres: item
            .kids(Some("Genre"))
            .iter()
            .filter_map(|g| g.attr("tag"))
            .collect(),
        directors: people(item, "Director"),
        writers: people(item, "Writer"),
        roles: people(item, "Role"),
        video_resolution: media.and_then(|m| m.attr("videoResolution")),
        hdr_format: hdr.map(str::to_string),
        audio_codec: default_audio
            .and_then(|a| a.attr("codec"))
            .or_else(|| media.and_then(|m| m.attr("audioCodec"))),
        audio_channels: default_audio
            .and_then(|a| a.attr_i32("channels"))
            .or_else(|| media.and_then(|m| m.attr_i32("audioChannels"))),
        audio_atmos: default_audio.is_some_and(|a| {
            let t = |n: &str| a.attr(n);
            let (x, y, z, w) = (
                t("title"),
                t("displayTitle"),
                t("extendedDisplayTitle"),
                t("profile"),
            );
            audio_labels::is_atmos(&[x.as_deref(), y.as_deref(), z.as_deref(), w.as_deref()])
        }),
        audio_languages: languages(&audio),
        subtitle_languages: languages(&subs),
        extras: item
            .kids(Some("Extras"))
            .into_iter()
            .next()
            .map(parse_extras)
            .unwrap_or_default(),
        related: item
            .kids(Some("Related"))
            .into_iter()
            .next()
            .map(parse_hubs)
            .unwrap_or_default(),
    })
}

/// Ratings from `<Rating>` children when there are any, else the `rating`/`audienceRating`
/// attributes. One per source and type; a source without a value is dropped.
pub fn parse_ratings(item: Node) -> Vec<PlexRating> {
    let mut out: Vec<PlexRating> = item
        .kids(Some("Rating"))
        .iter()
        .filter_map(|r| {
            Some(PlexRating {
                image: r.attr("image"),
                value: r.attr_f64("value")?,
                kind: r.attr("type").unwrap_or_else(|| "audience".into()),
            })
        })
        .collect();
    if out.is_empty() {
        if let Some(v) = item.attr_f64("rating") {
            out.push(PlexRating {
                image: item.attr("ratingImage"),
                value: v,
                kind: "critic".into(),
            });
        }
        if let Some(v) = item.attr_f64("audienceRating") {
            out.push(PlexRating {
                image: item.attr("audienceRatingImage"),
                value: v,
                kind: "audience".into(),
            });
        }
    }
    let mut seen = Vec::new();
    out.retain(|r| {
        let key = (rating_source(r.image.as_deref()), r.kind.clone());
        if seen.contains(&key) {
            false
        } else {
            seen.push(key);
            true
        }
    });
    out
}

/// "rottentomatoes", "imdb", "themoviedb", or "" when unknown.
pub fn rating_source(image: Option<&str>) -> String {
    image
        .and_then(|i| i.split_once("://"))
        .map(|(s, _)| s.to_lowercase())
        .unwrap_or_default()
}

/// `/library/metadata/{key}/extras` (or the inline `<Extras>`), in server order.
pub fn parse_extras(parent: Node) -> Vec<PlexExtra> {
    parent
        .kids(None)
        .into_iter()
        .filter(is_item)
        .filter_map(|v| {
            let item = parse_item(v)?;
            let part = v
                .kids(Some("Media"))
                .into_iter()
                .next()
                .and_then(|m| m.kids(Some("Part")).into_iter().next());
            Some(PlexExtra {
                item,
                extra_type: v.attr_i32("extraType"),
                subtype: v.attr("subtype"),
                part_key: part.and_then(|p| p.attr("key")),
            })
        })
        .collect()
}

/// The hubs of `/related` (or the inline `<Related>`): direct `<Hub>` children, capped per row.
pub fn parse_hubs(parent: Node) -> Vec<PlexHub> {
    parent
        .kids(Some("Hub"))
        .into_iter()
        .filter_map(|h| hub(h, MAX_HUB_ITEMS))
        .collect()
}

/// A hub that Plex cut short (`more=1`) and is worth fetching in full from its key.
pub fn needs_more(hub: &PlexHub) -> bool {
    hub.more && hub.key.is_some() && hub.items.len() < MAX_HUB_ITEMS
}

/// `hub` with its full list (capped, no duplicates); the inline items when the full list is empty.
pub fn with_more(hub: &PlexHub, full: Vec<PlexItem>) -> PlexHub {
    if full.is_empty() {
        return hub.clone();
    }
    let mut seen = std::collections::HashSet::new();
    let items = full
        .into_iter()
        .filter(|i| seen.insert(i.rating_key.clone()))
        .take(MAX_HUB_ITEMS)
        .collect();
    PlexHub {
        items,
        more: false,
        ..hub.clone()
    }
}

/// `/similar`: items directly in the container, as one row.
pub fn parse_similar(root: Node, title: &str) -> Option<PlexHub> {
    let items: Vec<PlexItem> = child_items(root).into_iter().take(MAX_HUB_ITEMS).collect();
    let kind = items.first()?.kind.clone();
    Some(PlexHub {
        identifier: "similar".into(),
        key: None,
        title: title.into(),
        kind,
        more: false,
        items,
    })
}

fn people(item: Node, tag: &str) -> Vec<PlexPerson> {
    item.kids(Some(tag))
        .iter()
        .filter_map(|p| {
            Some(PlexPerson {
                id: p.attr("id"),
                name: p.attr("tag")?,
                role: p.attr("role"),
                thumb: p.attr("thumb"),
            })
        })
        .take(MAX_PEOPLE)
        .collect()
}

fn languages(streams: &[Node]) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for l in streams.iter().filter_map(|s| {
        s.attr("language")
            .or_else(|| s.attr("languageTag"))
            .or_else(|| s.attr("languageCode"))
    }) {
        if !out.contains(&l) {
            out.push(l);
        }
    }
    out
}

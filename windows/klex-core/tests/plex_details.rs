//! Port of `PlexDetailsParserTest` (fixtures in app/src/test/resources/details).

mod common;

use klex_core::model::{PlexHub, PlexItem};
use klex_core::plex::details::{self, MAX_HUB_ITEMS, MAX_PEOPLE};
use klex_core::xml;

fn parse_details(text: &str) -> Option<klex_core::model::PlexDetails> {
    let doc = xml::parse(text).unwrap();
    details::parse_details(doc.root_element())
}

fn fx(name: &str) -> String {
    common::fixture(&format!("details/{name}"))
}

#[test]
fn movie_header_fields() {
    let d = parse_details(&fx("movie_main.xml")).unwrap();
    assert_eq!(d.rating_key, "40378");
    assert_eq!(d.kind, "movie");
    assert_eq!(d.title, "Trolls");
    assert_eq!(d.year, Some(2016));
    assert_eq!(d.content_rating.as_deref(), Some("PG"));
    assert_eq!(d.tagline.as_deref(), Some("Find your happy place."));
    assert_eq!(d.studio.as_deref(), Some("DreamWorks Animation"));
    assert_eq!(d.originally_available_at.as_deref(), Some("2016-10-12"));
    assert_eq!(d.library_section_id.as_deref(), Some("1"));
    assert_eq!(d.duration_ms, Some(5546560));
    assert_eq!(d.view_offset_ms, 2069711);
    assert_eq!(
        d.genres,
        [
            "Comedy",
            "Animation",
            "Adventure",
            "Family",
            "Fantasy",
            "Music",
            "Musical"
        ]
    );
    assert_eq!(
        d.directors
            .iter()
            .map(|p| p.name.as_str())
            .collect::<Vec<_>>(),
        ["Mike Mitchell"]
    );
    assert_eq!(d.writers.len(), 5);
}

#[test]
fn movie_cast_has_character_thumb_and_actor_id() {
    let d = parse_details(&fx("movie_main.xml")).unwrap();
    let first = &d.roles[0];
    assert_eq!(first.name, "Anna Kendrick");
    assert_eq!(first.role.as_deref(), Some("Poppy (voice)"));
    assert_eq!(first.id.as_deref(), Some("21667"));
    assert!(
        first
            .thumb
            .as_deref()
            .unwrap()
            .starts_with("https://metadata-static.plex.tv/")
    );
    assert_eq!(d.roles.len(), 10);
}

#[test]
fn movie_media_info() {
    let d = parse_details(&fx("movie_main.xml")).unwrap();
    assert_eq!(d.video_resolution.as_deref(), Some("4k"));
    assert_eq!(d.hdr_format.as_deref(), Some("HDR10"));
    assert_eq!(d.audio_codec.as_deref(), Some("eac3"));
    assert_eq!(d.audio_channels, Some(8));
    assert_eq!(d.audio_languages, ["English"]);
    assert_eq!(d.subtitle_languages, ["English", "Español", "Français"]);
}

#[test]
fn movie_ratings_come_from_rating_children() {
    let d = parse_details(&fx("movie_main.xml")).unwrap();
    let critic: Vec<_> = d.ratings.iter().filter(|r| r.kind == "critic").collect();
    assert_eq!(critic.len(), 1);
    assert_eq!(
        critic[0].image.as_deref(),
        Some("rottentomatoes://image.rating.ripe")
    );
    assert!((critic[0].value - 7.6).abs() < 0.001);
    assert_eq!(d.ratings.len(), 4);
}

#[test]
fn movie_inline_extras_and_related() {
    let d = parse_details(&fx("movie_main.xml")).unwrap();
    assert!(!d.extras.is_empty());
    assert!(d.extras[0].is_trailer());
    let titles: Vec<_> = d.related.iter().map(|h| h.title.as_str()).collect();
    assert_eq!(
        titles,
        [
            "The Trolls Collection",
            "More by Mike Mitchell",
            "More with Anna Kendrick",
            "More with Justin Timberlake"
        ]
    );
    assert_eq!(d.directors.len(), 1);
}

#[test]
fn extras_endpoint() {
    let text = fx("movie_extras.xml");
    let doc = xml::parse(&text).unwrap();
    let extras = details::parse_extras(doc.root_element());
    assert_eq!(extras.len(), 6);
    let t = &extras[0];
    assert_eq!(t.item.rating_key, "40379");
    assert_eq!(t.item.kind, "clip");
    assert_eq!(t.item.duration_ms, Some(152000));
    assert!(t.is_trailer());
    assert!(t.is_online());
    assert_eq!(extras[4].extra_type, Some(5));
    assert!(!extras[4].is_trailer());
}

#[test]
fn empty_extras() {
    let text = fx("show_extras.xml");
    let doc = xml::parse(&text).unwrap();
    assert!(details::parse_extras(doc.root_element()).is_empty());
}

#[test]
fn related_hubs_in_server_order() {
    let text = fx("movie_related.xml");
    let doc = xml::parse(&text).unwrap();
    let hubs = details::parse_hubs(doc.root_element());
    let titles: Vec<_> = hubs.iter().map(|h| h.title.as_str()).collect();
    assert_eq!(
        titles,
        [
            "The Trolls Collection",
            "More by Mike Mitchell",
            "More with Anna Kendrick",
            "More with Justin Timberlake"
        ]
    );
    assert_eq!(hubs[2].identifier, "movie.same.actor.0");
    assert!(hubs[2].more);
    assert!(
        hubs.iter()
            .all(|h| h.items.iter().all(|i| i.kind == "movie"))
    );
}

#[test]
fn show_related() {
    let text = fx("show_related.xml");
    let doc = xml::parse(&text).unwrap();
    let hubs = details::parse_hubs(doc.root_element());
    let titles: Vec<_> = hubs.iter().map(|h| h.title.as_str()).collect();
    assert_eq!(titles, ["Related Shows", "More from Toei Animation"]);
    assert_eq!(hubs[0].items[0].kind, "show");
}

#[test]
fn similar_is_one_row() {
    let text = fx("show_similar.xml");
    let doc = xml::parse(&text).unwrap();
    let hub = details::parse_similar(doc.root_element(), "More Like This").unwrap();
    assert_eq!(hub.title, "More Like This");
    assert_eq!(hub.items.len(), 3);
    let empty = xml::parse(r#"<MediaContainer size="0"/>"#).unwrap();
    assert!(details::parse_similar(empty.root_element(), "More Like This").is_none());
}

#[test]
fn show_fields() {
    let d = parse_details(&fx("show_main.xml")).unwrap();
    assert!(d.is_show());
    assert_eq!(d.title, "One Piece");
    assert_eq!(d.child_count, Some(15));
    assert_eq!(d.leaf_count, Some(578));
    assert_eq!(d.viewed_leaf_count, Some(1));
    assert!(!d.is_watched());
    assert_eq!(d.studio.as_deref(), Some("Toei Animation"));
    assert_eq!(
        d.content_rating.as_deref(),
        Some("PG-13 - Teens 13 or older")
    );
    assert_eq!(d.genres, ["Action", "Adventure", "Fantasy", "Shounen"]);
    assert_eq!(d.roles.len(), 12);
    assert!(d.video_resolution.is_none());
}

#[test]
fn people_are_capped() {
    let roles: String = (1..=50)
        .map(|i| format!(r#"<Role id="{i}" tag="Actor {i}"/>"#))
        .collect();
    let writers: String = (1..=40)
        .map(|i| format!(r#"<Writer tag="Writer {i}"/>"#))
        .collect();
    let d = parse_details(&format!(
        r#"<MediaContainer><Directory ratingKey="1" type="show" title="T">{roles}{writers}</Directory></MediaContainer>"#
    ))
    .unwrap();
    assert_eq!(d.roles.len(), MAX_PEOPLE);
    assert_eq!(d.writers.len(), MAX_PEOPLE);
    assert_eq!(d.roles[0].name, "Actor 1");
}

#[test]
fn hub_items_are_capped() {
    let items: String = (1..=30)
        .map(|i| format!(r#"<Video ratingKey="{i}" type="movie" title="M{i}"/>"#))
        .collect();
    let text = format!(
        r#"<MediaContainer><Hub title="H" more="1" key="/k">{items}</Hub></MediaContainer>"#
    );
    let doc = xml::parse(&text).unwrap();
    let hubs = details::parse_hubs(doc.root_element());
    assert_eq!(hubs.len(), 1);
    assert_eq!(hubs[0].items.len(), MAX_HUB_ITEMS);
    assert!(!details::needs_more(&hubs[0]));
}

#[test]
fn more_hubs_are_followed_only_when_short() {
    let hub = PlexHub {
        identifier: "id".into(),
        key: Some("/k".into()),
        title: "H".into(),
        kind: "movie".into(),
        more: true,
        items: vec![PlexItem::new("1", "A", "movie")],
    };
    assert!(details::needs_more(&hub));
    assert!(!details::needs_more(&PlexHub {
        more: false,
        ..hub.clone()
    }));
    assert!(!details::needs_more(&PlexHub {
        key: None,
        ..hub.clone()
    }));
    let full: Vec<_> = (1..=25)
        .map(|i| PlexItem::new(&i.to_string(), &format!("M{i}"), "movie"))
        .collect();
    assert_eq!(details::with_more(&hub, full).items.len(), MAX_HUB_ITEMS);
    assert_eq!(details::with_more(&hub, vec![]), hub);
}

#[test]
fn rating_attributes_fallback() {
    let d = parse_details(
        r#"<MediaContainer><Video ratingKey="1" type="movie" title="T" rating="8.7" ratingImage="rottentomatoes://image.rating.ripe" audienceRating="9.1" audienceRatingImage="rottentomatoes://image.rating.upright"/></MediaContainer>"#,
    )
    .unwrap();
    assert_eq!(
        d.ratings
            .iter()
            .map(|r| r.kind.as_str())
            .collect::<Vec<_>>(),
        ["critic", "audience"]
    );
}

#[test]
fn audience_image_without_value_is_dropped() {
    let d = parse_details(
        r#"<MediaContainer><Directory ratingKey="1" type="show" title="T" rating="8.7" audienceRatingImage="themoviedb://image.rating"/></MediaContainer>"#,
    )
    .unwrap();
    assert_eq!(d.ratings.len(), 1);
    assert!(d.ratings[0].image.is_none());
}

#[test]
fn duplicate_rating_sources_collapse() {
    let d = parse_details(concat!(
        r#"<MediaContainer><Video ratingKey="1" type="movie" title="T">"#,
        r#"<Rating image="rottentomatoes://image.rating.ripe" value="8.0" type="critic"/>"#,
        r#"<Rating image="rottentomatoes://image.rating.ripe" value="8.1" type="critic"/>"#,
        r#"<Rating image="rottentomatoes://image.rating.upright" value="9.0" type="audience"/>"#,
        r#"<Rating image="imdb://image.rating" type="audience"/>"#,
        r#"</Video></MediaContainer>"#
    ))
    .unwrap();
    assert_eq!(d.ratings.len(), 2);
    assert!((d.ratings[0].value - 8.0).abs() < 0.001);
}

#[test]
fn missing_attributes_are_null() {
    let d =
        parse_details(r#"<MediaContainer><Video ratingKey="9" type="movie"/></MediaContainer>"#)
            .unwrap();
    assert_eq!(d.title, "(untitled)");
    assert!(d.tagline.is_none());
    assert!(d.audio_codec.is_none());
    assert!(d.ratings.is_empty());
    assert!(d.roles.is_empty());
    assert!(parse_details(r#"<MediaContainer size="0"/>"#).is_none());
}

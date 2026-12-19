//! Library, hub and A–Z requests (port of `JellyfinQuery`). Hub keys are Klex's own.

use super::core::{MbDialect, enc};
use super::parse::ITEM_FIELDS;
use crate::model::{LibraryQuery, PlexSection};

pub const HUB_RESUME: &str = "jf:resume";
pub const HUB_NEXT_UP: &str = "jf:nextup";
const HUB_LATEST: &str = "jf:latest:";
const HUB_RESUME_IN: &str = "jf:resume:";

pub fn item_types_for(section_type: &str) -> &'static str {
    match section_type {
        "show" => "Series",
        "movie" => "Movie",
        "episode" => "Episode",
        _ => "Movie,Series",
    }
}

pub fn sort(plex_sort: &str) -> (&'static str, &'static str) {
    match plex_sort {
        LibraryQuery::SORT_ADDED => ("DateCreated,SortName", "Descending"),
        LibraryQuery::SORT_YEAR => ("ProductionYear,PremiereDate,SortName", "Descending"),
        LibraryQuery::SORT_RATING => ("CommunityRating,SortName", "Descending"),
        LibraryQuery::SORT_VIEWED => ("DatePlayed,SortName", "Descending"),
        _ => ("SortName", "Ascending"),
    }
}

fn base(uid: &str, section: &str, section_type: &str, q: &LibraryQuery, d: MbDialect) -> String {
    let (by, order) = sort(&q.sort);
    let mut s = format!(
        "{}&ParentId={}&Recursive=true&IncludeItemTypes={}&SortBy={by}&SortOrder={order}",
        d.items(&enc(uid)),
        enc(section),
        item_types_for(section_type)
    );
    let filters: Vec<&str> = [
        q.unwatched.then_some("IsUnplayed"),
        q.in_progress.then_some("IsResumable"),
    ]
    .into_iter()
    .flatten()
    .collect();
    if !filters.is_empty() {
        s.push_str(&format!("&Filters={}", filters.join(",")));
    }
    if let Some(g) = &q.genre_id {
        s.push_str(&format!("&GenreIds={}", enc(g)));
    }
    s
}

pub fn library_page(
    uid: &str,
    section: &str,
    section_type: &str,
    start: usize,
    limit: usize,
    q: &LibraryQuery,
    d: MbDialect,
) -> String {
    format!(
        "{}&StartIndex={start}&Limit={limit}&EnableTotalRecordCount=true&Fields={ITEM_FIELDS}&EnableImageTypes=Primary,Backdrop,Thumb&ImageTypeLimit=1",
        base(uid, section, section_type, q, d)
    )
}

/// A–Z: one count of titles before the letter (= its absolute start by SortName). `None` for '#'.
pub fn letter_count(
    uid: &str,
    section: &str,
    section_type: &str,
    letter: &str,
    q: &LibraryQuery,
    d: MbDialect,
) -> Option<String> {
    let l = letter.trim().to_uppercase();
    let c = l.chars().next().filter(char::is_ascii_uppercase)?;
    Some(format!(
        "{}&NameLessThan={c}&Limit=0&EnableTotalRecordCount=true",
        base(uid, section, section_type, q, d)
    ))
}

pub fn latest_hub(section: &PlexSection) -> String {
    format!("{HUB_LATEST}{}:{}", section.kind, section.key)
}

pub fn resume_hub(section: &PlexSection) -> String {
    format!("{HUB_RESUME_IN}{}", section.key)
}

pub fn hub_request(
    uid: &str,
    key: &str,
    start: usize,
    limit: usize,
    d: MbDialect,
) -> Option<String> {
    let page = format!(
        "&StartIndex={start}&Limit={limit}&EnableTotalRecordCount=true&Fields={ITEM_FIELDS}"
    );
    if key == HUB_RESUME {
        Some(format!("{}&MediaTypes=Video{page}", d.resume(&enc(uid))))
    } else if let Some(parent) = key.strip_prefix(HUB_RESUME_IN) {
        Some(format!(
            "{}&ParentId={}&MediaTypes=Video{page}",
            d.resume(&enc(uid)),
            enc(parent)
        ))
    } else if key == HUB_NEXT_UP {
        Some(format!("{}{page}", d.next_up(&enc(uid))))
    } else if let Some(rest) = key.strip_prefix(HUB_LATEST) {
        let (kind, parent) = rest.split_once(':').unwrap_or(("", rest));
        let (types, by) = if kind == "show" {
            ("Series", "DateLastContentAdded,SortName")
        } else {
            ("Movie", "DateCreated,SortName")
        };
        Some(format!(
            "{}&ParentId={}&Recursive=true&IncludeItemTypes={types}&SortBy={by}&SortOrder=Descending{page}",
            d.items(&enc(uid)),
            enc(parent)
        ))
    } else {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn requests() {
        let q = LibraryQuery {
            unwatched: true,
            genre_id: Some("g 1".into()),
            ..Default::default()
        };
        let p = library_page("u", "s", "show", 120, 60, &q, MbDialect::Jellyfin);
        assert!(p.starts_with("/Items?userId=u&ParentId=s&Recursive=true&IncludeItemTypes=Series&SortBy=SortName&SortOrder=Ascending&Filters=IsUnplayed&GenreIds=g%201&StartIndex=120&Limit=60"));
        assert!(
            library_page(
                "u",
                "s",
                "movie",
                0,
                1,
                &LibraryQuery::default(),
                MbDialect::Emby
            )
            .starts_with("/Users/u/Items?UserId=u&ParentId=s")
        );
        assert_eq!(
            letter_count(
                "u",
                "s",
                "movie",
                "#",
                &LibraryQuery::default(),
                MbDialect::Jellyfin
            ),
            None
        );
        assert!(
            letter_count(
                "u",
                "s",
                "movie",
                "m",
                &LibraryQuery::default(),
                MbDialect::Jellyfin
            )
            .unwrap()
            .ends_with("&NameLessThan=M&Limit=0&EnableTotalRecordCount=true")
        );
        assert!(
            hub_request("u", HUB_NEXT_UP, 0, 20, MbDialect::Emby)
                .unwrap()
                .starts_with("/Shows/NextUp?UserId=u&LegacyNextUp=true&StartIndex=0")
        );
        let sec = PlexSection {
            key: "p".into(),
            title: "T".into(),
            kind: "show".into(),
            server_id: None,
        };
        assert!(
            hub_request("u", &latest_hub(&sec), 0, 5, MbDialect::Jellyfin)
                .unwrap()
                .contains("IncludeItemTypes=Series&SortBy=DateLastContentAdded,SortName")
        );
        assert!(
            hub_request("u", &resume_hub(&sec), 0, 5, MbDialect::Jellyfin)
                .unwrap()
                .starts_with("/UserItems/Resume?userId=u&ParentId=p&MediaTypes=Video")
        );
        assert_eq!(hub_request("u", "other", 0, 5, MbDialect::Jellyfin), None);
    }
}

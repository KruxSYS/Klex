//! Jellyfin/Emby JSON → the Plex models (port of `JellyfinParser`). Pure.

use std::collections::BTreeMap;

use serde_json::Value;

use super::core::{MbDialect, image_path, ticks_to_ms};
use crate::model::{
    PlexChapter, PlexDetails, PlexEpisode, PlexGenre, PlexItem, PlexMarker, PlexPerson,
    PlexPlaybackMeta, PlexRating, PlexSeason, PlexSection, PlexStream, STREAM_AUDIO,
    STREAM_SUBTITLE,
};
use crate::playback::audio_labels;

pub const ITEM_FIELDS: &str = "PrimaryImageAspectRatio,SortName,Overview,Genres,DateCreated,ProductionYear,ChildCount,RecursiveItemCount,OfficialRating,CommunityRating,ParentId,ProviderIds";
pub const DETAIL_FIELDS: &str = "PrimaryImageAspectRatio,SortName,Overview,Genres,DateCreated,ProductionYear,ChildCount,RecursiveItemCount,OfficialRating,CommunityRating,ParentId,ProviderIds,People,Taglines,Studios,CriticRating,PremiereDate,MediaSources,MediaStreams,Chapters";
pub const MAX_PEOPLE: usize = 30;

// ---- JSON helpers (org.json semantics: blank strings and nulls are missing) ----

pub fn s<'a>(o: &'a Value, k: &str) -> Option<&'a str> {
    o.get(k)?.as_str().filter(|v| !v.trim().is_empty())
}
pub fn i(o: &Value, k: &str) -> Option<i64> {
    match o.get(k)? {
        Value::Number(n) => n.as_i64().or_else(|| n.as_f64().map(|f| f as i64)),
        Value::String(t) => t.trim().parse().ok(),
        _ => None,
    }
}
pub fn f(o: &Value, k: &str) -> Option<f64> {
    match o.get(k)? {
        Value::Number(n) => n.as_f64(),
        Value::String(t) => t.trim().parse().ok(),
        _ => None,
    }
}
pub fn b(o: &Value, k: &str) -> bool {
    flag(o, k).unwrap_or(false)
}
pub fn flag(o: &Value, k: &str) -> Option<bool> {
    match o.get(k)? {
        Value::Bool(v) => Some(*v),
        Value::Number(n) => Some(n.as_i64().unwrap_or(0) != 0),
        Value::String(t) => Some(t == "1" || t.eq_ignore_ascii_case("true")),
        _ => None,
    }
}
fn arr<'a>(o: &'a Value, k: &str) -> Vec<&'a Value> {
    o.get(k)
        .and_then(Value::as_array)
        .map(|a| a.iter().filter(|v| v.is_object()).collect())
        .unwrap_or_default()
}

/// The list in a reply: a bare array, or `{Items: […]}`.
fn list(reply: &Value) -> Vec<&Value> {
    match reply {
        Value::Array(a) => a.iter().filter(|v| v.is_object()).collect(),
        Value::Object(_) => arr(reply, "Items"),
        _ => vec![],
    }
}

fn plex_type(t: Option<&str>) -> Option<&'static str> {
    match t? {
        "Movie" => Some("movie"),
        "Series" => Some("show"),
        "Season" => Some("season"),
        "Episode" => Some("episode"),
        _ => None,
    }
}

pub fn jellyfin_type(plex: &str) -> Option<&'static str> {
    match plex {
        "movie" => Some("Movie"),
        "show" => Some("Series"),
        "season" => Some("Season"),
        "episode" => Some("Episode"),
        _ => None,
    }
}

pub fn items(reply: &Value) -> Vec<PlexItem> {
    list(reply).into_iter().filter_map(item).collect()
}

/// `TotalRecordCount`, else the list's length.
pub fn total(reply: &Value) -> usize {
    i(reply, "TotalRecordCount")
        .filter(|t| *t >= 0)
        .map(|t| t as usize)
        .unwrap_or_else(|| list(reply).len())
}

pub fn item(o: &Value) -> Option<PlexItem> {
    let id = s(o, "Id")?;
    let kind = plex_type(s(o, "Type"))?;
    let user = o.get("UserData").filter(|u| u.is_object());
    let played = user.is_some_and(|u| b(u, "Played"));
    let position = ticks_to_ms(user.and_then(|u| i(u, "PlaybackPositionTicks"))).unwrap_or(0);
    let folder = kind == "show" || kind == "season";
    let leaves = if folder {
        i(o, "RecursiveItemCount")
            .or_else(|| i(o, "ChildCount"))
            .map(|v| v as i32)
    } else {
        None
    };
    let unplayed = user
        .and_then(|u| i(u, "UnplayedItemCount"))
        .map(|v| v as i32);
    let viewed_leaves = match (leaves, unplayed) {
        (Some(l), Some(u)) => Some((l - u).max(0)),
        (Some(l), None) if played => Some(l),
        _ => None,
    };
    Some(PlexItem {
        rating_key: id.to_string(),
        title: s(o, "Name").unwrap_or("Untitled").to_string(),
        kind: kind.to_string(),
        title_sort: s(o, "SortName").map(str::to_string),
        year: i(o, "ProductionYear").map(|v| v as i32),
        thumb: primary(o),
        art: backdrop(o),
        summary: s(o, "Overview").map(str::to_string),
        duration_ms: ticks_to_ms(i(o, "RunTimeTicks")),
        view_offset_ms: if played { 0 } else { position },
        view_count: if played {
            user.and_then(|u| i(u, "PlayCount")).unwrap_or(0).max(1) as i32
        } else {
            0
        },
        leaf_count: leaves,
        viewed_leaf_count: viewed_leaves,
        grandparent_title: s(o, "SeriesName").map(str::to_string),
        grandparent_thumb: image_path(s(o, "SeriesId"), "Primary", s(o, "SeriesPrimaryImageTag")),
        parent_index: if kind == "episode" {
            i(o, "ParentIndexNumber").map(|v| v as i32)
        } else {
            None
        },
        index: i(o, "IndexNumber").map(|v| v as i32),
        parent_rating_key: match kind {
            "episode" => s(o, "SeasonId").or(s(o, "ParentId")).map(str::to_string),
            "season" => s(o, "SeriesId").or(s(o, "ParentId")).map(str::to_string),
            _ => None,
        },
        grandparent_rating_key: if kind == "episode" {
            s(o, "SeriesId").map(str::to_string)
        } else {
            None
        },
        added_at: s(o, "DateCreated").and_then(epoch_seconds),
        content_rating: s(o, "OfficialRating").map(str::to_string),
        rating: f(o, "CommunityRating"),
        guids: provider_ids(o),
        last_viewed_at: user
            .and_then(|u| s(u, "LastPlayedDate"))
            .and_then(epoch_seconds),
        ..Default::default()
    })
}

/// `ProviderIds` as merge keys: imdb / tmdb / tvdb (any case), not blank or "0".
pub fn provider_ids(o: &Value) -> BTreeMap<String, String> {
    let mut out = BTreeMap::new();
    if let Some(Value::Object(ids)) = o.get("ProviderIds") {
        for (k, v) in ids {
            let p = k.to_lowercase();
            if !["imdb", "tmdb", "tvdb"].contains(&p.as_str()) {
                continue;
            }
            let v = match v {
                Value::String(t) => t.trim().to_string(),
                Value::Number(n) => n.to_string(),
                _ => continue,
            };
            if !v.is_empty() && v != "0" {
                out.insert(p, v);
            }
        }
    }
    out
}

pub fn sections(reply: &Value) -> Vec<PlexSection> {
    list(reply)
        .into_iter()
        .filter_map(|v| {
            let kind = match s(v, "CollectionType")?.to_lowercase().as_str() {
                "movies" => "movie",
                "tvshows" => "show",
                _ => return None,
            };
            Some(PlexSection {
                key: s(v, "Id")?.into(),
                title: s(v, "Name").unwrap_or("Library").into(),
                kind: kind.into(),
                server_id: None,
            })
        })
        .collect()
}

pub fn genres(reply: &Value) -> Vec<PlexGenre> {
    list(reply)
        .into_iter()
        .filter_map(|g| {
            Some(PlexGenre {
                id: s(g, "Id")?.into(),
                title: s(g, "Name")?.into(),
            })
        })
        .collect()
}

pub fn seasons(reply: &Value) -> Vec<PlexSeason> {
    let mut out: Vec<PlexSeason> = list(reply)
        .into_iter()
        .filter_map(|x| {
            let id = s(x, "Id")?;
            let user = x.get("UserData");
            let leaves = i(x, "RecursiveItemCount")
                .or_else(|| i(x, "ChildCount"))
                .map(|v| v as i32);
            let unplayed = user
                .and_then(|u| i(u, "UnplayedItemCount"))
                .map(|v| v as i32);
            Some(PlexSeason {
                rating_key: id.into(),
                title: s(x, "Name").unwrap_or("Season").into(),
                index: i(x, "IndexNumber").map(|v| v as i32),
                thumb: image_path(
                    Some(id),
                    "Primary",
                    x.get("ImageTags").and_then(|t| s(t, "Primary")),
                )
                .or_else(|| image_path(s(x, "SeriesId"), "Primary", s(x, "SeriesPrimaryImageTag"))),
                leaf_count: leaves,
                viewed_leaf_count: match (leaves, unplayed) {
                    (Some(l), Some(u)) => Some((l - u).max(0)),
                    _ => None,
                },
            })
        })
        .collect();
    out.sort_by(|a, b| {
        (a.index.unwrap_or(i32::MAX), &a.title).cmp(&(b.index.unwrap_or(i32::MAX), &b.title))
    });
    out
}

pub fn episodes(reply: &Value) -> Vec<PlexEpisode> {
    let mut out: Vec<PlexEpisode> = list(reply)
        .into_iter()
        .filter(|e| s(e, "Type") == Some("Episode"))
        .filter_map(|e| {
            let user = e.get("UserData");
            let played = user.is_some_and(|u| b(u, "Played"));
            Some(PlexEpisode {
                rating_key: s(e, "Id")?.into(),
                title: s(e, "Name").unwrap_or("Episode").into(),
                season_index: i(e, "ParentIndexNumber").map(|v| v as i32),
                episode_index: i(e, "IndexNumber").map(|v| v as i32),
                thumb: primary(e),
                is_watched: played,
                duration_ms: ticks_to_ms(i(e, "RunTimeTicks")),
                view_offset_ms: if played {
                    0
                } else {
                    ticks_to_ms(user.and_then(|u| i(u, "PlaybackPositionTicks"))).unwrap_or(0)
                },
                summary: s(e, "Overview").map(str::to_string),
                last_viewed_at: user
                    .and_then(|u| s(u, "LastPlayedDate"))
                    .and_then(epoch_seconds),
            })
        })
        .collect();
    out.sort_by(|a, b| {
        (a.episode_index.unwrap_or(i32::MAX), &a.title)
            .cmp(&(b.episode_index.unwrap_or(i32::MAX), &b.title))
    });
    out
}

fn first_source(o: &Value) -> Option<&Value> {
    o.get("MediaSources")?
        .as_array()?
        .first()
        .filter(|v| v.is_object())
}

fn streams_of(o: &Value) -> Vec<&Value> {
    match first_source(o) {
        Some(src) => arr(src, "MediaStreams"),
        None => arr(o, "MediaStreams"),
    }
}

pub fn details(o: &Value) -> Option<PlexDetails> {
    let base = item(o)?;
    let people = arr(o, "People");
    let people_of = |types: &[&str]| -> Vec<PlexPerson> {
        people
            .iter()
            .filter(|p| {
                s(p, "Type").is_some_and(|t| types.iter().any(|x| x.eq_ignore_ascii_case(t)))
            })
            .take(MAX_PEOPLE)
            .filter_map(|p| {
                let name = s(p, "Name")?;
                let pid = s(p, "Id");
                Some(PlexPerson {
                    id: pid.map(str::to_string),
                    name: name.into(),
                    role: s(p, "Role").map(str::to_string),
                    thumb: image_path(pid, "Primary", s(p, "PrimaryImageTag")),
                })
            })
            .collect()
    };
    let streams = streams_of(o);
    let video = streams.iter().find(|x| s(x, "Type") == Some("Video"));
    let audio: Vec<&&Value> = streams
        .iter()
        .filter(|x| s(x, "Type") == Some("Audio"))
        .collect();
    let default_audio = audio.iter().find(|a| b(a, "IsDefault")).or(audio.first());
    let subs: Vec<&&Value> = streams
        .iter()
        .filter(|x| s(x, "Type") == Some("Subtitle"))
        .collect();
    let langs = |v: &[&&Value]| {
        let mut out: Vec<String> = vec![];
        for x in v {
            if let Some(l) = language_name(s(x, "Language"))
                && !out.contains(&l)
            {
                out.push(l);
            }
        }
        out
    };
    Some(PlexDetails {
        rating_key: base.rating_key.clone(),
        kind: base.kind.clone(),
        title: base.title.clone(),
        year: base.year,
        originally_available_at: s(o, "PremiereDate").map(|d| d.chars().take(10).collect()),
        duration_ms: base.duration_ms,
        content_rating: base.content_rating.clone(),
        studio: o
            .get("Studios")
            .and_then(|a| a.get(0))
            .and_then(|x| s(x, "Name"))
            .map(str::to_string),
        tagline: o
            .get("Taglines")
            .and_then(|a| a.get(0))
            .and_then(Value::as_str)
            .filter(|t| !t.trim().is_empty())
            .map(str::to_string),
        summary: base.summary.clone(),
        thumb: base.thumb.clone(),
        art: base.art.clone(),
        library_section_id: None,
        ratings: ratings(o),
        user_rating: None,
        view_count: base.view_count,
        view_offset_ms: base.view_offset_ms,
        leaf_count: base.leaf_count,
        viewed_leaf_count: base.viewed_leaf_count,
        child_count: if base.kind == "show" {
            i(o, "ChildCount").map(|v| v as i32)
        } else {
            None
        },
        genres: o
            .get("Genres")
            .and_then(Value::as_array)
            .map(|g| {
                g.iter()
                    .filter_map(Value::as_str)
                    .filter(|x| !x.trim().is_empty())
                    .map(str::to_string)
                    .collect()
            })
            .unwrap_or_default(),
        directors: people_of(&["Director"]),
        writers: people_of(&["Writer"]),
        roles: people_of(&["Actor", "GuestStar"]),
        video_resolution: video.and_then(|v| resolution(i(v, "Width"), i(v, "Height"))),
        hdr_format: video.and_then(|v| hdr_format(v)).map(str::to_string),
        audio_codec: default_audio
            .and_then(|a| s(a, "Codec"))
            .map(str::to_lowercase),
        audio_channels: default_audio
            .and_then(|a| i(a, "Channels"))
            .map(|v| v as i32),
        audio_atmos: default_audio.is_some_and(|a| is_atmos(a)),
        audio_languages: langs(&audio),
        subtitle_languages: langs(&subs),
        extras: vec![],
        related: vec![],
    })
}

/// `CriticRating` (0–100) as a Rotten Tomatoes critic rating, `CommunityRating` as ★.
pub fn ratings(o: &Value) -> Vec<PlexRating> {
    let mut out = vec![];
    if let Some(c) = f(o, "CriticRating").filter(|c| *c > 0.0) {
        out.push(PlexRating {
            image: Some("rottentomatoes://image.rating.ripe".into()),
            value: c / 10.0,
            kind: "critic".into(),
        });
    }
    if let Some(c) = f(o, "CommunityRating").filter(|c| *c > 0.0) {
        out.push(PlexRating {
            image: None,
            value: c,
            kind: "audience".into(),
        });
    }
    out
}

pub fn playback_meta(
    o: &Value,
    segments: Option<&Value>,
    dialect: MbDialect,
) -> Option<PlexPlaybackMeta> {
    let base = item(o)?;
    let source = first_source(o);
    let source_id = source
        .and_then(|x| s(x, "Id"))
        .unwrap_or(&base.rating_key)
        .to_string();
    let streams = streams_of(o);
    let video = streams
        .iter()
        .find(|x| s(x, "Type") == Some("Video"))
        .copied();
    let audio: Vec<&Value> = streams
        .iter()
        .copied()
        .filter(|x| s(x, "Type") == Some("Audio"))
        .collect();
    let def_idx = source.and_then(|x| i(x, "DefaultAudioStreamIndex"));
    let default_audio = audio
        .iter()
        .find(|a| i(a, "Index") == def_idx && def_idx.is_some())
        .or_else(|| audio.iter().find(|a| b(a, "IsDefault")))
        .or(audio.first())
        .copied();
    let duration = base
        .duration_ms
        .or_else(|| ticks_to_ms(source.and_then(|x| i(x, "RunTimeTicks"))));
    let range = video
        .and_then(|v| {
            s(v, "VideoRangeType")
                .map(str::to_string)
                .or_else(|| ema_range(v))
        })
        .unwrap_or_default();
    let range_up = range.to_uppercase();
    let markers = segments
        .map(|sg| segment_markers(sg, duration))
        .filter(|m| !m.is_empty())
        .unwrap_or_else(|| chapter_markers(o, duration));
    let default_index = default_audio.and_then(|a| i(a, "Index"));
    Some(PlexPlaybackMeta {
        rating_key: base.rating_key.clone(),
        kind: base.kind.clone(),
        title: base.title.clone(),
        duration_ms: duration,
        media_container: container(source.and_then(|x| s(x, "Container")).or(s(o, "Container"))),
        video_codec: video.and_then(|v| s(v, "Codec")).map(str::to_lowercase),
        audio_codec: default_audio
            .and_then(|a| s(a, "Codec"))
            .map(str::to_lowercase),
        part_key: Some(format!("/Videos/{}/stream", base.rating_key)),
        part_id: Some(source_id.clone()),
        view_offset_ms: Some(base.view_offset_ms),
        viewed_before: o.get("UserData").map(|u| b(u, "Played")),
        parent_rating_key: base.parent_rating_key.clone(),
        grandparent_rating_key: base.grandparent_rating_key.clone(),
        grandparent_title: base.grandparent_title.clone(),
        parent_index: base.parent_index,
        index: base.index,
        series_title: base.grandparent_title.clone(),
        parent_title: s(o, "SeasonName").map(str::to_string),
        year: base.year,
        guid: None,
        summary: base.summary.clone(),
        thumb: base.thumb.clone(),
        art: base.art.clone(),
        grandparent_thumb: base.grandparent_thumb.clone(),
        content_rating: base.content_rating.clone(),
        rating: base.rating,
        video_resolution: video.and_then(|v| resolution(i(v, "Width"), i(v, "Height"))),
        source_width: video.and_then(|v| i(v, "Width")).map(|v| v as i32),
        source_height: video.and_then(|v| i(v, "Height")).map(|v| v as i32),
        source_bitrate_kbps: source
            .and_then(|x| i(x, "Bitrate"))
            .map(|v| (v / 1000) as i32),
        dovi_profile: dovi_profile(
            &range,
            video.and_then(|v| i(v, "DvProfile")).map(|v| v as i32),
        ),
        dovi_bl_compat_id: video
            .and_then(|v| i(v, "DvBlSignalCompatibilityId"))
            .map(|v| v as i32),
        dovi_el_present: video.and_then(|v| flag(v, "ElPresentFlag")),
        dovi_rpu_present: video.and_then(|v| flag(v, "RpuPresentFlag")),
        video_color_trc: if range_up.contains("HDR10") {
            Some("smpte2084".into())
        } else if range_up.contains("HLG") {
            Some("arib-std-b67".into())
        } else {
            video
                .and_then(|v| s(v, "ColorTransfer"))
                .map(str::to_string)
        },
        video_bit_depth: video.and_then(|v| i(v, "BitDepth")).map(|v| v as i32),
        markers,
        streams: streams
            .iter()
            .filter_map(|x| stream(x, &base.rating_key, &source_id, default_index, dialect))
            .collect(),
        chapters: chapters(o, duration),
        has_preview_thumbs: false,
        part_size: source.and_then(|x| i(x, "Size")),
        audio_channels: default_audio
            .and_then(|a| i(a, "Channels"))
            .map(|v| v as i32),
    })
}

pub fn stream(
    x: &Value,
    item_id: &str,
    source_id: &str,
    default_audio: Option<i64>,
    dialect: MbDialect,
) -> Option<PlexStream> {
    let index = i(x, "Index")?;
    let kind = match s(x, "Type")? {
        "Audio" => STREAM_AUDIO,
        "Subtitle" => STREAM_SUBTITLE,
        _ => return None,
    };
    let codec = s(x, "Codec").map(str::to_lowercase);
    let external = b(x, "IsExternal");
    let text = kind == STREAM_SUBTITLE && b(x, "IsTextSubtitleStream");
    let ext = if matches!(codec.as_deref(), Some("vtt" | "webvtt")) {
        "vtt"
    } else {
        "srt"
    };
    Some(PlexStream {
        id: index.to_string(),
        stream_type: kind,
        language: language_name(s(x, "Language")),
        language_code: s(x, "Language")
            .filter(|l| !l.eq_ignore_ascii_case("und"))
            .map(str::to_string),
        title: s(x, "DisplayTitle").or(s(x, "Title")).map(str::to_string),
        codec,
        selected: kind == STREAM_AUDIO && Some(index) == default_audio,
        is_default: b(x, "IsDefault"),
        forced: b(x, "IsForced"),
        channels: i(x, "Channels").map(|v| v as i32),
        key: text.then(|| dialect.subtitle_path(item_id, source_id, index, ext)),
        stream_index: if external { None } else { Some(index as i32) },
        atmos: kind == STREAM_AUDIO && is_atmos(x),
    })
}

pub fn is_atmos(x: &Value) -> bool {
    audio_labels::is_atmos(&[s(x, "DisplayTitle"), s(x, "Title"), s(x, "Profile")])
}

/// The Dolby Vision profile: `DvProfile`, else from `VideoRangeType`.
pub fn dovi_profile(range: &str, dv: Option<i32>) -> Option<i32> {
    if dv.is_some() {
        return dv;
    }
    match range.to_uppercase().as_str() {
        "DOVIWITHEL" | "DOVIWITHELHDR10PLUS" => Some(7),
        "DOVI" => Some(5),
        "DOVIWITHHDR10" | "DOVIWITHHLG" | "DOVIWITHSDR" | "DOVIWITHHDR10PLUS" => Some(8),
        _ => None,
    }
}

/// Emby's `VideoRange` / `ExtendedVideoSubType` as a Jellyfin-style range type.
pub fn ema_range(v: &Value) -> Option<String> {
    let sub = s(v, "ExtendedVideoSubType").unwrap_or("").to_lowercase();
    let range = s(v, "VideoRange").unwrap_or("").to_lowercase();
    if let Some(p) = sub.find("doviprofile") {
        let digits: Vec<char> = sub[p + 11..].chars().take(2).collect();
        return match digits.first() {
            Some('7') => Some("DOVIWithEL".into()),
            Some('5') => Some("DOVI".into()),
            Some('8') => Some(match digits.get(1) {
                Some('4') => "DOVIWithHLG".into(),
                Some('2') => "DOVIWithSDR".into(),
                _ => "DOVIWithHDR10".into(),
            }),
            _ => None,
        };
    }
    if sub.contains("hdr10plus") || range.contains("hdr10+") {
        Some("HDR10Plus".into())
    } else if sub.contains("hdr10") || range.contains("hdr 10") || range.contains("hdr10") {
        Some("HDR10".into())
    } else if sub.contains("hlg") || range.contains("hlg") {
        Some("HLG".into())
    } else if range == "sdr" || sub == "none" {
        Some("SDR".into())
    } else {
        None
    }
}

/// Emby: intro/credits from `Chapters[].MarkerType`.
pub fn chapter_markers(o: &Value, duration: Option<i64>) -> Vec<PlexMarker> {
    let mut marks: Vec<(String, i64)> = arr(o, "Chapters")
        .into_iter()
        .filter_map(|c| {
            Some((
                s(c, "MarkerType")?.to_string(),
                ticks_to_ms(i(c, "StartPositionTicks"))?,
            ))
        })
        .collect();
    marks.sort_by_key(|m| m.1);
    let mut out = vec![];
    for (_, start) in marks.iter().filter(|m| m.0 == "IntroStart") {
        if let Some((_, end)) = marks.iter().find(|m| m.0 == "IntroEnd" && m.1 > *start) {
            out.push(PlexMarker {
                kind: "intro".into(),
                start_ms: *start,
                end_ms: *end,
                is_final: false,
            });
        }
    }
    if let Some((_, start)) = marks.iter().find(|m| m.0 == "CreditsStart")
        && let Some(end) = duration.filter(|d| d > start)
    {
        out.push(PlexMarker {
            kind: "credits".into(),
            start_ms: *start,
            end_ms: end,
            is_final: true,
        });
    }
    out.sort_by_key(|m| m.start_ms);
    out
}

/// Jellyfin `/MediaSegments`: Intro → intro, Outro → credits (final near the end).
pub fn segment_markers(reply: &Value, duration: Option<i64>) -> Vec<PlexMarker> {
    let mut out: Vec<PlexMarker> = list(reply)
        .into_iter()
        .filter_map(|sg| {
            let kind = match s(sg, "Type")?.to_lowercase().as_str() {
                "intro" => "intro",
                "outro" => "credits",
                _ => return None,
            };
            let start = ticks_to_ms(i(sg, "StartTicks"))?;
            let end = ticks_to_ms(i(sg, "EndTicks"))?;
            if end <= start {
                return None;
            }
            let fin = kind == "credits" && duration.is_some_and(|d| end >= d - 10_000.max(d / 50));
            Some(PlexMarker {
                kind: kind.into(),
                start_ms: start,
                end_ms: end,
                is_final: fin,
            })
        })
        .collect();
    out.sort_by_key(|m| m.start_ms);
    out
}

pub fn chapters(o: &Value, duration: Option<i64>) -> Vec<PlexChapter> {
    let mut starts: Vec<(i64, Option<String>)> = arr(o, "Chapters")
        .into_iter()
        .filter_map(|c| {
            Some((
                ticks_to_ms(i(c, "StartPositionTicks"))?,
                s(c, "Name").map(str::to_string),
            ))
        })
        .collect();
    starts.sort_by_key(|c| c.0);
    (0..starts.len())
        .map(|n| PlexChapter {
            index: n as i32 + 1,
            title: starts[n].1.clone(),
            start_ms: starts[n].0,
            end_ms: starts.get(n + 1).map(|x| x.0).or(duration),
        })
        .collect()
}

pub fn resolution(w: Option<i64>, h: Option<i64>) -> Option<String> {
    let (w, h) = (w.unwrap_or(0), h.unwrap_or(0));
    if w <= 0 && h <= 0 {
        return None;
    }
    Some(
        if w >= 3456 || h >= 1944 {
            "4k"
        } else if w >= 1728 || h >= 972 {
            "1080"
        } else if w >= 1152 || h >= 648 {
            "720"
        } else {
            "sd"
        }
        .into(),
    )
}

pub fn hdr_format(v: &Value) -> Option<&'static str> {
    let range = s(v, "VideoRangeType").or(s(v, "VideoRange"))?;
    let up = range.to_uppercase();
    if up == "DOVIINVALID" {
        return s(v, "ColorTransfer")
            .filter(|t| t.eq_ignore_ascii_case("smpte2084"))
            .map(|_| "HDR10");
    }
    if up.starts_with("DOVI") {
        Some("Dolby Vision")
    } else if up.starts_with("HDR10") || up == "HDR" {
        Some("HDR10")
    } else if up == "HLG" {
        Some("HLG")
    } else {
        None
    }
}

pub fn container(raw: Option<&str>) -> Option<String> {
    let parts: Vec<String> = raw?
        .split(',')
        .map(|p| p.trim().to_lowercase())
        .filter(|p| !p.is_empty())
        .collect();
    if parts.iter().any(|p| p == "mp4") {
        Some("mp4".into())
    } else if parts.iter().any(|p| p == "matroska" || p == "mkv") {
        Some("mkv".into())
    } else if parts.iter().any(|p| p == "webm") {
        Some("webm".into())
    } else {
        parts.into_iter().next()
    }
}

/// An ISO 639 code as an English name (the common ones), else the code.
pub fn language_name(code: Option<&str>) -> Option<String> {
    let c = code?.trim();
    if c.is_empty() || c.eq_ignore_ascii_case("und") {
        return None;
    }
    let name = match c.to_lowercase().as_str() {
        "en" | "eng" => "English",
        "es" | "spa" => "Spanish",
        "fr" | "fre" | "fra" => "French",
        "de" | "ger" | "deu" => "German",
        "it" | "ita" => "Italian",
        "ja" | "jpn" => "Japanese",
        "pt" | "por" => "Portuguese",
        "ru" | "rus" => "Russian",
        "zh" | "chi" | "zho" => "Chinese",
        "ko" | "kor" => "Korean",
        "nl" | "dut" | "nld" => "Dutch",
        "sv" | "swe" => "Swedish",
        "no" | "nor" | "nb" | "nob" => "Norwegian",
        "da" | "dan" => "Danish",
        "fi" | "fin" => "Finnish",
        "pl" | "pol" => "Polish",
        "tr" | "tur" => "Turkish",
        "ar" | "ara" => "Arabic",
        "hi" | "hin" => "Hindi",
        _ => return Some(c.to_string()),
    };
    Some(name.into())
}

fn primary(o: &Value) -> Option<String> {
    image_path(
        s(o, "Id"),
        "Primary",
        o.get("ImageTags").and_then(|t| s(t, "Primary")),
    )
    .or_else(|| image_path(s(o, "SeriesId"), "Primary", s(o, "SeriesPrimaryImageTag")))
}

fn backdrop(o: &Value) -> Option<String> {
    let first = |k: &str| o.get(k).and_then(|a| a.get(0)).and_then(Value::as_str);
    image_path(s(o, "Id"), "Backdrop", first("BackdropImageTags"))
        .or_else(|| {
            image_path(
                s(o, "ParentBackdropItemId"),
                "Backdrop",
                first("ParentBackdropImageTags"),
            )
        })
        .or_else(|| {
            image_path(
                s(o, "Id"),
                "Thumb",
                o.get("ImageTags").and_then(|t| s(t, "Thumb")),
            )
        })
}

/// ISO-8601 (`2024-01-02T03:04:05.1234567Z`) → epoch seconds.
pub fn epoch_seconds(iso: &str) -> Option<i64> {
    let (date, time) = iso.trim().split_once('T')?;
    let mut d = date.split('-').map(|x| x.parse::<i64>());
    let (y, m, dd) = (d.next()?.ok()?, d.next()?.ok()?, d.next()?.ok()?);
    let time = time.trim_end_matches('Z');
    let time = time.split(['+']).next()?;
    let mut t = time.split(':');
    let (hh, mm) = (
        t.next()?.parse::<i64>().ok()?,
        t.next()?.parse::<i64>().ok()?,
    );
    let ss = t
        .next()
        .and_then(|x| x.split('.').next()?.parse::<i64>().ok())
        .unwrap_or(0);
    // Days from civil (Howard Hinnant).
    let y2 = if m <= 2 { y - 1 } else { y };
    let era = y2.div_euclid(400);
    let yoe = y2 - era * 400;
    let mp = (m + 9) % 12;
    let doy = (153 * mp + 2) / 5 + dd - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    let days = era * 146_097 + doe - 719_468;
    Some(days * 86_400 + hh * 3600 + mm * 60 + ss)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn small_rules() {
        assert_eq!(resolution(Some(3840), Some(1600)).as_deref(), Some("4k"));
        assert_eq!(resolution(Some(1920), Some(800)).as_deref(), Some("1080"));
        assert_eq!(resolution(Some(720), Some(480)).as_deref(), Some("sd"));
        assert_eq!(resolution(None, None), None);
        assert_eq!(
            hdr_format(&json!({"VideoRangeType": "DOVIWithHDR10"})),
            Some("Dolby Vision")
        );
        assert_eq!(
            hdr_format(&json!({"VideoRangeType": "HDR10Plus"})),
            Some("HDR10")
        );
        assert_eq!(hdr_format(&json!({"VideoRangeType": "HLG"})), Some("HLG"));
        assert_eq!(hdr_format(&json!({"VideoRangeType": "SDR"})), None);
        assert_eq!(dovi_profile("DOVIWithEL", None), Some(7));
        assert_eq!(dovi_profile("DOVI", None), Some(5));
        assert_eq!(dovi_profile("DOVIWithHLG", None), Some(8));
        assert_eq!(dovi_profile("DOVIInvalid", None), None);
        assert_eq!(
            ema_range(&json!({"ExtendedVideoSubType": "DoviProfile76"})).as_deref(),
            Some("DOVIWithEL")
        );
        assert_eq!(
            ema_range(&json!({"ExtendedVideoSubType": "DoviProfile84"})).as_deref(),
            Some("DOVIWithHLG")
        );
        assert_eq!(
            ema_range(&json!({"VideoRange": "HDR 10"})).as_deref(),
            Some("HDR10")
        );
        assert_eq!(container(Some("mov,mp4,m4a")).as_deref(), Some("mp4"));
        assert_eq!(container(Some("matroska,webm")).as_deref(), Some("mkv"));
        assert_eq!(epoch_seconds("1970-01-02T00:00:01.5Z"), Some(86_401));
        assert_eq!(epoch_seconds("2024-03-01T00:00:00Z"), Some(1_709_251_200));
        assert_eq!(language_name(Some("eng")).as_deref(), Some("English"));
        assert_eq!(language_name(Some("und")), None);
    }

    #[test]
    fn unknown_types_are_left_out() {
        let r = json!([{"Id":"1","Type":"MusicAlbum"},{"Id":"2","Type":"Movie","Name":"M"}]);
        assert_eq!(
            items(&r)
                .iter()
                .map(|x| x.rating_key.as_str())
                .collect::<Vec<_>>(),
            ["2"]
        );
    }

    #[test]
    fn played_and_providers() {
        let o = json!({"Id":"1","Type":"Movie","UserData":{"Played":true,"PlayCount":2,"PlaybackPositionTicks":5},"ProviderIds":{"Imdb":"tt1","Tmdb":"0","Tvdb":""}});
        let m = item(&o).unwrap();
        assert!(m.is_watched() && m.view_offset_ms == 0 && m.view_count == 2);
        assert_eq!(m.guids.get("imdb").map(String::as_str), Some("tt1"));
        assert_eq!(m.guids.len(), 1);
        let o2 = json!({"Id":"1","Type":"Movie","UserData":{"Played":false,"PlayCount":3}});
        assert!(!item(&o2).unwrap().is_watched());
    }

    #[test]
    fn markers_from_segments_and_chapters() {
        let seg = json!({"Items":[{"Type":"Intro","StartTicks":0,"EndTicks":300_000_000},{"Type":"Outro","StartTicks":5_400_000_000i64,"EndTicks":6_000_000_000i64},{"Type":"Recap","StartTicks":1,"EndTicks":2}]});
        let m = segment_markers(&seg, Some(600_000));
        assert_eq!(m.len(), 2);
        assert!(m[1].is_final && m[1].kind == "credits");
        let o = json!({"Chapters":[{"MarkerType":"IntroStart","StartPositionTicks":10_000_000},{"MarkerType":"IntroEnd","StartPositionTicks":600_000_000},{"MarkerType":"CreditsStart","StartPositionTicks":5_000_000_000i64}]});
        let c = chapter_markers(&o, Some(600_000));
        assert_eq!(c[0].start_ms, 1000);
        assert_eq!(c[0].end_ms, 60_000);
        assert_eq!(c[1].kind, "credits");
        assert_eq!(chapters(&o, Some(600_000)).len(), 3);
    }
}

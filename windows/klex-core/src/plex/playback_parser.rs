//! `/library/metadata/{key}?includeMarkers=1&includeChapters=1` → [`PlexPlaybackMeta`] (port of
//! `PlexPlaybackParser`). Used for the live reply and for a download's stored `meta.xml`.

use roxmltree::Node;

use crate::model::{
    PlexChapter, PlexMarker, PlexPlaybackMeta, PlexStream, STREAM_AUDIO, STREAM_SUBTITLE,
};
use crate::playback::audio_labels;
use crate::xml::{self, NodeExt};

#[derive(Debug, thiserror::Error)]
pub enum PlaybackParseError {
    #[error("not XML: {0}")]
    Xml(#[from] roxmltree::Error),
    #[error("No playable item for ratingKey={0}")]
    NoItem(String),
}

/// Parses stored or received XML text.
pub fn parse_xml(text: &str, rating_key: &str) -> Result<PlexPlaybackMeta, PlaybackParseError> {
    let doc = xml::parse(text)?;
    parse(doc.root_element(), rating_key)
}

pub fn parse(root: Node, rating_key: &str) -> Result<PlexPlaybackMeta, PlaybackParseError> {
    let first = |tag: &str| root.all(tag).into_iter().next();
    let item = first("Video")
        .or_else(|| first("Directory"))
        .or_else(|| first("Track"))
        .ok_or_else(|| PlaybackParseError::NoItem(rating_key.to_string()))?;
    let media = item.all("Media").into_iter().next();
    let part = media.and_then(|m| m.all("Part").into_iter().next());

    let watched =
        item.attr_i32("viewCount").unwrap_or(0) > 0 || item.attr_i64("viewedAt").unwrap_or(0) > 0;

    let markers = item
        .all("Marker")
        .iter()
        .filter_map(|m| {
            let start = m.attr_i64("startTimeOffset")?;
            let end = m.attr_i64("endTimeOffset")?;
            (end > start).then(|| PlexMarker {
                kind: m.attr("type").unwrap_or_default().to_lowercase(),
                start_ms: start,
                end_ms: end,
                is_final: m.attr_bool("final"),
            })
        })
        .collect();

    let mut chapters: Vec<PlexChapter> = item
        .all("Chapter")
        .iter()
        .enumerate()
        .filter_map(|(i, c)| {
            Some(PlexChapter {
                index: c.attr_i32("index").unwrap_or(i as i32 + 1),
                title: c.attr("tag"),
                start_ms: c.attr_i64("startTimeOffset")?,
                end_ms: c.attr_i64("endTimeOffset"),
            })
        })
        .collect();
    chapters.sort_by_key(|c| c.start_ms);

    let stream_nodes = part.map(|p| p.all("Stream")).unwrap_or_default();
    let video = stream_nodes
        .iter()
        .find(|s| s.attr_i32("streamType") == Some(1));
    let streams = stream_nodes
        .iter()
        .filter_map(|s| {
            let kind = s.attr_i32("streamType")?;
            if kind != STREAM_AUDIO && kind != STREAM_SUBTITLE {
                return None;
            }
            let t = |n: &str| s.attr(n);
            Some(PlexStream {
                id: s.attr("id")?,
                stream_type: kind,
                language: t("language")
                    .or_else(|| t("languageTag"))
                    .or_else(|| t("languageCode")),
                language_code: t("languageCode").or_else(|| t("languageTag")),
                title: t("displayTitle")
                    .or_else(|| t("extendedDisplayTitle"))
                    .or_else(|| t("title")),
                codec: t("codec").map(|c| c.to_lowercase()),
                selected: s.attr_bool("selected"),
                is_default: s.attr_bool("default"),
                forced: s.attr_bool("forced"),
                channels: s.attr_i32("channels"),
                key: t("key"),
                stream_index: s.attr_i32("index"),
                atmos: kind == STREAM_AUDIO && {
                    let (a, b, c, d) = (
                        t("title"),
                        t("displayTitle"),
                        t("extendedDisplayTitle"),
                        t("profile"),
                    );
                    audio_labels::is_atmos(&[
                        a.as_deref(),
                        b.as_deref(),
                        c.as_deref(),
                        d.as_deref(),
                    ])
                },
            })
        })
        .collect();

    Ok(PlexPlaybackMeta {
        rating_key: rating_key.to_string(),
        kind: item.attribute("type").unwrap_or_default().to_string(),
        title: item.attr("title").unwrap_or_else(|| "(untitled)".into()),
        duration_ms: item.attr_i64("duration"),
        media_container: media.and_then(|m| m.attr("container")),
        video_codec: media.and_then(|m| m.attr("videoCodec")),
        audio_codec: media.and_then(|m| m.attr("audioCodec")),
        part_key: part.and_then(|p| p.attr("key")),
        part_id: part.and_then(|p| p.attr("id")),
        view_offset_ms: item.attr_i64("viewOffset"),
        viewed_before: Some(watched),
        parent_rating_key: item.attr("parentRatingKey"),
        grandparent_rating_key: item.attr("grandparentRatingKey"),
        grandparent_title: item.attr("grandparentTitle"),
        parent_index: item.attr_i32("parentIndex"),
        index: item.attr_i32("index"),
        series_title: None,
        parent_title: item.attr("parentTitle"),
        year: item.attr_i32("year"),
        guid: item.attr("guid"),
        summary: item.attr("summary"),
        thumb: item.attr("thumb"),
        art: item.attr("art"),
        grandparent_thumb: item.attr("grandparentThumb"),
        content_rating: item.attr("contentRating"),
        rating: item
            .attr_f64("rating")
            .or_else(|| item.attr_f64("audienceRating")),
        video_resolution: media.and_then(|m| m.attr("videoResolution")),
        source_width: media.and_then(|m| m.attr_i32("width")),
        source_height: media.and_then(|m| m.attr_i32("height")),
        source_bitrate_kbps: media.and_then(|m| m.attr_i32("bitrate")),
        dovi_profile: video.and_then(|v| v.attr_i32("DOVIProfile")),
        dovi_bl_compat_id: video.and_then(|v| v.attr_i32("DOVIBLCompatID")),
        dovi_el_present: video.and_then(|v| v.attr_opt_bool("DOVIELPresent")),
        dovi_rpu_present: video.and_then(|v| v.attr_opt_bool("DOVIRPUPresent")),
        video_color_trc: video.and_then(|v| v.attr("colorTrc")),
        video_bit_depth: video.and_then(|v| v.attr_i32("bitDepth")),
        markers,
        streams,
        chapters,
        has_preview_thumbs: part
            .and_then(|p| p.attr("indexes"))
            .is_some_and(|i| i.split(',').any(|x| x == "sd")),
        part_size: part.and_then(|p| p.attr_i64("size")),
        audio_channels: media.and_then(|m| m.attr_i32("audioChannels")),
    })
}

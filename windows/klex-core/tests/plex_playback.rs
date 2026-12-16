//! Port of `PlexDvAtmosParserTest` plus the downloads' stored `meta.xml`
//! (fixtures in app/src/test/resources/playback and downloads).

mod common;

use klex_core::model::STREAM_AUDIO;
use klex_core::plex::{details, playback_parser};
use klex_core::xml;

fn fx(name: &str) -> String {
    common::fixture(&format!("playback/{name}"))
}

fn details_of(text: &str) -> klex_core::model::PlexDetails {
    let doc = xml::parse(text).unwrap();
    details::parse_details(doc.root_element()).unwrap()
}

#[test]
fn profile7_record_is_parsed() {
    let m = playback_parser::parse_xml(&fx("p7_truehd_atmos.xml"), "9001").unwrap();
    assert_eq!(m.dovi_profile, Some(7));
    assert_eq!(m.dovi_bl_compat_id, Some(6));
    assert_eq!(m.dovi_el_present, Some(true));
    assert_eq!(m.dovi_rpu_present, Some(true));
    assert_eq!(m.hdr_format(), Some("Dolby Vision"));
}

#[test]
fn missing_dovi_attributes_stay_null() {
    let m = playback_parser::parse_xml(&fx("eac3_atmos.xml"), "9002").unwrap();
    assert_eq!(m.dovi_profile, Some(8));
    assert!(m.dovi_bl_compat_id.is_none());
    assert!(m.dovi_el_present.is_none());
    assert!(m.dovi_rpu_present.is_none());
}

#[test]
fn no_dovi_at_all() {
    let text = fx("eac3_atmos.xml").replace(r#" DOVIProfile="8""#, "");
    let m = playback_parser::parse_xml(&text, "9002").unwrap();
    assert!(m.dovi_profile.is_none());
    assert_eq!(m.hdr_format(), Some("HDR10"));
}

#[test]
fn atmos_truehd_from_extended_title() {
    let m = playback_parser::parse_xml(&fx("p7_truehd_atmos.xml"), "9001").unwrap();
    let audio: Vec<_> = m
        .streams
        .iter()
        .filter(|s| s.stream_type == STREAM_AUDIO)
        .collect();
    assert!(audio.iter().find(|s| s.id == "9302").unwrap().atmos);
    assert!(!audio.iter().find(|s| s.id == "9303").unwrap().atmos);
    assert!(!m.streams.iter().find(|s| s.id == "9304").unwrap().atmos);
}

#[test]
fn atmos_eac3_from_stream_profile() {
    let m = playback_parser::parse_xml(&fx("eac3_atmos.xml"), "9002").unwrap();
    assert!(m.streams.iter().find(|s| s.id == "9312").unwrap().atmos);
    assert!(!m.streams.iter().find(|s| s.id == "9313").unwrap().atmos);
}

#[test]
fn details_default_audio_atmos() {
    let d = details_of(&fx("p7_truehd_atmos.xml"));
    assert_eq!(d.audio_codec.as_deref(), Some("truehd"));
    assert_eq!(d.audio_channels, Some(8));
    assert!(d.audio_atmos);
    assert_eq!(d.hdr_format.as_deref(), Some("Dolby Vision"));
    assert!(details_of(&fx("eac3_atmos.xml")).audio_atmos);
}

#[test]
fn details_without_atmos() {
    let text = fx("eac3_atmos.xml").replace(r#"profile="dolby digital plus + dolby atmos" "#, "");
    assert!(!details_of(&text).audio_atmos);
}

#[test]
fn stored_episode_meta() {
    let m =
        playback_parser::parse_xml(&common::fixture("downloads/meta_episode.xml"), "1").unwrap();
    assert_eq!(m.kind, "episode");
    assert!(m.part_key.is_some());
    assert!(m.part_id.is_some());
    assert!(m.parent_index.is_some() && m.index.is_some());
}

#[test]
fn no_item_is_an_error() {
    let err = playback_parser::parse_xml("<MediaContainer/>", "42").unwrap_err();
    assert_eq!(err.to_string(), "No playable item for ratingKey=42");
}

#[test]
fn dtd_is_refused() {
    assert!(
        playback_parser::parse_xml(r#"<!DOCTYPE x [<!ENTITY a "b">]><MediaContainer/>"#, "1")
            .is_err()
    );
}

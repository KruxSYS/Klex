//! Shared helpers: fixtures are read from the Android app's test resources, so both apps are
//! checked against the same sanitised replies.

#![allow(dead_code)]

use std::path::PathBuf;

pub fn fixture(rel: &str) -> String {
    let p = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../../app/src/test/resources")
        .join(rel);
    std::fs::read_to_string(&p).unwrap_or_else(|e| panic!("missing fixture {}: {e}", p.display()))
}

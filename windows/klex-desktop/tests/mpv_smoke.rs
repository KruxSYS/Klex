//! Loads the real libmpv and initialises a handle. Skips (passes with a note) when no libmpv is
//! installed, unless KLEX_REQUIRE_MPV=1, which run-linux.sh / the Windows checks set.

use klex_desktop::mpv::{LoadError, Mpv, MpvLib};

#[test]
fn loads_and_initialises_libmpv() {
    let lib = match MpvLib::load() {
        Ok(lib) => lib,
        Err(e @ LoadError::NotFound(_))
            if std::env::var("KLEX_REQUIRE_MPV").as_deref() != Ok("1") =>
        {
            eprintln!("skipped: {e}");
            return;
        }
        Err(e) => panic!("{e}"),
    };
    assert!(lib.api_version().starts_with("2."));
    let mpv = Mpv::create(lib).unwrap();
    mpv.set_option("vo", "null").unwrap();
    mpv.set_option("ao", "null").unwrap();
    mpv.initialize().unwrap();
    let v = mpv.get_string("mpv-version").unwrap();
    assert!(v.starts_with("mpv"), "{v}");
    assert!(mpv.set_option("no-such-option", "1").is_err());
}

#[test]
fn missing_library_is_a_clear_error() {
    let err = MpvLib::load_from(std::path::Path::new("/nonexistent/libmpv-2.dll"))
        .err()
        .unwrap();
    assert!(matches!(err, LoadError::Broken { .. }), "{err}");
}

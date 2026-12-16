//! Smoke check for the bundled libmpv: loads it, creates and initialises a handle, prints
//! `mpv-version`, and plays a file (if given) with `vo=null`/`ao=null` to its end.
//!
//!   mpv-smoke [file]        exit 0 = ok

use std::time::{Duration, Instant};

use klex_desktop::mpv::{EndReason, Event, Format, Mpv, MpvLib};

fn main() {
    if let Err(e) = run() {
        eprintln!("mpv-smoke: FAIL: {e}");
        std::process::exit(1);
    }
}

fn run() -> Result<(), Box<dyn std::error::Error>> {
    let lib = MpvLib::load()?;
    println!(
        "loaded {} (client API {})",
        lib.path.display(),
        lib.api_version()
    );
    let mpv = Mpv::create(lib)?;
    for (k, v) in [
        ("vo", "null"),
        ("ao", "null"),
        ("idle", "yes"),
        ("terminal", "no"),
    ] {
        mpv.set_option(k, v)?;
    }
    mpv.initialize()?;
    println!(
        "mpv-version: {}",
        mpv.get_string("mpv-version").unwrap_or_default()
    );
    let Some(file) = std::env::args().nth(1) else {
        return Ok(());
    };
    mpv.observe(1, "time-pos", Format::Double)?;
    mpv.command(&["loadfile", &file, "replace"])?;
    let start = Instant::now();
    let mut last_pos = 0.0;
    let mut loaded = false;
    while start.elapsed() < Duration::from_secs(60) {
        match mpv.wait_event(1.0) {
            Event::FileLoaded => {
                loaded = true;
                println!(
                    "loaded: duration={:.2}s video={} audio={}",
                    mpv.get_f64("duration").unwrap_or(0.0),
                    mpv.get_string("video-codec").unwrap_or_default(),
                    mpv.get_string("audio-codec-name").unwrap_or_default()
                );
            }
            Event::Property {
                value: klex_desktop::mpv::PropValue::Double(p),
                ..
            } => last_pos = p,
            Event::EndFile { reason, error } => {
                println!("end: {reason:?} error={error} last time-pos={last_pos:.2}s");
                return if reason == EndReason::Eof && loaded {
                    Ok(())
                } else {
                    Err(format!("playback ended with {reason:?} ({error})").into())
                };
            }
            _ => {}
        }
    }
    Err("timed out".into())
}

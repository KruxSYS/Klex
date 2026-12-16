// Klex for Windows: no console window in release builds.
#![cfg_attr(all(windows, not(debug_assertions)), windows_subsystem = "windows")]

use std::sync::Arc;

use klex_desktop::app::KlexApp;
use klex_desktop::mpv::{Mpv, MpvLib};

fn main() -> eframe::Result {
    let mpv = load_mpv();
    match &mpv {
        Ok(lib) => eprintln!(
            "klex: libmpv loaded: {} ({})",
            mpv_version(lib),
            lib.path.display()
        ),
        Err(e) => eprintln!("klex: libmpv not available: {e}"),
    }
    // ✅ wgpu first: D3D12 (with Windows' WARP software adapter when there is no GPU driver),
    // Vulkan or GL. A VM's display driver offers only OpenGL 1.1, which the glow renderer can't
    // use ("egui_glow requires opengl 2.0+"), so glow is the fallback, not the default.
    let mut last = None;
    for renderer in [eframe::Renderer::Wgpu, eframe::Renderer::Glow] {
        let lib = mpv.clone();
        match eframe::run_native(
            "Klex",
            native_options(renderer),
            Box::new(move |cc| Ok(Box::new(KlexApp::new(cc, lib)))),
        ) {
            Ok(()) => return Ok(()),
            Err(e) => {
                eprintln!("klex: the {renderer:?} renderer failed: {e}");
                last = Some(e);
            }
        }
    }
    Err(last.expect("at least one renderer was tried"))
}

fn native_options(renderer: eframe::Renderer) -> eframe::NativeOptions {
    eframe::NativeOptions {
        renderer,
        viewport: egui::ViewportBuilder::default()
            .with_title("Klex")
            .with_inner_size([1280.0, 720.0])
            .with_min_inner_size([960.0, 540.0]),
        ..Default::default()
    }
}

fn load_mpv() -> Result<Arc<MpvLib>, String> {
    MpvLib::load().map_err(|e| e.to_string())
}

fn mpv_version(lib: &Arc<MpvLib>) -> String {
    Mpv::create(lib.clone())
        .and_then(|m| {
            m.set_option("vo", "null")?;
            m.set_option("ao", "null")?;
            m.initialize()?;
            Ok(m.get_string("mpv-version").unwrap_or_default())
        })
        .unwrap_or_else(|e| e.to_string())
}

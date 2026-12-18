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
    let mut order = vec![eframe::Renderer::Wgpu, eframe::Renderer::Glow];
    // TEST ONLY (debug builds): `KLEX_RENDERER=glow` starts on the fallback renderer directly.
    if cfg!(debug_assertions) && std::env::var("KLEX_RENDERER").as_deref() == Ok("glow") {
        order.remove(0);
    }
    for renderer in order {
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
    let mut wgpu_new = eframe::egui_wgpu::WgpuSetupCreateNew::without_display_handle();
    // ✅ DirectComposition swapchains on D3D12: the only kind that can be transparent, which the
    // player's overlay window (controls over mpv's HDR video window) needs.
    wgpu_new
        .instance_descriptor
        .backend_options
        .dx12
        .presentation_system = eframe::wgpu::Dx12SwapchainKind::DxgiFromVisual;
    eframe::NativeOptions {
        renderer,
        viewport: egui::ViewportBuilder::default()
            .with_title("Klex")
            .with_icon(icon())
            // ✅ egui-wgpu gives surfaces an alpha channel only when the root window is created
            // transparent; the player's overlay viewport needs one (every screen paints its own
            // background, so the main window looks the same).
            .with_transparent(true)
            .with_inner_size([1280.0, 720.0])
            .with_min_inner_size([960.0, 540.0]),
        wgpu_options: eframe::egui_wgpu::WgpuConfiguration {
            wgpu_setup: eframe::egui_wgpu::WgpuSetup::CreateNew(wgpu_new),
            ..Default::default()
        },
        ..Default::default()
    }
}

/// The K (assets/brand/klex-icon.svg, rendered by assets/make-icon.sh).
fn icon() -> egui::IconData {
    let png = include_bytes!("../assets/klex-256.png");
    match image::load_from_memory(png) {
        Ok(img) => {
            let rgba = img.to_rgba8();
            egui::IconData {
                width: rgba.width(),
                height: rgba.height(),
                rgba: rgba.into_raw(),
            }
        }
        Err(_) => egui::IconData::default(),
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

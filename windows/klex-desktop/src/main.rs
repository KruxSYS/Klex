// Klex for Windows: no console window in release builds.
#![cfg_attr(all(windows, not(debug_assertions)), windows_subsystem = "windows")]

use klex_desktop::mpv::{Mpv, MpvLib};

fn main() -> eframe::Result {
    let mpv_status = mpv_status();
    eprintln!("klex: {mpv_status}");
    // ✅ wgpu first: D3D12 (with Windows' WARP software adapter when there is no GPU driver),
    // Vulkan or GL. A VM's display driver offers only OpenGL 1.1, which the glow renderer can't
    // use ("egui_glow requires opengl 2.0+"), so glow is the fallback, not the default.
    let mut last = None;
    for renderer in [eframe::Renderer::Wgpu, eframe::Renderer::Glow] {
        let status = mpv_status.clone();
        match eframe::run_native(
            "Klex",
            native_options(renderer),
            Box::new(move |_cc| Ok(Box::new(Placeholder { mpv_status: status }))),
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

/// Loads libmpv and initialises a handle, for the start-up line.
fn mpv_status() -> String {
    match MpvLib::load() {
        Ok(lib) => {
            let path = lib.path.display().to_string();
            match Mpv::create(lib).and_then(|m| {
                m.set_option("vo", "null")?;
                m.set_option("ao", "null")?;
                m.initialize()?;
                Ok(m.get_string("mpv-version").unwrap_or_default())
            }) {
                Ok(v) => format!("libmpv loaded: {v} ({path})"),
                Err(e) => format!("libmpv found but failed: {e}"),
            }
        }
        Err(e) => format!("libmpv not available: {e}"),
    }
}

struct Placeholder {
    mpv_status: String,
}

impl eframe::App for Placeholder {
    fn ui(&mut self, ui: &mut egui::Ui, _frame: &mut eframe::Frame) {
        let bg = egui::Color32::from_rgb(0x0C, 0x10, 0x16);
        egui::CentralPanel::default()
            .frame(egui::Frame::NONE.fill(bg))
            .show(ui, |ui| {
                ui.vertical_centered(|ui| {
                    ui.add_space(ui.available_height() * 0.35);
                    ui.label(
                        egui::RichText::new("Klex")
                            .size(64.0)
                            .strong()
                            .color(egui::Color32::from_rgb(0xE8, 0xEC, 0xF2)),
                    );
                    ui.label(
                        egui::RichText::new("by KruxSYS")
                            .size(18.0)
                            .color(egui::Color32::from_rgb(0x8E, 0x9B, 0xB0)),
                    );
                    ui.add_space(24.0);
                    ui.label(
                        egui::RichText::new(&self.mpv_status)
                            .size(14.0)
                            .color(egui::Color32::from_rgb(0x22, 0xD3, 0xEE)),
                    );
                });
            });
    }
}

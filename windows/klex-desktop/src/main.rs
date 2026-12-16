fn main() -> eframe::Result {
    eframe::run_native(
        "Klex",
        eframe::NativeOptions::default(),
        Box::new(|_cc| Ok(Box::new(Hello))),
    )
}
struct Hello;
impl eframe::App for Hello {
    fn update(&mut self, ctx: &egui::Context, _f: &mut eframe::Frame) {
        egui::CentralPanel::default().show(ctx, |ui| ui.heading("Klex"));
    }
}

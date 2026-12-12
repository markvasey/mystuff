use eframe::egui;
use onepassword_viewer::ui::OnePasswordViewerApp;

fn main() -> eframe::Result<()> {
    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_title("1PasswordViewer")
            .with_inner_size([1120.0, 720.0])
            .with_min_inner_size([760.0, 520.0]),
        ..Default::default()
    };

    eframe::run_native(
        "1PasswordViewer",
        options,
        Box::new(|cc| Ok(Box::new(OnePasswordViewerApp::new(cc)))),
    )
}

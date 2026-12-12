use crate::settings::AppSettings;
use crate::vault::validate_vault_dir;
use eframe::egui;
use std::path::{Path, PathBuf};

#[derive(Default)]
pub struct VaultPickerActions {
    pub browse_clicked: bool,
    pub add_manual_path: Option<PathBuf>,
    pub unlock_requested: Option<PathBuf>,
    pub remove_vault_path: Option<String>,
    pub settings_changed: bool,
}

#[allow(clippy::too_many_arguments)]
pub fn render_vault_picker(
    ctx: &egui::Context,
    settings: &mut AppSettings,
    settings_path: &Path,
    selected_vault_path: &mut Option<String>,
    password_input: &mut String,
    show_password: &mut bool,
    manual_path_input: &mut String,
    show_manual_add: &mut bool,
    is_unlocking: bool,
    is_browsing: bool,
    error_message: &Option<String>,
    focus_password: &mut bool,
) -> VaultPickerActions {
    let mut actions = VaultPickerActions::default();

    egui::CentralPanel::default().show(ctx, |ui| {
        egui::ScrollArea::vertical().show(ui, |ui| {
            ui.add_space(24.0);
            ui.vertical_centered(|ui| {
                egui::Frame::group(ui.style())
                    .inner_margin(egui::Margin::same(20))
                    .corner_radius(egui::CornerRadius::same(8))
                    .show(ui, |ui| {
                        ui.set_max_width(640.0);
                        ui.set_min_width(480.0);
                        ui.with_layout(egui::Layout::top_down(egui::Align::LEFT), |ui| {
                            // Header
                            ui.horizontal(|ui| {
                                ui.heading("1PasswordViewer");
                                ui.with_layout(
                                    egui::Layout::right_to_left(egui::Align::Center),
                                    |ui| {
                                        let theme_label = if settings.dark_mode {
                                            "Light Theme"
                                        } else {
                                            "Dark Theme"
                                        };
                                        if ui.button(theme_label).clicked() {
                                            settings.dark_mode = !settings.dark_mode;
                                            actions.settings_changed = true;
                                        }
                                    },
                                );
                            });
                            ui.label(
                                egui::RichText::new(
                                    "Local, read-only OpVault decryptor. Passwords are never stored.",
                                )
                                .weak()
                                .small(),
                            );
                            ui.add_space(14.0);

                            // Vault list header + Browse button
                            ui.horizontal(|ui| {
                                ui.strong("Remembered Vaults");
                                ui.with_layout(
                                    egui::Layout::right_to_left(egui::Align::Center),
                                    |ui| {
                                        let browse_btn = ui.add_enabled(
                                            !is_unlocking && !is_browsing,
                                            egui::Button::new("+ Browse for .opvault..."),
                                        );
                                        if browse_btn.clicked() {
                                            actions.browse_clicked = true;
                                        }
                                        if ui
                                            .small_button(if *show_manual_add {
                                                "Hide Path Input"
                                            } else {
                                                "Enter Path"
                                            })
                                            .clicked()
                                        {
                                            *show_manual_add = !*show_manual_add;
                                        }
                                    },
                                );
                            });

                            if *show_manual_add {
                                ui.add_space(6.0);
                                ui.horizontal(|ui| {
                                    let resp = ui.add(
                                        egui::TextEdit::singleline(manual_path_input)
                                            .desired_width(460.0)
                                            .hint_text("/path/to/1Password.opvault"),
                                    );
                                    let enter_add = resp.lost_focus()
                                        && ui.input(|i| i.key_pressed(egui::Key::Enter));
                                    if (ui.button("Add").clicked() || enter_add)
                                        && !manual_path_input.trim().is_empty()
                                    {
                                        actions.add_manual_path =
                                            Some(PathBuf::from(manual_path_input.trim()));
                                    }
                                });
                            }

                            ui.add_space(8.0);

                            // Remembered Vaults list
                            if settings.vaults.is_empty() {
                                egui::Frame::canvas(ui.style())
                                    .inner_margin(egui::Margin::same(14))
                                    .show(ui, |ui| {
                                        ui.label("No remembered vaults yet.");
                                        ui.label(
                                            egui::RichText::new(
                                                "Click \"+ Browse for .opvault...\" or \"Enter Path\" to select a vault folder.",
                                            )
                                            .weak()
                                            .small(),
                                        );
                                    });
                            } else {
                                egui::ScrollArea::vertical()
                                    .max_height(220.0)
                                    .show(ui, |ui| {
                                        let vaults_snapshot = settings.vaults.clone();
                                        for vault in &vaults_snapshot {
                                            let is_selected =
                                                selected_vault_path.as_deref() == Some(vault.path.as_str());
                                            let is_valid =
                                                validate_vault_dir(Path::new(&vault.path)).is_ok();

                                            let stroke = if is_selected {
                                                egui::Stroke::new(
                                                    1.5_f32,
                                                    ui.visuals().selection.stroke.color,
                                                )
                                            } else {
                                                ui.visuals().widgets.noninteractive.bg_stroke
                                            };
                                            let fill = if is_selected {
                                                ui.visuals().selection.bg_fill.linear_multiply(0.35)
                                            } else {
                                                ui.visuals().faint_bg_color
                                            };

                                            let frame_resp = egui::Frame::NONE
                                                .fill(fill)
                                                .stroke(stroke)
                                                .corner_radius(egui::CornerRadius::same(6))
                                                .inner_margin(egui::Margin::same(10))
                                                .show(ui, |ui| {
                                                    ui.horizontal(|ui| {
                                                        if ui
                                                            .radio(is_selected, "")
                                                            .clicked()
                                                        {
                                                            *selected_vault_path =
                                                                Some(vault.path.clone());
                                                            *focus_password = true;
                                                        }

                                                        ui.vertical(|ui| {
                                                            ui.horizontal(|ui| {
                                                                ui.strong(&vault.name);
                                                                if !is_valid {
                                                                    ui.colored_label(
                                                                        egui::Color32::from_rgb(220, 90, 90),
                                                                        "(missing profile.js)",
                                                                    );
                                                                }
                                                            });
                                                            ui.label(
                                                                egui::RichText::new(&vault.path)
                                                                    .small()
                                                                    .weak(),
                                                            );
                                                            if let Some(ref opened) = vault.last_opened {
                                                                ui.label(
                                                                    egui::RichText::new(format!(
                                                                        "Last opened: {opened}"
                                                                    ))
                                                                    .small()
                                                                    .weak(),
                                                                );
                                                            }
                                                        });

                                                        ui.with_layout(
                                                            egui::Layout::right_to_left(
                                                                egui::Align::Center,
                                                            ),
                                                            |ui| {
                                                                if ui
                                                                    .add_enabled(
                                                                        !is_unlocking,
                                                                        egui::Button::new("Remove")
                                                                            .small(),
                                                                    )
                                                                    .clicked()
                                                                {
                                                                    actions.remove_vault_path =
                                                                        Some(vault.path.clone());
                                                                }
                                                            },
                                                        );
                                                    });
                                                });

                                            if frame_resp.response.interact(egui::Sense::click()).clicked() {
                                                *selected_vault_path = Some(vault.path.clone());
                                                *focus_password = true;
                                            }
                                            ui.add_space(6.0);
                                        }
                                    });
                            }

                            ui.add_space(12.0);
                            ui.separator();
                            ui.add_space(10.0);

                            // Selected vault status + Master password input
                            let selected_valid_path = selected_vault_path
                                .as_deref()
                                .map(PathBuf::from)
                                .filter(|p| validate_vault_dir(p).is_ok());

                            if let Some(ref sel_str) = selected_vault_path {
                                if selected_valid_path.is_some() {
                                    ui.colored_label(
                                        egui::Color32::from_rgb(90, 190, 120),
                                        format!("Ready to unlock: {sel_str}"),
                                    );
                                } else {
                                    ui.colored_label(
                                        egui::Color32::from_rgb(220, 90, 90),
                                        format!(
                                            "Invalid vault folder (default/profile.js not found): {sel_str}"
                                        ),
                                    );
                                }
                            } else {
                                ui.label(
                                    egui::RichText::new("Select or browse for a vault above to unlock.")
                                        .weak(),
                                );
                            }

                            ui.add_space(8.0);
                            ui.label(egui::RichText::new("Master Password").strong());
                            ui.add_space(4.0);

                            let can_unlock = selected_valid_path.is_some()
                                && !password_input.is_empty()
                                && !is_unlocking;

                            ui.horizontal(|ui| {
                                let pw_edit = egui::TextEdit::singleline(password_input)
                                    .password(!*show_password)
                                    .desired_width(380.0)
                                    .hint_text("Enter master password (never saved)");
                                let pw_resp = ui.add_enabled(
                                    selected_valid_path.is_some() && !is_unlocking,
                                    pw_edit,
                                );

                                if *focus_password && selected_valid_path.is_some() {
                                    pw_resp.request_focus();
                                    *focus_password = false;
                                }

                                let enter_pressed = pw_resp.lost_focus()
                                    && ui.input(|i| i.key_pressed(egui::Key::Enter));

                                if ui
                                    .button(if *show_password { "Hide" } else { "Show" })
                                    .clicked()
                                {
                                    *show_password = !*show_password;
                                }

                                let unlock_btn = ui.add_enabled(
                                    can_unlock,
                                    egui::Button::new("Unlock Vault"),
                                );

                                if unlock_btn.clicked() || (enter_pressed && can_unlock) {
                                    if let Some(valid_path) = selected_valid_path.clone() {
                                        actions.unlock_requested = Some(valid_path);
                                    }
                                }
                            });

                            if is_unlocking {
                                ui.add_space(10.0);
                                ui.horizontal(|ui| {
                                    ui.spinner();
                                    ui.label("Deriving keys and decrypting vault...");
                                });
                            }

                            if let Some(ref err) = error_message {
                                ui.add_space(10.0);
                                egui::Frame::NONE
                                    .fill(egui::Color32::from_rgba_unmultiplied(200, 50, 50, 40))
                                    .stroke(egui::Stroke::new(
                                        1.0_f32,
                                        egui::Color32::from_rgb(210, 80, 80),
                                    ))
                                    .corner_radius(egui::CornerRadius::same(4))
                                    .inner_margin(egui::Margin::same(8))
                                    .show(ui, |ui| {
                                        ui.colored_label(
                                            egui::Color32::from_rgb(235, 110, 110),
                                            err,
                                        );
                                    });
                            }

                            ui.add_space(14.0);
                            ui.label(
                                egui::RichText::new(format!(
                                    "Settings file: {}",
                                    settings_path.display()
                                ))
                                .small()
                                .weak(),
                            );
                        });
                    });
            });
        });
    });

    actions
}

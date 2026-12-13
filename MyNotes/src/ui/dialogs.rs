use crate::db::{Attachment, NotebookSummary, Stack};
use crate::settings::AppSettings;
use eframe::egui;

#[derive(Debug, Clone)]
pub enum ActiveDialog {
    CreateNotebook {
        name: String,
        stack: String,
        error: Option<String>,
    },
    EditNotebook {
        notebook_id: String,
        old_name: String,
        old_stack: Option<String>,
        name: String,
        stack: String,
        error: Option<String>,
    },
    DeleteNoteConfirm {
        note_id: String,
        title: String,
        notebook_name: String,
        attachment_count: usize,
        permanent: bool,
        typed_confirm: String,
    },
    DeleteNotebookConfirm {
        notebook_id: String,
        notebook_name: String,
        stack_name: Option<String>,
        note_count: usize,
        move_instead_of_delete: bool,
        move_target_id: Option<String>,
        typed_name: String,
    },
    DeleteAttachmentConfirm {
        attachment: Attachment,
    },
    EmptyTrashConfirm {
        trashed_count: usize,
        typed_confirm: String,
    },
    Settings {
        import_dir: String,
        html_sync_dir: String,
        backup_dir: String,
        auto_sync_html: bool,
        auto_backup: bool,
        recent_limit: usize,
        max_html_image_width: u32,
        confirm_reimport: bool,
    },
}

#[derive(Debug, Default)]
pub struct DialogOutcome {
    pub close_dialog: bool,
    pub create_notebook: Option<(String, Option<String>)>,
    pub update_notebook: Option<(String, Option<String>, String, String, Option<String>)>, // (id, old_stack, old_name, new_name, new_stack)
    pub confirm_soft_delete_note: Option<String>,
    pub confirm_permanent_delete_note: Option<String>,
    pub confirm_delete_notebook: Option<(String, Option<String>)>, // (notebook_id, move_notes_to)
    pub confirm_delete_attachment: Option<Attachment>,
    pub confirm_empty_trash: bool,
    pub save_settings: Option<(String, String, String, bool, bool, usize, u32)>,
    pub browse_import_dir: bool,
    pub browse_html_sync_dir: bool,
    pub browse_backup_dir: bool,
    pub start_import: bool,
    pub start_clean_reimport: bool,
    pub start_incremental_sync: bool,
    pub start_force_full_sync: bool,
    pub start_backup: bool,
}

pub fn render_active_dialog(
    ctx: &egui::Context,
    dialog: &mut ActiveDialog,
    stacks: &[Stack],
    notebooks: &[NotebookSummary],
    busy_background_task: bool,
) -> DialogOutcome {
    let mut outcome = DialogOutcome::default();

    match dialog {
        ActiveDialog::CreateNotebook { name, stack, error } => {
            egui::Window::new("Create New Notebook")
                .collapsible(false)
                .resizable(false)
                .anchor(egui::Align2::CENTER_CENTER, [0.0, 0.0])
                .show(ctx, |ui| {
                    ui.set_min_width(360.0);
                    ui.label("Notebook Name:");
                    let resp = ui.add(
                        egui::TextEdit::singleline(name)
                            .desired_width(f32::INFINITY)
                            .hint_text("e.g., Holiday 2027"),
                    );
                    if resp.gained_focus() || name.is_empty() {
                        // Let user type naturally
                    }
                    ui.add_space(6.0);
                    ui.label("Stack (optional — leave blank for unstacked):");
                    ui.add(
                        egui::TextEdit::singleline(stack)
                            .desired_width(f32::INFINITY)
                            .hint_text("Existing or new stack name..."),
                    );
                    if !stacks.is_empty() {
                        ui.horizontal_wrapped(|ui| {
                            ui.label(egui::RichText::new("Existing stacks:").small().weak());
                            for st in stacks.iter().take(12) {
                                if ui.small_button(&st.name).clicked() {
                                    *stack = st.name.clone();
                                }
                            }
                        });
                    }
                    if let Some(err) = error {
                        ui.add_space(4.0);
                        ui.colored_label(egui::Color32::from_rgb(220, 90, 90), err.as_str());
                    }
                    ui.add_space(10.0);
                    ui.horizontal(|ui| {
                        let can_submit = !name.trim().is_empty();
                        if ui
                            .add_enabled(can_submit, egui::Button::new("Create Notebook"))
                            .clicked()
                        {
                            let st_opt = if stack.trim().is_empty() {
                                None
                            } else {
                                Some(stack.trim().to_string())
                            };
                            outcome.create_notebook = Some((name.trim().to_string(), st_opt));
                        }
                        if ui.button("Cancel").clicked() {
                            outcome.close_dialog = true;
                        }
                    });
                });
        }

        ActiveDialog::EditNotebook {
            notebook_id,
            old_name,
            old_stack,
            name,
            stack,
            error,
        } => {
            egui::Window::new("Edit Notebook")
                .collapsible(false)
                .resizable(false)
                .anchor(egui::Align2::CENTER_CENTER, [0.0, 0.0])
                .show(ctx, |ui| {
                    ui.set_min_width(360.0);
                    ui.label("Notebook Name:");
                    ui.add(egui::TextEdit::singleline(name).desired_width(f32::INFINITY));
                    ui.add_space(6.0);
                    ui.label("Stack (optional — leave blank for unstacked):");
                    ui.add(egui::TextEdit::singleline(stack).desired_width(f32::INFINITY));
                    if !stacks.is_empty() {
                        ui.horizontal_wrapped(|ui| {
                            ui.label(egui::RichText::new("Existing stacks:").small().weak());
                            if ui.small_button("(None)").clicked() {
                                stack.clear();
                            }
                            for st in stacks.iter().take(12) {
                                if ui.small_button(&st.name).clicked() {
                                    *stack = st.name.clone();
                                }
                            }
                        });
                    }
                    if let Some(err) = error {
                        ui.add_space(4.0);
                        ui.colored_label(egui::Color32::from_rgb(220, 90, 90), err.as_str());
                    }
                    ui.add_space(10.0);
                    ui.horizontal(|ui| {
                        let can_submit = !name.trim().is_empty();
                        if ui
                            .add_enabled(can_submit, egui::Button::new("Save Changes"))
                            .clicked()
                        {
                            let new_st = if stack.trim().is_empty() {
                                None
                            } else {
                                Some(stack.trim().to_string())
                            };
                            outcome.update_notebook = Some((
                                notebook_id.clone(),
                                old_stack.clone(),
                                old_name.clone(),
                                name.trim().to_string(),
                                new_st,
                            ));
                        }
                        if ui.button("Cancel").clicked() {
                            outcome.close_dialog = true;
                        }
                    });
                });
        }

        ActiveDialog::DeleteNoteConfirm {
            note_id,
            title,
            notebook_name,
            attachment_count,
            permanent,
            typed_confirm,
        } => {
            let win_title = if *permanent {
                "⚠ Permanently Delete Note?"
            } else {
                "⚠ Move Note to Trash?"
            };
            egui::Window::new(win_title)
                .collapsible(false)
                .resizable(false)
                .anchor(egui::Align2::CENTER_CENTER, [0.0, 0.0])
                .show(ctx, |ui| {
                    ui.set_min_width(400.0);
                    ui.label(egui::RichText::new(format!("Note: {title}")).strong());
                    ui.label(format!("Notebook: {notebook_name}"));
                    if *attachment_count > 0 {
                        ui.label(format!("Attachments: {attachment_count}"));
                    }
                    ui.add_space(6.0);

                    if *permanent {
                        ui.colored_label(
                            egui::Color32::from_rgb(225, 90, 90),
                            "This will permanently erase the note from the database. This action cannot be undone.",
                        );
                        ui.add_space(6.0);
                        ui.label("Type DELETE to confirm permanent deletion:");
                        ui.add(
                            egui::TextEdit::singleline(typed_confirm)
                                .desired_width(f32::INFINITY)
                                .hint_text("DELETE"),
                        );
                    } else {
                        ui.label(
                            "The note will be moved to Trash and removed from the Dropbox HTML Notes folder. You can restore it later from Trash.",
                        );
                    }

                    ui.add_space(10.0);
                    ui.horizontal(|ui| {
                        if *permanent {
                            let ok = typed_confirm.trim() == "DELETE";
                            if ui
                                .add_enabled(
                                    ok,
                                    egui::Button::new(
                                        egui::RichText::new("Delete Permanently")
                                            .color(egui::Color32::from_rgb(235, 95, 95)),
                                    ),
                                )
                                .clicked()
                            {
                                outcome.confirm_permanent_delete_note = Some(note_id.clone());
                                outcome.close_dialog = true;
                            }
                        } else if ui
                            .button(
                                egui::RichText::new("Move to Trash")
                                    .color(egui::Color32::from_rgb(235, 110, 90)),
                            )
                            .clicked()
                        {
                            outcome.confirm_soft_delete_note = Some(note_id.clone());
                            outcome.close_dialog = true;
                        }

                        if ui.button("Cancel").clicked() {
                            outcome.close_dialog = true;
                        }
                    });
                });
        }

        ActiveDialog::DeleteNotebookConfirm {
            notebook_id,
            notebook_name,
            stack_name,
            note_count,
            move_instead_of_delete,
            move_target_id,
            typed_name,
        } => {
            egui::Window::new("⚠ Confirm Notebook Deletion")
                .collapsible(false)
                .resizable(false)
                .anchor(egui::Align2::CENTER_CENTER, [0.0, 0.0])
                .show(ctx, |ui| {
                    ui.set_min_width(440.0);
                    let display = match stack_name {
                        Some(st) => format!("{st} / {notebook_name}"),
                        None => notebook_name.clone(),
                    };
                    ui.label(egui::RichText::new(format!("Notebook: {display}")).strong());
                    ui.label(format!("Contains {note_count} active note(s)."));
                    ui.add_space(8.0);

                    let other_notebooks: Vec<&NotebookSummary> = notebooks
                        .iter()
                        .filter(|n| n.id != *notebook_id)
                        .collect();

                    if *note_count > 0 {
                        if !other_notebooks.is_empty() {
                            ui.radio_value(
                                move_instead_of_delete,
                                true,
                                format!("Move all {note_count} notes to another notebook first (Recommended)"),
                            );
                            if *move_instead_of_delete {
                                if move_target_id.is_none() {
                                    *move_target_id =
                                        other_notebooks.first().map(|n| n.id.clone());
                                }
                                let sel_label = other_notebooks
                                    .iter()
                                    .find(|n| move_target_id.as_deref() == Some(n.id.as_str()))
                                    .map(|n| n.name.clone())
                                    .unwrap_or_else(|| "Select notebook...".to_string());
                                ui.indent("move_nb_indent", |ui| {
                                    egui::ComboBox::from_id_salt("move_target_nb")
                                        .selected_text(sel_label)
                                        .width(260.0)
                                        .show_ui(ui, |ui| {
                                            for nb in &other_notebooks {
                                                let lbl = match &nb.stack_name {
                                                    Some(st) => format!("{st} / {}", nb.name),
                                                    None => nb.name.clone(),
                                                };
                                                ui.selectable_value(
                                                    move_target_id,
                                                    Some(nb.id.clone()),
                                                    lbl,
                                                );
                                            }
                                        });
                                });
                            }
                            ui.add_space(4.0);
                        } else {
                            *move_instead_of_delete = false;
                        }

                        ui.radio_value(
                            move_instead_of_delete,
                            false,
                            format!(
                                "Permanently delete notebook AND all {note_count} notes (cannot be undone)"
                            ),
                        );

                        if !*move_instead_of_delete {
                            ui.add_space(6.0);
                            ui.colored_label(
                                egui::Color32::from_rgb(230, 90, 90),
                                format!(
                                    "Type the exact notebook name \"{notebook_name}\" to confirm permanent deletion:"
                                ),
                            );
                            ui.add(
                                egui::TextEdit::singleline(typed_name)
                                    .desired_width(f32::INFINITY)
                                    .hint_text(notebook_name.as_str()),
                            );
                        }
                    } else {
                        ui.label("This notebook is empty. Are you sure you want to delete it?");
                    }

                    ui.add_space(10.0);
                    ui.horizontal(|ui| {
                        let enabled = if *note_count == 0 {
                            true
                        } else if *move_instead_of_delete {
                            move_target_id.is_some()
                        } else {
                            typed_name.trim() == notebook_name.as_str()
                        };

                        let btn_text = if *note_count > 0 && *move_instead_of_delete {
                            "Move Notes & Delete Notebook".to_string()
                        } else if *note_count > 0 {
                            format!("Permanently Delete Notebook & {note_count} Notes")
                        } else {
                            "Delete Empty Notebook".to_string()
                        };

                        if ui
                            .add_enabled(
                                enabled,
                                egui::Button::new(
                                    egui::RichText::new(btn_text)
                                        .color(egui::Color32::from_rgb(235, 95, 95)),
                                ),
                            )
                            .clicked()
                        {
                            let target = if *note_count > 0 && *move_instead_of_delete {
                                move_target_id.clone()
                            } else {
                                None
                            };
                            outcome.confirm_delete_notebook =
                                Some((notebook_id.clone(), target));
                            outcome.close_dialog = true;
                        }
                        if ui.button("Cancel").clicked() {
                            outcome.close_dialog = true;
                        }
                    });
                });
        }

        ActiveDialog::DeleteAttachmentConfirm { attachment } => {
            egui::Window::new("⚠ Remove Attachment?")
                .collapsible(false)
                .resizable(false)
                .anchor(egui::Align2::CENTER_CENTER, [0.0, 0.0])
                .show(ctx, |ui| {
                    ui.set_min_width(360.0);
                    ui.label(egui::RichText::new(&attachment.filename).strong());
                    ui.label(format!(
                        "{} ({})",
                        attachment.mime_type,
                        attachment.human_size()
                    ));
                    ui.add_space(6.0);
                    ui.label("Remove this attachment from the note?");
                    ui.add_space(10.0);
                    ui.horizontal(|ui| {
                        if ui
                            .button(
                                egui::RichText::new("Remove Attachment")
                                    .color(egui::Color32::from_rgb(235, 95, 95)),
                            )
                            .clicked()
                        {
                            outcome.confirm_delete_attachment = Some(attachment.clone());
                            outcome.close_dialog = true;
                        }
                        if ui.button("Cancel").clicked() {
                            outcome.close_dialog = true;
                        }
                    });
                });
        }

        ActiveDialog::EmptyTrashConfirm {
            trashed_count,
            typed_confirm,
        } => {
            egui::Window::new("⚠ Empty Trash?")
                .collapsible(false)
                .resizable(false)
                .anchor(egui::Align2::CENTER_CENTER, [0.0, 0.0])
                .show(ctx, |ui| {
                    ui.set_min_width(380.0);
                    ui.colored_label(
                        egui::Color32::from_rgb(230, 90, 90),
                        format!(
                            "This will permanently delete all {trashed_count} note(s) in Trash. This cannot be undone."
                        ),
                    );
                    ui.add_space(6.0);
                    ui.label("Type EMPTY to confirm:");
                    ui.add(
                        egui::TextEdit::singleline(typed_confirm)
                            .desired_width(f32::INFINITY)
                            .hint_text("EMPTY"),
                    );
                    ui.add_space(10.0);
                    ui.horizontal(|ui| {
                        let ok = typed_confirm.trim() == "EMPTY";
                        if ui
                            .add_enabled(
                                ok,
                                egui::Button::new(
                                    egui::RichText::new("Empty Trash Permanently")
                                        .color(egui::Color32::from_rgb(235, 95, 95)),
                                ),
                            )
                            .clicked()
                        {
                            outcome.confirm_empty_trash = true;
                            outcome.close_dialog = true;
                        }
                        if ui.button("Cancel").clicked() {
                            outcome.close_dialog = true;
                        }
                    });
                });
        }

        ActiveDialog::Settings {
            import_dir,
            html_sync_dir,
            backup_dir,
            auto_sync_html,
            auto_backup,
            recent_limit,
            max_html_image_width,
            confirm_reimport,
        } => {
            egui::Window::new("Settings, Import, Backup & Dropbox HTML Sync")
                .collapsible(false)
                .resizable(false)
                .anchor(egui::Align2::CENTER_CENTER, [0.0, 0.0])
                .show(ctx, |ui| {
                    ui.set_min_width(540.0);

                    ui.strong("Directories");
                    ui.add_space(4.0);

                    ui.label("Evernote Backup Source Folder (read-only enex/ & en_backup.db):");
                    ui.horizontal(|ui| {
                        ui.add(
                            egui::TextEdit::singleline(import_dir)
                                .desired_width(ui.available_width() - 80.0),
                        );
                        if ui.button("Browse...").clicked() {
                            outcome.browse_import_dir = true;
                        }
                    });

                    ui.add_space(6.0);
                    ui.label("Dropbox HTML Mirror Folder (Notes/ with stack subfolders):");
                    ui.horizontal(|ui| {
                        ui.add(
                            egui::TextEdit::singleline(html_sync_dir)
                                .desired_width(ui.available_width() - 80.0),
                        );
                        if ui.button("Browse...").clicked() {
                            outcome.browse_html_sync_dir = true;
                        }
                    });

                    ui.add_space(6.0);
                    ui.label("Dropbox Data Backup Folder (mynotes.db, blobs/, settings.json):");
                    ui.horizontal(|ui| {
                        ui.add(
                            egui::TextEdit::singleline(backup_dir)
                                .desired_width(ui.available_width() - 80.0),
                        );
                        if ui.button("Browse...").clicked() {
                            outcome.browse_backup_dir = true;
                        }
                    });

                    ui.add_space(8.0);
                    ui.checkbox(
                        auto_sync_html,
                        "Automatically sync HTML file to Dropbox Notes/ on every save or delete",
                    );
                    ui.checkbox(
                        auto_backup,
                        "Automatically back up local DB, blobs & settings to Dropbox Backup/ after changes",
                    );

                    ui.horizontal(|ui| {
                        ui.label("Recent notes count:");
                        ui.add(egui::DragValue::new(recent_limit).range(10..=500));
                        ui.separator();
                        ui.label("Max HTML inline image width (px):");
                        ui.add(egui::DragValue::new(max_html_image_width).range(400..=4000));
                    });

                    ui.separator();
                    ui.strong("Actions");
                    ui.add_space(4.0);

                    ui.add_enabled_ui(!busy_background_task, |ui| {
                        ui.horizontal_wrapped(|ui| {
                            if ui.button("📥 Import Evernote ENEX").clicked() {
                                outcome.start_import = true;
                                outcome.close_dialog = true;
                            }
                            if ui
                                .button("🔄 Sync HTML (Incremental)")
                                .on_hover_text("Only exports new, modified, or missing HTML files")
                                .clicked()
                            {
                                outcome.start_incremental_sync = true;
                                outcome.close_dialog = true;
                            }
                            if ui
                                .button("Rebuild All HTML")
                                .on_hover_text("Force re-render every note HTML file from scratch")
                                .clicked()
                            {
                                outcome.start_force_full_sync = true;
                                outcome.close_dialog = true;
                            }
                            if ui
                                .button("💾 Backup Now")
                                .on_hover_text("Copy SQLite snapshot, new blobs, and settings.json to Dropbox Backup/")
                                .clicked()
                            {
                                outcome.start_backup = true;
                                outcome.close_dialog = true;
                            }
                        });

                        ui.add_space(4.0);
                        ui.checkbox(
                            confirm_reimport,
                            "Enable clean re-import (replaces existing local database before importing)",
                        );
                        if *confirm_reimport
                            && ui
                                .button(
                                    egui::RichText::new("⚠ Wipe Local DB & Re-Import All ENEX")
                                        .color(egui::Color32::from_rgb(230, 95, 95)),
                                )
                                .clicked()
                        {
                            outcome.start_clean_reimport = true;
                            outcome.close_dialog = true;
                        }
                    });

                    ui.separator();
                    ui.horizontal(|ui| {
                        if ui.button("Save Settings").clicked() {
                            outcome.save_settings = Some((
                                import_dir.trim().to_string(),
                                html_sync_dir.trim().to_string(),
                                backup_dir.trim().to_string(),
                                *auto_sync_html,
                                *auto_backup,
                                *recent_limit,
                                *max_html_image_width,
                            ));
                            outcome.close_dialog = true;
                        }
                        if ui.button("Close").clicked() {
                            outcome.close_dialog = true;
                        }
                    });
                });
        }
    }

    outcome
}

impl ActiveDialog {
    pub fn settings_from(s: &AppSettings) -> Self {
        Self::Settings {
            import_dir: s.import_dir.clone(),
            html_sync_dir: s.html_sync_dir.clone(),
            backup_dir: s.backup_dir.clone(),
            auto_sync_html: s.auto_sync_html,
            auto_backup: s.auto_backup,
            recent_limit: s.recent_limit,
            max_html_image_width: s.max_html_image_width,
            confirm_reimport: false,
        }
    }
}

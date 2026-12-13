use crate::db::{Attachment, BlobStore, NoteDetail, NotebookSummary};
use crate::html_sync::renderer::format_short_date;
use crate::settings::EditorMode;
use crate::ui::image_cache::ImageCache;
use crate::ui::rich_view::{render_markdown_preview, toggle_markdown_checkbox, RichViewAction};
use eframe::egui;

#[derive(Debug, Default)]
pub struct EditorPanelAction {
    pub save_requested: bool,
    pub dirty_marked: bool,
    pub notebook_changed: Option<String>,
    pub editor_mode_changed: Option<EditorMode>,
    pub delete_note_requested: bool,
    pub restore_note_requested: bool,
    pub permanent_delete_requested: bool,
    pub attach_file_requested: bool,
    pub open_attachment_sha: Option<String>,
    pub save_attachment_copy: Option<Attachment>,
    pub delete_attachment_requested: Option<Attachment>,
    pub open_html_requested: bool,
    pub open_url: Option<String>,
    pub create_note_requested: bool,
    pub import_requested: bool,
}

#[allow(clippy::too_many_arguments)]
pub fn render_editor_panel(
    ctx: &egui::Context,
    active_note: Option<&NoteDetail>,
    draft_title: &mut String,
    draft_body: &mut String,
    draft_notebook_id: &mut String,
    is_dirty: bool,
    editor_mode: EditorMode,
    notebooks: &[NotebookSummary],
    blobs: &BlobStore,
    image_cache: &mut ImageCache,
    db_is_empty: bool,
    import_dir_exists: bool,
) -> EditorPanelAction {
    let mut action = EditorPanelAction::default();

    egui::CentralPanel::default().show(ctx, |ui| {
        let Some(note) = active_note else {
            render_empty_state(ui, db_is_empty, import_dir_exists, &mut action);
            return;
        };

        let is_trashed = note.is_deleted;

        // Trash banner if viewing a trashed note
        if is_trashed {
            egui::Frame::group(ui.style())
                .fill(egui::Color32::from_rgba_unmultiplied(210, 140, 30, 35))
                .inner_margin(egui::Margin::symmetric(10, 6))
                .show(ui, |ui| {
                    ui.horizontal(|ui| {
                        ui.strong("This note is in Trash.");
                        ui.label("Restore it to edit or re-sync to Dropbox Notes.");
                        ui.with_layout(
                            egui::Layout::right_to_left(egui::Align::Center),
                            |ui| {
                                if ui
                                    .button(
                                        egui::RichText::new("Delete Permanently...")
                                            .color(egui::Color32::from_rgb(220, 90, 90)),
                                    )
                                    .clicked()
                                {
                                    action.permanent_delete_requested = true;
                                }
                                if ui.button("Restore Note").clicked() {
                                    action.restore_note_requested = true;
                                }
                            },
                        );
                    });
                });
            ui.add_space(6.0);
        }

        // Top Note Header: Editable Title + Save + Delete
        ui.horizontal(|ui| {
            let title_resp = ui.add_enabled(
                !is_trashed,
                egui::TextEdit::singleline(draft_title)
                    .font(egui::TextStyle::Heading)
                    .desired_width((ui.available_width() - 280.0).max(160.0))
                    .hint_text("Note title..."),
            );
            if title_resp.changed() {
                action.dirty_marked = true;
            }

            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                if !is_trashed {
                    if ui
                        .button(
                            egui::RichText::new("🗑 Delete...")
                                .color(egui::Color32::from_rgb(220, 90, 90)),
                        )
                        .on_hover_text("Move note to Trash (requires confirmation)")
                        .clicked()
                    {
                        action.delete_note_requested = true;
                    }

                    if ui
                        .button("🌐 HTML")
                        .on_hover_text("Open synced HTML file in default browser")
                        .clicked()
                    {
                        action.open_html_requested = true;
                    }

                    let save_label = if is_dirty { "💾 Save*" } else { "✓ Saved" };
                    let save_btn = ui
                        .add_enabled(is_dirty, egui::Button::new(save_label))
                        .on_hover_text("Save note & sync HTML (Ctrl+S)");
                    if save_btn.clicked() {
                        action.save_requested = true;
                    }
                }
            });
        });

        ui.add_space(4.0);

        // Metadata & Mode bar
        ui.horizontal(|ui| {
            ui.label(egui::RichText::new("Notebook:").small().weak());
            let current_nb_label = notebooks
                .iter()
                .find(|n| n.id == *draft_notebook_id)
                .map(|n| match &n.stack_name {
                    Some(st) => format!("{st} / {}", n.name),
                    None => n.name.clone(),
                })
                .unwrap_or_else(|| note.notebook_name.clone());

            ui.add_enabled_ui(!is_trashed, |ui| {
                egui::ComboBox::from_id_salt("note_notebook_combo")
                    .selected_text(current_nb_label)
                    .width(220.0)
                    .show_ui(ui, |ui| {
                        for nb in notebooks {
                            let lbl = match &nb.stack_name {
                                Some(st) => format!("{st} / {}", nb.name),
                                None => nb.name.clone(),
                            };
                            if ui
                                .selectable_value(draft_notebook_id, nb.id.clone(), lbl)
                                .changed()
                            {
                                action.notebook_changed = Some(nb.id.clone());
                            }
                        }
                    });
            });

            ui.separator();
            ui.label(
                egui::RichText::new(format!(
                    "Created {}  ·  Updated {}",
                    format_short_date(&note.created_at),
                    format_short_date(&note.updated_at)
                ))
                .small()
                .weak(),
            );

            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                for (mode, lbl) in [
                    (EditorMode::Preview, "Preview"),
                    (EditorMode::Split, "Split"),
                    (EditorMode::Edit, "Edit"),
                ] {
                    if ui.selectable_label(editor_mode == mode, lbl).clicked() {
                        action.editor_mode_changed = Some(mode);
                    }
                }
            });
        });

        // Formatting toolbar when editing
        if !is_trashed && matches!(editor_mode, EditorMode::Edit | EditorMode::Split) {
            ui.add_space(2.0);
            ui.horizontal_wrapped(|ui| {
                if ui.small_button("H1").on_hover_text("Insert Heading 1").clicked() {
                    append_snippet(draft_body, "\n# Heading\n");
                    action.dirty_marked = true;
                }
                if ui.small_button("H2").on_hover_text("Insert Heading 2").clicked() {
                    append_snippet(draft_body, "\n## Subheading\n");
                    action.dirty_marked = true;
                }
                if ui.small_button("B").on_hover_text("Insert Bold").clicked() {
                    append_snippet(draft_body, "**bold**");
                    action.dirty_marked = true;
                }
                if ui.small_button("I").on_hover_text("Insert Italic").clicked() {
                    append_snippet(draft_body, "*italic*");
                    action.dirty_marked = true;
                }
                if ui.small_button("`Code`").on_hover_text("Insert Code Block").clicked() {
                    append_snippet(draft_body, "\n```\ncode\n```\n");
                    action.dirty_marked = true;
                }
                if ui.small_button("• List").on_hover_text("Insert Bullet Item").clicked() {
                    append_snippet(draft_body, "\n- ");
                    action.dirty_marked = true;
                }
                if ui.small_button("☑ Todo").on_hover_text("Insert Checkbox Item").clicked() {
                    append_snippet(draft_body, "\n- [ ] ");
                    action.dirty_marked = true;
                }
                if ui.small_button("Table").on_hover_text("Insert Markdown Table").clicked() {
                    append_snippet(
                        draft_body,
                        "\n| Column 1 | Column 2 |\n| --- | --- |\n| Value 1 | Value 2 |\n",
                    );
                    action.dirty_marked = true;
                }
                if ui.small_button("🔗 Link").on_hover_text("Insert Web Link").clicked() {
                    append_snippet(draft_body, "[Link text](https://example.com)");
                    action.dirty_marked = true;
                }
                ui.separator();
                if ui
                    .small_button("📎 Attach File...")
                    .on_hover_text("Attach an image, PDF, or document to this note")
                    .clicked()
                {
                    action.attach_file_requested = true;
                }
            });
        }

        ui.separator();

        // Reserve space at bottom for attachments strip if present
        let att_strip_height = if note.attachments.is_empty() { 0.0 } else { 78.0 };
        let body_height = (ui.available_height() - att_strip_height).max(160.0);

        // Main Body: Edit / Preview / Split
        let effective_mode = if is_trashed {
            EditorMode::Preview
        } else {
            editor_mode
        };

        ui.allocate_ui(egui::vec2(ui.available_width(), body_height), |ui| {
            match effective_mode {
                EditorMode::Edit => {
                    render_editor_pane(ui, draft_body, &mut action);
                }
                EditorMode::Preview => {
                    render_preview_pane(
                        ui,
                        draft_body,
                        &note.attachments,
                        blobs,
                        image_cache,
                        !is_trashed,
                        &mut action,
                    );
                }
                EditorMode::Split => {
                    ui.columns(2, |cols| {
                        render_editor_pane(&mut cols[0], draft_body, &mut action);
                        render_preview_pane(
                            &mut cols[1],
                            draft_body,
                            &note.attachments,
                            blobs,
                            image_cache,
                            true,
                            &mut action,
                        );
                    });
                }
            }
        });

        // Attachments Strip
        if !note.attachments.is_empty() {
            ui.separator();
            ui.horizontal(|ui| {
                ui.strong(format!("Attachments ({})", note.attachments.len()));
                if !is_trashed && ui.small_button("+ Attach...").clicked() {
                    action.attach_file_requested = true;
                }
            });
            egui::ScrollArea::horizontal()
                .id_salt("attachments_strip_scroll")
                .max_height(46.0)
                .show(ui, |ui| {
                    ui.horizontal(|ui| {
                        for att in &note.attachments {
                            egui::Frame::group(ui.style())
                                .inner_margin(egui::Margin::symmetric(8, 4))
                                .show(ui, |ui| {
                                    ui.horizontal(|ui| {
                                        let icon = if att.is_image() {
                                            "🖼"
                                        } else if att.mime_type == "application/pdf" {
                                            "📄"
                                        } else {
                                            "📎"
                                        };
                                        ui.label(format!("{icon} {}", att.filename));
                                        ui.label(
                                            egui::RichText::new(format!("({})", att.human_size()))
                                                .small()
                                                .weak(),
                                        );
                                        if ui
                                            .small_button("Open")
                                            .on_hover_text("Open with system viewer")
                                            .clicked()
                                        {
                                            action.open_attachment_sha = Some(att.sha256.clone());
                                        }
                                        if ui
                                            .small_button("Save")
                                            .on_hover_text("Export copy to disk")
                                            .clicked()
                                        {
                                            action.save_attachment_copy = Some(att.clone());
                                        }
                                        if !is_trashed
                                            && ui
                                                .small_button("✕")
                                                .on_hover_text("Remove attachment (requires confirmation)")
                                                .clicked()
                                        {
                                            action.delete_attachment_requested = Some(att.clone());
                                        }
                                    });
                                });
                        }
                    });
                });
        }
    });

    action
}

fn render_editor_pane(
    ui: &mut egui::Ui,
    draft_body: &mut String,
    action: &mut EditorPanelAction,
) {
    let avail = ui.available_size();
    egui::ScrollArea::vertical()
        .id_salt("note_editor_scroll")
        .auto_shrink([false, false])
        .show(ui, |ui| {
            let edit = egui::TextEdit::multiline(draft_body)
                .font(egui::TextStyle::Monospace)
                .desired_width(f32::INFINITY)
                .desired_rows(((avail.y / 18.0) as usize).max(16))
                .lock_focus(true)
                .hint_text("Write your note in Markdown...");
            if ui.add(edit).changed() {
                action.dirty_marked = true;
            }
        });
}

fn render_preview_pane(
    ui: &mut egui::Ui,
    draft_body: &mut String,
    attachments: &[Attachment],
    blobs: &BlobStore,
    image_cache: &mut ImageCache,
    allow_checkbox_toggle: bool,
    action: &mut EditorPanelAction,
) {
    egui::ScrollArea::vertical()
        .id_salt("note_preview_scroll")
        .auto_shrink([false, false])
        .show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            if let Some(rv_act) = render_markdown_preview(
                ui,
                draft_body,
                attachments,
                blobs,
                image_cache,
                allow_checkbox_toggle,
            ) {
                match rv_act {
                    RichViewAction::ToggleCheckbox(idx) => {
                        *draft_body = toggle_markdown_checkbox(draft_body, idx);
                        action.dirty_marked = true;
                        action.save_requested = true;
                    }
                    RichViewAction::OpenAttachment(sha) => {
                        action.open_attachment_sha = Some(sha);
                    }
                    RichViewAction::OpenUrl(url) => {
                        action.open_url = Some(url);
                    }
                }
            }
        });
}

fn render_empty_state(
    ui: &mut egui::Ui,
    db_is_empty: bool,
    import_dir_exists: bool,
    action: &mut EditorPanelAction,
) {
    ui.vertical_centered(|ui| {
        ui.add_space(80.0);
        ui.heading("MyNotes");
        ui.add_space(8.0);
        if db_is_empty {
            ui.label("Your local notes database is currently empty.");
            ui.add_space(12.0);
            if import_dir_exists {
                if ui
                    .button("📥 Import Evernote Backup (enex/) Now")
                    .clicked()
                {
                    action.import_requested = true;
                }
                ui.add_space(6.0);
                ui.label(
                    egui::RichText::new(
                        "Reads .enex files safely (read-only) into ~/.local/share/mynotes",
                    )
                    .small()
                    .weak(),
                );
            }
            ui.add_space(12.0);
            if ui.button("+ Create Your First Note").clicked() {
                action.create_note_requested = true;
            }
        } else {
            ui.label(egui::RichText::new("Select a note from the list, or create a new one.").weak());
            ui.add_space(10.0);
            if ui.button("+ New Note (Ctrl+N)").clicked() {
                action.create_note_requested = true;
            }
        }
    });
}

fn append_snippet(body: &mut String, snippet: &str) {
    if !body.is_empty() && !body.ends_with('\n') && snippet.starts_with('\n') {
        body.push_str(snippet);
    } else if !body.is_empty() && !body.ends_with(' ') && !body.ends_with('\n') && !snippet.starts_with('\n') {
        body.push(' ');
        body.push_str(snippet);
    } else {
        body.push_str(snippet);
    }
}

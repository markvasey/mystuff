use crate::db::{NoteFilter, NoteSummary, SortOrder};
use crate::html_sync::renderer::format_short_date;
use eframe::egui;

#[derive(Debug, Default)]
pub struct NotesPanelAction {
    pub select_note_id: Option<String>,
    pub search_changed: bool,
    pub sort_changed: bool,
    pub create_note_requested: bool,
    pub collapse_requested: bool,
}

#[allow(clippy::too_many_arguments)]
pub fn render_notes_panel(
    ctx: &egui::Context,
    header_title: &str,
    notes: &[NoteSummary],
    selected_filter: &NoteFilter,
    selected_note_id: Option<&str>,
    search_query: &mut String,
    sort_order: &mut SortOrder,
    focus_search: &mut bool,
) -> NotesPanelAction {
    let mut action = NotesPanelAction::default();
    let show_notebook_badge = !matches!(selected_filter, NoteFilter::Notebook(_));

    egui::SidePanel::left("notes_panel")
        .resizable(true)
        .default_width(290.0)
        .min_width(220.0)
        .max_width(480.0)
        .show(ctx, |ui| {
            ui.add_space(4.0);
            ui.horizontal(|ui| {
                ui.add(
                    egui::Label::new(
                        egui::RichText::new(format!("{header_title} ({})", notes.len())).strong(),
                    )
                    .truncate(),
                );
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if ui
                        .small_button("«")
                        .on_hover_text("Collapse Notes list (Ctrl+2)")
                        .clicked()
                    {
                        action.collapse_requested = true;
                    }
                    if !matches!(selected_filter, NoteFilter::Trash)
                        && ui
                            .small_button("+ Note")
                            .on_hover_text("Create a new note (Ctrl+N)")
                            .clicked()
                    {
                        action.create_note_requested = true;
                    }
                });
            });

            ui.add_space(4.0);

            // Search bar
            ui.horizontal(|ui| {
                let search_resp = ui.add_sized(
                    [ui.available_width() - 26.0, 24.0],
                    egui::TextEdit::singleline(search_query)
                        .hint_text("Search notes... (Ctrl+F)"),
                );
                if *focus_search {
                    search_resp.request_focus();
                    *focus_search = false;
                }
                if search_resp.changed() {
                    action.search_changed = true;
                }
                if !search_query.is_empty()
                    && ui
                        .small_button("✕")
                        .on_hover_text("Clear search")
                        .clicked()
                {
                    search_query.clear();
                    action.search_changed = true;
                }
            });

            // Sort selector
            ui.horizontal(|ui| {
                ui.label(egui::RichText::new("Sort:").small().weak());
                egui::ComboBox::from_id_salt("notes_sort_combo")
                    .selected_text(sort_order.label())
                    .width(ui.available_width() - 4.0)
                    .show_ui(ui, |ui| {
                        for opt in SortOrder::ALL {
                            if ui.selectable_value(sort_order, opt, opt.label()).changed() {
                                action.sort_changed = true;
                            }
                        }
                    });
            });

            ui.separator();

            if notes.is_empty() {
                ui.add_space(20.0);
                ui.vertical_centered(|ui| {
                    let msg = if !search_query.trim().is_empty() {
                        "No notes match your search."
                    } else if matches!(selected_filter, NoteFilter::Trash) {
                        "Trash is empty."
                    } else {
                        "No notes in this view."
                    };
                    ui.label(egui::RichText::new(msg).weak());
                });
                return;
            }

            // Virtualized scrolling (handles 3,293+ rows smoothly at 60 FPS)
            let row_height = 66.0;
            egui::ScrollArea::vertical()
                .id_salt("notes_list_scroll")
                .auto_shrink([false, false])
                .show_rows(ui, row_height, notes.len(), |ui, row_range| {
                    for idx in row_range {
                        let note = &notes[idx];
                        let is_selected = selected_note_id == Some(note.id.as_str());

                        let bg = if is_selected {
                            ui.visuals().selection.bg_fill
                        } else if idx % 2 == 1 {
                            ui.visuals().faint_bg_color
                        } else {
                            egui::Color32::TRANSPARENT
                        };

                        let frame = egui::Frame::NONE
                            .fill(bg)
                            .corner_radius(4.0)
                            .inner_margin(egui::Margin::symmetric(8, 5));

                        let resp = frame
                            .show(ui, |ui| {
                                ui.set_min_width(ui.available_width());
                                ui.set_height(row_height - 12.0);
                                ui.vertical(|ui| {
                                    // Line 1: Title
                                    ui.add(
                                        egui::Label::new(
                                            egui::RichText::new(&note.title).strong(),
                                        )
                                        .truncate()
                                        .selectable(false),
                                    );

                                    // Line 2: Date + notebook badge + attachment indicator
                                    ui.horizontal(|ui| {
                                        ui.label(
                                            egui::RichText::new(format_short_date(&note.updated_at))
                                                .small()
                                                .weak(),
                                        );
                                        if note.attachment_count > 0 {
                                            ui.label(
                                                egui::RichText::new(format!(
                                                    "📎 {}",
                                                    note.attachment_count
                                                ))
                                                .small()
                                                .weak(),
                                            );
                                        }
                                        if show_notebook_badge {
                                            ui.add(
                                                egui::Label::new(
                                                    egui::RichText::new(&note.notebook_name)
                                                        .small()
                                                        .weak(),
                                                )
                                                .truncate()
                                                .selectable(false),
                                            );
                                        }
                                    });

                                    // Line 3: Snippet
                                    if !note.snippet.is_empty() {
                                        ui.add(
                                            egui::Label::new(
                                                egui::RichText::new(&note.snippet).small().weak(),
                                            )
                                            .truncate()
                                            .selectable(false),
                                        );
                                    }
                                });
                            })
                            .response
                            .interact(egui::Sense::click());

                        if resp.clicked() {
                            action.select_note_id = Some(note.id.clone());
                        }
                    }
                });
        });

    action
}

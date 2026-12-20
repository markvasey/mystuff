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
    browse_sort_order: &mut SortOrder,
    search_sort_order: &mut SortOrder,
    focus_search: &mut bool,
    reset_scroll: &mut bool,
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
                    *reset_scroll = true;
                }
                if search_resp.lost_focus()
                    && ui.input(|i| i.key_pressed(egui::Key::Enter))
                    && !notes.is_empty()
                {
                    action.select_note_id = Some(notes[0].id.clone());
                }
                if !search_query.is_empty()
                    && ui
                        .small_button("✕")
                        .on_hover_text("Clear search")
                        .clicked()
                {
                    search_query.clear();
                    action.search_changed = true;
                    *reset_scroll = true;
                }
            });

            let is_searching = !search_query.trim().is_empty();
            let active_sort = if is_searching {
                &mut *search_sort_order
            } else {
                &mut *browse_sort_order
            };
            let sort_options: &[SortOrder] = if is_searching {
                &SortOrder::SEARCH_ALL
            } else {
                &SortOrder::BROWSE_ALL
            };

            // Sort selector
            ui.horizontal(|ui| {
                ui.label(egui::RichText::new("Sort:").small().weak());
                egui::ComboBox::from_id_salt("notes_sort_combo")
                    .selected_text(active_sort.label())
                    .width(ui.available_width() - 4.0)
                    .show_ui(ui, |ui| {
                        for &opt in sort_options {
                            if ui.selectable_value(active_sort, opt, opt.label()).changed() {
                                action.sort_changed = true;
                                *reset_scroll = true;
                            }
                        }
                    });
            });

            ui.separator();

            if notes.is_empty() {
                *reset_scroll = false;
                ui.add_space(20.0);
                ui.vertical_centered(|ui| {
                    let msg = if is_searching {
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

            // Virtualized scrolling (handles 3,293+ rows smoothly at 60 FPS).
            // Reset scroll offset to 0.0 whenever search, filter, or sort changes so top matches
            // are never left scrolled off the top after browsing a long list.
            let row_height = 66.0;
            let mut scroll_area = egui::ScrollArea::vertical()
                .id_salt("notes_list_scroll")
                .auto_shrink([false, false]);
            if *reset_scroll {
                scroll_area = scroll_area.vertical_scroll_offset(0.0);
                *reset_scroll = false;
            }

            scroll_area.show_rows(ui, row_height, notes.len(), |ui, row_range| {
                for idx in row_range {
                    let note = &notes[idx];
                    let is_selected = selected_note_id == Some(note.id.as_str());

                    let (row_rect, resp) = ui.allocate_exact_size(
                        egui::vec2(ui.available_width(), row_height),
                        egui::Sense::click(),
                    );

                    let bg = if is_selected {
                        ui.visuals().selection.bg_fill
                    } else if resp.hovered() {
                        ui.visuals().widgets.hovered.bg_fill
                    } else if idx % 2 == 1 {
                        ui.visuals().faint_bg_color
                    } else {
                        egui::Color32::TRANSPARENT
                    };

                    if bg != egui::Color32::TRANSPARENT {
                        ui.painter().rect_filled(row_rect, 4.0, bg);
                    }

                    let inner_rect = row_rect.shrink2(egui::vec2(8.0, 5.0));
                    let mut row_ui = ui.new_child(
                        egui::UiBuilder::new()
                            .max_rect(inner_rect)
                            .layout(egui::Layout::top_down(egui::Align::Min)),
                    );
                    row_ui.set_clip_rect(inner_rect.intersect(ui.clip_rect()));

                    // Line 1: Title
                    row_ui.add(
                        egui::Label::new(egui::RichText::new(&note.title).strong())
                            .truncate()
                            .selectable(false),
                    );

                    // Line 2: Date + notebook badge + attachment indicator
                    row_ui.horizontal(|ui| {
                        ui.label(
                            egui::RichText::new(format_short_date(&note.updated_at))
                                .small()
                                .weak(),
                        );
                        if note.attachment_count > 0 {
                            ui.label(
                                egui::RichText::new(format!("📎 {}", note.attachment_count))
                                    .small()
                                    .weak(),
                            );
                        }
                        if show_notebook_badge {
                            ui.add(
                                egui::Label::new(
                                    egui::RichText::new(&note.notebook_name).small().weak(),
                                )
                                .truncate()
                                .selectable(false),
                            );
                        }
                    });

                    // Line 3: Snippet
                    if !note.snippet.is_empty() {
                        row_ui.add(
                            egui::Label::new(egui::RichText::new(&note.snippet).small().weak())
                                .truncate()
                                .selectable(false),
                        );
                    }

                    if resp.clicked() {
                        action.select_note_id = Some(note.id.clone());
                    }
                }
            });
        });

    action
}

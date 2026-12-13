use crate::db::{DbStats, NoteFilter, NotebookSummary};
use eframe::egui;
use std::collections::{BTreeMap, HashSet};

#[derive(Debug, Default)]
pub struct NotebooksPanelAction {
    pub filter_changed: Option<NoteFilter>,
    pub collapse_requested: bool,
    pub create_notebook_requested: bool,
    pub edit_notebook_requested: Option<String>,
    pub delete_notebook_requested: Option<String>,
    pub empty_trash_requested: bool,
}

#[allow(clippy::too_many_arguments)]
pub fn render_notebooks_panel(
    ctx: &egui::Context,
    notebooks: &[NotebookSummary],
    stats: &DbStats,
    recent_limit: usize,
    selected_filter: &NoteFilter,
    collapsed_stacks: &mut HashSet<String>,
) -> NotebooksPanelAction {
    let mut action = NotebooksPanelAction::default();

    egui::SidePanel::left("notebooks_panel")
        .resizable(true)
        .default_width(240.0)
        .min_width(180.0)
        .max_width(380.0)
        .show(ctx, |ui| {
            ui.add_space(4.0);
            ui.horizontal(|ui| {
                ui.strong("Notebooks");
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if ui
                        .small_button("«")
                        .on_hover_text("Collapse Notebooks panel (Ctrl+1)")
                        .clicked()
                    {
                        action.collapse_requested = true;
                    }
                    if ui
                        .small_button("+ New")
                        .on_hover_text("Create a new notebook")
                        .clicked()
                    {
                        action.create_notebook_requested = true;
                    }
                });
            });
            ui.separator();

            // Virtual top-level notebooks: All & Recent (+ Trash)
            render_virtual_row(
                ui,
                "All Notes",
                stats.active_notes,
                *selected_filter == NoteFilter::All,
                || {
                    action.filter_changed = Some(NoteFilter::All);
                },
            );

            let recent_count = stats.active_notes.min(recent_limit);
            render_virtual_row(
                ui,
                "Recent",
                recent_count,
                *selected_filter == NoteFilter::Recent,
                || {
                    action.filter_changed = Some(NoteFilter::Recent);
                },
            );

            ui.horizontal(|ui| {
                let selected = *selected_filter == NoteFilter::Trash;
                let label = format!("Trash ({})", stats.trashed_notes);
                let resp = ui.selectable_label(selected, label);
                if resp.clicked() {
                    action.filter_changed = Some(NoteFilter::Trash);
                }
                if stats.trashed_notes > 0 {
                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        if ui
                            .small_button("Empty")
                            .on_hover_text("Permanently delete all trashed notes")
                            .clicked()
                        {
                            action.empty_trash_requested = true;
                        }
                    });
                }
            });

            ui.separator();

            // Group notebooks by stack (sorted case-insensitively via BTreeMap)
            let mut stacked: BTreeMap<String, (String, Vec<&NotebookSummary>)> = BTreeMap::new();
            let mut unstacked: Vec<&NotebookSummary> = Vec::new();

            for nb in notebooks {
                if let (Some(ref st_id), Some(ref st_name)) = (&nb.stack_id, &nb.stack_name) {
                    stacked
                        .entry(st_name.to_lowercase())
                        .or_insert_with(|| (st_id.clone(), Vec::new()))
                        .1
                        .push(nb);
                } else {
                    unstacked.push(nb);
                }
            }

            egui::ScrollArea::vertical()
                .id_salt("notebooks_scroll")
                .auto_shrink([false, false])
                .show(ui, |ui| {
                    // Render Stacks
                    for (_key, (stack_id, nbs)) in &stacked {
                        let stack_name = nbs
                            .first()
                            .and_then(|n| n.stack_name.as_deref())
                            .unwrap_or("Stack");
                        let stack_total: usize = nbs.iter().map(|n| n.note_count).sum();
                        let is_collapsed = collapsed_stacks.contains(stack_id);
                        let arrow = if is_collapsed { "▸" } else { "▾" };

                        ui.horizontal(|ui| {
                            if ui
                                .small_button(arrow)
                                .on_hover_text(if is_collapsed {
                                    "Expand stack"
                                } else {
                                    "Collapse stack"
                                })
                                .clicked()
                            {
                                if is_collapsed {
                                    collapsed_stacks.remove(stack_id);
                                } else {
                                    collapsed_stacks.insert(stack_id.clone());
                                }
                            }
                            let stack_selected =
                                *selected_filter == NoteFilter::Stack(stack_id.clone());
                            let resp = ui.selectable_label(
                                stack_selected,
                                egui::RichText::new(stack_name).strong(),
                            );
                            if resp.clicked() {
                                action.filter_changed = Some(NoteFilter::Stack(stack_id.clone()));
                            }
                            ui.with_layout(
                                egui::Layout::right_to_left(egui::Align::Center),
                                |ui| {
                                    ui.label(
                                        egui::RichText::new(stack_total.to_string())
                                            .small()
                                            .weak(),
                                    );
                                },
                            );
                        });

                        if !is_collapsed {
                            for nb in nbs {
                                render_notebook_row(ui, nb, true, selected_filter, &mut action);
                            }
                        }
                    }

                    if !stacked.is_empty() && !unstacked.is_empty() {
                        ui.add_space(6.0);
                        ui.label(egui::RichText::new("Unstacked").small().weak());
                        ui.separator();
                    }

                    for nb in &unstacked {
                        render_notebook_row(ui, nb, false, selected_filter, &mut action);
                    }
                });
        });

    action
}

fn render_virtual_row(
    ui: &mut egui::Ui,
    label: &str,
    count: usize,
    selected: bool,
    mut on_click: impl FnMut(),
) {
    ui.horizontal(|ui| {
        let resp = ui.selectable_label(selected, egui::RichText::new(label).strong());
        if resp.clicked() {
            on_click();
        }
        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
            ui.label(egui::RichText::new(count.to_string()).small().weak());
        });
    });
}

fn render_notebook_row(
    ui: &mut egui::Ui,
    nb: &NotebookSummary,
    indented: bool,
    selected_filter: &NoteFilter,
    action: &mut NotebooksPanelAction,
) {
    let is_selected = matches!(selected_filter, NoteFilter::Notebook(id) if id == &nb.id);

    ui.horizontal(|ui| {
        if indented {
            ui.add_space(16.0);
        }

        let resp = ui
            .add(
                egui::Button::new(&nb.name)
                    .selected(is_selected)
                    .frame(is_selected)
                    .truncate(),
            )
            .on_hover_text(format!("{} ({} notes) — right-click to edit/delete", nb.name, nb.note_count));

        if resp.clicked() {
            action.filter_changed = Some(NoteFilter::Notebook(nb.id.clone()));
        }

        resp.context_menu(|ui| {
            if ui.button("Rename / Change Stack...").clicked() {
                action.edit_notebook_requested = Some(nb.id.clone());
                ui.close_menu();
            }
            if ui
                .button(
                    egui::RichText::new("Delete Notebook...")
                        .color(egui::Color32::from_rgb(220, 90, 90)),
                )
                .clicked()
            {
                action.delete_notebook_requested = Some(nb.id.clone());
                ui.close_menu();
            }
        });

        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
            if is_selected {
                if ui
                    .small_button("🗑")
                    .on_hover_text("Delete notebook (requires confirmation)")
                    .clicked()
                {
                    action.delete_notebook_requested = Some(nb.id.clone());
                }
                if ui
                    .small_button("✎")
                    .on_hover_text("Rename / change stack")
                    .clicked()
                {
                    action.edit_notebook_requested = Some(nb.id.clone());
                }
            }
            ui.label(egui::RichText::new(nb.note_count.to_string()).small().weak());
        });
    });
}

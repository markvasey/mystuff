use crate::vault::{CategoryFilter, DecryptedItem};
use eframe::egui;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SortOrder {
    FavoritesThenTitle,
    TitleAsc,
    UpdatedDesc,
}

impl SortOrder {
    pub fn label(self) -> &'static str {
        match self {
            SortOrder::FavoritesThenTitle => "Favorites + A-Z",
            SortOrder::TitleAsc => "Title A-Z",
            SortOrder::UpdatedDesc => "Recently Updated",
        }
    }
}

pub fn sort_indices(items: &[DecryptedItem], indices: &mut [usize], order: SortOrder) {
    match order {
        SortOrder::FavoritesThenTitle => {
            indices.sort_by(|&a, &b| {
                items[b]
                    .is_favorite
                    .cmp(&items[a].is_favorite)
                    .then_with(|| {
                        items[a]
                            .title
                            .to_lowercase()
                            .cmp(&items[b].title.to_lowercase())
                    })
                    .then_with(|| items[a].uuid.cmp(&items[b].uuid))
            });
        }
        SortOrder::TitleAsc => {
            indices.sort_by(|&a, &b| {
                items[a]
                    .title
                    .to_lowercase()
                    .cmp(&items[b].title.to_lowercase())
                    .then_with(|| items[a].uuid.cmp(&items[b].uuid))
            });
        }
        SortOrder::UpdatedDesc => {
            indices.sort_by(|&a, &b| {
                items[b]
                    .updated
                    .unwrap_or(0)
                    .cmp(&items[a].updated.unwrap_or(0))
                    .then_with(|| {
                        items[a]
                            .title
                            .to_lowercase()
                            .cmp(&items[b].title.to_lowercase())
                    })
            });
        }
    }
}

#[allow(clippy::too_many_arguments)]
pub fn render_item_list(
    ctx: &egui::Context,
    items: &[DecryptedItem],
    filtered_indices: &[usize],
    selected_category: &CategoryFilter,
    search_query: &mut String,
    sort_order: &mut SortOrder,
    selected_uuid: &mut Option<String>,
    focus_search: &mut bool,
) -> bool {
    let mut selection_changed = false;

    egui::SidePanel::left("items_list_panel")
        .resizable(true)
        .default_width(300.0)
        .min_width(220.0)
        .max_width(480.0)
        .show(ctx, |ui| {
            ui.add_space(6.0);

            // Search box scoped to current category
            let hint = format!("Search in {}...", selected_category.display_label());
            ui.horizontal(|ui| {
                let clear_btn_space = if search_query.is_empty() { 4.0 } else { 28.0 };
                let search_edit = egui::TextEdit::singleline(search_query)
                    .hint_text(hint)
                    .desired_width(ui.available_width() - clear_btn_space);
                let resp = ui.add(search_edit);
                if *focus_search {
                    resp.request_focus();
                    *focus_search = false;
                }
                if !search_query.is_empty() && ui.small_button("×").on_hover_text("Clear search").clicked() {
                    search_query.clear();
                    resp.request_focus();
                }
            });

            ui.add_space(4.0);
            ui.horizontal(|ui| {
                let count_label = if filtered_indices.len() == 1 {
                    "1 item".to_string()
                } else {
                    format!("{} items", filtered_indices.len())
                };
                ui.label(egui::RichText::new(count_label).small().weak());

                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    egui::ComboBox::from_id_salt("sort_order_combo")
                        .selected_text(egui::RichText::new(sort_order.label()).small())
                        .width(125.0)
                        .show_ui(ui, |ui| {
                            ui.selectable_value(
                                sort_order,
                                SortOrder::FavoritesThenTitle,
                                SortOrder::FavoritesThenTitle.label(),
                            );
                            ui.selectable_value(
                                sort_order,
                                SortOrder::TitleAsc,
                                SortOrder::TitleAsc.label(),
                            );
                            ui.selectable_value(
                                sort_order,
                                SortOrder::UpdatedDesc,
                                SortOrder::UpdatedDesc.label(),
                            );
                        });
                });
            });

            ui.separator();

            // Keyboard navigation (Up / Down) when not typing in search box
            if !ctx.wants_keyboard_input() && !filtered_indices.is_empty() {
                let move_delta: isize = if ui.input(|i| i.key_pressed(egui::Key::ArrowDown)) {
                    1
                } else if ui.input(|i| i.key_pressed(egui::Key::ArrowUp)) {
                    -1
                } else {
                    0
                };
                if move_delta != 0 {
                    let cur_pos = selected_uuid.as_deref().and_then(|u| {
                        filtered_indices
                            .iter()
                            .position(|&idx| items[idx].uuid == u)
                    });
                    let next_pos = match cur_pos {
                        Some(pos) => {
                            let np = (pos as isize + move_delta)
                                .clamp(0, (filtered_indices.len() - 1) as isize);
                            np as usize
                        }
                        None => 0,
                    };
                    *selected_uuid = Some(items[filtered_indices[next_pos]].uuid.clone());
                    selection_changed = true;
                }
            }

            if filtered_indices.is_empty() {
                ui.add_space(20.0);
                ui.vertical_centered(|ui| {
                    ui.label(egui::RichText::new("No matching items").weak());
                    if !search_query.is_empty() {
                        ui.label(
                            egui::RichText::new("Search uses AND matching across all decrypted fields.")
                                .small()
                                .weak(),
                        );
                    }
                });
            } else {
                let show_category_badge = matches!(
                    selected_category,
                    CategoryFilter::Favourites | CategoryFilter::All | CategoryFilter::Archive
                );
                egui::ScrollArea::vertical()
                    .id_salt("items_scroll")
                    .auto_shrink([false, false])
                    .show_rows(ui, 50.0, filtered_indices.len(), |ui, row_range| {
                        for row_idx in row_range {
                            let item = &items[filtered_indices[row_idx]];
                            let is_selected =
                                selected_uuid.as_deref() == Some(item.uuid.as_str());

                            let fill = if is_selected {
                                ui.visuals().selection.bg_fill
                            } else {
                                egui::Color32::TRANSPARENT
                            };

                            let frame_resp = egui::Frame::NONE
                                .fill(fill)
                                .corner_radius(egui::CornerRadius::same(5))
                                .inner_margin(egui::Margin::symmetric(8, 6))
                                .show(ui, |ui| {
                                    ui.set_width(ui.available_width());
                                    let text_color = if is_selected {
                                        ui.visuals().selection.stroke.color
                                    } else {
                                        ui.visuals().text_color()
                                    };

                                    ui.horizontal(|ui| {
                                        let prefix = if item.is_favorite { "★ " } else { "" };
                                        let title_text = format!("{prefix}{}", item.title);
                                        ui.add(
                                            egui::Label::new(
                                                egui::RichText::new(title_text)
                                                    .strong()
                                                    .color(text_color),
                                            )
                                            .truncate(),
                                        );
                                    });

                                    ui.horizontal(|ui| {
                                        let mut meta_parts = Vec::new();
                                        if show_category_badge {
                                            meta_parts.push(item.category_name.clone());
                                        }
                                        if let Some(sub) = item.subtitle() {
                                            meta_parts.push(sub);
                                        }
                                        if item.trashed {
                                            meta_parts.push("[TRASHED]".to_string());
                                        }
                                        let meta = meta_parts.join(" · ");
                                        if !meta.is_empty() {
                                            let sub_color = if is_selected {
                                                text_color.linear_multiply(0.85)
                                            } else {
                                                ui.visuals().weak_text_color()
                                            };
                                            ui.add(
                                                egui::Label::new(
                                                    egui::RichText::new(meta)
                                                        .small()
                                                        .color(sub_color),
                                                )
                                                .truncate(),
                                            );
                                        }
                                    });
                                });

                            if frame_resp.response.interact(egui::Sense::click()).clicked() {
                                *selected_uuid = Some(item.uuid.clone());
                                selection_changed = true;
                            }
                            ui.add_space(2.0);
                        }
                    });
            }
        });

    selection_changed
}

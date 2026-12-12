use crate::vault::{build_sidebar_categories, CategoryFilter, DecryptedItem};
use eframe::egui;

pub struct SidebarResult {
    pub category_changed: bool,
    pub show_empty_toggled: bool,
}

pub fn render_sidebar(
    ctx: &egui::Context,
    items: &[DecryptedItem],
    selected_category: &mut CategoryFilter,
    include_trash: bool,
    show_empty_categories: &mut bool,
) -> SidebarResult {
    let mut result = SidebarResult {
        category_changed: false,
        show_empty_toggled: false,
    };

    let (categories, archive) =
        build_sidebar_categories(items, include_trash, *show_empty_categories);

    egui::SidePanel::left("categories_panel")
        .resizable(true)
        .default_width(210.0)
        .min_width(160.0)
        .max_width(320.0)
        .show(ctx, |ui| {
            ui.add_space(6.0);
            ui.label(egui::RichText::new("CATEGORIES").small().strong().weak());
            ui.add_space(4.0);

            egui::ScrollArea::vertical()
                .id_salt("sidebar_scroll")
                .auto_shrink([false, false])
                .show(ui, |ui| {
                    for (idx, cat) in categories.iter().enumerate() {
                        if idx == 1 {
                            ui.add_space(4.0);
                            ui.separator();
                            ui.add_space(4.0);
                        }
                        if render_category_row(ui, &cat.label, cat.count, *selected_category == cat.filter) {
                            *selected_category = cat.filter.clone();
                            result.category_changed = true;
                        }
                    }

                    ui.add_space(6.0);
                    ui.separator();
                    ui.add_space(6.0);

                    if render_category_row(
                        ui,
                        &archive.label,
                        archive.count,
                        *selected_category == archive.filter,
                    ) {
                        *selected_category = archive.filter.clone();
                        result.category_changed = true;
                    }

                    ui.add_space(12.0);
                    ui.separator();
                    ui.add_space(4.0);
                    if ui
                        .checkbox(show_empty_categories, "Show empty categories")
                        .changed()
                    {
                        result.show_empty_toggled = true;
                    }
                });
        });

    result
}

fn render_category_row(ui: &mut egui::Ui, label: &str, count: usize, selected: bool) -> bool {
    let desired_size = egui::vec2(ui.available_width(), 28.0);
    let (rect, response) = ui.allocate_exact_size(desired_size, egui::Sense::click());

    if ui.is_rect_visible(rect) {
        let visuals = ui.style().interact_selectable(&response, selected);
        if selected || response.hovered() {
            let fill = if selected {
                ui.visuals().selection.bg_fill
            } else {
                ui.visuals().widgets.hovered.bg_fill
            };
            ui.painter()
                .rect_filled(rect, egui::CornerRadius::same(5), fill);
        }

        let text_color = if selected {
            ui.visuals().selection.stroke.color
        } else {
            visuals.text_color()
        };

        // Category label on the left
        ui.painter().text(
            egui::pos2(rect.left() + 10.0, rect.center().y),
            egui::Align2::LEFT_CENTER,
            label,
            egui::FontId::proportional(13.5),
            text_color,
        );

        // Count badge on the right
        let count_text = count.to_string();
        ui.painter().text(
            egui::pos2(rect.right() - 10.0, rect.center().y),
            egui::Align2::RIGHT_CENTER,
            count_text,
            egui::FontId::proportional(12.0),
            if selected {
                text_color
            } else {
                ui.visuals().weak_text_color()
            },
        );
    }

    response.clicked()
}

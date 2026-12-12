use crate::ui::platform::{open_url_in_browser, ClipboardManager};
use crate::vault::formatter::{
    format_epoch_seconds, format_json_value, format_section_field_value,
    is_internal_detail_property, is_internal_overview_property,
};
use crate::vault::DecryptedItem;
use eframe::egui;
use std::collections::HashSet;

pub fn render_item_detail(
    ctx: &egui::Context,
    item: Option<&DecryptedItem>,
    show_raw_json: bool,
    revealed_keys: &mut HashSet<String>,
    clipboard: &mut ClipboardManager,
    clipboard_clear_secs: u64,
    status_error: &mut Option<String>,
) {
    egui::CentralPanel::default().show(ctx, |ui| {
        let Some(item) = item else {
            ui.centered_and_justified(|ui| {
                ui.label(
                    egui::RichText::new("Select an item to view its decrypted details.")
                        .weak()
                        .size(15.0),
                );
            });
            return;
        };

        egui::ScrollArea::vertical()
            .id_salt(("item_detail_scroll", &item.uuid))
            .auto_shrink([false, false])
            .show(ui, |ui| {
                ui.add_space(6.0);

                // Item header
                ui.horizontal_wrapped(|ui| {
                    if item.is_favorite {
                        ui.label(
                            egui::RichText::new("★")
                                .size(22.0)
                                .color(egui::Color32::from_rgb(240, 190, 50)),
                        );
                    }
                    ui.heading(&item.title);
                });

                ui.horizontal_wrapped(|ui| {
                    badge(ui, &item.category_name, ui.visuals().selection.bg_fill);
                    if let Some(ref folder) = item.folder_path {
                        badge(
                            ui,
                            &format!("Folder: {folder}"),
                            ui.visuals().faint_bg_color,
                        );
                    }
                    if item.trashed {
                        badge(
                            ui,
                            "TRASHED / ARCHIVED",
                            egui::Color32::from_rgba_unmultiplied(200, 60, 60, 80),
                        );
                    }
                    if let Some(ref tags) = item.overview.tags {
                        for tag in tags {
                            if !tag.trim().is_empty() {
                                badge(ui, &format!("#{tag}"), ui.visuals().faint_bg_color);
                            }
                        }
                    }
                });

                ui.add_space(10.0);
                ui.separator();
                ui.add_space(8.0);

                // 1. Overview metadata (URLs, ainfo, non-internal extra)
                let has_overview_rows = item
                    .overview
                    .ainfo
                    .as_deref()
                    .is_some_and(|s| !s.trim().is_empty())
                    || item
                        .overview
                        .url
                        .as_deref()
                        .is_some_and(|s| !s.trim().is_empty())
                    || item
                        .overview
                        .urls
                        .as_ref()
                        .is_some_and(|u| u.iter().any(|x| x.url.as_deref().is_some_and(|s| !s.trim().is_empty())))
                    || item.overview.extra.iter().any(|(k, v)| {
                        (show_raw_json || !is_internal_overview_property(k))
                            && !format_json_value(k, v).trim().is_empty()
                    });

                if has_overview_rows {
                    section_card(ui, "Overview", |ui| {
                        if let Some(ref ainfo) = item.overview.ainfo {
                            if !ainfo.trim().is_empty() {
                                field_row(
                                    ui,
                                    "Info",
                                    ainfo,
                                    false,
                                    &format!("{}:ov:ainfo", item.uuid),
                                    revealed_keys,
                                    clipboard,
                                    clipboard_clear_secs,
                                );
                            }
                        }

                        let mut shown_urls: HashSet<String> = HashSet::new();
                        if let Some(ref url) = item.overview.url {
                            if !url.trim().is_empty() {
                                shown_urls.insert(url.clone());
                                url_row(ui, "URL", url, clipboard, status_error);
                            }
                        }
                        if let Some(ref urls) = item.overview.urls {
                            for u in urls {
                                if let Some(ref url) = u.url {
                                    if !url.trim().is_empty() && shown_urls.insert(url.clone()) {
                                        let label = u
                                            .label
                                            .as_deref()
                                            .filter(|l| !l.trim().is_empty())
                                            .unwrap_or("URL");
                                        url_row(ui, label, url, clipboard, status_error);
                                    }
                                }
                            }
                        }

                        if show_raw_json {
                            if let Some(ps) = item.overview.ps {
                                field_row(
                                    ui,
                                    "Password Strength",
                                    &ps.to_string(),
                                    false,
                                    &format!("{}:ov:ps", item.uuid),
                                    revealed_keys,
                                    clipboard,
                                    clipboard_clear_secs,
                                );
                            }
                        }

                        for (k, v) in &item.overview.extra {
                            if !show_raw_json && is_internal_overview_property(k) {
                                continue;
                            }
                            let val_str = format_json_value(k, v);
                            if !val_str.trim().is_empty() {
                                field_row(
                                    ui,
                                    k,
                                    &val_str,
                                    false,
                                    &format!("{}:ov:extra:{k}", item.uuid),
                                    revealed_keys,
                                    clipboard,
                                    clipboard_clear_secs,
                                );
                            }
                        }
                    });
                    ui.add_space(8.0);
                }

                // 2. Details error (if any)
                if let Some(ref err) = item.details_error {
                    ui.colored_label(
                        egui::Color32::from_rgb(220, 90, 90),
                        format!("Failed to decrypt/parse item details: {err}"),
                    );
                    ui.add_space(8.0);
                }

                // 3. Decrypted Details
                if let Some(ref details) = item.details {
                    // A. Standard Web Form Fields + explicit top-level credentials
                    let has_primary_fields = details
                        .fields
                        .as_ref()
                        .is_some_and(|fs| {
                            fs.iter().any(|f| {
                                show_raw_json
                                    || f.value.as_deref().is_some_and(|v| !v.trim().is_empty())
                            })
                        })
                        || details
                            .password
                            .as_deref()
                            .is_some_and(|s| !s.is_empty())
                        || details
                            .number
                            .as_deref()
                            .is_some_and(|s| !s.is_empty())
                        || details
                            .membership_no
                            .as_deref()
                            .is_some_and(|s| !s.is_empty());

                    if has_primary_fields {
                        section_card(ui, "Credentials & Fields", |ui| {
                            if let Some(ref fields) = details.fields {
                                for (idx, field) in fields.iter().enumerate() {
                                    let val = field.value.as_deref().unwrap_or("");
                                    if !show_raw_json && val.trim().is_empty() {
                                        continue;
                                    }
                                    let mut label = field.display_label().to_string();
                                    if show_raw_json {
                                        let mut meta = Vec::new();
                                        if let Some(ref id) = field.id {
                                            meta.push(format!("id:{id}"));
                                        }
                                        if let Some(ref t) = field.field_type {
                                            meta.push(format!("type:{t}"));
                                        }
                                        if let Some(ref d) = field.designation {
                                            meta.push(format!("desig:{d}"));
                                        }
                                        if !meta.is_empty() {
                                            label.push_str(&format!(" ({})", meta.join(", ")));
                                        }
                                    }
                                    field_row(
                                        ui,
                                        &label,
                                        val,
                                        field.is_secret(),
                                        &format!("{}:field:{idx}", item.uuid),
                                        revealed_keys,
                                        clipboard,
                                        clipboard_clear_secs,
                                    );
                                }
                            }

                            if let Some(ref pw) = details.password {
                                if !pw.is_empty() {
                                    field_row(
                                        ui,
                                        "Password",
                                        pw,
                                        true,
                                        &format!("{}:top:password", item.uuid),
                                        revealed_keys,
                                        clipboard,
                                        clipboard_clear_secs,
                                    );
                                }
                            }
                            if let Some(ref num) = details.number {
                                if !num.is_empty() {
                                    field_row(
                                        ui,
                                        "Number",
                                        num,
                                        false,
                                        &format!("{}:top:number", item.uuid),
                                        revealed_keys,
                                        clipboard,
                                        clipboard_clear_secs,
                                    );
                                }
                            }
                            if let Some(ref mem) = details.membership_no {
                                if !mem.is_empty() {
                                    field_row(
                                        ui,
                                        "Membership No.",
                                        mem,
                                        false,
                                        &format!("{}:top:membership_no", item.uuid),
                                        revealed_keys,
                                        clipboard,
                                        clipboard_clear_secs,
                                    );
                                }
                            }
                        });
                        ui.add_space(8.0);
                    }

                    // B. Structured Sections
                    if let Some(ref sections) = details.sections {
                        for (s_idx, section) in sections.iter().enumerate() {
                            let Some(ref sfields) = section.fields else {
                                continue;
                            };
                            let visible_fields: Vec<_> = sfields
                                .iter()
                                .enumerate()
                                .filter(|(_, sf)| {
                                    show_raw_json
                                        || !format_section_field_value(sf).trim().is_empty()
                                })
                                .collect();
                            if visible_fields.is_empty() {
                                continue;
                            }

                            let sec_title = section
                                .title
                                .as_deref()
                                .filter(|t| !t.trim().is_empty())
                                .or_else(|| {
                                    section
                                        .name
                                        .as_deref()
                                        .filter(|n| !n.trim().is_empty())
                                })
                                .unwrap_or("Details");

                            section_card(ui, sec_title, |ui| {
                                for (f_idx, sf) in visible_fields {
                                    let val = format_section_field_value(sf);
                                    let mut label = sf.display_label().to_string();
                                    if show_raw_json {
                                        if let Some(ref k) = sf.kind {
                                            if !k.trim().is_empty() {
                                                label.push_str(&format!(" ({k})"));
                                            }
                                        }
                                    }
                                    let is_url = sf
                                        .kind
                                        .as_deref()
                                        .map(|k| k.eq_ignore_ascii_case("URL"))
                                        .unwrap_or(false)
                                        && (val.starts_with("http://") || val.starts_with("https://"));

                                    if is_url {
                                        url_row(ui, &label, &val, clipboard, status_error);
                                    } else {
                                        field_row(
                                            ui,
                                            &label,
                                            &val,
                                            sf.is_secret(),
                                            &format!("{}:sec:{s_idx}:{f_idx}", item.uuid),
                                            revealed_keys,
                                            clipboard,
                                            clipboard_clear_secs,
                                        );
                                    }
                                }
                            });
                            ui.add_space(8.0);
                        }
                    }

                    // C. Catch-all top-level detail properties
                    let extra_rows: Vec<_> = details
                        .extra
                        .iter()
                        .filter_map(|(k, v)| {
                            if !show_raw_json && is_internal_detail_property(k) {
                                return None;
                            }
                            let formatted = format_json_value(k, v);
                            if formatted.trim().is_empty() {
                                None
                            } else {
                                Some((k.clone(), formatted))
                            }
                        })
                        .collect();

                    if !extra_rows.is_empty() {
                        section_card(ui, "Additional Properties", |ui| {
                            for (k, val) in extra_rows {
                                let looks_secret = k.to_lowercase().contains("password")
                                    || k.to_lowercase().contains("pin")
                                    || k.to_lowercase().contains("cvv")
                                    || k.to_lowercase().contains("secret");
                                field_row(
                                    ui,
                                    &k,
                                    &val,
                                    looks_secret,
                                    &format!("{}:extra:{k}", item.uuid),
                                    revealed_keys,
                                    clipboard,
                                    clipboard_clear_secs,
                                );
                            }
                        });
                        ui.add_space(8.0);
                    }

                    // D. Notes
                    if let Some(ref notes) = details.notes_plain {
                        if !notes.trim().is_empty() {
                            section_card(ui, "Notes", |ui| {
                                ui.horizontal(|ui| {
                                    ui.with_layout(
                                        egui::Layout::right_to_left(egui::Align::Center),
                                        |ui| {
                                            if ui.small_button("Copy Notes").clicked() {
                                                clipboard.copy_secret(
                                                    "Notes",
                                                    notes,
                                                    clipboard_clear_secs,
                                                );
                                            }
                                        },
                                    );
                                });
                                let mut notes_display = notes.clone();
                                ui.add(
                                    egui::TextEdit::multiline(&mut notes_display)
                                        .desired_width(f32::INFINITY)
                                        .desired_rows(4)
                                        .interactive(true)
                                        .font(egui::TextStyle::Monospace),
                                );
                            });
                            ui.add_space(8.0);
                        }
                    }

                    // E. Password History
                    if let Some(ref history) = details.password_history {
                        if !history.is_empty() {
                            egui::CollapsingHeader::new(format!(
                                "Password History ({})",
                                history.len()
                            ))
                            .id_salt(("pw_history", &item.uuid))
                            .show(ui, |ui| {
                                for (idx, entry) in history.iter().enumerate() {
                                    let val = entry.value.as_deref().unwrap_or("");
                                    let label = match entry.time {
                                        Some(ts) => format_epoch_seconds(ts),
                                        None => format!("Previous #{}", idx + 1),
                                    };
                                    field_row(
                                        ui,
                                        &label,
                                        val,
                                        true,
                                        &format!("{}:hist:{idx}", item.uuid),
                                        revealed_keys,
                                        clipboard,
                                        clipboard_clear_secs,
                                    );
                                }
                            });
                            ui.add_space(8.0);
                        }
                    }
                }

                // 4. Optional Raw Decrypted JSON (matches 1PasswordCLI showRawDecrypted)
                if show_raw_json {
                    egui::CollapsingHeader::new("Raw Decrypted JSON")
                        .id_salt(("raw_json", &item.uuid))
                        .default_open(true)
                        .show(ui, |ui| {
                            ui.label(egui::RichText::new(format!("UUID: {}", item.uuid)).small().monospace());
                            ui.label(egui::RichText::new("Overview JSON:").small().strong());
                            let mut pretty_ov = pretty_json(&item.raw_overview_json);
                            ui.add(
                                egui::TextEdit::multiline(&mut pretty_ov)
                                    .desired_width(f32::INFINITY)
                                    .desired_rows(5)
                                    .font(egui::TextStyle::Monospace),
                            );
                            if let Some(ref raw_d) = item.raw_details_json {
                                ui.add_space(6.0);
                                ui.label(egui::RichText::new("Details JSON:").small().strong());
                                let mut pretty_d = pretty_json(raw_d);
                                ui.add(
                                    egui::TextEdit::multiline(&mut pretty_d)
                                        .desired_width(f32::INFINITY)
                                        .desired_rows(10)
                                        .font(egui::TextStyle::Monospace),
                                );
                            }
                        });
                    ui.add_space(8.0);
                }

                // 5. Timestamps footer
                ui.separator();
                ui.add_space(4.0);
                ui.horizontal_wrapped(|ui| {
                    if let Some(created) = item.created {
                        ui.label(
                            egui::RichText::new(format!(
                                "Created: {}",
                                format_epoch_seconds(created)
                            ))
                            .small()
                            .weak(),
                        );
                    }
                    if let Some(updated) = item.updated {
                        ui.label(
                            egui::RichText::new(format!(
                                "Updated: {}",
                                format_epoch_seconds(updated)
                            ))
                            .small()
                            .weak(),
                        );
                    }
                });
                ui.add_space(12.0);
            });
    });
}

fn section_card(ui: &mut egui::Ui, title: &str, add_contents: impl FnOnce(&mut egui::Ui)) {
    egui::Frame::group(ui.style())
        .inner_margin(egui::Margin::same(12))
        .corner_radius(egui::CornerRadius::same(6))
        .show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.label(egui::RichText::new(title.to_uppercase()).small().strong().weak());
            ui.add_space(6.0);
            add_contents(ui);
        });
}

fn badge(ui: &mut egui::Ui, text: &str, fill: egui::Color32) {
    egui::Frame::NONE
        .fill(fill)
        .corner_radius(egui::CornerRadius::same(4))
        .inner_margin(egui::Margin::symmetric(6, 2))
        .show(ui, |ui| {
            ui.label(egui::RichText::new(text).small());
        });
}

fn url_row(
    ui: &mut egui::Ui,
    label: &str,
    url: &str,
    clipboard: &mut ClipboardManager,
    status_error: &mut Option<String>,
) {
    ui.horizontal(|ui| {
        ui.allocate_ui_with_layout(
            egui::vec2(140.0, 20.0),
            egui::Layout::left_to_right(egui::Align::Center),
            |ui| {
                ui.label(egui::RichText::new(label).weak());
            },
        );
        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
            if ui.small_button("Copy").clicked() {
                clipboard.copy_plain(label, url);
            }
            if (url.starts_with("http://") || url.starts_with("https://"))
                && ui.small_button("Open").clicked()
            {
                if let Err(e) = open_url_in_browser(url) {
                    *status_error = Some(e);
                }
            }
            ui.with_layout(egui::Layout::left_to_right(egui::Align::Center), |ui| {
                ui.add(egui::Label::new(egui::RichText::new(url).monospace()).selectable(true).wrap());
            });
        });
    });
    ui.add_space(4.0);
}

#[allow(clippy::too_many_arguments)]
fn field_row(
    ui: &mut egui::Ui,
    label: &str,
    value: &str,
    is_secret: bool,
    reveal_key: &str,
    revealed_keys: &mut HashSet<String>,
    clipboard: &mut ClipboardManager,
    clipboard_clear_secs: u64,
) {
    let is_revealed = !is_secret || revealed_keys.contains(reveal_key);

    ui.horizontal(|ui| {
        ui.allocate_ui_with_layout(
            egui::vec2(140.0, 20.0),
            egui::Layout::left_to_right(egui::Align::Center),
            |ui| {
                ui.add(egui::Label::new(egui::RichText::new(label).weak()).wrap());
            },
        );

        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
            if !value.is_empty() && ui.small_button("Copy").clicked() {
                if is_secret {
                    clipboard.copy_secret(label, value, clipboard_clear_secs);
                } else {
                    clipboard.copy_plain(label, value);
                }
            }
            if is_secret {
                let btn_label = if is_revealed { "Hide" } else { "Show" };
                if ui.small_button(btn_label).clicked() {
                    if is_revealed {
                        revealed_keys.remove(reveal_key);
                    } else {
                        revealed_keys.insert(reveal_key.to_string());
                    }
                }
            }

            ui.with_layout(egui::Layout::left_to_right(egui::Align::Center), |ui| {
                let shown_text = if is_revealed {
                    value.to_string()
                } else {
                    "•".repeat(value.chars().count().clamp(8, 20))
                };
                ui.add(
                    egui::Label::new(egui::RichText::new(shown_text).monospace())
                        .selectable(is_revealed)
                        .wrap(),
                );
            });
        });
    });
    ui.add_space(4.0);
}

fn pretty_json(raw: &str) -> String {
    serde_json::from_str::<serde_json::Value>(raw)
        .and_then(|v| serde_json::to_string_pretty(&v))
        .unwrap_or_else(|_| raw.to_string())
}

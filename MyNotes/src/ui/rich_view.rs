use crate::db::{Attachment, BlobStore};
use crate::ui::image_cache::{ImageCache, ImageState};
use eframe::egui;
use pulldown_cmark::{Event, HeadingLevel, Options, Parser, Tag, TagEnd};
use std::collections::HashMap;

#[derive(Debug, Clone)]
pub enum RichViewAction {
    ToggleCheckbox(usize),
    OpenAttachment(String), // sha256
    OpenUrl(String),
}

/// Renders Markdown natively in egui: headings, bold/italic/strikethrough/code,
/// clickable URLs, bullet & numbered lists, interactive checkboxes, native tables,
/// blockquotes, code blocks, inline images, and clickable attachment chips.
pub fn render_markdown_preview(
    ui: &mut egui::Ui,
    markdown: &str,
    attachments: &[Attachment],
    blobs: &BlobStore,
    image_cache: &mut ImageCache,
    allow_checkbox_toggle: bool,
) -> Option<RichViewAction> {
    let mut action: Option<RichViewAction> = None;
    let att_by_sha: HashMap<&str, &Attachment> = attachments
        .iter()
        .map(|a| (a.sha256.as_str(), a))
        .collect();

    let mut opts = Options::empty();
    opts.insert(Options::ENABLE_TABLES);
    opts.insert(Options::ENABLE_TASKLISTS);
    opts.insert(Options::ENABLE_STRIKETHROUGH);

    let parser = Parser::new_ext(markdown, opts);

    let mut heading_level: Option<HeadingLevel> = None;
    let mut strong = false;
    let mut emphasis = false;
    let mut strikethrough = false;
    let mut in_code_block = false;
    let mut code_buf = String::new();
    let mut in_blockquote = false;
    let mut list_stack: Vec<Option<u64>> = Vec::new();
    let mut current_link: Option<String> = None;
    let mut in_image: Option<(String, String)> = None; // (dest_url, alt)

    // Paragraph / inline spans buffer
    let mut spans: Vec<InlineSpan> = Vec::new();
    let mut checkbox_counter: usize = 0;
    let mut pending_checkbox: Option<(usize, bool)> = None;
    let mut in_list_item = false;

    // Table buffer
    let mut in_table = false;
    let mut table_rows: Vec<Vec<String>> = Vec::new();
    let mut current_row: Vec<String> = Vec::new();
    let mut in_cell = false;
    let mut current_cell = String::new();
    let mut table_id_counter: usize = 0;

    for ev in parser {
        match ev {
            Event::Start(Tag::Heading { level, .. }) => {
                flush_spans(
                    ui,
                    &mut spans,
                    heading_level,
                    in_blockquote,
                    &list_stack,
                    &mut pending_checkbox,
                    in_list_item,
                    allow_checkbox_toggle,
                    &mut action,
                );
                heading_level = Some(level);
            }
            Event::End(TagEnd::Heading(_)) => {
                flush_spans(
                    ui,
                    &mut spans,
                    heading_level,
                    in_blockquote,
                    &list_stack,
                    &mut pending_checkbox,
                    in_list_item,
                    allow_checkbox_toggle,
                    &mut action,
                );
                heading_level = None;
                ui.add_space(4.0);
            }
            Event::Start(Tag::Paragraph) => {}
            Event::End(TagEnd::Paragraph) => {
                if !in_cell {
                    flush_spans(
                        ui,
                        &mut spans,
                        heading_level,
                        in_blockquote,
                        &list_stack,
                        &mut pending_checkbox,
                        in_list_item,
                        allow_checkbox_toggle,
                        &mut action,
                    );
                    ui.add_space(4.0);
                }
            }
            Event::Start(Tag::BlockQuote(_)) => {
                in_blockquote = true;
            }
            Event::End(TagEnd::BlockQuote(_)) => {
                flush_spans(
                    ui,
                    &mut spans,
                    heading_level,
                    in_blockquote,
                    &list_stack,
                    &mut pending_checkbox,
                    in_list_item,
                    allow_checkbox_toggle,
                    &mut action,
                );
                in_blockquote = false;
                ui.add_space(4.0);
            }
            Event::Start(Tag::CodeBlock(_)) => {
                flush_spans(
                    ui,
                    &mut spans,
                    heading_level,
                    in_blockquote,
                    &list_stack,
                    &mut pending_checkbox,
                    in_list_item,
                    allow_checkbox_toggle,
                    &mut action,
                );
                in_code_block = true;
                code_buf.clear();
            }
            Event::End(TagEnd::CodeBlock) => {
                in_code_block = false;
                egui::Frame::group(ui.style())
                    .inner_margin(egui::Margin::same(8))
                    .show(ui, |ui| {
                        ui.set_min_width(ui.available_width().min(600.0));
                        ui.add(
                            egui::Label::new(
                                egui::RichText::new(code_buf.trim_end()).monospace(),
                            )
                            .selectable(true),
                        );
                    });
                ui.add_space(4.0);
                code_buf.clear();
            }
            Event::Start(Tag::List(start)) => {
                flush_spans(
                    ui,
                    &mut spans,
                    heading_level,
                    in_blockquote,
                    &list_stack,
                    &mut pending_checkbox,
                    in_list_item,
                    allow_checkbox_toggle,
                    &mut action,
                );
                list_stack.push(start);
            }
            Event::End(TagEnd::List(_)) => {
                list_stack.pop();
                if list_stack.is_empty() {
                    ui.add_space(4.0);
                }
            }
            Event::Start(Tag::Item) => {
                in_list_item = true;
                if let Some(Some(n)) = list_stack.last_mut() {
                    // Will increment after rendering this item
                    let _ = n;
                }
            }
            Event::End(TagEnd::Item) => {
                flush_spans(
                    ui,
                    &mut spans,
                    heading_level,
                    in_blockquote,
                    &list_stack,
                    &mut pending_checkbox,
                    in_list_item,
                    allow_checkbox_toggle,
                    &mut action,
                );
                if let Some(Some(n)) = list_stack.last_mut() {
                    *n += 1;
                }
                in_list_item = false;
            }
            Event::TaskListMarker(checked) => {
                let idx = checkbox_counter;
                checkbox_counter += 1;
                pending_checkbox = Some((idx, checked));
            }
            Event::Start(Tag::Strong) => strong = true,
            Event::End(TagEnd::Strong) => strong = false,
            Event::Start(Tag::Emphasis) => emphasis = true,
            Event::End(TagEnd::Emphasis) => emphasis = false,
            Event::Start(Tag::Strikethrough) => strikethrough = true,
            Event::End(TagEnd::Strikethrough) => strikethrough = false,
            Event::Start(Tag::Link { dest_url, .. }) => {
                current_link = Some(dest_url.to_string());
            }
            Event::End(TagEnd::Link) => {
                current_link = None;
            }
            Event::Start(Tag::Image { dest_url, .. }) => {
                in_image = Some((dest_url.to_string(), String::new()));
            }
            Event::End(TagEnd::Image) => {
                if let Some((dest, alt)) = in_image.take() {
                    if in_cell {
                        current_cell.push_str(&format!("[Image: {alt}]"));
                    } else {
                        flush_spans(
                            ui,
                            &mut spans,
                            heading_level,
                            in_blockquote,
                            &list_stack,
                            &mut pending_checkbox,
                            in_list_item,
                            allow_checkbox_toggle,
                            &mut action,
                        );
                        if let Some(sha) = dest.strip_prefix("attachment://") {
                            render_inline_attachment_image(
                                ui,
                                sha,
                                &alt,
                                att_by_sha.get(sha).copied(),
                                blobs,
                                image_cache,
                                &mut action,
                            );
                        } else {
                            ui.label(
                                egui::RichText::new(format!("🖼 [External image: {}]", if alt.is_empty() { &dest } else { &alt }))
                                    .small()
                                    .weak(),
                            );
                        }
                    }
                }
            }
            Event::Start(Tag::Table(_)) => {
                flush_spans(
                    ui,
                    &mut spans,
                    heading_level,
                    in_blockquote,
                    &list_stack,
                    &mut pending_checkbox,
                    in_list_item,
                    allow_checkbox_toggle,
                    &mut action,
                );
                in_table = true;
                table_rows.clear();
            }
            Event::End(TagEnd::Table) => {
                in_table = false;
                table_id_counter += 1;
                render_table(ui, table_id_counter, &table_rows);
                table_rows.clear();
                ui.add_space(6.0);
            }
            Event::Start(Tag::TableHead | Tag::TableRow) => {
                if in_table {
                    current_row.clear();
                }
            }
            Event::End(TagEnd::TableHead | TagEnd::TableRow) => {
                if in_table && !current_row.is_empty() {
                    table_rows.push(std::mem::take(&mut current_row));
                }
            }
            Event::Start(Tag::TableCell) => {
                if in_table {
                    in_cell = true;
                    current_cell.clear();
                }
            }
            Event::End(TagEnd::TableCell) => {
                if in_table && in_cell {
                    current_row.push(current_cell.trim().to_string());
                    current_cell.clear();
                    in_cell = false;
                }
            }
            Event::Text(text) => {
                if in_code_block {
                    code_buf.push_str(&text);
                } else if let Some((_, ref mut alt)) = in_image {
                    alt.push_str(&text);
                } else if in_cell {
                    current_cell.push_str(&text);
                } else {
                    spans.push(InlineSpan {
                        text: text.to_string(),
                        strong,
                        emphasis,
                        strikethrough,
                        code: false,
                        link: current_link.clone(),
                    });
                }
            }
            Event::Code(text) => {
                if in_cell {
                    current_cell.push_str(&text);
                } else {
                    spans.push(InlineSpan {
                        text: text.to_string(),
                        strong,
                        emphasis,
                        strikethrough,
                        code: true,
                        link: current_link.clone(),
                    });
                }
            }
            Event::SoftBreak => {
                if in_code_block {
                    code_buf.push('\n');
                } else if in_cell {
                    current_cell.push(' ');
                } else {
                    flush_spans(
                        ui,
                        &mut spans,
                        heading_level,
                        in_blockquote,
                        &list_stack,
                        &mut pending_checkbox,
                        in_list_item,
                        allow_checkbox_toggle,
                        &mut action,
                    );
                }
            }
            Event::HardBreak => {
                if in_cell {
                    current_cell.push(' ');
                } else {
                    flush_spans(
                        ui,
                        &mut spans,
                        heading_level,
                        in_blockquote,
                        &list_stack,
                        &mut pending_checkbox,
                        in_list_item,
                        allow_checkbox_toggle,
                        &mut action,
                    );
                }
            }
            Event::Rule => {
                flush_spans(
                    ui,
                    &mut spans,
                    heading_level,
                    in_blockquote,
                    &list_stack,
                    &mut pending_checkbox,
                    in_list_item,
                    allow_checkbox_toggle,
                    &mut action,
                );
                ui.separator();
                ui.add_space(4.0);
            }
            _ => {}
        }
    }

    flush_spans(
        ui,
        &mut spans,
        heading_level,
        in_blockquote,
        &list_stack,
        &mut pending_checkbox,
        in_list_item,
        allow_checkbox_toggle,
        &mut action,
    );

    action
}

struct InlineSpan {
    text: String,
    strong: bool,
    emphasis: bool,
    strikethrough: bool,
    code: bool,
    link: Option<String>,
}

#[allow(clippy::too_many_arguments)]
fn flush_spans(
    ui: &mut egui::Ui,
    spans: &mut Vec<InlineSpan>,
    heading_level: Option<HeadingLevel>,
    in_blockquote: bool,
    list_stack: &[Option<u64>],
    pending_checkbox: &mut Option<(usize, bool)>,
    in_list_item: bool,
    allow_checkbox_toggle: bool,
    action: &mut Option<RichViewAction>,
) {
    if spans.is_empty() && pending_checkbox.is_none() {
        return;
    }

    let taken = std::mem::take(spans);
    let checkbox = pending_checkbox.take();

    ui.horizontal_wrapped(|ui| {
        ui.spacing_mut().item_spacing.x = 2.0;

        if in_blockquote {
            ui.label(
                egui::RichText::new("▌ ")
                    .color(ui.visuals().weak_text_color()),
            );
        }

        if in_list_item && !list_stack.is_empty() {
            let indent = (list_stack.len().saturating_sub(1)) as f32 * 16.0;
            if indent > 0.0 {
                ui.add_space(indent);
            }
            if let Some((cb_idx, mut checked)) = checkbox {
                let resp = ui.add_enabled(allow_checkbox_toggle, egui::Checkbox::without_text(&mut checked));
                if resp.changed() {
                    *action = Some(RichViewAction::ToggleCheckbox(cb_idx));
                }
            } else {
                match list_stack.last().copied().flatten() {
                    Some(num) => {
                        ui.label(egui::RichText::new(format!("{num}. ")).weak());
                    }
                    None => {
                        ui.label(egui::RichText::new("• ").weak());
                    }
                }
            }
        } else if let Some((cb_idx, mut checked)) = checkbox {
            let resp = ui.add_enabled(allow_checkbox_toggle, egui::Checkbox::without_text(&mut checked));
            if resp.changed() {
                *action = Some(RichViewAction::ToggleCheckbox(cb_idx));
            }
        }

        let base_size = match heading_level {
            Some(HeadingLevel::H1) => 22.0,
            Some(HeadingLevel::H2) => 18.5,
            Some(HeadingLevel::H3) => 16.0,
            Some(HeadingLevel::H4 | HeadingLevel::H5 | HeadingLevel::H6) => 14.5,
            None => 14.0,
        };

        for sp in taken {
            let mut rt = egui::RichText::new(&sp.text).size(base_size);
            if sp.strong || heading_level.is_some() {
                rt = rt.strong();
            }
            if sp.emphasis {
                rt = rt.italics();
            }
            if sp.strikethrough {
                rt = rt.strikethrough();
            }
            if sp.code {
                rt = rt.monospace().background_color(ui.visuals().code_bg_color);
            }
            if in_blockquote {
                rt = rt.color(ui.visuals().weak_text_color());
            }

            if let Some(ref href) = sp.link {
                if let Some(sha) = href.strip_prefix("attachment://") {
                    if ui
                        .link(rt)
                        .on_hover_text("Click to open attachment")
                        .clicked()
                    {
                        *action = Some(RichViewAction::OpenAttachment(sha.to_string()));
                    }
                } else if ui.link(rt).on_hover_text(href).clicked() {
                    *action = Some(RichViewAction::OpenUrl(href.clone()));
                }
            } else {
                ui.add(egui::Label::new(rt).selectable(true));
            }
        }
    });
}

fn render_inline_attachment_image(
    ui: &mut egui::Ui,
    sha256: &str,
    alt: &str,
    att: Option<&Attachment>,
    blobs: &BlobStore,
    image_cache: &mut ImageCache,
    action: &mut Option<RichViewAction>,
) {
    let label = att
        .map(|a| a.filename.as_str())
        .filter(|s| !s.is_empty())
        .unwrap_or(alt);

    match image_cache.get_or_load(ui.ctx(), blobs, sha256) {
        ImageState::Ready(tex) => {
            let avail_w = (ui.available_width() - 16.0).clamp(120.0, 760.0);
            let orig = tex.size_vec2();
            let scale = (avail_w / orig.x.max(1.0)).min(1.0);
            let display_size = orig * scale;

            let resp = ui
                .add(
                    egui::Image::new((tex.id(), display_size))
                        .corner_radius(4.0)
                        .sense(egui::Sense::click()),
                )
                .on_hover_text(format!("{label} — click to open in system viewer"));
            if resp.clicked() {
                *action = Some(RichViewAction::OpenAttachment(sha256.to_string()));
            }
            ui.add_space(6.0);
        }
        ImageState::Loading => {
            ui.horizontal(|ui| {
                ui.spinner();
                ui.label(egui::RichText::new(format!("Loading {label}...")).small().weak());
            });
        }
        ImageState::Unsupported => {
            if ui
                .button(format!("🖼 Open {label}"))
                .on_hover_text("Open image in system viewer")
                .clicked()
            {
                *action = Some(RichViewAction::OpenAttachment(sha256.to_string()));
            }
        }
    }
}

fn render_table(ui: &mut egui::Ui, id_num: usize, rows: &[Vec<String>]) {
    if rows.is_empty() {
        return;
    }
    let cols = rows.iter().map(|r| r.len()).max().unwrap_or(0);
    if cols == 0 {
        return;
    }

    egui::ScrollArea::horizontal()
        .id_salt(format!("md_table_scroll_{id_num}"))
        .show(ui, |ui| {
            egui::Grid::new(format!("md_table_{id_num}"))
                .striped(true)
                .spacing([12.0, 4.0])
                .show(ui, |ui| {
                    for (r_idx, row) in rows.iter().enumerate() {
                        for c in 0..cols {
                            let cell = row.get(c).map(String::as_str).unwrap_or("");
                            let text = if r_idx == 0 {
                                egui::RichText::new(cell).strong()
                            } else {
                                egui::RichText::new(cell)
                            };
                            ui.add(egui::Label::new(text).selectable(true));
                        }
                        ui.end_row();
                    }
                });
        });
}

/// Toggles the `target_idx`-th Markdown tasklist checkbox (`- [ ]` <-> `- [x]`) in `markdown`.
pub fn toggle_markdown_checkbox(markdown: &str, target_idx: usize) -> String {
    let mut out = String::with_capacity(markdown.len());
    let mut seen = 0usize;
    for (i, line) in markdown.split('\n').enumerate() {
        if i > 0 {
            out.push('\n');
        }
        let trimmed = line.trim_start();
        let leading_len = line.len() - trimmed.len();
        if let Some(rest) = trimmed
            .strip_prefix("- [ ] ")
            .or_else(|| trimmed.strip_prefix("* [ ] "))
        {
            if seen == target_idx {
                let bullet = &trimmed[..2];
                out.push_str(&line[..leading_len]);
                out.push_str(bullet);
                out.push_str("[x] ");
                out.push_str(rest);
                seen += 1;
                continue;
            }
            seen += 1;
        } else if let Some(rest) = trimmed
            .strip_prefix("- [x] ")
            .or_else(|| trimmed.strip_prefix("- [X] "))
            .or_else(|| trimmed.strip_prefix("* [x] "))
            .or_else(|| trimmed.strip_prefix("* [X] "))
        {
            if seen == target_idx {
                let bullet = &trimmed[..2];
                out.push_str(&line[..leading_len]);
                out.push_str(bullet);
                out.push_str("[ ] ");
                out.push_str(rest);
                seen += 1;
                continue;
            }
            seen += 1;
        }
        out.push_str(line);
    }
    out
}

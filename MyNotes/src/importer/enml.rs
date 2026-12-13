use quick_xml::events::Event;
use quick_xml::Reader;
use std::collections::{HashMap, HashSet};

#[derive(Debug, Clone)]
pub struct ResolvedResource {
    pub sha256: String,
    pub md5: String,
    pub filename: String,
    pub mime_type: String,
    pub is_image: bool,
}

#[derive(Debug, Clone)]
pub struct EnexTask {
    pub title: String,
    pub completed: bool,
}

#[derive(Debug, Clone)]
pub struct ConvertedEnml {
    pub markdown: String,
    pub sanitized_html: String,
    pub plain_text: String,
}

/// Converts Evernote ENML XML + optional `<task>` items into:
/// - Clean editable Markdown (`attachment://<sha256>` links for embedded media)
/// - Sanitized HTML via `ammonia` (preserving rich web clips & tables safely)
/// - Plain text for SQLite FTS5 indexing
pub fn convert_enml(
    enml: &str,
    resources_by_md5: &HashMap<String, ResolvedResource>,
    tasks: &[EnexTask],
) -> ConvertedEnml {
    let mut md = String::with_capacity(enml.len() / 2);
    let mut html_out = String::with_capacity(enml.len());
    let mut plain = String::with_capacity(enml.len() / 2);

    let mut reader = Reader::from_str(enml);
    reader.config_mut().trim_text(false);
    reader.config_mut().check_end_names = false;

    let mut in_note = false;
    let mut skip_depth: usize = 0;
    let mut list_stack: Vec<ListKind> = Vec::new();
    let mut link_href_stack: Vec<Option<String>> = Vec::new();
    let mut in_code_block = false;

    // Table tracking for Markdown rendering
    let mut in_table = false;
    let mut table_rows: Vec<Vec<String>> = Vec::new();
    let mut current_row: Vec<String> = Vec::new();
    let mut in_cell = false;
    let mut current_cell = String::new();

    let mut referenced_md5s: HashSet<String> = HashSet::new();

    let mut buf = Vec::new();
    loop {
        match reader.read_event_into(&mut buf) {
            Ok(Event::Start(ref e)) => {
                let tag = String::from_utf8_lossy(e.name().as_ref()).to_ascii_lowercase();
                if tag == "en-note" {
                    in_note = true;
                    buf.clear();
                    continue;
                }
                if !in_note {
                    buf.clear();
                    continue;
                }
                if matches!(tag.as_str(), "script" | "style" | "iframe" | "object" | "embed") {
                    skip_depth += 1;
                    buf.clear();
                    continue;
                }
                if skip_depth > 0 {
                    skip_depth += 1;
                    buf.clear();
                    continue;
                }

                // Handle ENML-specific elements
                if tag == "en-todo" {
                    let checked = attr_value(e, "checked")
                        .map(|v| v.eq_ignore_ascii_case("true"))
                        .unwrap_or(false);
                    push_todo(&mut md, &mut html_out, &mut plain, in_cell, &mut current_cell, checked);
                    buf.clear();
                    continue;
                }
                if tag == "en-media" {
                    handle_en_media(
                        e,
                        resources_by_md5,
                        &mut referenced_md5s,
                        &mut md,
                        &mut html_out,
                        &mut plain,
                        in_cell,
                        &mut current_cell,
                    );
                    buf.clear();
                    continue;
                }

                // Append safe raw start tag to html_out (will be sanitized by ammonia after)
                append_html_start_tag(&mut html_out, &tag, e);

                // Markdown emission
                match tag.as_str() {
                    "h1" => push_md_block_prefix(&mut md, in_cell, "# "),
                    "h2" => push_md_block_prefix(&mut md, in_cell, "## "),
                    "h3" => push_md_block_prefix(&mut md, in_cell, "### "),
                    "h4" => push_md_block_prefix(&mut md, in_cell, "#### "),
                    "h5" => push_md_block_prefix(&mut md, in_cell, "##### "),
                    "h6" => push_md_block_prefix(&mut md, in_cell, "###### "),
                    "p" | "div" => {
                        if !in_cell && !md.is_empty() && !md.ends_with('\n') {
                            md.push('\n');
                        }
                        if !plain.is_empty() && !plain.ends_with('\n') {
                            plain.push('\n');
                        }
                    }
                    "br" => {
                        if in_cell {
                            current_cell.push(' ');
                        } else {
                            md.push('\n');
                        }
                        plain.push('\n');
                    }
                    "hr" => {
                        if !in_cell {
                            ensure_newline(&mut md);
                            md.push_str("\n---\n\n");
                        }
                    }
                    "b" | "strong" => push_inline(&mut md, in_cell, &mut current_cell, "**"),
                    "i" | "em" => push_inline(&mut md, in_cell, &mut current_cell, "*"),
                    "s" | "del" | "strike" => push_inline(&mut md, in_cell, &mut current_cell, "~~"),
                    "code" => {
                        if !in_code_block {
                            push_inline(&mut md, in_cell, &mut current_cell, "`");
                        }
                    }
                    "pre" => {
                        in_code_block = true;
                        if !in_cell {
                            ensure_newline(&mut md);
                            md.push_str("```\n");
                        }
                    }
                    "blockquote" => {
                        if !in_cell {
                            ensure_newline(&mut md);
                            md.push_str("> ");
                        }
                    }
                    "ul" => {
                        list_stack.push(ListKind::Unordered);
                        if !in_cell {
                            ensure_newline(&mut md);
                        }
                    }
                    "ol" => {
                        list_stack.push(ListKind::Ordered(0));
                        if !in_cell {
                            ensure_newline(&mut md);
                        }
                    }
                    "li" => {
                        if !in_cell {
                            ensure_newline(&mut md);
                            let indent = "  ".repeat(list_stack.len().saturating_sub(1));
                            md.push_str(&indent);
                            match list_stack.last_mut() {
                                Some(ListKind::Ordered(n)) => {
                                    *n += 1;
                                    md.push_str(&format!("{n}. "));
                                }
                                _ => md.push_str("- "),
                            }
                        }
                        if !plain.is_empty() && !plain.ends_with('\n') {
                            plain.push('\n');
                        }
                    }
                    "a" => {
                        let href = attr_value(e, "href").filter(|h| is_safe_url(h));
                        if href.is_some() {
                            push_inline(&mut md, in_cell, &mut current_cell, "[");
                        }
                        link_href_stack.push(href);
                    }
                    "table" => {
                        in_table = true;
                        table_rows.clear();
                    }
                    "tr" => {
                        if in_table {
                            current_row.clear();
                        }
                    }
                    "td" | "th" => {
                        if in_table {
                            in_cell = true;
                            current_cell.clear();
                        }
                    }
                    "img" => {
                        if let Some(src) = attr_value(e, "src").filter(|s| is_safe_url(s)) {
                            let alt = attr_value(e, "alt").unwrap_or_else(|| "image".to_string());
                            let snippet = format!("![{}]({})", escape_md_bracket(&alt), src);
                            push_inline(&mut md, in_cell, &mut current_cell, &snippet);
                        }
                    }
                    _ => {}
                }
            }
            Ok(Event::Empty(ref e)) => {
                let tag = String::from_utf8_lossy(e.name().as_ref()).to_ascii_lowercase();
                if !in_note || skip_depth > 0 {
                    buf.clear();
                    continue;
                }
                match tag.as_str() {
                    "en-todo" => {
                        let checked = attr_value(e, "checked")
                            .map(|v| v.eq_ignore_ascii_case("true"))
                            .unwrap_or(false);
                        push_todo(
                            &mut md,
                            &mut html_out,
                            &mut plain,
                            in_cell,
                            &mut current_cell,
                            checked,
                        );
                    }
                    "en-media" => {
                        handle_en_media(
                            e,
                            resources_by_md5,
                            &mut referenced_md5s,
                            &mut md,
                            &mut html_out,
                            &mut plain,
                            in_cell,
                            &mut current_cell,
                        );
                    }
                    "br" => {
                        html_out.push_str("<br/>");
                        if in_cell {
                            current_cell.push(' ');
                        } else {
                            md.push('\n');
                        }
                        plain.push('\n');
                    }
                    "hr" => {
                        html_out.push_str("<hr/>");
                        if !in_cell {
                            ensure_newline(&mut md);
                            md.push_str("\n---\n\n");
                        }
                    }
                    "img" => {
                        append_html_start_tag(&mut html_out, "img", e);
                        if let Some(src) = attr_value(e, "src").filter(|s| is_safe_url(s)) {
                            let alt = attr_value(e, "alt").unwrap_or_else(|| "image".to_string());
                            let snippet = format!("![{}]({})", escape_md_bracket(&alt), src);
                            push_inline(&mut md, in_cell, &mut current_cell, &snippet);
                        }
                    }
                    _ => {}
                }
            }
            Ok(Event::End(ref e)) => {
                let tag = String::from_utf8_lossy(e.name().as_ref()).to_ascii_lowercase();
                if tag == "en-note" {
                    in_note = false;
                    buf.clear();
                    continue;
                }
                if !in_note {
                    buf.clear();
                    continue;
                }
                if skip_depth > 0 {
                    skip_depth -= 1;
                    buf.clear();
                    continue;
                }
                if matches!(tag.as_str(), "en-todo" | "en-media") {
                    buf.clear();
                    continue;
                }

                html_out.push_str(&format!("</{tag}>"));

                match tag.as_str() {
                    "h1" | "h2" | "h3" | "h4" | "h5" | "h6" | "p" => {
                        if !in_cell {
                            ensure_double_newline(&mut md);
                        }
                        if !plain.ends_with('\n') {
                            plain.push('\n');
                        }
                    }
                    "div" | "li" | "blockquote" => {
                        if !in_cell {
                            ensure_newline(&mut md);
                        }
                        if !plain.ends_with('\n') {
                            plain.push('\n');
                        }
                    }
                    "b" | "strong" => push_inline(&mut md, in_cell, &mut current_cell, "**"),
                    "i" | "em" => push_inline(&mut md, in_cell, &mut current_cell, "*"),
                    "s" | "del" | "strike" => push_inline(&mut md, in_cell, &mut current_cell, "~~"),
                    "code" => {
                        if !in_code_block {
                            push_inline(&mut md, in_cell, &mut current_cell, "`");
                        }
                    }
                    "pre" => {
                        in_code_block = false;
                        if !in_cell {
                            ensure_newline(&mut md);
                            md.push_str("```\n\n");
                        }
                    }
                    "ul" | "ol" => {
                        list_stack.pop();
                        if list_stack.is_empty() && !in_cell {
                            ensure_double_newline(&mut md);
                        }
                    }
                    "a" => {
                        if let Some(Some(href)) = link_href_stack.pop() {
                            push_inline(&mut md, in_cell, &mut current_cell, &format!("]({href})"));
                        }
                    }
                    "td" | "th" => {
                        if in_table && in_cell {
                            let cleaned = current_cell
                                .replace('\n', " ")
                                .replace('|', "\\|")
                                .trim()
                                .to_string();
                            current_row.push(cleaned);
                            current_cell.clear();
                            in_cell = false;
                            plain.push(' ');
                        }
                    }
                    "tr" => {
                        if in_table && !current_row.is_empty() {
                            table_rows.push(std::mem::take(&mut current_row));
                            plain.push('\n');
                        }
                    }
                    "table" => {
                        if in_table {
                            flush_markdown_table(&mut md, &table_rows);
                            table_rows.clear();
                            in_table = false;
                            in_cell = false;
                        }
                    }
                    _ => {}
                }
            }
            Ok(Event::Text(ref e)) => {
                if !in_note || skip_depth > 0 {
                    buf.clear();
                    continue;
                }
                let text = e.unescape().map(|c| c.into_owned()).unwrap_or_default();
                let normalized = text.replace('\u{00a0}', " ");
                html_out.push_str(&escape_html(&normalized));
                if in_cell {
                    current_cell.push_str(&normalized);
                } else {
                    md.push_str(&normalized);
                }
                plain.push_str(&normalized);
            }
            Ok(Event::CData(ref e)) => {
                if !in_note || skip_depth > 0 {
                    buf.clear();
                    continue;
                }
                let text = String::from_utf8_lossy(e.as_ref());
                html_out.push_str(&escape_html(&text));
                if in_cell {
                    current_cell.push_str(&text);
                } else {
                    md.push_str(&text);
                }
                plain.push_str(&text);
            }
            Ok(Event::Eof) => break,
            Err(_) => break,
            _ => {}
        }
        buf.clear();
    }

    // Append any resources that weren't referenced by an <en-media> tag
    let mut unreferenced: Vec<&ResolvedResource> = resources_by_md5
        .values()
        .filter(|r| !referenced_md5s.contains(&r.md5))
        .collect();
    unreferenced.sort_by(|a, b| a.filename.cmp(&b.filename));
    if !unreferenced.is_empty() {
        ensure_double_newline(&mut md);
        for r in unreferenced {
            if r.is_image {
                md.push_str(&format!(
                    "![{}](attachment://{})\n\n",
                    escape_md_bracket(&r.filename),
                    r.sha256
                ));
                html_out.push_str(&format!(
                    "<p><img src=\"attachment://{}\" alt=\"{}\"/></p>",
                    r.sha256,
                    escape_html(&r.filename)
                ));
            } else {
                md.push_str(&format!(
                    "- [📎 {}](attachment://{})\n",
                    escape_md_bracket(&r.filename),
                    r.sha256
                ));
                html_out.push_str(&format!(
                    "<p><a href=\"attachment://{}\">📎 {}</a></p>",
                    r.sha256,
                    escape_html(&r.filename)
                ));
            }
            plain.push(' ');
            plain.push_str(&r.filename);
        }
    }

    // Append Evernote <task> items if present
    if !tasks.is_empty() {
        ensure_double_newline(&mut md);
        md.push_str("## Tasks\n\n");
        html_out.push_str("<h2>Tasks</h2><ul class=\"en-tasks\">");
        plain.push_str("\nTasks:\n");
        for t in tasks {
            let mark = if t.completed { "x" } else { " " };
            md.push_str(&format!("- [{mark}] {}\n", t.title));
            let checked_attr = if t.completed { " checked" } else { "" };
            html_out.push_str(&format!(
                "<li><input type=\"checkbox\" disabled{checked_attr}/> {}</li>",
                escape_html(&t.title)
            ));
            plain.push_str(&t.title);
            plain.push('\n');
        }
        html_out.push_str("</ul>");
    }

    let cleaned_md = collapse_excess_newlines(md.trim());
    let sanitized_html = sanitize_html(&html_out);
    let cleaned_plain = collapse_whitespace(&plain);

    ConvertedEnml {
        markdown: cleaned_md,
        sanitized_html,
        plain_text: cleaned_plain,
    }
}

/// Sanitizes HTML safely using `ammonia`, allowing our internal `attachment:` scheme
/// and disabled `<input type="checkbox">` for rendered to-do lists while stripping
/// all scripts, iframes, event handlers, and `javascript:` URLs.
pub fn sanitize_html(raw_html: &str) -> String {
    let mut builder = ammonia::Builder::default();
    builder.add_url_schemes(["attachment", "data"]);
    builder.add_tags(["input"]);
    builder.add_tag_attributes("input", ["type", "checked", "disabled"]);
    builder.add_generic_attributes(["class"]);
    builder.clean(raw_html).to_string()
}

#[derive(Debug, Clone, Copy)]
enum ListKind {
    Unordered,
    Ordered(usize),
}

fn push_todo(
    md: &mut String,
    html_out: &mut String,
    plain: &mut String,
    in_cell: bool,
    current_cell: &mut String,
    checked: bool,
) {
    let mark = if checked { "[x] " } else { "[ ] " };
    if in_cell {
        current_cell.push_str(mark);
    } else {
        if !md.is_empty() && !md.ends_with('\n') && !md.ends_with("- ") {
            md.push('\n');
        }
        if !md.ends_with("- ") {
            md.push_str("- ");
        }
        md.push_str(mark);
    }
    let checked_attr = if checked { " checked" } else { "" };
    html_out.push_str(&format!(
        "<input type=\"checkbox\" disabled{checked_attr}/> "
    ));
    plain.push_str(mark);
}

#[allow(clippy::too_many_arguments)]
fn handle_en_media(
    e: &quick_xml::events::BytesStart<'_>,
    resources_by_md5: &HashMap<String, ResolvedResource>,
    referenced_md5s: &mut HashSet<String>,
    md: &mut String,
    html_out: &mut String,
    plain: &mut String,
    in_cell: bool,
    current_cell: &mut String,
) {
    let hash = attr_value(e, "hash").map(|s| s.to_ascii_lowercase());
    let Some(md5) = hash else { return };
    let Some(res) = resources_by_md5.get(&md5) else {
        return;
    };
    referenced_md5s.insert(md5);

    if res.is_image {
        let md_img = format!(
            "![{}](attachment://{})",
            escape_md_bracket(&res.filename),
            res.sha256
        );
        if in_cell {
            current_cell.push_str(&md_img);
        } else {
            ensure_newline(md);
            md.push_str(&md_img);
            md.push('\n');
        }
        html_out.push_str(&format!(
            "<img src=\"attachment://{}\" alt=\"{}\"/>",
            res.sha256,
            escape_html(&res.filename)
        ));
    } else {
        let md_link = format!(
            "[📎 {}](attachment://{})",
            escape_md_bracket(&res.filename),
            res.sha256
        );
        if in_cell {
            current_cell.push_str(&md_link);
        } else {
            ensure_newline(md);
            md.push_str(&md_link);
            md.push('\n');
        }
        html_out.push_str(&format!(
            "<p class=\"attachment-ref\"><a href=\"attachment://{}\">📎 {}</a></p>",
            res.sha256,
            escape_html(&res.filename)
        ));
    }
    plain.push(' ');
    plain.push_str(&res.filename);
    plain.push(' ');
}

fn append_html_start_tag(out: &mut String, tag: &str, e: &quick_xml::events::BytesStart<'_>) {
    out.push('<');
    out.push_str(tag);
    for attr in e.attributes().flatten() {
        let k = String::from_utf8_lossy(attr.key.as_ref()).to_ascii_lowercase();
        if matches!(
            k.as_str(),
            "href" | "src" | "alt" | "title" | "colspan" | "rowspan" | "align"
        ) {
            if let Ok(v) = attr.unescape_value() {
                if matches!(k.as_str(), "href" | "src") && !is_safe_url(&v) {
                    continue;
                }
                out.push(' ');
                out.push_str(&k);
                out.push_str("=\"");
                out.push_str(&escape_html(&v));
                out.push('"');
            }
        }
    }
    out.push('>');
}

fn attr_value(e: &quick_xml::events::BytesStart<'_>, name: &str) -> Option<String> {
    for attr in e.attributes().flatten() {
        let k = String::from_utf8_lossy(attr.key.as_ref());
        if k.eq_ignore_ascii_case(name) {
            return attr.unescape_value().ok().map(|v| v.into_owned());
        }
    }
    None
}

fn is_safe_url(url: &str) -> bool {
    let trimmed = url.trim().to_ascii_lowercase();
    trimmed.starts_with("http://")
        || trimmed.starts_with("https://")
        || trimmed.starts_with("mailto:")
        || trimmed.starts_with("attachment://")
        || trimmed.starts_with('#')
}

fn push_md_block_prefix(md: &mut String, in_cell: bool, prefix: &str) {
    if !in_cell {
        ensure_double_newline(md);
        md.push_str(prefix);
    }
}

fn push_inline(md: &mut String, in_cell: bool, current_cell: &mut String, s: &str) {
    if in_cell {
        current_cell.push_str(s);
    } else {
        md.push_str(s);
    }
}

fn ensure_newline(s: &mut String) {
    if !s.is_empty() && !s.ends_with('\n') {
        s.push('\n');
    }
}

fn ensure_double_newline(s: &mut String) {
    if s.is_empty() {
        return;
    }
    if s.ends_with("\n\n") {
        return;
    }
    if s.ends_with('\n') {
        s.push('\n');
    } else {
        s.push_str("\n\n");
    }
}

fn flush_markdown_table(md: &mut String, rows: &[Vec<String>]) {
    if rows.is_empty() {
        return;
    }
    let cols = rows.iter().map(|r| r.len()).max().unwrap_or(0);
    if cols == 0 {
        return;
    }
    ensure_double_newline(md);
    for (i, row) in rows.iter().enumerate() {
        md.push('|');
        for c in 0..cols {
            let cell = row.get(c).map(String::as_str).unwrap_or("");
            md.push(' ');
            md.push_str(cell);
            md.push_str(" |");
        }
        md.push('\n');
        if i == 0 {
            md.push('|');
            for _ in 0..cols {
                md.push_str(" --- |");
            }
            md.push('\n');
        }
    }
    md.push('\n');
}

fn collapse_excess_newlines(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut newline_run = 0usize;
    for ch in s.chars() {
        if ch == '\r' {
            continue;
        }
        if ch == '\n' {
            newline_run += 1;
            if newline_run <= 2 {
                out.push('\n');
            }
        } else {
            newline_run = 0;
            out.push(ch);
        }
    }
    out
}

fn collapse_whitespace(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut prev_ws = false;
    for ch in s.chars() {
        if ch.is_whitespace() {
            if !prev_ws && !out.is_empty() {
                out.push(' ');
            }
            prev_ws = true;
        } else {
            out.push(ch);
            prev_ws = false;
        }
    }
    out.trim().to_string()
}

pub fn escape_html(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for ch in s.chars() {
        match ch {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&#39;"),
            _ => out.push(ch),
        }
    }
    out
}

fn escape_md_bracket(s: &str) -> String {
    s.replace('[', "\\[").replace(']', "\\]")
}

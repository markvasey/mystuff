use crate::db::{Attachment, BlobStore, NoteDetail};
use crate::html_sync::paths::{sanitize_attachment_filename, url_encode_path_segment};
use crate::importer::enml::{escape_html, sanitize_html};
use base64::Engine;
use image::ImageReader;
use pulldown_cmark::{html as cmark_html, Options, Parser};
use std::collections::HashMap;
use std::io::Cursor;

pub struct RenderedHtmlNote {
    pub html: String,
    /// Non-image attachments to write into `_attachments/<note_stem>/<filename>`.
    pub external_attachments: Vec<(String, Vec<u8>)>,
}

/// Renders a note to a self-contained, mobile-friendly HTML5 page suitable for
/// Dropbox iPhone/web search and preview.
/// - Images are inlined as `data:` URIs (downscaled if oversized so HTML files stay fast on iOS).
/// - Non-image files (PDF, DOCX, XLSX, M4A, etc.) are returned for `_attachments/<note_stem>/`.
pub fn render_note_html(
    note: &NoteDetail,
    blobs: &BlobStore,
    note_stem: &str,
    max_image_width: u32,
) -> RenderedHtmlNote {
    // 1. Convert body to sanitized HTML (use untouched legacy_html for legacy clips,
    //    or Markdown -> HTML for native/edited notes).
    let base_html = if let Some(ref legacy) = note.legacy_html {
        sanitize_html(legacy)
    } else {
        let mut opts = Options::empty();
        opts.insert(Options::ENABLE_TABLES);
        opts.insert(Options::ENABLE_TASKLISTS);
        opts.insert(Options::ENABLE_STRIKETHROUGH);
        let parser = Parser::new_ext(&note.content_md, opts);
        let mut raw = String::new();
        cmark_html::push_html(&mut raw, parser);
        sanitize_html(&raw)
    };

    // 2. Prepare attachment lookup by sha256
    let mut external_attachments: Vec<(String, Vec<u8>)> = Vec::new();
    let mut external_file_links: Vec<(String, String, String)> = Vec::new(); // (safe_name, href, size)
    let mut sha_to_replacement: HashMap<String, String> = HashMap::new();
    let mut used_att_names: HashMap<String, usize> = HashMap::new();

    for att in &note.attachments {
        let Ok(raw_bytes) = blobs.get_bytes(&att.sha256) else {
            continue;
        };

        if att.is_image() {
            let data_uri = encode_image_data_uri(&raw_bytes, &att.mime_type, max_image_width);
            sha_to_replacement.insert(att.sha256.clone(), data_uri);
        } else {
            let safe_name = deduplicate_name(
                &sanitize_attachment_filename(&att.filename),
                &mut used_att_names,
            );
            let href = format!(
                "_attachments/{}/{}",
                url_encode_path_segment(note_stem),
                url_encode_path_segment(&safe_name)
            );
            sha_to_replacement.insert(att.sha256.clone(), href.clone());
            external_file_links.push((safe_name.clone(), href, att.human_size()));
            external_attachments.push((safe_name, raw_bytes));
        }
    }

    // 3. Rewrite `attachment://<sha256>` references in the body HTML
    let mut body_html = base_html;
    for (sha, replacement) in &sha_to_replacement {
        let needle = format!("attachment://{sha}");
        if body_html.contains(&needle) {
            body_html = body_html.replace(&needle, replacement);
        }
    }

    // Also append any image attachments that weren't referenced inline in legacy/edited body
    let mut orphan_images_html = String::new();
    for att in &note.attachments {
        if att.is_image() {
            if let Some(data_uri) = sha_to_replacement.get(&att.sha256) {
                if !body_html.contains(data_uri.as_str()) {
                    orphan_images_html.push_str(&format!(
                        "<figure class=\"att-img\"><img src=\"{}\" alt=\"{}\"/><figcaption>{}</figcaption></figure>\n",
                        data_uri,
                        escape_html(&att.filename),
                        escape_html(&att.filename)
                    ));
                }
            }
        }
    }

    let attachments_section = if external_file_links.is_empty() {
        String::new()
    } else {
        let mut sec = String::from("<section class=\"attachments\"><h2>Attachments</h2><ul>");
        for (name, href, size) in &external_file_links {
            sec.push_str(&format!(
                "<li><a href=\"{href}\">📎 {}</a> <span class=\"meta\">({})</span></li>",
                escape_html(name),
                escape_html(size)
            ));
        }
        sec.push_str("</ul></section>");
        sec
    };

    let breadcrumb = match &note.stack_name {
        Some(st) => format!("{} / {}", escape_html(st), escape_html(&note.notebook_name)),
        None => escape_html(&note.notebook_name),
    };

    let title_esc = escape_html(&note.title);
    let created_short = format_short_date(&note.created_at);
    let updated_short = format_short_date(&note.updated_at);

    let html = format!(
        r#"<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>{title_esc}</title>
<style>
  :root {{ color-scheme: light; }}
  body {{
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Helvetica, Arial, sans-serif;
    line-height: 1.6;
    color: #1f2328;
    background: #ffffff;
    max-width: 860px;
    margin: 0 auto;
    padding: 20px 18px 48px;
    word-wrap: break-word;
  }}
  header.note-header {{
    border-bottom: 1px solid #d8dee4;
    margin-bottom: 20px;
    padding-bottom: 12px;
  }}
  header.note-header h1 {{
    margin: 0 0 6px 0;
    font-size: 1.65rem;
    line-height: 1.25;
  }}
  .note-meta {{
    font-size: 0.85rem;
    color: #57606a;
  }}
  article img {{
    max-width: 100%;
    height: auto;
    border-radius: 4px;
    display: block;
    margin: 12px 0;
  }}
  article table {{
    border-collapse: collapse;
    width: 100%;
    margin: 14px 0;
    font-size: 0.94rem;
    display: block;
    overflow-x: auto;
  }}
  article th, article td {{
    border: 1px solid #d0d7de;
    padding: 6px 10px;
    text-align: left;
  }}
  article th {{ background: #f6f8fa; }}
  article pre, article code {{
    font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
    background: #f6f8fa;
    border-radius: 4px;
  }}
  article code {{ padding: 2px 5px; font-size: 0.9em; }}
  article pre {{ padding: 12px; overflow-x: auto; }}
  article pre code {{ padding: 0; background: none; }}
  article blockquote {{
    margin: 12px 0;
    padding: 4px 14px;
    border-left: 3px solid #d0d7de;
    color: #57606a;
  }}
  section.attachments {{
    margin-top: 28px;
    padding-top: 14px;
    border-top: 1px solid #d8dee4;
  }}
  section.attachments h2 {{ font-size: 1.05rem; margin: 0 0 8px 0; }}
  section.attachments ul {{ padding-left: 20px; }}
  figure.att-img {{ margin: 16px 0; }}
  figure.att-img figcaption {{ font-size: 0.82rem; color: #57606a; }}
</style>
</head>
<body>
<header class="note-header">
  <h1>{title_esc}</h1>
  <div class="note-meta">{breadcrumb} &middot; Created {created_short} &middot; Updated {updated_short}</div>
</header>
<article>
{body_html}
{orphan_images_html}
</article>
{attachments_section}
</body>
</html>
"#
    );

    RenderedHtmlNote {
        html,
        external_attachments,
    }
}

/// Encodes an image as a `data:` URI, downscaling oversized photos so mobile Dropbox
/// HTML previews load quickly without blowing up file sizes.
pub fn encode_image_data_uri(raw: &[u8], mime_type: &str, max_width: u32) -> String {
    let mime_lower = mime_type.to_ascii_lowercase();
    if mime_lower == "image/svg+xml" {
        let b64 = base64::engine::general_purpose::STANDARD.encode(raw);
        return format!("data:image/svg+xml;base64,{b64}");
    }

    // Small images (<= 220 KB) can be embedded losslessly without re-encoding
    const DIRECT_EMBED_THRESHOLD: usize = 220 * 1024;
    if raw.len() <= DIRECT_EMBED_THRESHOLD || mime_lower == "image/gif" {
        let b64 = base64::engine::general_purpose::STANDARD.encode(raw);
        return format!("data:{mime_lower};base64,{b64}");
    }

    // Try decoding & downscaling oversized raster images
    if let Ok(reader) = ImageReader::new(Cursor::new(raw)).with_guessed_format() {
        if let Ok(img) = reader.decode() {
            let resized = if max_width > 0 && img.width() > max_width {
                let new_h = ((img.height() as u64 * max_width as u64) / img.width() as u64)
                    .max(1) as u32;
                img.resize(max_width, new_h, image::imageops::FilterType::Triangle)
            } else {
                img
            };

            let rgb = resized.to_rgb8();
            let mut jpeg_buf = Vec::new();
            let mut encoder = image::codecs::jpeg::JpegEncoder::new_with_quality(&mut jpeg_buf, 80);
            if encoder.encode_image(&rgb).is_ok() && jpeg_buf.len() < raw.len() {
                let b64 = base64::engine::general_purpose::STANDARD.encode(&jpeg_buf);
                return format!("data:image/jpeg;base64,{b64}");
            }
        }
    }

    // Fallback: embed original bytes directly
    let b64 = base64::engine::general_purpose::STANDARD.encode(raw);
    format!("data:{mime_lower};base64,{b64}")
}

/// Renders the root `Notes/index.html` catalog page linking to all synced notes.
pub fn render_root_index_html(
    entries: &[(Option<String>, String, String, String, String)], // (stack, notebook, title, rel_href, updated)
) -> String {
    let mut grouped: Vec<(String, Vec<(&str, &str, &str)>)> = Vec::new();
    let mut group_idx: HashMap<String, usize> = HashMap::new();

    for (stack, nb, title, href, updated) in entries {
        let key = match stack {
            Some(st) => format!("{st} / {nb}"),
            None => nb.clone(),
        };
        let idx = *group_idx.entry(key.clone()).or_insert_with(|| {
            let i = grouped.len();
            grouped.push((key, Vec::new()));
            i
        });
        grouped[idx].1.push((title.as_str(), href.as_str(), updated.as_str()));
    }

    let mut sections = String::new();
    for (nb_label, notes) in &grouped {
        sections.push_str(&format!(
            "<details open><summary><strong>{}</strong> <span class=\"cnt\">({})</span></summary><ul>\n",
            escape_html(nb_label),
            notes.len()
        ));
        for (title, href, updated) in notes {
            sections.push_str(&format!(
                "<li><a href=\"{href}\">{}</a> <span class=\"dt\">{}</span></li>\n",
                escape_html(title),
                escape_html(&format_short_date(updated))
            ));
        }
        sections.push_str("</ul></details>\n");
    }

    format!(
        r#"<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>MyNotes Index</title>
<style>
  body {{
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
    max-width: 860px; margin: 0 auto; padding: 20px 16px 48px;
    color: #1f2328; background: #fff; line-height: 1.5;
  }}
  h1 {{ margin-top: 0; border-bottom: 1px solid #d8dee4; padding-bottom: 10px; }}
  details {{ margin: 10px 0; }}
  summary {{ cursor: pointer; padding: 4px 0; }}
  .cnt, .dt {{ color: #57606a; font-size: 0.85em; }}
  ul {{ margin: 4px 0 8px 0; }}
</style>
</head>
<body>
<h1>MyNotes ({} notes)</h1>
{sections}
</body>
</html>
"#,
        entries.len()
    )
}

fn deduplicate_name(name: &str, counts: &mut HashMap<String, usize>) -> String {
    let key = name.to_ascii_lowercase();
    let entry = counts.entry(key).or_insert(0);
    *entry += 1;
    if *entry == 1 {
        name.to_string()
    } else if let Some((stem, ext)) = name.rsplit_once('.') {
        format!("{stem}_{}.{ext}", *entry)
    } else {
        format!("{name}_{}", *entry)
    }
}

pub fn format_short_date(iso: &str) -> String {
    if iso.len() >= 10 {
        iso[..10].to_string()
    } else {
        iso.to_string()
    }
}

#[allow(dead_code)]
fn _assert_attachment_ref(_: &Attachment) {}

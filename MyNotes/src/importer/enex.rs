use crate::db::{hex_lower, BlobStore, NotesDb};
use crate::importer::backup_db::load_original_notebook_names;
use crate::importer::enml::{convert_enml, EnexTask, ResolvedResource};
use base64::Engine;
use md5::{Digest as Md5Digest, Md5};
use quick_xml::events::Event;
use quick_xml::Reader;
use std::collections::HashMap;
use std::fs::{self, File};
use std::io::BufReader;
use std::path::{Path, PathBuf};
use std::sync::mpsc::Sender;

#[derive(Debug, Clone)]
pub struct ImportProgress {
    pub files_done: usize,
    pub total_files: usize,
    pub notes_imported: usize,
    pub attachments_imported: usize,
    pub current_notebook: String,
    pub finished: bool,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Default)]
pub struct ImportSummary {
    pub notebooks_imported: usize,
    pub notes_imported: usize,
    pub attachments_imported: usize,
    pub warnings: Vec<String>,
}

/// Imports all `.enex` files found under `<import_dir>/enex/` (or directly in `<import_dir>` if no
/// `enex/` subdirectory exists), optionally cross-referencing `<import_dir>/en_backup.db`'s plain
/// `notebooks` SQL table (read-only, zero pickle parsing) to recover exact unsanitized notebook names.
pub fn import_evernote_directory(
    import_dir: &Path,
    db: &mut NotesDb,
    blobs: &BlobStore,
    progress_tx: Option<&Sender<ImportProgress>>,
) -> Result<ImportSummary, String> {
    let enex_root = if import_dir.join("enex").is_dir() {
        import_dir.join("enex")
    } else if import_dir.is_dir() {
        import_dir.to_path_buf()
    } else {
        return Err(format!(
            "Import directory does not exist: {}",
            import_dir.display()
        ));
    };

    let original_names = load_original_notebook_names(&import_dir.join("en_backup.db"));

    let mut enex_files = Vec::new();
    collect_enex_files(&enex_root, &mut enex_files)?;
    enex_files.sort();

    if enex_files.is_empty() {
        return Err(format!("No .enex files found in {}", enex_root.display()));
    }

    let total_files = enex_files.len();
    let mut summary = ImportSummary::default();

    for (idx, file_path) in enex_files.iter().enumerate() {
        let rel = file_path.strip_prefix(&enex_root).unwrap_or(file_path);
        let raw_stack = rel
            .parent()
            .and_then(|p| p.file_name())
            .and_then(|n| n.to_str())
            .map(|s| s.to_string());
        let raw_nb = rel
            .file_stem()
            .and_then(|n| n.to_str())
            .unwrap_or("Imported")
            .to_string();

        let lookup_key = (
            raw_stack.as_deref().unwrap_or("").to_lowercase(),
            raw_nb.to_lowercase(),
        );
        let (stack_name, notebook_name) = original_names
            .get(&lookup_key)
            .cloned()
            .unwrap_or((raw_stack, raw_nb));

        let display_nb = match &stack_name {
            Some(st) => format!("{st} / {notebook_name}"),
            None => notebook_name.clone(),
        };

        if let Some(tx) = progress_tx {
            let _ = tx.send(ImportProgress {
                files_done: idx,
                total_files,
                notes_imported: summary.notes_imported,
                attachments_imported: summary.attachments_imported,
                current_notebook: display_nb.clone(),
                finished: false,
                error: None,
            });
        }

        let nb = db.get_or_create_notebook(&notebook_name, stack_name.as_deref())?;
        summary.notebooks_imported += 1;

        match import_single_enex_file(file_path, &nb.id, db, blobs) {
            Ok((notes_cnt, att_cnt)) => {
                summary.notes_imported += notes_cnt;
                summary.attachments_imported += att_cnt;
            }
            Err(e) => {
                summary.warnings.push(format!("{display_nb}: {e}"));
            }
        }
    }

    db.set_meta("import_completed", &NotesDb::now_iso())?;

    if let Some(tx) = progress_tx {
        let _ = tx.send(ImportProgress {
            files_done: total_files,
            total_files,
            notes_imported: summary.notes_imported,
            attachments_imported: summary.attachments_imported,
            current_notebook: "Complete".to_string(),
            finished: true,
            error: None,
        });
    }

    Ok(summary)
}

fn collect_enex_files(dir: &Path, out: &mut Vec<PathBuf>) -> Result<(), String> {
    let entries = fs::read_dir(dir)
        .map_err(|e| format!("Failed to read directory {}: {e}", dir.display()))?;
    for entry in entries.flatten() {
        let path = entry.path();
        if path.is_dir() {
            collect_enex_files(&path, out)?;
        } else if path
            .extension()
            .and_then(|e| e.to_str())
            .is_some_and(|e| e.eq_ignore_ascii_case("enex"))
        {
            out.push(path);
        }
    }
    Ok(())
}

#[derive(Default)]
struct ParsedResource {
    data_b64: String,
    mime: String,
    filename: Option<String>,
    width: Option<i64>,
    height: Option<i64>,
}

#[derive(Default)]
struct ParsedNote {
    title: String,
    created: String,
    updated: String,
    author: Option<String>,
    source_url: Option<String>,
    content: String,
    resources: Vec<ParsedResource>,
    tasks: Vec<EnexTask>,
}

/// Streams a single `.enex` file note-by-note using bounded memory.
pub fn import_single_enex_file(
    path: &Path,
    notebook_id: &str,
    db: &mut NotesDb,
    blobs: &BlobStore,
) -> Result<(usize, usize), String> {
    let file = File::open(path)
        .map_err(|e| format!("Failed to open ENEX {}: {e}", path.display()))?;
    let mut reader = Reader::from_reader(BufReader::with_capacity(64 * 1024, file));
    reader.config_mut().trim_text(false);
    reader.config_mut().check_end_names = false;

    let mut notes_count = 0usize;
    let mut attachments_count = 0usize;

    let mut buf = Vec::with_capacity(8192);
    let mut current_note: Option<ParsedNote> = None;
    let mut current_res: Option<ParsedResource> = None;
    let mut current_task_title = String::new();
    let mut current_task_done = false;
    let mut in_task = false;
    let mut in_note_attrs = false;
    let mut in_res_attrs = false;
    let mut active_tag: Option<String> = None;

    // Use a transaction per .enex file for high throughput
    db.conn()
        .execute_batch("BEGIN IMMEDIATE;")
        .map_err(|e| format!("Failed to begin transaction: {e}"))?;

    let result: Result<(), String> = (|| {
        loop {
            match reader.read_event_into(&mut buf) {
                Ok(Event::Start(ref e)) => {
                    let tag = String::from_utf8_lossy(e.name().as_ref()).into_owned();
                    match tag.as_str() {
                        "note" => {
                            current_note = Some(ParsedNote::default());
                        }
                        "resource" if current_note.is_some() => {
                            current_res = Some(ParsedResource::default());
                        }
                        "task" if current_note.is_some() => {
                            in_task = true;
                            current_task_title.clear();
                            current_task_done = false;
                        }
                        "note-attributes" if current_note.is_some() => {
                            in_note_attrs = true;
                        }
                        "resource-attributes" if current_res.is_some() => {
                            in_res_attrs = true;
                        }
                        _ => {
                            if current_note.is_some() {
                                active_tag = Some(tag);
                            }
                        }
                    }
                }
                Ok(Event::Text(ref e)) => {
                    if let Some(ref tag) = active_tag {
                        let txt = e.unescape().map(|c| c.into_owned()).unwrap_or_default();
                        append_field(
                            tag,
                            &txt,
                            &mut current_note,
                            &mut current_res,
                            in_task,
                            &mut current_task_title,
                            &mut current_task_done,
                            in_note_attrs,
                            in_res_attrs,
                        );
                    }
                }
                Ok(Event::CData(ref e)) => {
                    if let Some(ref tag) = active_tag {
                        let txt = String::from_utf8_lossy(e.as_ref());
                        append_field(
                            tag,
                            &txt,
                            &mut current_note,
                            &mut current_res,
                            in_task,
                            &mut current_task_title,
                            &mut current_task_done,
                            in_note_attrs,
                            in_res_attrs,
                        );
                    }
                }
                Ok(Event::End(ref e)) => {
                    let tag = String::from_utf8_lossy(e.name().as_ref()).into_owned();
                    match tag.as_str() {
                        "note" => {
                            if let Some(note) = current_note.take() {
                                let att_n = persist_parsed_note(note, notebook_id, db, blobs)?;
                                notes_count += 1;
                                attachments_count += att_n;
                            }
                        }
                        "resource" => {
                            if let (Some(note), Some(res)) =
                                (current_note.as_mut(), current_res.take())
                            {
                                note.resources.push(res);
                            }
                        }
                        "task" => {
                            if in_task {
                                if let Some(note) = current_note.as_mut() {
                                    let t = current_task_title.trim().to_string();
                                    if !t.is_empty() {
                                        note.tasks.push(EnexTask {
                                            title: t,
                                            completed: current_task_done,
                                        });
                                    }
                                }
                                in_task = false;
                            }
                        }
                        "note-attributes" => in_note_attrs = false,
                        "resource-attributes" => in_res_attrs = false,
                        _ => {
                            if active_tag.as_deref() == Some(tag.as_str()) {
                                active_tag = None;
                            }
                        }
                    }
                }
                Ok(Event::Eof) => break,
                Err(e) => {
                    return Err(format!(
                        "XML parse error in {} at byte {}: {e}",
                        path.display(),
                        reader.error_position()
                    ));
                }
                _ => {}
            }
            buf.clear();
        }
        Ok(())
    })();

    match result {
        Ok(()) => {
            db.conn()
                .execute_batch("COMMIT;")
                .map_err(|e| format!("Failed to commit transaction: {e}"))?;
            Ok((notes_count, attachments_count))
        }
        Err(e) => {
            let _ = db.conn().execute_batch("ROLLBACK;");
            Err(e)
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn append_field(
    tag: &str,
    txt: &str,
    current_note: &mut Option<ParsedNote>,
    current_res: &mut Option<ParsedResource>,
    in_task: bool,
    current_task_title: &mut String,
    current_task_done: &mut bool,
    in_note_attrs: bool,
    in_res_attrs: bool,
) {
    if in_task {
        match tag {
            "title" => current_task_title.push_str(txt),
            "taskStatus" => {
                if txt.trim().eq_ignore_ascii_case("completed") {
                    *current_task_done = true;
                }
            }
            _ => {}
        }
        return;
    }

    if let Some(res) = current_res.as_mut() {
        if in_res_attrs {
            if tag == "file-name" {
                let s = res.filename.get_or_insert_with(String::new);
                s.push_str(txt);
            }
        } else {
            match tag {
                "data" => res.data_b64.push_str(txt),
                "mime" => res.mime.push_str(txt),
                "width" => {
                    if let Ok(w) = txt.trim().parse::<i64>() {
                        res.width = Some(w);
                    }
                }
                "height" => {
                    if let Ok(h) = txt.trim().parse::<i64>() {
                        res.height = Some(h);
                    }
                }
                _ => {}
            }
        }
        return;
    }

    if let Some(note) = current_note.as_mut() {
        if in_note_attrs {
            match tag {
                "author" => note.author.get_or_insert_with(String::new).push_str(txt),
                "source-url" => note
                    .source_url
                    .get_or_insert_with(String::new)
                    .push_str(txt),
                _ => {}
            }
        } else {
            match tag {
                "title" => note.title.push_str(txt),
                "created" => note.created.push_str(txt),
                "updated" => note.updated.push_str(txt),
                "content" => note.content.push_str(txt),
                _ => {}
            }
        }
    }
}

fn persist_parsed_note(
    note: ParsedNote,
    notebook_id: &str,
    db: &NotesDb,
    blobs: &BlobStore,
) -> Result<usize, String> {
    let mut resources_by_md5: HashMap<String, ResolvedResource> = HashMap::new();
    let mut stored_attachments = Vec::with_capacity(note.resources.len());

    for (idx, res) in note.resources.into_iter().enumerate() {
        let cleaned_b64: String = res
            .data_b64
            .chars()
            .filter(|c| !c.is_whitespace())
            .collect();
        if cleaned_b64.is_empty() {
            continue;
        }
        let Ok(bytes) = base64::engine::general_purpose::STANDARD.decode(&cleaned_b64) else {
            continue;
        };

        let mut md5_hasher = Md5::new();
        md5_hasher.update(&bytes);
        let md5_hex = hex_lower(&md5_hasher.finalize());

        let sha256 = blobs.put_bytes(&bytes)?;
        let mime = if res.mime.trim().is_empty() {
            "application/octet-stream".to_string()
        } else {
            res.mime.trim().to_string()
        };
        let is_image = mime.to_ascii_lowercase().starts_with("image/");
        let filename = res
            .filename
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| default_filename_for_mime(&mime, idx + 1));

        let resolved = ResolvedResource {
            sha256: sha256.clone(),
            md5: md5_hex.clone(),
            filename: filename.clone(),
            mime_type: mime.clone(),
            is_image,
        };
        resources_by_md5.insert(md5_hex.clone(), resolved);
        stored_attachments.push((
            sha256,
            md5_hex,
            filename,
            mime,
            bytes.len() as i64,
            res.width,
            res.height,
        ));
    }

    let converted = convert_enml(&note.content, &resources_by_md5, &note.tasks);
    let created_iso = parse_evernote_timestamp(&note.created).unwrap_or_else(NotesDb::now_iso);
    let updated_iso = parse_evernote_timestamp(&note.updated).unwrap_or_else(|| created_iso.clone());

    let note_id = db.insert_imported_note(
        notebook_id,
        note.title.trim(),
        &converted.markdown,
        Some(&converted.sanitized_html),
        &converted.plain_text,
        note.author.as_deref().map(str::trim).filter(|s| !s.is_empty()),
        note.source_url
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty()),
        &created_iso,
        &updated_iso,
    )?;

    for (sha256, md5_hex, filename, mime, size, w, h) in &stored_attachments {
        db.add_attachment(
            &note_id,
            sha256,
            Some(md5_hex),
            filename,
            mime,
            *size,
            *w,
            *h,
        )?;
    }

    Ok(stored_attachments.len())
}

/// Converts Evernote timestamp (`20240121T192443Z`) to ISO-8601 (`2024-01-21T19:24:43Z`).
pub fn parse_evernote_timestamp(raw: &str) -> Option<String> {
    let s = raw.trim();
    if s.len() >= 15 && s.as_bytes().get(8) == Some(&b'T') {
        let y = &s[0..4];
        let mo = &s[4..6];
        let d = &s[6..8];
        let h = &s[9..11];
        let mi = &s[11..13];
        let sec = &s[13..15];
        return Some(format!("{y}-{mo}-{d}T{h}:{mi}:{sec}Z"));
    }
    None
}

pub fn default_filename_for_mime(mime: &str, index: usize) -> String {
    let ext = match mime.to_ascii_lowercase().as_str() {
        "image/jpeg" | "image/jpg" => "jpg",
        "image/png" => "png",
        "image/gif" => "gif",
        "image/webp" => "webp",
        "image/svg+xml" => "svg",
        "image/bmp" => "bmp",
        "image/jp2" => "jp2",
        "image/vnd.microsoft.icon" => "ico",
        "application/pdf" => "pdf",
        "audio/x-m4a" | "audio/mp4" => "m4a",
        "text/calendar" => "ics",
        "text/html" => "html",
        "text/plain" => "txt",
        "text/x-markdown" => "md",
        "application/json" => "json",
        "application/msword" => "doc",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" => "docx",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" => "xlsx",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" => "pptx",
        _ => "bin",
    };
    let prefix = if mime.to_ascii_lowercase().starts_with("image/") {
        "image"
    } else {
        "attachment"
    };
    format!("{prefix}_{index}.{ext}")
}

pub mod paths;
pub mod renderer;

use crate::db::{BlobStore, NotesDb};
use crate::html_sync::paths::{
    atomic_write, choose_unique_html_filename, notebook_dir, safe_join_under,
    sanitize_filename_segment, url_encode_path_segment,
};
use crate::html_sync::renderer::{render_note_html, render_root_index_html};
use std::collections::HashSet;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::mpsc::Sender;

#[derive(Debug, Clone)]
pub struct SyncProgress {
    pub notes_done: usize,
    pub total_notes: usize,
    pub notes_written: usize,
    pub notes_skipped: usize,
    pub current_note: String,
    pub finished: bool,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Default)]
pub struct SyncSummary {
    pub notes_synced: usize,
    pub notes_skipped: usize,
    pub attachments_written: usize,
    pub stale_files_removed: usize,
}

/// Incrementally syncs a single note to the Dropbox `Notes/` HTML mirror.
/// If the note was renamed or moved from a previous location, pass `previous_location`
/// `(old_stack, old_notebook, old_export_filename)` so stale files are cleaned up cleanly.
pub fn sync_single_note(
    db: &NotesDb,
    blobs: &BlobStore,
    sync_root: &Path,
    note_id: &str,
    previous_location: Option<(Option<String>, String, Option<String>)>,
    max_image_width: u32,
) -> Result<Option<PathBuf>, String> {
    fs::create_dir_all(sync_root)
        .map_err(|e| format!("Failed to create HTML sync dir {}: {e}", sync_root.display()))?;

    let note_opt = db.get_note(note_id)?;
    let Some(note) = note_opt else {
        if let Some((old_st, old_nb, Some(old_fn))) = previous_location {
            let _ = remove_note_files(sync_root, old_st.as_deref(), &old_nb, &old_fn);
        }
        return Ok(None);
    };

    if note.is_deleted {
        if let Some(ref old_fn) = note.export_filename {
            let _ = remove_note_files(
                sync_root,
                note.stack_name.as_deref(),
                &note.notebook_name,
                old_fn,
            );
        }
        if let Some((old_st, old_nb, Some(old_fn))) = previous_location {
            let _ = remove_note_files(sync_root, old_st.as_deref(), &old_nb, &old_fn);
        }
        db.set_note_export_state(note_id, None, None)?;
        return Ok(None);
    }

    let target_dir = notebook_dir(sync_root, note.stack_name.as_deref(), &note.notebook_name)?;
    let used_in_nb = db.list_export_filenames_in_notebook(&note.notebook_id, &note.id)?;
    let new_filename = choose_unique_html_filename(&note.title, &used_in_nb);

    // Clean up old file if moved or renamed
    if let Some((old_st, old_nb, Some(old_fn))) = previous_location {
        let old_dir = notebook_dir(sync_root, old_st.as_deref(), &old_nb)?;
        if old_dir != target_dir || old_fn != new_filename {
            let _ = remove_note_files(sync_root, old_st.as_deref(), &old_nb, &old_fn);
        }
    } else if let Some(ref existing_fn) = note.export_filename {
        if existing_fn != &new_filename {
            let _ = remove_note_files(
                sync_root,
                note.stack_name.as_deref(),
                &note.notebook_name,
                existing_fn,
            );
        }
    }

    let note_stem = new_filename
        .strip_suffix(".html")
        .unwrap_or(&new_filename)
        .to_string();
    let rendered = render_note_html(&note, blobs, &note_stem, max_image_width);

    let html_path = safe_join_under(&target_dir, Path::new(&new_filename))?;
    atomic_write(&html_path, rendered.html.as_bytes())?;

    // Sync non-image attachments folder for this note
    let att_dir = safe_join_under(&target_dir, &PathBuf::from("_attachments").join(&note_stem))?;
    if rendered.external_attachments.is_empty() {
        if att_dir.exists() {
            let _ = fs::remove_dir_all(&att_dir);
        }
    } else {
        fs::create_dir_all(&att_dir)
            .map_err(|e| format!("Failed to create attachments dir {}: {e}", att_dir.display()))?;
        let mut expected_att_files = HashSet::new();
        for (fname, bytes) in &rendered.external_attachments {
            let dest = safe_join_under(&att_dir, Path::new(fname))?;
            atomic_write(&dest, bytes)?;
            expected_att_files.insert(dest);
        }
        // Remove stale attachment files in this note's attachment dir
        if let Ok(entries) = fs::read_dir(&att_dir) {
            for entry in entries.flatten() {
                let p = entry.path();
                if !expected_att_files.contains(&p) {
                    let _ = fs::remove_file(&p);
                }
            }
        }
    }

    db.set_note_export_state(&note.id, Some(&new_filename), Some(&note.updated_at))?;

    Ok(Some(html_path))
}

/// Removes an exported `.html` file and its sibling `_attachments/<stem>/` directory.
pub fn remove_note_files(
    sync_root: &Path,
    stack_name: Option<&str>,
    notebook_name: &str,
    export_filename: &str,
) -> Result<(), String> {
    let dir = notebook_dir(sync_root, stack_name, notebook_name)?;
    let html_path = safe_join_under(&dir, Path::new(export_filename))?;
    if html_path.is_file() {
        let _ = fs::remove_file(&html_path);
    }
    let stem = export_filename
        .strip_suffix(".html")
        .unwrap_or(export_filename);
    let att_dir = safe_join_under(&dir, &PathBuf::from("_attachments").join(stem))?;
    if att_dir.is_dir() {
        let _ = fs::remove_dir_all(&att_dir);
    }
    cleanup_empty_parents(&dir, sync_root);
    Ok(())
}

/// Removes an entire exported notebook directory (used when a notebook is deleted or renamed).
pub fn remove_notebook_dir(
    sync_root: &Path,
    stack_name: Option<&str>,
    notebook_name: &str,
) -> Result<(), String> {
    let dir = notebook_dir(sync_root, stack_name, notebook_name)?;
    if dir.is_dir() && dir != sync_root {
        let _ = fs::remove_dir_all(&dir);
        if let Some(parent) = dir.parent() {
            cleanup_empty_parents(parent, sync_root);
        }
    }
    Ok(())
}

/// Syncs all active notes to `sync_root`, pruning stale files/folders and writing `index.html`.
/// When `force_full` is `false`, unchanged notes whose exported `.html` already exists on disk
/// are skipped (fast incremental sync).
pub fn sync_all_notes(
    db: &NotesDb,
    blobs: &BlobStore,
    sync_root: &Path,
    max_image_width: u32,
    force_full: bool,
    progress_tx: Option<&Sender<SyncProgress>>,
) -> Result<SyncSummary, String> {
    fs::create_dir_all(sync_root)
        .map_err(|e| format!("Failed to create HTML sync dir {}: {e}", sync_root.display()))?;

    let prev_width = db
        .get_meta("export_max_img_width")?
        .and_then(|v| v.parse::<u32>().ok());
    let effective_force = force_full || prev_width != Some(max_image_width);

    let note_ids = db.list_active_note_ids()?;
    let total_notes = note_ids.len();
    let mut summary = SyncSummary::default();
    let mut expected_files: HashSet<PathBuf> = HashSet::new();
    let mut index_entries: Vec<(Option<String>, String, String, String, String)> =
        Vec::with_capacity(total_notes);

    // Track assigned filenames per notebook during this sync pass so collisions are deterministic
    let mut used_per_nb: std::collections::HashMap<String, Vec<String>> =
        std::collections::HashMap::new();

    for (idx, note_id) in note_ids.iter().enumerate() {
        let Some(note) = db.get_note(note_id)? else {
            continue;
        };

        if let Some(tx) = progress_tx {
            if idx % 10 == 0 || idx + 1 == total_notes {
                let _ = tx.send(SyncProgress {
                    notes_done: idx,
                    total_notes,
                    notes_written: summary.notes_synced,
                    notes_skipped: summary.notes_skipped,
                    current_note: note.title.clone(),
                    finished: false,
                    error: None,
                });
            }
        }

        let target_dir = notebook_dir(sync_root, note.stack_name.as_deref(), &note.notebook_name)?;
        let used = used_per_nb.entry(note.notebook_id.clone()).or_default();
        let filename = choose_unique_html_filename(&note.title, used);
        used.push(filename.clone());

        let note_stem = filename.strip_suffix(".html").unwrap_or(&filename);
        let html_path = safe_join_under(&target_dir, Path::new(&filename))?;
        let att_dir =
            safe_join_under(&target_dir, &PathBuf::from("_attachments").join(note_stem))?;

        let has_non_image_att = note.attachments.iter().any(|a| !a.is_image());
        let att_dir_ok = !has_non_image_att || att_dir.is_dir();

        let is_up_to_date = !effective_force
            && note.export_filename.as_deref() == Some(filename.as_str())
            && note.export_synced_at.as_deref() == Some(note.updated_at.as_str())
            && html_path.is_file()
            && att_dir_ok;

        if is_up_to_date {
            expected_files.insert(html_path);
            if has_non_image_att {
                if let Ok(entries) = fs::read_dir(&att_dir) {
                    for entry in entries.flatten() {
                        let p = entry.path();
                        if p.is_file() {
                            expected_files.insert(p);
                        }
                    }
                }
            }
            summary.notes_skipped += 1;
        } else {
            let rendered = render_note_html(&note, blobs, note_stem, max_image_width);
            atomic_write(&html_path, rendered.html.as_bytes())?;
            expected_files.insert(html_path);

            if !rendered.external_attachments.is_empty() {
                fs::create_dir_all(&att_dir).map_err(|e| {
                    format!("Failed to create attachments dir {}: {e}", att_dir.display())
                })?;
                for (fname, bytes) in &rendered.external_attachments {
                    let dest = safe_join_under(&att_dir, Path::new(fname))?;
                    atomic_write(&dest, bytes)?;
                    expected_files.insert(dest);
                    summary.attachments_written += 1;
                }
            }

            db.set_note_export_state(&note.id, Some(&filename), Some(&note.updated_at))?;
            summary.notes_synced += 1;
        }

        let rel_href = build_relative_href(
            note.stack_name.as_deref(),
            &note.notebook_name,
            &filename,
        );
        index_entries.push((
            note.stack_name,
            note.notebook_name,
            note.title,
            rel_href,
            note.updated_at,
        ));
    }

    // Write root index.html
    let index_path = sync_root.join("index.html");
    let index_html = render_root_index_html(&index_entries);
    atomic_write(&index_path, index_html.as_bytes())?;
    expected_files.insert(index_path);

    // Prune stale files and empty directories inside sync_root
    summary.stale_files_removed = prune_stale_files(sync_root, &expected_files);
    db.set_meta("export_max_img_width", &max_image_width.to_string())?;
    db.set_meta("last_sync_at", &NotesDb::now_iso())?;

    if let Some(tx) = progress_tx {
        let _ = tx.send(SyncProgress {
            notes_done: total_notes,
            total_notes,
            notes_written: summary.notes_synced,
            notes_skipped: summary.notes_skipped,
            current_note: "Complete".to_string(),
            finished: true,
            error: None,
        });
    }

    Ok(summary)
}

/// Regenerates `Notes/index.html` quickly from database metadata without rewriting every note.
pub fn refresh_root_index(db: &NotesDb, sync_root: &Path) -> Result<(), String> {
    if !sync_root.is_dir() {
        return Ok(());
    }
    let ids = db.list_active_note_ids()?;
    let mut entries = Vec::with_capacity(ids.len());
    for id in ids {
        if let Some(note) = db.get_note(&id)? {
            if let Some(fname) = note.export_filename {
                let href =
                    build_relative_href(note.stack_name.as_deref(), &note.notebook_name, &fname);
                entries.push((
                    note.stack_name,
                    note.notebook_name,
                    note.title,
                    href,
                    note.updated_at,
                ));
            }
        }
    }
    let index_html = render_root_index_html(&entries);
    atomic_write(&sync_root.join("index.html"), index_html.as_bytes())?;
    Ok(())
}

fn build_relative_href(stack_name: Option<&str>, notebook_name: &str, filename: &str) -> String {
    let nb_seg = url_encode_path_segment(&sanitize_filename_segment(notebook_name, 100));
    let fn_seg = url_encode_path_segment(filename);
    match stack_name.map(str::trim).filter(|s| !s.is_empty()) {
        Some(st) => {
            let st_seg = url_encode_path_segment(&sanitize_filename_segment(st, 100));
            format!("{st_seg}/{nb_seg}/{fn_seg}")
        }
        None => format!("{nb_seg}/{fn_seg}"),
    }
}

fn prune_stale_files(root: &Path, expected: &HashSet<PathBuf>) -> usize {
    let mut removed = 0usize;
    prune_dir_rec(root, root, expected, &mut removed);
    removed
}

fn prune_dir_rec(dir: &Path, root: &Path, expected: &HashSet<PathBuf>, removed: &mut usize) {
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        if path.is_dir() {
            prune_dir_rec(&path, root, expected, removed);
            // Remove directory if empty (and never remove root itself)
            if path != root {
                if let Ok(mut rd) = fs::read_dir(&path) {
                    if rd.next().is_none() {
                        let _ = fs::remove_dir(&path);
                    }
                }
            }
        } else if !expected.contains(&path) {
            // Never delete hidden Dropbox metadata files (e.g. .dropbox)
            let is_hidden = path
                .file_name()
                .and_then(|n| n.to_str())
                .is_some_and(|n| n.starts_with('.'));
            if !is_hidden && fs::remove_file(&path).is_ok() {
                *removed += 1;
            }
        }
    }
}

fn cleanup_empty_parents(dir: &Path, stop_root: &Path) {
    let mut cur = dir.to_path_buf();
    while cur != stop_root && cur.starts_with(stop_root) {
        if let Ok(mut rd) = fs::read_dir(&cur) {
            if rd.next().is_none() {
                let _ = fs::remove_dir(&cur);
            } else {
                break;
            }
        } else {
            break;
        }
        if let Some(p) = cur.parent() {
            cur = p.to_path_buf();
        } else {
            break;
        }
    }
}

use crate::html_sync::paths::atomic_write;
use rusqlite::{params, Connection};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::mpsc::Sender;

#[derive(Debug, Clone, Default)]
pub struct BackupSummary {
    pub db_backed_up: bool,
    pub blobs_copied: usize,
    pub blobs_skipped: usize,
    pub settings_backed_up: bool,
    pub backup_dir: PathBuf,
}

#[derive(Debug, Clone)]
pub struct BackupProgress {
    pub message: String,
    pub finished: bool,
    pub summary: Option<BackupSummary>,
    pub error: Option<String>,
}

/// Backs up the local SQLite DB (consistent WAL-safe snapshot via `VACUUM INTO`),
/// content-addressed `blobs/` (incrementally skipping already-copied immutable blobs),
/// and `settings.json` into `backup_dir` (e.g. `~/Dropbox/MyNotes/Backup`).
pub fn run_backup(
    db_path: &Path,
    blobs_dir: &Path,
    settings_path: &Path,
    backup_dir: &Path,
    progress_tx: Option<&Sender<BackupProgress>>,
) -> Result<BackupSummary, String> {
    fs::create_dir_all(backup_dir)
        .map_err(|e| format!("Failed to create backup directory {}: {e}", backup_dir.display()))?;

    let mut summary = BackupSummary {
        backup_dir: backup_dir.to_path_buf(),
        ..Default::default()
    };

    // 1. Create a consistent, standalone, WAL-free SQLite snapshot via `VACUUM INTO`
    if db_path.is_file() {
        if let Some(tx) = progress_tx {
            let _ = tx.send(BackupProgress {
                message: "Backing up database...".to_string(),
                finished: false,
                summary: None,
                error: None,
            });
        }

        let tmp_db = backup_dir.join(format!(".mynotes.db.{}.tmp", uuid::Uuid::new_v4()));
        let dest_db = backup_dir.join("mynotes.db");

        let conn = Connection::open(db_path)
            .map_err(|e| format!("Failed to open DB for backup {}: {e}", db_path.display()))?;
        let _ = conn.execute_batch("PRAGMA busy_timeout = 10000;");

        let tmp_str = tmp_db
            .to_str()
            .ok_or_else(|| "Backup path is not valid UTF-8".to_string())?;
        if let Err(e) = conn.execute("VACUUM INTO ?1", params![tmp_str]) {
            let _ = fs::remove_file(&tmp_db);
            return Err(format!("SQLite VACUUM INTO backup failed: {e}"));
        }
        drop(conn);

        // VACUUM renumbers implicit rowids on tables without INTEGER PRIMARY KEY if rows were
        // ever deleted; verify/rebuild notes_fts in the snapshot so backups stay FTS-consistent.
        if let Ok(snap_conn) = Connection::open(&tmp_db) {
            let _ = crate::db::ensure_fts_integrity(&snap_conn);
        }

        fs::rename(&tmp_db, &dest_db).map_err(|e| {
            let _ = fs::remove_file(&tmp_db);
            format!("Failed to finalize backup DB {}: {e}", dest_db.display())
        })?;
        summary.db_backed_up = true;
    }

    // 2. Incrementally copy immutable SHA-256 blobs (only copies files not already present)
    if blobs_dir.is_dir() {
        if let Some(tx) = progress_tx {
            let _ = tx.send(BackupProgress {
                message: "Backing up attachments (incremental)...".to_string(),
                finished: false,
                summary: None,
                error: None,
            });
        }

        let dest_blobs_root = backup_dir.join("blobs");
        fs::create_dir_all(&dest_blobs_root).map_err(|e| {
            format!(
                "Failed to create backup blobs dir {}: {e}",
                dest_blobs_root.display()
            )
        })?;

        copy_blobs_incremental(
            blobs_dir,
            &dest_blobs_root,
            &mut summary.blobs_copied,
            &mut summary.blobs_skipped,
        )?;
    }

    // 3. Copy settings.json (only write if missing or changed)
    if settings_path.is_file() {
        let src_bytes = fs::read(settings_path)
            .map_err(|e| format!("Failed to read settings {}: {e}", settings_path.display()))?;
        let dest_settings = backup_dir.join("settings.json");
        let needs_write = match fs::read(&dest_settings) {
            Ok(existing) => existing != src_bytes,
            Err(_) => true,
        };
        if needs_write {
            atomic_write(&dest_settings, &src_bytes)?;
        }
        summary.settings_backed_up = true;
    }

    if let Some(tx) = progress_tx {
        let _ = tx.send(BackupProgress {
            message: "Backup complete".to_string(),
            finished: true,
            summary: Some(summary.clone()),
            error: None,
        });
    }

    Ok(summary)
}

fn copy_blobs_incremental(
    src_dir: &Path,
    dest_dir: &Path,
    copied: &mut usize,
    skipped: &mut usize,
) -> Result<(), String> {
    let entries = fs::read_dir(src_dir)
        .map_err(|e| format!("Failed to read blobs dir {}: {e}", src_dir.display()))?;

    for entry in entries.flatten() {
        let src_path = entry.path();
        let file_name = entry.file_name();
        // Skip hidden temp files
        if file_name.to_str().is_some_and(|n| n.starts_with('.')) {
            continue;
        }
        let dest_path = dest_dir.join(&file_name);

        if src_path.is_dir() {
            fs::create_dir_all(&dest_path).map_err(|e| {
                format!("Failed to create backup shard dir {}: {e}", dest_path.display())
            })?;
            copy_blobs_incremental(&src_path, &dest_path, copied, skipped)?;
        } else if src_path.is_file() {
            // Blobs are content-addressed by SHA-256 and immutable: if destination exists with same size, skip
            let already_backed_up = match (fs::metadata(&src_path), fs::metadata(&dest_path)) {
                (Ok(sm), Ok(dm)) => dm.is_file() && dm.len() == sm.len(),
                _ => false,
            };
            if already_backed_up {
                *skipped += 1;
            } else {
                let tmp_name = format!(
                    ".{}.{}.tmp",
                    file_name.to_string_lossy(),
                    uuid::Uuid::new_v4()
                );
                let tmp_dest = dest_dir.join(tmp_name);
                fs::copy(&src_path, &tmp_dest).map_err(|e| {
                    format!(
                        "Failed to copy blob {} to backup: {e}",
                        src_path.display()
                    )
                })?;
                fs::rename(&tmp_dest, &dest_path).map_err(|e| {
                    let _ = fs::remove_file(&tmp_dest);
                    format!("Failed to finalize backup blob {}: {e}", dest_path.display())
                })?;
                *copied += 1;
            }
        }
    }

    Ok(())
}

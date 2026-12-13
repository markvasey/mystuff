use rusqlite::{Connection, OpenFlags};
use std::collections::HashMap;
use std::path::Path;

/// Reads ONLY the plain SQL `notebooks` table from `en_backup.db` in strict read-only mode
/// (never touches `raw_note` Python pickle blobs). Returns a map from
/// `(stack_lowercase_or_empty, evernote_backup_sanitized_name_lowercase)` -> `(original_stack, original_name)`.
pub fn load_original_notebook_names(
    backup_db_path: &Path,
) -> HashMap<(String, String), (Option<String>, String)> {
    let mut map = HashMap::new();
    if !backup_db_path.is_file() {
        return map;
    }

    let Ok(conn) = Connection::open_with_flags(
        backup_db_path,
        OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NO_MUTEX,
    ) else {
        return map;
    };

    let Ok(mut stmt) = conn.prepare("SELECT name, stack FROM notebooks") else {
        return map;
    };

    let Ok(rows) = stmt.query_map([], |r| {
        let name: String = r.get(0)?;
        let stack: Option<String> = r.get(1)?;
        Ok((name, stack))
    }) else {
        return map;
    };

    for row in rows.flatten() {
        let (name, stack) = row;
        let sanitized_name = evernote_backup_sanitize(&name).to_lowercase();
        let stack_key = stack
            .as_deref()
            .map(|s| evernote_backup_sanitize(s).to_lowercase())
            .unwrap_or_default();
        map.insert((stack_key, sanitized_name), (stack, name));
    }

    map
}

fn evernote_backup_sanitize(s: &str) -> String {
    s.chars()
        .map(|c| match c {
            '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|' => '_',
            _ => c,
        })
        .collect()
}

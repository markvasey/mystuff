use std::collections::HashSet;
use std::fs;
use std::io::Write;
use std::path::{Component, Path, PathBuf};

const WINDOWS_RESERVED: &[&str] = &[
    "CON", "PRN", "AUX", "NUL", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8",
    "COM9", "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
];

/// Sanitizes a note title, notebook name, or stack name into a safe cross-platform
/// filename segment compatible with Linux, macOS, Windows, and Dropbox/iOS.
pub fn sanitize_filename_segment(raw: &str, max_chars: usize) -> String {
    let mut out = String::with_capacity(raw.len().min(max_chars));
    let mut prev_space = false;

    for ch in raw.trim().chars() {
        let mapped = match ch {
            '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|' => '_',
            c if c.is_control() => ' ',
            c => c,
        };
        if mapped.is_whitespace() {
            if !prev_space && !out.is_empty() {
                out.push(' ');
            }
            prev_space = true;
        } else {
            out.push(mapped);
            prev_space = false;
        }
        if out.chars().count() >= max_chars {
            break;
        }
    }

    let mut cleaned = out.trim().trim_matches('.').trim().to_string();
    if cleaned.is_empty() || cleaned == "." || cleaned == ".." {
        cleaned = "Untitled".to_string();
    }
    let upper = cleaned.to_ascii_uppercase();
    if WINDOWS_RESERVED.contains(&upper.as_str()) {
        cleaned.push('_');
    }
    cleaned
}

/// Sanitizes an attachment filename while preserving its file extension where possible.
pub fn sanitize_attachment_filename(raw: &str) -> String {
    let path = Path::new(raw);
    let stem = path
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("attachment");
    let ext = path
        .extension()
        .and_then(|e| e.to_str())
        .map(|e| {
            e.chars()
                .filter(|c| c.is_ascii_alphanumeric())
                .take(12)
                .collect::<String>()
        })
        .filter(|e| !e.is_empty());

    let clean_stem = sanitize_filename_segment(stem, 90);
    match ext {
        Some(e) => format!("{clean_stem}.{e}"),
        None => clean_stem,
    }
}

/// Computes the target folder for a notebook inside `sync_root`, mirroring Evernote stacks.
/// Enforces strict path containment inside `sync_root`.
pub fn notebook_dir(
    sync_root: &Path,
    stack_name: Option<&str>,
    notebook_name: &str,
) -> Result<PathBuf, String> {
    let nb_seg = sanitize_filename_segment(notebook_name, 100);
    let rel = match stack_name.map(str::trim).filter(|s| !s.is_empty()) {
        Some(st) => {
            let st_seg = sanitize_filename_segment(st, 100);
            PathBuf::from(st_seg).join(nb_seg)
        }
        None => PathBuf::from(nb_seg),
    };
    safe_join_under(sync_root, &rel)
}

/// Joins a relative path under `root`, rejecting any absolute paths or `..` traversal components.
pub fn safe_join_under(root: &Path, rel: &Path) -> Result<PathBuf, String> {
    if rel.is_absolute() {
        return Err(format!("Refusing absolute relative path: {}", rel.display()));
    }
    let mut joined = root.to_path_buf();
    for comp in rel.components() {
        match comp {
            Component::Normal(part) => joined.push(part),
            Component::CurDir => {}
            Component::ParentDir | Component::RootDir | Component::Prefix(_) => {
                return Err(format!(
                    "Path traversal rejected in HTML sync path: {}",
                    rel.display()
                ));
            }
        }
    }
    if !joined.starts_with(root) {
        return Err(format!(
            "Resolved path {} escapes sync root {}",
            joined.display(),
            root.display()
        ));
    }
    Ok(joined)
}

/// Picks a deterministic, collision-free `.html` filename within a notebook folder,
/// using case-insensitive comparison for Dropbox/macOS/Windows safety.
pub fn choose_unique_html_filename(title: &str, used_filenames: &[String]) -> String {
    let used_lower: HashSet<String> = used_filenames
        .iter()
        .map(|s| s.to_ascii_lowercase())
        .collect();

    let base = sanitize_filename_segment(title, 110);
    let candidate = format!("{base}.html");
    if !used_lower.contains(&candidate.to_ascii_lowercase()) {
        return candidate;
    }

    for n in 2..10_000 {
        let numbered = format!("{base} ({n}).html");
        if !used_lower.contains(&numbered.to_ascii_lowercase()) {
            return numbered;
        }
    }
    format!("{base} ({}).html", uuid::Uuid::new_v4())
}

/// Writes `bytes` atomically to `dest` via a sibling temp file + rename so Dropbox never
/// observes half-written files.
pub fn atomic_write(dest: &Path, bytes: &[u8]) -> Result<(), String> {
    if let Some(parent) = dest.parent() {
        fs::create_dir_all(parent)
            .map_err(|e| format!("Failed to create directory {}: {e}", parent.display()))?;
    }
    let tmp_name = format!(".mynotes.{}.tmp", uuid::Uuid::new_v4());
    let tmp_path = dest.with_file_name(tmp_name);
    {
        let mut f = fs::File::create(&tmp_path)
            .map_err(|e| format!("Failed to create temp file {}: {e}", tmp_path.display()))?;
        f.write_all(bytes)
            .map_err(|e| format!("Failed to write temp file {}: {e}", tmp_path.display()))?;
        f.sync_all()
            .map_err(|e| format!("Failed to sync temp file {}: {e}", tmp_path.display()))?;
    }
    fs::rename(&tmp_path, dest)
        .map_err(|e| format!("Failed to commit file {}: {e}", dest.display()))?;
    Ok(())
}

/// Minimal percent-encoding for relative hrefs in generated HTML links.
pub fn url_encode_path_segment(seg: &str) -> String {
    let mut out = String::with_capacity(seg.len());
    for b in seg.as_bytes() {
        match *b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(*b as char);
            }
            _ => out.push_str(&format!("%{:02X}", b)),
        }
    }
    out
}

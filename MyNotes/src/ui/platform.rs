use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::mpsc::{self, Receiver};

#[derive(Debug, Clone)]
pub enum PickerResult {
    Selected(PathBuf),
    Cancelled,
    Error(String),
}

pub fn pick_file_async(title: String, start_dir: Option<PathBuf>) -> Receiver<PickerResult> {
    let (tx, rx) = mpsc::channel();
    std::thread::spawn(move || {
        let res = run_file_dialog(&title, start_dir.as_deref(), false, None);
        let _ = tx.send(res);
    });
    rx
}

pub fn save_file_async(title: String, suggested_name: String) -> Receiver<PickerResult> {
    let (tx, rx) = mpsc::channel();
    std::thread::spawn(move || {
        let res = run_file_dialog(&title, None, false, Some(&suggested_name));
        let _ = tx.send(res);
    });
    rx
}

pub fn pick_folder_async(title: String, start_dir: Option<PathBuf>) -> Receiver<PickerResult> {
    let (tx, rx) = mpsc::channel();
    std::thread::spawn(move || {
        let res = run_file_dialog(&title, start_dir.as_deref(), true, None);
        let _ = tx.send(res);
    });
    rx
}

fn run_file_dialog(
    title: &str,
    start_dir: Option<&Path>,
    directory_only: bool,
    save_filename: Option<&str>,
) -> PickerResult {
    // Try zenity first (GNOME / Pop!_OS / Ubuntu)
    let mut z = Command::new("zenity");
    z.arg("--file-selection").arg(format!("--title={title}"));
    if directory_only {
        z.arg("--directory");
    }
    if let Some(name) = save_filename {
        z.arg("--save")
            .arg("--confirm-overwrite")
            .arg(format!("--filename={name}"));
    } else if let Some(dir) = start_dir {
        if dir.is_dir() {
            let mut s = dir.to_string_lossy().to_string();
            if !s.ends_with('/') {
                s.push('/');
            }
            z.arg(format!("--filename={s}"));
        }
    }

    match z.output() {
        Ok(out) => {
            if out.status.success() {
                let s = String::from_utf8_lossy(&out.stdout).trim().to_string();
                if s.is_empty() {
                    return PickerResult::Cancelled;
                }
                return PickerResult::Selected(PathBuf::from(s));
            }
            return PickerResult::Cancelled;
        }
        Err(_) => {
            // Fallback to kdialog (KDE)
            let mut k = Command::new("kdialog");
            k.arg("--title").arg(title);
            if directory_only {
                k.arg("--getexistingdirectory");
                k.arg(
                    start_dir
                        .map(|d| d.to_string_lossy().to_string())
                        .unwrap_or_else(|| ".".to_string()),
                );
            } else if let Some(name) = save_filename {
                k.arg("--getsavefilename").arg(name);
            } else {
                k.arg("--getopenfilename");
                k.arg(
                    start_dir
                        .map(|d| d.to_string_lossy().to_string())
                        .unwrap_or_else(|| ".".to_string()),
                );
            }

            match k.output() {
                Ok(out) => {
                    if out.status.success() {
                        let s = String::from_utf8_lossy(&out.stdout).trim().to_string();
                        if s.is_empty() {
                            return PickerResult::Cancelled;
                        }
                        PickerResult::Selected(PathBuf::from(s))
                    } else {
                        PickerResult::Cancelled
                    }
                }
                Err(_) => PickerResult::Error(
                    "Neither 'zenity' nor 'kdialog' was found. Please enter paths manually."
                        .to_string(),
                ),
            }
        }
    }
}

/// Opens a file or URL using the system default application (`xdg-open`).
pub fn open_with_system(target: &str) -> Result<(), String> {
    Command::new("xdg-open")
        .arg(target)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .map_err(|e| format!("Failed to launch xdg-open: {e}"))?;
    Ok(())
}

/// Infers a sensible MIME type from a file extension when attaching local files.
pub fn guess_mime_from_path(path: &Path) -> &'static str {
    let ext = path
        .extension()
        .and_then(|e| e.to_str())
        .map(|s| s.to_ascii_lowercase());
    match ext.as_deref() {
        Some("jpg" | "jpeg") => "image/jpeg",
        Some("png") => "image/png",
        Some("gif") => "image/gif",
        Some("webp") => "image/webp",
        Some("bmp") => "image/bmp",
        Some("ico") => "image/vnd.microsoft.icon",
        Some("svg") => "image/svg+xml",
        Some("pdf") => "application/pdf",
        Some("txt") => "text/plain",
        Some("md") => "text/x-markdown",
        Some("html" | "htm") => "text/html",
        Some("json") => "application/json",
        Some("ics") => "text/calendar",
        Some("m4a") => "audio/x-m4a",
        Some("mp3") => "audio/mpeg",
        Some("doc") => "application/msword",
        Some("docx") => "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        Some("xls") => "application/vnd.ms-excel",
        Some("xlsx") => "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        Some("ppt") => "application/vnd.ms-powerpoint",
        Some("pptx") => "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        _ => "application/octet-stream",
    }
}

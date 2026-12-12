use sha2::{Digest, Sha256};
use std::path::PathBuf;
use std::process::Command;
use std::sync::mpsc::{self, Receiver};
use std::time::{Duration, Instant};

#[derive(Debug)]
pub enum FolderPickResult {
    Selected(PathBuf),
    Cancelled,
    Error(String),
}

/// Spawns a background thread to invoke a native Linux folder picker (`zenity` or `kdialog`)
/// without blocking the GUI or requiring GTK `-dev` headers at compile time.
pub fn pick_vault_folder_async(initial_dir: Option<PathBuf>) -> Receiver<FolderPickResult> {
    let (tx, rx) = mpsc::channel();
    std::thread::spawn(move || {
        let result = pick_folder_blocking(initial_dir);
        let _ = tx.send(result);
    });
    rx
}

fn pick_folder_blocking(initial_dir: Option<PathBuf>) -> FolderPickResult {
    // Prefer zenity (pre-installed on Pop!_OS / Ubuntu GNOME desktops)
    let mut zenity = Command::new("zenity");
    zenity
        .arg("--file-selection")
        .arg("--directory")
        .arg("--title=Select 1Password .opvault Folder");
    if let Some(ref dir) = initial_dir {
        if dir.exists() {
            let mut s = dir.to_string_lossy().to_string();
            if !s.ends_with('/') {
                s.push('/');
            }
            zenity.arg(format!("--filename={s}"));
        }
    }

    match zenity.output() {
        Ok(out) => {
            if out.status.success() {
                let path_str = String::from_utf8_lossy(&out.stdout).trim().to_string();
                if path_str.is_empty() {
                    FolderPickResult::Cancelled
                } else {
                    FolderPickResult::Selected(PathBuf::from(path_str))
                }
            } else {
                // Exit code 1 = user clicked Cancel
                FolderPickResult::Cancelled
            }
        }
        Err(_) => {
            // Fall back to kdialog on KDE systems
            let start = initial_dir
                .filter(|d| d.exists())
                .map(|d| d.to_string_lossy().to_string())
                .unwrap_or_else(|| ".".to_string());
            match Command::new("kdialog")
                .arg("--getexistingdirectory")
                .arg(start)
                .arg("--title")
                .arg("Select 1Password .opvault Folder")
                .output()
            {
                Ok(out) => {
                    if out.status.success() {
                        let path_str = String::from_utf8_lossy(&out.stdout).trim().to_string();
                        if path_str.is_empty() {
                            FolderPickResult::Cancelled
                        } else {
                            FolderPickResult::Selected(PathBuf::from(path_str))
                        }
                    } else {
                        FolderPickResult::Cancelled
                    }
                }
                Err(_) => FolderPickResult::Error(
                    "Neither 'zenity' nor 'kdialog' found. Please paste the .opvault path manually."
                        .to_string(),
                ),
            }
        }
    }
}

/// Opens an http/https URL safely in the user's default browser via `xdg-open`.
pub fn open_url_in_browser(url: &str) -> Result<(), String> {
    let trimmed = url.trim();
    if !(trimmed.starts_with("https://") || trimmed.starts_with("http://")) {
        return Err("Only http:// and https:// URLs can be opened".to_string());
    }
    Command::new("xdg-open")
        .arg(trimmed)
        .spawn()
        .map(|_| ())
        .map_err(|e| format!("Failed to launch browser: {e}"))
}

/// Manages clipboard copy with optional automatic clearing of copied secrets.
pub struct ClipboardManager {
    clipboard: Option<arboard::Clipboard>,
    secret_hash: Option<[u8; 32]>,
    clear_at: Option<Instant>,
    last_message: Option<(String, Instant)>,
}

impl Default for ClipboardManager {
    fn default() -> Self {
        Self::new()
    }
}

impl ClipboardManager {
    pub fn new() -> Self {
        Self {
            clipboard: arboard::Clipboard::new().ok(),
            secret_hash: None,
            clear_at: None,
            last_message: None,
        }
    }

    fn ensure_clipboard(&mut self) -> Option<&mut arboard::Clipboard> {
        if self.clipboard.is_none() {
            self.clipboard = arboard::Clipboard::new().ok();
        }
        self.clipboard.as_mut()
    }

    pub fn copy_plain(&mut self, label: &str, text: &str) {
        if let Some(cb) = self.ensure_clipboard() {
            if cb.set_text(text.to_string()).is_ok() {
                self.secret_hash = None;
                self.clear_at = None;
                self.last_message = Some((format!("Copied {label}"), Instant::now()));
            }
        }
    }

    pub fn copy_secret(&mut self, label: &str, secret: &str, clear_after_secs: u64) {
        if let Some(cb) = self.ensure_clipboard() {
            if cb.set_text(secret.to_string()).is_ok() {
                let hash: [u8; 32] = Sha256::digest(secret.as_bytes()).into();
                self.secret_hash = Some(hash);
                if clear_after_secs > 0 {
                    self.clear_at = Some(Instant::now() + Duration::from_secs(clear_after_secs));
                    self.last_message = Some((
                        format!("Copied {label} (auto-clears in {clear_after_secs}s)"),
                        Instant::now(),
                    ));
                } else {
                    self.clear_at = None;
                    self.last_message = Some((format!("Copied {label}"), Instant::now()));
                }
            }
        }
    }

    /// Checks whether the secret clipboard timer expired and clears if unchanged.
    pub fn tick(&mut self) {
        if let Some(deadline) = self.clear_at {
            if Instant::now() >= deadline {
                self.clear_secret_if_matching();
            }
        }
    }

    pub fn clear_secret_if_matching(&mut self) {
        if let Some(expected_hash) = self.secret_hash.take() {
            self.clear_at = None;
            if let Some(cb) = self.ensure_clipboard() {
                if let Ok(current) = cb.get_text() {
                    let current_hash: [u8; 32] = Sha256::digest(current.as_bytes()).into();
                    if current_hash == expected_hash {
                        let _ = cb.set_text(String::new());
                        self.last_message =
                            Some(("Clipboard cleared".to_string(), Instant::now()));
                    }
                }
            }
        }
    }

    pub fn remaining_clear_seconds(&self) -> Option<u64> {
        let deadline = self.clear_at?;
        let now = Instant::now();
        if deadline > now {
            Some((deadline - now).as_secs() + 1)
        } else {
            None
        }
    }

    pub fn recent_status(&self) -> Option<&str> {
        let (msg, at) = self.last_message.as_ref()?;
        if at.elapsed() < Duration::from_secs(5) {
            Some(msg.as_str())
        } else {
            None
        }
    }
}

impl Drop for ClipboardManager {
    fn drop(&mut self) {
        self.clear_secret_if_matching();
    }
}

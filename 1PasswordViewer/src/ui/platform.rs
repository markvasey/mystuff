use pbkdf2::pbkdf2_hmac;
use sha2::Sha256;
use std::path::PathBuf;
use std::process::Command;
use std::sync::mpsc::{self, Receiver};
use std::time::{Duration, Instant};
use subtle::ConstantTimeEq;
use zeroize::{Zeroize, ZeroizeOnDrop, Zeroizing};

/// PBKDF2-HMAC-SHA256 iterations for in-memory clipboard secret fingerprinting.
/// Fast enough (~1-2ms) on Copy/Clear while satisfying password-hashing best practices.
const CLIPBOARD_KDF_ITERATIONS: u32 = 10_000;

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

/// Salted PBKDF2-HMAC-SHA256 fingerprint of a copied secret, deterministically zeroized on drop.
/// Lets `ClipboardManager` check whether the clipboard still holds the same secret before clearing,
/// without keeping plaintext or a fast unsalted hash in memory.
#[derive(Zeroize, ZeroizeOnDrop)]
pub struct SecretFingerprint {
    salt: [u8; 16],
    digest: [u8; 32],
}

impl SecretFingerprint {
    pub fn from_secret(secret: &str) -> Result<Self, getrandom::Error> {
        let mut salt = [0u8; 16];
        getrandom::fill(&mut salt)?;
        let mut digest = [0u8; 32];
        pbkdf2_hmac::<Sha256>(secret.as_bytes(), &salt, CLIPBOARD_KDF_ITERATIONS, &mut digest);
        Ok(Self { salt, digest })
    }

    pub fn matches(&self, candidate: &str) -> bool {
        let mut computed = Zeroizing::new([0u8; 32]);
        pbkdf2_hmac::<Sha256>(
            candidate.as_bytes(),
            &self.salt,
            CLIPBOARD_KDF_ITERATIONS,
            &mut *computed,
        );
        bool::from(computed.ct_eq(&self.digest))
    }
}

/// Abstraction over OS clipboard so `ClipboardManager` behavior can be thoroughly unit-tested
/// without requiring a live X11/Wayland display.
pub trait ClipboardBackend {
    fn get_text(&mut self) -> Result<String, String>;
    fn set_text(&mut self, text: String) -> Result<(), String>;
}

struct SystemClipboard(arboard::Clipboard);

impl ClipboardBackend for SystemClipboard {
    fn get_text(&mut self) -> Result<String, String> {
        self.0.get_text().map_err(|e| e.to_string())
    }

    fn set_text(&mut self, text: String) -> Result<(), String> {
        self.0.set_text(text).map_err(|e| e.to_string())
    }
}

/// Manages clipboard copy with optional automatic clearing of copied secrets.
pub struct ClipboardManager {
    clipboard: Option<Box<dyn ClipboardBackend>>,
    lazy_system_init: bool,
    secret_fingerprint: Option<SecretFingerprint>,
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
            clipboard: arboard::Clipboard::new()
                .ok()
                .map(|cb| Box::new(SystemClipboard(cb)) as Box<dyn ClipboardBackend>),
            lazy_system_init: true,
            secret_fingerprint: None,
            clear_at: None,
            last_message: None,
        }
    }

    /// Creates a `ClipboardManager` backed by a custom implementation (for testing).
    pub fn with_backend(backend: Box<dyn ClipboardBackend>) -> Self {
        Self {
            clipboard: Some(backend),
            lazy_system_init: false,
            secret_fingerprint: None,
            clear_at: None,
            last_message: None,
        }
    }

    fn ensure_clipboard(&mut self) -> Option<&mut (dyn ClipboardBackend + 'static)> {
        if self.clipboard.is_none() && self.lazy_system_init {
            self.clipboard = arboard::Clipboard::new()
                .ok()
                .map(|cb| Box::new(SystemClipboard(cb)) as Box<dyn ClipboardBackend>);
        }
        self.clipboard.as_deref_mut()
    }

    pub fn copy_plain(&mut self, label: &str, text: &str) {
        if let Some(cb) = self.ensure_clipboard() {
            if cb.set_text(text.to_string()).is_ok() {
                self.secret_fingerprint = None;
                self.clear_at = None;
                self.last_message = Some((format!("Copied {label}"), Instant::now()));
            }
        }
    }

    pub fn copy_secret(&mut self, label: &str, secret: &str, clear_after_secs: u64) {
        if let Some(cb) = self.ensure_clipboard() {
            if cb.set_text(secret.to_string()).is_ok() {
                match SecretFingerprint::from_secret(secret) {
                    Ok(fp) => {
                        self.secret_fingerprint = Some(fp);
                        if clear_after_secs > 0 {
                            self.clear_at =
                                Some(Instant::now() + Duration::from_secs(clear_after_secs));
                            self.last_message = Some((
                                format!("Copied {label} (auto-clears in {clear_after_secs}s)"),
                                Instant::now(),
                            ));
                        } else {
                            self.clear_at = None;
                            self.last_message = Some((format!("Copied {label}"), Instant::now()));
                        }
                    }
                    Err(_) => {
                        self.secret_fingerprint = None;
                        self.clear_at = None;
                        self.last_message = Some((format!("Copied {label}"), Instant::now()));
                    }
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
        if let Some(fingerprint) = self.secret_fingerprint.take() {
            self.clear_at = None;
            if let Some(cb) = self.ensure_clipboard() {
                if let Ok(current) = cb.get_text() {
                    let current = Zeroizing::new(current);
                    if fingerprint.matches(&current) {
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

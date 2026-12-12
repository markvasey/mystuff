use crate::vault::loader::load_vault_profile;
use chrono::Utc;
use serde::{Deserialize, Serialize};
use std::env;
use std::fs;
use std::path::{Path, PathBuf};

/// A remembered vault entry saved in local JSON settings.
/// SECURITY: Passwords and keys are NEVER stored here.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RememberedVault {
    pub name: String,
    pub path: String,
    #[serde(default)]
    pub last_opened: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AppSettings {
    #[serde(default)]
    pub last_vault_path: Option<String>,
    #[serde(default)]
    pub vaults: Vec<RememberedVault>,
    #[serde(default = "default_dark_mode")]
    pub dark_mode: bool,
    #[serde(default)]
    pub show_empty_categories: bool,
    #[serde(default = "default_clipboard_clear_seconds")]
    pub clipboard_clear_seconds: u64,
}

fn default_dark_mode() -> bool {
    true
}

fn default_clipboard_clear_seconds() -> u64 {
    30
}

impl Default for AppSettings {
    fn default() -> Self {
        Self {
            last_vault_path: None,
            vaults: Vec::new(),
            dark_mode: default_dark_mode(),
            show_empty_categories: false,
            clipboard_clear_seconds: default_clipboard_clear_seconds(),
        }
    }
}

/// Returns the standard XDG config file path:
/// `$XDG_CONFIG_HOME/1PasswordViewer/settings.json` or `$HOME/.config/1PasswordViewer/settings.json`.
pub fn default_settings_path() -> PathBuf {
    if let Ok(xdg) = env::var("XDG_CONFIG_HOME") {
        let trimmed = xdg.trim();
        if !trimmed.is_empty() {
            return PathBuf::from(trimmed)
                .join("1PasswordViewer")
                .join("settings.json");
        }
    }
    if let Ok(home) = env::var("HOME") {
        return PathBuf::from(home)
            .join(".config")
            .join("1PasswordViewer")
            .join("settings.json");
    }
    PathBuf::from(".config")
        .join("1PasswordViewer")
        .join("settings.json")
}

/// Derives a friendly display name for an `.opvault` folder from `profile.js` or its path.
pub fn suggest_vault_name(vault_path: &Path) -> String {
    if let Ok(profile) = load_vault_profile(vault_path) {
        if let Some(name) = profile.profile_name {
            let trimmed = name.trim();
            if !trimmed.is_empty() && !trimmed.eq_ignore_ascii_case("default") {
                return trimmed.to_string();
            }
        }
    }
    let dir_name = vault_path
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("Vault");
    let stripped = dir_name
        .strip_suffix(".opvault")
        .unwrap_or(dir_name)
        .trim();

    if stripped.is_empty() || stripped.eq_ignore_ascii_case("1password") {
        if let Some(parent_name) = vault_path
            .parent()
            .and_then(|p| p.file_name())
            .and_then(|n| n.to_str())
        {
            if !parent_name.trim().is_empty() {
                return format!("{parent_name} ({dir_name})");
            }
        }
    }

    if stripped.is_empty() {
        dir_name.to_string()
    } else {
        stripped.to_string()
    }
}

impl AppSettings {
    pub fn load_default() -> (Self, PathBuf, Option<String>) {
        let path = default_settings_path();
        match Self::load_from_path(&path) {
            Ok(s) => (s, path, None),
            Err(e) => (Self::default(), path, Some(e)),
        }
    }

    pub fn load_from_path(path: &Path) -> Result<Self, String> {
        if !path.exists() {
            return Ok(Self::default());
        }
        let content = fs::read_to_string(path)
            .map_err(|e| format!("Failed to read settings at {}: {e}", path.display()))?;
        if content.trim().is_empty() {
            return Ok(Self::default());
        }
        serde_json::from_str::<Self>(&content)
            .map_err(|e| format!("Failed to parse settings at {}: {e}", path.display()))
    }

    pub fn save_to_path(&self, path: &Path) -> Result<(), String> {
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)
                .map_err(|e| format!("Failed to create config dir {}: {e}", parent.display()))?;
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                let _ = fs::set_permissions(parent, fs::Permissions::from_mode(0o700));
            }
        }

        let json = serde_json::to_string_pretty(self)
            .map_err(|e| format!("Failed to serialize settings: {e}"))?;
        fs::write(path, json)
            .map_err(|e| format!("Failed to write settings at {}: {e}", path.display()))?;

        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = fs::set_permissions(path, fs::Permissions::from_mode(0o600));
        }

        Ok(())
    }

    /// Adds a vault to the remembered list (or updates its name if already present) and selects it as last used.
    pub fn add_or_update_vault(&mut self, path: &Path, custom_name: Option<String>) -> String {
        let canonical = fs::canonicalize(path).unwrap_or_else(|_| path.to_path_buf());
        let path_str = canonical.to_string_lossy().to_string();
        let name = custom_name
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| suggest_vault_name(&canonical));

        if let Some(existing) = self.vaults.iter_mut().find(|v| v.path == path_str) {
            if existing.name.trim().is_empty() {
                existing.name = name;
            }
        } else {
            self.vaults.push(RememberedVault {
                name,
                path: path_str.clone(),
                last_opened: None,
            });
        }
        self.last_vault_path = Some(path_str.clone());
        path_str
    }

    /// Updates `last_opened` timestamp and `last_vault_path` after a successful unlock.
    pub fn mark_vault_opened(&mut self, path: &Path) {
        let canonical = fs::canonicalize(path).unwrap_or_else(|_| path.to_path_buf());
        let path_str = canonical.to_string_lossy().to_string();
        let now = Utc::now().format("%Y-%m-%d %H:%M UTC").to_string();

        if let Some(existing) = self.vaults.iter_mut().find(|v| v.path == path_str) {
            existing.last_opened = Some(now);
        } else {
            self.vaults.push(RememberedVault {
                name: suggest_vault_name(&canonical),
                path: path_str.clone(),
                last_opened: Some(now),
            });
        }
        self.last_vault_path = Some(path_str);
    }

    /// Removes a vault from the remembered list by path.
    pub fn remove_vault(&mut self, path_str: &str) {
        self.vaults.retain(|v| v.path != path_str);
        if self.last_vault_path.as_deref() == Some(path_str) {
            self.last_vault_path = self.vaults.first().map(|v| v.path.clone());
        }
    }

    /// Renames a remembered vault.
    pub fn rename_vault(&mut self, path_str: &str, new_name: &str) {
        let trimmed = new_name.trim();
        if trimmed.is_empty() {
            return;
        }
        if let Some(v) = self.vaults.iter_mut().find(|v| v.path == path_str) {
            v.name = trimmed.to_string();
        }
    }
}

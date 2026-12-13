use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum EditorMode {
    Preview,
    Split,
    Edit,
}

impl Default for EditorMode {
    fn default() -> Self {
        Self::Preview
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct AppSettings {
    pub data_dir: String,
    pub import_dir: String,
    pub html_sync_dir: String,
    pub backup_dir: String,
    pub dark_mode: bool,
    pub show_notebooks_panel: bool,
    pub show_notes_panel: bool,
    pub auto_sync_html: bool,
    pub auto_backup: bool,
    pub recent_limit: usize,
    pub editor_mode: EditorMode,
    pub max_html_image_width: u32,
}

impl Default for AppSettings {
    fn default() -> Self {
        let home = std::env::var("HOME").unwrap_or_else(|_| ".".to_string());
        let data_home = std::env::var("XDG_DATA_HOME")
            .ok()
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| format!("{home}/.local/share"));

        Self {
            data_dir: format!("{data_home}/mynotes"),
            import_dir: format!("{home}/Dropbox/MyNotes"),
            html_sync_dir: format!("{home}/Dropbox/MyNotes/Notes"),
            backup_dir: format!("{home}/Dropbox/MyNotes/Backup"),
            dark_mode: true,
            show_notebooks_panel: true,
            show_notes_panel: true,
            auto_sync_html: true,
            auto_backup: true,
            recent_limit: 50,
            editor_mode: EditorMode::Preview,
            max_html_image_width: 1400,
        }
    }
}

impl AppSettings {
    pub fn default_settings_path() -> PathBuf {
        let base = std::env::var("XDG_CONFIG_HOME")
            .ok()
            .filter(|s| !s.trim().is_empty())
            .map(PathBuf::from)
            .or_else(|| {
                std::env::var("HOME")
                    .ok()
                    .map(|h| PathBuf::from(h).join(".config"))
            })
            .unwrap_or_else(|| PathBuf::from("."));
        base.join("MyNotes").join("settings.json")
    }

    pub fn load_default() -> (Self, PathBuf, Option<String>) {
        let path = Self::default_settings_path();
        match Self::load_from_path(&path) {
            Ok(s) => (s, path, None),
            Err(e) => (Self::default(), path, Some(e)),
        }
    }

    pub fn load_from_path(path: &Path) -> Result<Self, String> {
        if !path.exists() {
            return Ok(Self::default());
        }
        let raw = fs::read_to_string(path)
            .map_err(|e| format!("Failed to read settings {}: {e}", path.display()))?;
        serde_json::from_str(&raw)
            .map_err(|e| format!("Failed to parse settings {}: {e}", path.display()))
    }

    pub fn save_to_path(&self, path: &Path) -> Result<(), String> {
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)
                .map_err(|e| format!("Failed to create config dir {}: {e}", parent.display()))?;
        }
        let json = serde_json::to_string_pretty(self)
            .map_err(|e| format!("Failed to serialize settings: {e}"))?;
        let tmp = path.with_extension("json.tmp");
        fs::write(&tmp, json.as_bytes())
            .map_err(|e| format!("Failed to write settings {}: {e}", tmp.display()))?;

        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = fs::set_permissions(&tmp, fs::Permissions::from_mode(0o600));
        }

        fs::rename(&tmp, path)
            .map_err(|e| format!("Failed to finalize settings {}: {e}", path.display()))?;
        Ok(())
    }

    pub fn data_path(&self) -> PathBuf {
        PathBuf::from(&self.data_dir)
    }

    pub fn db_path(&self) -> PathBuf {
        self.data_path().join("mynotes.db")
    }

    pub fn blobs_path(&self) -> PathBuf {
        self.data_path().join("blobs")
    }

    pub fn import_path(&self) -> PathBuf {
        PathBuf::from(&self.import_dir)
    }

    pub fn html_sync_path(&self) -> PathBuf {
        PathBuf::from(&self.html_sync_dir)
    }

    pub fn backup_path(&self) -> PathBuf {
        PathBuf::from(&self.backup_dir)
    }
}

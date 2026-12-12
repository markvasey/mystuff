use crate::crypto::{decrypt_item_details, decrypt_opdata, unlock_vault_keys, CryptoError};
use crate::vault::categories::category_name;
use crate::vault::models::{
    DecryptedItem, ItemDetails, ItemOverview, OpenedVault, RawVaultItem, VaultFolder, VaultProfile,
};
use crate::vault::search::build_searchable_haystack;
use base64::{engine::general_purpose::STANDARD as BASE64, Engine};
use std::collections::{BTreeMap, HashMap, HashSet};
use std::fmt;
use std::fs;
use std::path::{Path, PathBuf};
use zeroize::Zeroizing;

#[derive(Debug)]
pub enum VaultError {
    ProfileNotFound(PathBuf),
    Io(String),
    InvalidFormat(String),
    Crypto(CryptoError),
}

impl fmt::Display for VaultError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            VaultError::ProfileNotFound(p) => {
                write!(f, "Vault profile not found at {}", p.display())
            }
            VaultError::Io(e) => write!(f, "I/O error: {e}"),
            VaultError::InvalidFormat(e) => write!(f, "Invalid vault format: {e}"),
            VaultError::Crypto(e) => write!(f, "{e}"),
        }
    }
}

impl std::error::Error for VaultError {}

impl From<CryptoError> for VaultError {
    fn from(value: CryptoError) -> Self {
        VaultError::Crypto(value)
    }
}

/// Checks whether a directory looks like a valid `.opvault` folder (has `default/profile.js`).
pub fn validate_vault_dir(vault_path: &Path) -> Result<PathBuf, VaultError> {
    let profile_path = vault_path.join("default").join("profile.js");
    if !profile_path.is_file() {
        return Err(VaultError::ProfileNotFound(profile_path));
    }
    Ok(profile_path)
}

/// Strips JSONP wrapper (e.g. `var profile={...};` or `ld({...});`) leaving `{...}`.
pub fn extract_json_object(js_content: &str) -> Option<&str> {
    let start = js_content.find('{')?;
    let end = js_content.rfind('}')?;
    if end < start {
        return None;
    }
    Some(&js_content[start..=end])
}

/// Reads and parses `<vault>/default/profile.js`.
pub fn load_vault_profile(vault_path: &Path) -> Result<VaultProfile, VaultError> {
    let profile_path = validate_vault_dir(vault_path)?;
    let content = fs::read_to_string(&profile_path)
        .map_err(|e| VaultError::Io(format!("reading {}: {e}", profile_path.display())))?;

    let json = extract_json_object(&content)
        .ok_or_else(|| VaultError::InvalidFormat("Invalid profile.js JSONP format".into()))?;

    serde_json::from_str::<VaultProfile>(json)
        .map_err(|e| VaultError::InvalidFormat(format!("Failed to parse profile.js: {e}")))
}

/// Loads all `default/band_*.js` files, merging duplicate UUIDs by keeping the highest `updated` timestamp.
/// Standard `band_0.js..band_F.js` are processed before Dropbox `"conflicted copy"` files.
pub fn load_merged_items(vault_path: &Path) -> (BTreeMap<String, RawVaultItem>, Vec<String>) {
    let mut merged: BTreeMap<String, RawVaultItem> = BTreeMap::new();
    let mut warnings = Vec::new();

    let default_dir = vault_path.join("default");
    let Ok(entries) = fs::read_dir(&default_dir) else {
        warnings.push(format!("Could not read directory {}", default_dir.display()));
        return (merged, warnings);
    };

    let mut band_files: Vec<PathBuf> = entries
        .filter_map(|e| e.ok().map(|de| de.path()))
        .filter(|p| {
            p.file_name()
                .and_then(|n| n.to_str())
                .map(|n| n.starts_with("band_") && n.ends_with(".js"))
                .unwrap_or(false)
        })
        .collect();

    // Sort standard band files before "conflicted copy" files, then lexicographically by filename
    band_files.sort_by(|a, b| {
        let name_a = a.file_name().and_then(|n| n.to_str()).unwrap_or("");
        let name_b = b.file_name().and_then(|n| n.to_str()).unwrap_or("");
        let conflict_a = name_a.contains("conflicted copy");
        let conflict_b = name_b.contains("conflicted copy");
        conflict_a.cmp(&conflict_b).then_with(|| name_a.cmp(name_b))
    });

    for band_file in band_files {
        let file_name = band_file
            .file_name()
            .and_then(|n| n.to_str())
            .unwrap_or("band")
            .to_string();
        let is_conflicted = file_name.contains("conflicted copy");

        let content = match fs::read_to_string(&band_file) {
            Ok(c) => c,
            Err(e) => {
                if !is_conflicted {
                    warnings.push(format!("Error reading {file_name}: {e}"));
                }
                continue;
            }
        };

        let Some(json) = extract_json_object(&content) else {
            continue;
        };

        let parsed: HashMap<String, RawVaultItem> = match serde_json::from_str(json) {
            Ok(map) => map,
            Err(e) => {
                if !is_conflicted {
                    warnings.push(format!("Error parsing {file_name}: {e}"));
                }
                continue;
            }
        };

        for (uuid, mut item) in parsed {
            if item.uuid.is_none() {
                item.uuid = Some(uuid.clone());
            }
            match merged.get(&uuid) {
                None => {
                    merged.insert(uuid, item);
                }
                Some(existing) => {
                    let existing_updated = existing.updated.unwrap_or(0);
                    let candidate_updated = item.updated.unwrap_or(0);
                    if candidate_updated > existing_updated {
                        merged.insert(uuid, item);
                    }
                }
            }
        }
    }

    (merged, warnings)
}

/// Loads and decrypts `default/folders.js` using the Vault Overview Key.
pub fn load_folders(
    vault_path: &Path,
    vault_overview_key: &[u8; 64],
) -> (HashMap<String, VaultFolder>, Vec<String>) {
    let mut folders = HashMap::new();
    let mut warnings = Vec::new();

    let folders_path = vault_path.join("default").join("folders.js");
    if !folders_path.is_file() {
        return (folders, warnings);
    }

    let content = match fs::read_to_string(&folders_path) {
        Ok(c) => c,
        Err(e) => {
            warnings.push(format!("Error reading folders.js: {e}"));
            return (folders, warnings);
        }
    };

    let Some(json) = extract_json_object(&content) else {
        return (folders, warnings);
    };

    let parsed: HashMap<String, VaultFolder> = match serde_json::from_str(json) {
        Ok(m) => m,
        Err(e) => {
            warnings.push(format!("Error parsing folders.js: {e}"));
            return (folders, warnings);
        }
    };

    for (uuid, mut folder) in parsed {
        if folder.uuid.is_none() {
            folder.uuid = Some(uuid.clone());
        }
        if let Some(ref ov_b64) = folder.overview {
            if let Ok(ov_bytes) = BASE64.decode(ov_b64.trim()) {
                if let Ok(decrypted) = decrypt_opdata(&ov_bytes, vault_overview_key) {
                    if let Ok(ov) = serde_json::from_slice::<ItemOverview>(&decrypted) {
                        if let Some(title) = ov.title {
                            if !title.trim().is_empty() {
                                folder.decrypted_title = Some(title);
                            }
                        }
                    }
                }
            }
        }
        folders.insert(uuid, folder);
    }

    (folders, warnings)
}

/// Resolves a folder UUID to its full hierarchical path (`Parent / Child`) with cycle protection.
pub fn resolve_folder_path(
    folder_uuid: Option<&str>,
    folders: &HashMap<String, VaultFolder>,
) -> Option<String> {
    let uuid = folder_uuid?.trim();
    if uuid.is_empty() {
        return None;
    }
    let Some(start) = folders.get(uuid) else {
        return Some(uuid.to_string());
    };

    let mut parts: Vec<String> = Vec::new();
    let mut visited: HashSet<String> = HashSet::new();
    let mut current: Option<&VaultFolder> = Some(start);

    while let Some(folder) = current {
        let Some(ref cur_uuid) = folder.uuid else {
            break;
        };
        if !visited.insert(cur_uuid.clone()) {
            break;
        }
        let name = folder
            .decrypted_title
            .as_deref()
            .filter(|t| !t.trim().is_empty())
            .unwrap_or(cur_uuid.as_str());
        parts.push(name.to_string());

        current = folder
            .parent
            .as_deref()
            .and_then(|parent_id| folders.get(parent_id));
    }

    if parts.is_empty() {
        Some(uuid.to_string())
    } else {
        parts.reverse();
        Some(parts.join(" / "))
    }
}

/// Opens, authenticates, and fully decrypts a vault (profile, folders, item overviews, and details)
/// so that full-text search across titles, fields, notes, and password fragments is instant.
/// Derived keys are zeroized automatically as soon as decryption completes.
pub fn open_and_decrypt_vault(vault_path: &Path, password: &str) -> Result<OpenedVault, VaultError> {
    let profile = load_vault_profile(vault_path)?;
    let keys = unlock_vault_keys(
        password,
        &profile.salt,
        profile.iterations,
        &profile.master_key,
        &profile.overview_key,
    )?;

    let (folders, mut warnings) = load_folders(vault_path, &keys.overview_key);
    let (raw_items, band_warnings) = load_merged_items(vault_path);
    warnings.extend(band_warnings);

    let mut items = Vec::with_capacity(raw_items.len());

    for (uuid, raw) in raw_items {
        let Some(ref o_b64) = raw.o else {
            continue;
        };

        let ov_bytes = match BASE64.decode(o_b64.trim()) {
            Ok(b) => b,
            Err(e) => {
                warnings.push(format!("Item {uuid}: invalid overview base64: {e}"));
                continue;
            }
        };

        let decrypted_ov = match decrypt_opdata(&ov_bytes, &keys.overview_key) {
            Ok(b) => Zeroizing::new(b),
            Err(e) => {
                warnings.push(format!("Item {uuid}: overview decrypt failed: {e}"));
                continue;
            }
        };

        let raw_overview_json = String::from_utf8_lossy(&decrypted_ov).to_string();
        let overview: ItemOverview = match serde_json::from_slice(&decrypted_ov) {
            Ok(o) => o,
            Err(e) => {
                warnings.push(format!("Item {uuid}: overview JSON parse failed: {e}"));
                continue;
            }
        };

        let title = overview
            .title
            .as_deref()
            .filter(|t| !t.trim().is_empty())
            .unwrap_or("No Title")
            .to_string();

        let cat_code = raw.category.clone().unwrap_or_default();
        let cat_name = category_name(&cat_code).to_string();
        let folder_path = resolve_folder_path(raw.folder.as_deref(), &folders);

        let mut details: Option<ItemDetails> = None;
        let mut raw_details_json: Option<String> = None;
        let mut details_error: Option<String> = None;

        if let (Some(ref k_b64), Some(ref d_b64)) = (&raw.k, &raw.d) {
            match (BASE64.decode(k_b64.trim()), BASE64.decode(d_b64.trim())) {
                (Ok(k_bytes), Ok(d_bytes)) => {
                    match decrypt_item_details(&k_bytes, &d_bytes, &keys.master_key) {
                        Ok(json_str) => match serde_json::from_str::<ItemDetails>(&json_str) {
                            Ok(parsed) => {
                                details = Some(parsed);
                                raw_details_json = Some(json_str);
                            }
                            Err(e) => {
                                raw_details_json = Some(json_str);
                                details_error = Some(format!("Failed to parse details JSON: {e}"));
                            }
                        },
                        Err(e) => {
                            details_error = Some(e.to_string());
                        }
                    }
                }
                (Err(e), _) => details_error = Some(format!("Invalid item key base64: {e}")),
                (_, Err(e)) => details_error = Some(format!("Invalid item details base64: {e}")),
            }
        }

        let searchable_haystack = build_searchable_haystack(
            &title,
            &cat_name,
            folder_path.as_deref(),
            &overview,
            details.as_ref(),
        );

        items.push(DecryptedItem {
            uuid,
            category_code: cat_code,
            category_name: cat_name,
            title,
            created: raw.created,
            updated: raw.updated,
            trashed: raw.trashed.unwrap_or(false),
            is_favorite: raw.fave.unwrap_or(0) > 0,
            folder_uuid: raw.folder,
            folder_path,
            overview,
            raw_overview_json,
            details,
            raw_details_json,
            details_error,
            searchable_haystack,
        });
    }

    // Default sort: favorites first, then case-insensitive title
    items.sort_by(|a, b| {
        b.is_favorite
            .cmp(&a.is_favorite)
            .then_with(|| a.title.to_lowercase().cmp(&b.title.to_lowercase()))
            .then_with(|| a.uuid.cmp(&b.uuid))
    });

    Ok(OpenedVault {
        path: vault_path.to_path_buf(),
        profile,
        items,
        load_warnings: warnings,
    })
}

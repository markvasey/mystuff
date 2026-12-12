use serde::{Deserialize, Deserializer, Serialize};
use serde_json::Value;
use std::collections::BTreeMap;
use zeroize::Zeroize;

fn deserialize_opt_string_lenient<'de, D>(deserializer: D) -> Result<Option<String>, D::Error>
where
    D: Deserializer<'de>,
{
    let val: Option<Value> = Option::deserialize(deserializer)?;
    Ok(match val {
        None | Some(Value::Null) => None,
        Some(Value::String(s)) => Some(s),
        Some(Value::Number(n)) => Some(n.to_string()),
        Some(Value::Bool(b)) => Some(b.to_string()),
        Some(other) => Some(other.to_string()),
    })
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VaultProfile {
    pub salt: String,
    pub iterations: u32,
    pub master_key: String,
    pub overview_key: String,
    #[serde(default)]
    pub profile_name: Option<String>,
    #[serde(default)]
    pub last_updated_by: Option<String>,
    #[serde(default)]
    pub updated_at: Option<i64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RawVaultItem {
    #[serde(default)]
    pub uuid: Option<String>,
    #[serde(default)]
    pub hmac: Option<String>,
    #[serde(default)]
    pub o: Option<String>,
    #[serde(default)]
    pub d: Option<String>,
    #[serde(default)]
    pub k: Option<String>,
    #[serde(default)]
    pub category: Option<String>,
    #[serde(default)]
    pub created: Option<i64>,
    #[serde(default)]
    pub updated: Option<i64>,
    #[serde(default)]
    pub tx: Option<i64>,
    #[serde(default)]
    pub trashed: Option<bool>,
    #[serde(default)]
    pub fave: Option<i64>,
    #[serde(default)]
    pub folder: Option<String>,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct VaultFolder {
    #[serde(default)]
    pub uuid: Option<String>,
    #[serde(default)]
    pub parent: Option<String>,
    #[serde(default)]
    pub overview: Option<String>,
    #[serde(default)]
    pub created: Option<i64>,
    #[serde(default)]
    pub updated: Option<i64>,
    #[serde(default)]
    pub tx: Option<i64>,
    #[serde(default)]
    pub trashed: Option<bool>,
    #[serde(skip)]
    pub decrypted_title: Option<String>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct OverviewUrl {
    #[serde(rename = "l", default)]
    pub label: Option<String>,
    #[serde(rename = "u", default)]
    pub url: Option<String>,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct ItemOverview {
    #[serde(default)]
    pub title: Option<String>,
    #[serde(default)]
    pub url: Option<String>,
    #[serde(default)]
    pub ainfo: Option<String>,
    #[serde(default)]
    pub ps: Option<i64>,
    #[serde(default)]
    pub tags: Option<Vec<String>>,
    #[serde(rename = "URLs", default)]
    pub urls: Option<Vec<OverviewUrl>>,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct ItemField {
    #[serde(default)]
    pub id: Option<String>,
    #[serde(default)]
    pub name: Option<String>,
    #[serde(default, deserialize_with = "deserialize_opt_string_lenient")]
    pub value: Option<String>,
    #[serde(rename = "type", default)]
    pub field_type: Option<String>,
    #[serde(default)]
    pub designation: Option<String>,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

impl ItemField {
    pub fn display_label(&self) -> &str {
        if let Some(ref name) = self.name {
            if !name.trim().is_empty() {
                return name;
            }
        }
        if let Some(ref desig) = self.designation {
            if !desig.trim().is_empty() {
                return desig;
            }
        }
        "field"
    }

    pub fn is_secret(&self) -> bool {
        let by_type = self
            .field_type
            .as_deref()
            .map(|t| t.eq_ignore_ascii_case("P") || t.eq_ignore_ascii_case("password"))
            .unwrap_or(false);
        let by_desig = self
            .designation
            .as_deref()
            .map(|d| d.eq_ignore_ascii_case("password"))
            .unwrap_or(false);
        by_type || by_desig
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct ItemSectionField {
    #[serde(rename = "k", default)]
    pub kind: Option<String>,
    #[serde(rename = "n", default)]
    pub name: Option<String>,
    #[serde(rename = "t", default)]
    pub title: Option<String>,
    #[serde(rename = "v", default)]
    pub value: Option<Value>,
    #[serde(rename = "a", default)]
    pub attributes: Option<BTreeMap<String, Value>>,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

impl ItemSectionField {
    pub fn display_label(&self) -> &str {
        if let Some(ref title) = self.title {
            if !title.trim().is_empty() {
                return title;
            }
        }
        if let Some(ref name) = self.name {
            if !name.trim().is_empty() {
                return name;
            }
        }
        "field"
    }

    pub fn is_secret(&self) -> bool {
        self.kind
            .as_deref()
            .map(|k| k.eq_ignore_ascii_case("concealed"))
            .unwrap_or(false)
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct ItemSection {
    #[serde(default)]
    pub name: Option<String>,
    #[serde(default)]
    pub title: Option<String>,
    #[serde(default)]
    pub fields: Option<Vec<ItemSectionField>>,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct PasswordHistoryEntry {
    #[serde(default, deserialize_with = "deserialize_opt_string_lenient")]
    pub value: Option<String>,
    #[serde(default)]
    pub time: Option<i64>,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct ItemDetails {
    #[serde(default)]
    pub fields: Option<Vec<ItemField>>,
    #[serde(default)]
    pub sections: Option<Vec<ItemSection>>,
    #[serde(rename = "notesPlain", default)]
    pub notes_plain: Option<String>,
    #[serde(default, deserialize_with = "deserialize_opt_string_lenient")]
    pub number: Option<String>,
    #[serde(default, deserialize_with = "deserialize_opt_string_lenient")]
    pub password: Option<String>,
    #[serde(default, deserialize_with = "deserialize_opt_string_lenient")]
    pub membership_no: Option<String>,
    #[serde(rename = "passwordHistory", default)]
    pub password_history: Option<Vec<PasswordHistoryEntry>>,
    #[serde(flatten)]
    pub extra: BTreeMap<String, Value>,
}

impl ItemDetails {
    pub fn zeroize_secrets(&mut self) {
        if let Some(ref mut p) = self.password {
            p.zeroize();
        }
        if let Some(ref mut n) = self.notes_plain {
            n.zeroize();
        }
        if let Some(ref mut num) = self.number {
            num.zeroize();
        }
        if let Some(ref mut m) = self.membership_no {
            m.zeroize();
        }
        if let Some(ref mut fields) = self.fields {
            for f in fields {
                if let Some(ref mut v) = f.value {
                    v.zeroize();
                }
            }
        }
        if let Some(ref mut hist) = self.password_history {
            for h in hist {
                if let Some(ref mut v) = h.value {
                    v.zeroize();
                }
            }
        }
        if let Some(ref mut sections) = self.sections {
            for s in sections {
                if let Some(ref mut fields) = s.fields {
                    for f in fields {
                        if let Some(Value::String(ref mut sv)) = f.value {
                            sv.zeroize();
                        }
                    }
                }
            }
        }
        for v in self.extra.values_mut() {
            if let Value::String(ref mut sv) = v {
                sv.zeroize();
            }
        }
    }
}

/// Fully decrypted vault item ready for search and display.
#[derive(Debug, Clone)]
pub struct DecryptedItem {
    pub uuid: String,
    pub category_code: String,
    pub category_name: String,
    pub title: String,
    pub created: Option<i64>,
    pub updated: Option<i64>,
    pub trashed: bool,
    pub is_favorite: bool,
    pub folder_uuid: Option<String>,
    pub folder_path: Option<String>,
    pub overview: ItemOverview,
    pub raw_overview_json: String,
    pub details: Option<ItemDetails>,
    pub raw_details_json: Option<String>,
    pub details_error: Option<String>,
    pub searchable_haystack: String,
}

impl DecryptedItem {
    pub fn primary_url(&self) -> Option<&str> {
        if let Some(ref u) = self.overview.url {
            if !u.trim().is_empty() {
                return Some(u);
            }
        }
        if let Some(ref urls) = self.overview.urls {
            for u in urls {
                if let Some(ref s) = u.url {
                    if !s.trim().is_empty() {
                        return Some(s);
                    }
                }
            }
        }
        None
    }

    pub fn subtitle(&self) -> Option<String> {
        if let Some(ref ainfo) = self.overview.ainfo {
            if !ainfo.trim().is_empty() {
                return Some(ainfo.clone());
            }
        }
        if let Some(url) = self.primary_url() {
            return Some(url.to_string());
        }
        None
    }

    pub fn zeroize_secrets(&mut self) {
        self.searchable_haystack.zeroize();
        self.raw_overview_json.zeroize();
        if let Some(ref mut raw_d) = self.raw_details_json {
            raw_d.zeroize();
        }
        if let Some(ref mut details) = self.details {
            details.zeroize_secrets();
        }
    }
}

impl Drop for DecryptedItem {
    fn drop(&mut self) {
        self.zeroize_secrets();
    }
}

#[derive(Debug)]
pub struct OpenedVault {
    pub path: std::path::PathBuf,
    pub profile: VaultProfile,
    pub items: Vec<DecryptedItem>,
    pub load_warnings: Vec<String>,
}

impl Drop for OpenedVault {
    fn drop(&mut self) {
        for item in &mut self.items {
            item.zeroize_secrets();
        }
    }
}

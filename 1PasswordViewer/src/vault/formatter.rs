use crate::vault::models::ItemSectionField;
use chrono::{DateTime, Local};
use serde_json::Value;

pub fn format_epoch_seconds(epoch_secs: i64) -> String {
    match DateTime::from_timestamp(epoch_secs, 0) {
        Some(dt) => dt.with_timezone(&Local).format("%Y-%m-%d %H:%M:%S").to_string(),
        None => epoch_secs.to_string(),
    }
}

pub fn format_epoch_date(epoch_secs: i64) -> String {
    match DateTime::from_timestamp(epoch_secs, 0) {
        Some(dt) => dt.with_timezone(&Local).format("%Y-%m-%d").to_string(),
        None => epoch_secs.to_string(),
    }
}

pub fn format_json_value(key: &str, value: &Value) -> String {
    match value {
        Value::Null => String::new(),
        Value::String(s) => s.clone(),
        Value::Bool(b) => b.to_string(),
        Value::Number(n) => {
            if let Some(secs) = n.as_i64() {
                let lower = key.to_lowercase();
                if (lower.contains("date")
                    || lower.contains("time")
                    || lower == "expires"
                    || lower == "validfrom")
                    && secs > 100_000_000
                    && secs < 10_000_000_000
                {
                    return format!("{} ({})", format_epoch_seconds(secs), secs);
                }
            }
            n.to_string()
        }
        Value::Object(map) => {
            let parts: Vec<String> = map
                .iter()
                .filter_map(|(k, v)| {
                    let s = format_json_value(k, v);
                    if s.trim().is_empty() {
                        None
                    } else {
                        Some(format!("{k}: {s}"))
                    }
                })
                .collect();
            if parts.is_empty() {
                String::new()
            } else {
                format!("{{{}}}", parts.join(", "))
            }
        }
        Value::Array(arr) => arr
            .iter()
            .map(|v| format_json_value("", v))
            .filter(|s| !s.trim().is_empty())
            .collect::<Vec<_>>()
            .join(", "),
    }
}

/// Formats an `ItemSectionField` value matching 1PasswordCLI's `ItemSectionField.getFormattedValue()`.
pub fn format_section_field_value(field: &ItemSectionField) -> String {
    let Some(ref val) = field.value else {
        return String::new();
    };

    let kind = field.kind.as_deref().unwrap_or("");

    if kind.eq_ignore_ascii_case("date") {
        if let Some(secs) = val.as_i64() {
            return format!("{} ({})", format_epoch_date(secs), secs);
        }
    }

    if kind.eq_ignore_ascii_case("monthYear") {
        if let Some(ym) = val.as_i64() {
            if ym > 190_000 && ym < 220_000 {
                let year = ym / 100;
                let month = ym % 100;
                return format!("{:02}/{:04}", month, year);
            }
        }
    }

    format_json_value(field.name.as_deref().unwrap_or(""), val)
}

pub fn is_internal_overview_property(key: &str) -> bool {
    matches!(key, "pbe" | "pgrng" | "ps")
}

pub fn is_internal_detail_property(key: &str) -> bool {
    matches!(
        key,
        "backupKeys" | "htmlForm" | "htmlMethod" | "htmlAction" | "htmlId" | "htmlName"
    )
}

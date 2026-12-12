use crate::vault::models::DecryptedItem;
use std::collections::BTreeSet;

/// Standard 1Password OPVault category code -> display name mapping (from 1PasswordCLI Utils.java).
pub const STANDARD_CATEGORIES: &[(&str, &str)] = &[
    ("001", "Logins"),
    ("003", "Secure Notes"),
    ("002", "Credit Cards"),
    ("005", "Passwords"),
    ("101", "Bank Accounts"),
    ("004", "Identities"),
    ("100", "Software Licenses"),
    ("102", "Databases"),
    ("103", "Driver Licenses"),
    ("104", "Outdoor Licenses"),
    ("105", "Memberships"),
    ("106", "Passports"),
    ("107", "Rewards"),
    ("108", "SSNs"),
    ("109", "Wireless Routers"),
    ("110", "Servers"),
    ("111", "Email Accounts"),
    ("112", "Documents"),
];

pub fn category_name(code: &str) -> &str {
    match code {
        "001" => "Login",
        "002" => "Credit Card",
        "003" => "Secure Note",
        "004" => "Identity",
        "005" => "Password",
        "099" => "Tombstone",
        "100" => "Software License",
        "101" => "Bank Account",
        "102" => "Database",
        "103" => "Driver License",
        "104" => "Outdoor License",
        "105" => "Membership",
        "106" => "Passport",
        "107" => "Rewards",
        "108" => "SSN",
        "109" => "Wireless Router",
        "110" => "Server",
        "111" => "Email",
        "112" => "Document",
        "" => "Uncategorized",
        other => other,
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub enum CategoryFilter {
    Favourites,
    All,
    Code(String),
    Archive,
}

impl CategoryFilter {
    pub fn display_label(&self) -> String {
        match self {
            CategoryFilter::Favourites => "Favourites".to_string(),
            CategoryFilter::All => "All Items".to_string(),
            CategoryFilter::Archive => "Archive (Trash)".to_string(),
            CategoryFilter::Code(code) => {
                for &(c, plural) in STANDARD_CATEGORIES {
                    if c == code {
                        return plural.to_string();
                    }
                }
                category_name(code).to_string()
            }
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SidebarCategory {
    pub filter: CategoryFilter,
    pub label: String,
    pub count: usize,
}

/// Computes sidebar categories: `Favourites`, `All Items`, standard categories
/// (plus any extra codes found in the vault), and `Archive` at the end.
pub fn build_sidebar_categories(
    items: &[DecryptedItem],
    include_trash: bool,
    show_empty: bool,
) -> (Vec<SidebarCategory>, SidebarCategory) {
    let fav_count = items
        .iter()
        .filter(|i| (include_trash || !i.trashed) && i.is_favorite)
        .count();
    let all_count = items
        .iter()
        .filter(|i| include_trash || !i.trashed)
        .count();
    let archive_count = items.iter().filter(|i| i.trashed).count();

    let mut entries = Vec::new();
    entries.push(SidebarCategory {
        filter: CategoryFilter::Favourites,
        label: "★ Favourites".to_string(),
        count: fav_count,
    });
    entries.push(SidebarCategory {
        filter: CategoryFilter::All,
        label: "All Items".to_string(),
        count: all_count,
    });

    let mut seen_codes: BTreeSet<&str> = BTreeSet::new();

    for &(code, plural_label) in STANDARD_CATEGORIES {
        seen_codes.insert(code);
        let count = items
            .iter()
            .filter(|i| (include_trash || !i.trashed) && i.category_code == code)
            .count();
        if show_empty || count > 0 {
            entries.push(SidebarCategory {
                filter: CategoryFilter::Code(code.to_string()),
                label: plural_label.to_string(),
                count,
            });
        }
    }

    // Include any non-standard category codes present in the vault (e.g., 099 Tombstone or custom)
    let mut extra_codes: BTreeSet<&str> = BTreeSet::new();
    for item in items {
        if (include_trash || !item.trashed) && !seen_codes.contains(item.category_code.as_str()) {
            extra_codes.insert(item.category_code.as_str());
        }
    }
    for code in extra_codes {
        let count = items
            .iter()
            .filter(|i| (include_trash || !i.trashed) && i.category_code == code)
            .count();
        if count > 0 {
            entries.push(SidebarCategory {
                filter: CategoryFilter::Code(code.to_string()),
                label: category_name(code).to_string(),
                count,
            });
        }
    }

    let archive = SidebarCategory {
        filter: CategoryFilter::Archive,
        label: "Archive".to_string(),
        count: archive_count,
    };

    (entries, archive)
}

pub mod categories;
pub mod formatter;
pub mod loader;
pub mod models;
pub mod search;

pub use categories::{build_sidebar_categories, category_name, CategoryFilter, SidebarCategory};
pub use loader::{
    extract_json_object, load_folders, load_merged_items, load_vault_profile,
    open_and_decrypt_vault, resolve_folder_path, validate_vault_dir, VaultError,
};
pub use models::{
    DecryptedItem, ItemDetails, ItemField, ItemOverview, ItemSection, ItemSectionField,
    OpenedVault, OverviewUrl, PasswordHistoryEntry, RawVaultItem, VaultFolder, VaultProfile,
};
pub use search::{build_searchable_haystack, filter_item_indices, item_matches, parse_search_terms};

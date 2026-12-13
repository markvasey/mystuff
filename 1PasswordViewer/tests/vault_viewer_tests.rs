use aes::cipher::{block_padding::NoPadding, BlockEncryptMut, KeyIvInit};
use base64::{engine::general_purpose::STANDARD as BASE64, Engine};
use hmac::{Hmac, Mac};
use onepassword_viewer::crypto::{derive_keys, OP_DATA_MAGIC};
use onepassword_viewer::settings::{suggest_vault_name, AppSettings};
use onepassword_viewer::vault::formatter::{
    format_json_value, format_section_field_value, is_internal_detail_property,
    is_internal_overview_property,
};
use onepassword_viewer::vault::{
    build_sidebar_categories, category_name, extract_json_object, filter_item_indices,
    load_vault_profile, open_and_decrypt_vault, parse_search_terms, resolve_folder_path,
    validate_vault_dir, CategoryFilter, ItemSectionField, VaultError, VaultFolder,
};
use serde_json::json;
use sha2::{Digest, Sha256, Sha512};
use std::collections::HashMap;
use std::fs;
use std::path::Path;
use tempfile::TempDir;

type Aes256CbcEnc = cbc::Encryptor<aes::Aes256>;
type HmacSha256 = Hmac<Sha256>;

fn random_bytes<const N: usize>() -> [u8; N] {
    let mut buf = [0u8; N];
    getrandom::fill(&mut buf).expect("OS CSPRNG should succeed");
    buf
}

fn random_password() -> String {
    hex::encode(random_bytes::<16>())
}

fn encrypt_opdata(plaintext: &[u8], key: &[u8; 64]) -> Vec<u8> {
    let enc_key = &key[0..32];
    let mac_key = &key[32..64];
    let iv = random_bytes::<16>();
    let rem = plaintext.len() % 16;
    let pad_len = if plaintext.is_empty() || rem == 0 {
        16
    } else {
        16 - rem
    };
    let mut padded = vec![0u8; pad_len];
    getrandom::fill(&mut padded).expect("OS CSPRNG should succeed");
    padded.extend_from_slice(plaintext);

    let padded_len = padded.len();
    let encryptor = Aes256CbcEnc::new_from_slices(enc_key, &iv).unwrap();
    let ct = encryptor
        .encrypt_padded_mut::<NoPadding>(&mut padded, padded_len)
        .unwrap()
        .to_vec();

    let mut out = Vec::new();
    out.extend_from_slice(OP_DATA_MAGIC);
    out.extend_from_slice(&(plaintext.len() as u64).to_le_bytes());
    out.extend_from_slice(&iv);
    out.extend_from_slice(&ct);

    let mut mac = HmacSha256::new_from_slice(mac_key).unwrap();
    mac.update(&out);
    out.extend_from_slice(&mac.finalize().into_bytes());
    out
}

fn encrypt_item_key(item_key: &[u8; 64], vault_master_key: &[u8; 64]) -> Vec<u8> {
    let enc_key = &vault_master_key[0..32];
    let mac_key = &vault_master_key[32..64];
    let iv = random_bytes::<16>();
    let mut buf = item_key.to_vec();
    let buf_len = buf.len();
    let encryptor = Aes256CbcEnc::new_from_slices(enc_key, &iv).unwrap();
    let ct = encryptor
        .encrypt_padded_mut::<NoPadding>(&mut buf, buf_len)
        .unwrap()
        .to_vec();

    let mut out = Vec::new();
    out.extend_from_slice(&iv);
    out.extend_from_slice(&ct);

    let mut mac = HmacSha256::new_from_slice(mac_key).unwrap();
    mac.update(&out);
    out.extend_from_slice(&mac.finalize().into_bytes());
    out
}

struct SyntheticVault {
    _dir: TempDir,
    vault_path: std::path::PathBuf,
    password: String,
}

fn create_synthetic_vault() -> SyntheticVault {
    let dir = TempDir::new().unwrap();
    let vault_path = dir.path().join("Test.opvault");
    let default_dir = vault_path.join("default");
    fs::create_dir_all(&default_dir).unwrap();

    let password = random_password();
    let salt_b64 = BASE64.encode(random_bytes::<16>());
    let iterations = 1000u32;

    let master_unlock_key = derive_keys(&password, &salt_b64, iterations).unwrap();
    let raw_master = random_bytes::<64>();
    let raw_overview = random_bytes::<64>();

    let enc_master_b64 = BASE64.encode(encrypt_opdata(&raw_master, &master_unlock_key));
    let enc_overview_b64 = BASE64.encode(encrypt_opdata(&raw_overview, &master_unlock_key));

    let vault_master_key: [u8; 64] = Sha512::digest(raw_master).into();
    let vault_overview_key: [u8; 64] = Sha512::digest(raw_overview).into();

    // 1. profile.js
    let profile_js = format!(
        "var profile={};",
        json!({
            "profileName": "Personal Test Vault",
            "lastUpdatedBy": "1PasswordViewerTests",
            "updatedAt": 1700000000,
            "salt": salt_b64,
            "iterations": iterations,
            "masterKey": enc_master_b64,
            "overviewKey": enc_overview_b64
        })
    );
    fs::write(default_dir.join("profile.js"), profile_js).unwrap();

    // 2. folders.js (Work -> Dev hierarchy)
    let work_ov = BASE64.encode(encrypt_opdata(br#"{"title":"Work"}"#, &vault_overview_key));
    let dev_ov = BASE64.encode(encrypt_opdata(br#"{"title":"Dev"}"#, &vault_overview_key));
    let folders_js = format!(
        "loadFolders({});",
        json!({
            "F_WORK": { "uuid": "F_WORK", "overview": work_ov },
            "F_DEV": { "uuid": "F_DEV", "parent": "F_WORK", "overview": dev_ov }
        })
    );
    fs::write(default_dir.join("folders.js"), folders_js).unwrap();

    let make_item = |uuid: &str,
                     cat: &str,
                     ov_json: serde_json::Value,
                     det_json: serde_json::Value,
                     updated: i64,
                     trashed: bool,
                     fave: i64,
                     folder: Option<&str>| {
        let item_key = random_bytes::<64>();
        let o_b64 = BASE64.encode(encrypt_opdata(
            ov_json.to_string().as_bytes(),
            &vault_overview_key,
        ));
        let k_b64 = BASE64.encode(encrypt_item_key(&item_key, &vault_master_key));
        let d_b64 = BASE64.encode(encrypt_opdata(det_json.to_string().as_bytes(), &item_key));
        json!({
            "uuid": uuid,
            "category": cat,
            "o": o_b64,
            "k": k_b64,
            "d": d_b64,
            "created": 1600000000,
            "updated": updated,
            "trashed": trashed,
            "fave": fave,
            "folder": folder
        })
    };

    // 3. band_0.js (GitHub login, Barclays bank login, trashed Old Login)
    let band0 = format!(
        "ld({});",
        json!({
            "UUID_GITHUB": make_item(
                "UUID_GITHUB",
                "001",
                json!({
                    "title": "GitHub Main",
                    "url": "https://github.com",
                    "ainfo": "markvasey",
                    "tags": ["git", "code"]
                }),
                json!({
                    "fields": [
                        {"name": "username", "value": "markvasey", "type": "T", "designation": "username"},
                        {"name": "password", "value": "XyZ-HorseBattery-99!", "type": "P", "designation": "password"}
                    ],
                    "notesPlain": "Hardware key enabled for SSH access",
                    "passwordHistory": [
                        {"value": "OldPass-Alpha77", "time": 1650000000}
                    ]
                }),
                1700000100,
                false,
                1,
                Some("F_DEV")
            ),
            "UUID_BANK": make_item(
                "UUID_BANK",
                "001",
                json!({
                    "title": "UK Bank Portal",
                    "url": "https://bank.example.co.uk",
                    "ainfo": "mark@bank"
                }),
                json!({
                    "fields": [
                        {"name": "username", "value": "mark123", "type": "T"},
                        {"name": "password", "value": "SuperSecretBank42", "type": "P"}
                    ],
                    "sections": [
                        {
                            "title": "Security",
                            "fields": [
                                {"k": "concealed", "n": "pin", "t": "PIN", "v": "8492"},
                                {"k": "monthYear", "n": "expiry", "t": "Expiry", "v": 202812}
                            ]
                        }
                    ]
                }),
                1700000200,
                false,
                0,
                None
            ),
            "UUID_TRASHED": make_item(
                "UUID_TRASHED",
                "001",
                json!({"title": "Retired Forum"}),
                json!({"password": "OldForumPassword"}),
                1690000000,
                true,
                0,
                None
            )
        })
    );
    fs::write(default_dir.join("band_0.js"), band0).unwrap();

    // 4. band_1.js (Secure Note + Credit Card)
    let band1 = format!(
        "ld({});",
        json!({
            "UUID_NOTE": make_item(
                "UUID_NOTE",
                "003",
                json!({"title": "Home Wi-Fi Recovery", "tags": ["home"]}),
                json!({"notesPlain": "UK router backup phrase: HorseBattery fallback"}),
                1700000300,
                false,
                0,
                None
            ),
            "UUID_CARD": make_item(
                "UUID_CARD",
                "002",
                json!({"title": "Visa Platinum"}),
                json!({"number": "4111-2222-3333-4444"}),
                1700000050,
                false,
                0,
                None
            )
        })
    );
    fs::write(default_dir.join("band_1.js"), band1).unwrap();

    // 5. Conflicted copy band file with a NEWER version of UUID_GITHUB (should win merge!)
    //    and a second corrupted conflicted copy (should be ignored cleanly)
    let conflicted_newer = format!(
        "ld({});",
        json!({
            "UUID_GITHUB": make_item(
                "UUID_GITHUB",
                "001",
                json!({
                    "title": "GitHub Main (Updated)",
                    "url": "https://github.com",
                    "ainfo": "markvasey",
                    "tags": ["git", "code"]
                }),
                json!({
                    "fields": [
                        {"name": "username", "value": "markvasey", "type": "T", "designation": "username"},
                        {"name": "password", "value": "XyZ-HorseBattery-99!", "type": "P", "designation": "password"}
                    ],
                    "notesPlain": "Hardware key enabled for SSH access",
                    "passwordHistory": [
                        {"value": "OldPass-Alpha77", "time": 1650000000}
                    ]
                }),
                1700000999, // newer than 1700000100
                false,
                1,
                Some("F_DEV")
            )
        })
    );
    fs::write(
        default_dir.join("band_0 (mark's conflicted copy 2026-01-01).js"),
        conflicted_newer,
    )
    .unwrap();
    fs::write(
        default_dir.join("band_0 (broken conflicted copy).js"),
        "not valid json at all",
    )
    .unwrap();

    SyntheticVault {
        _dir: dir,
        vault_path,
        password,
    }
}

#[test]
fn test_end_to_end_open_decrypt_merge_and_folders() {
    let fixture = create_synthetic_vault();
    assert!(validate_vault_dir(&fixture.vault_path).is_ok());

    let profile = load_vault_profile(&fixture.vault_path).unwrap();
    assert_eq!(profile.profile_name.as_deref(), Some("Personal Test Vault"));
    assert_eq!(profile.iterations, 1000);

    // Wrong password rejected
    let wrong_password = random_password();
    let err = open_and_decrypt_vault(&fixture.vault_path, &wrong_password);
    assert!(matches!(err, Err(VaultError::Crypto(_))));

    // Correct password unlocks and decrypts all items
    let vault = open_and_decrypt_vault(&fixture.vault_path, &fixture.password).unwrap();
    assert_eq!(vault.items.len(), 5);
    assert!(
        vault.load_warnings.is_empty(),
        "Broken conflicted copy should be silently skipped, got: {:?}",
        vault.load_warnings
    );

    // Conflicted copy with newer updated timestamp won for UUID_GITHUB
    let gh = vault
        .items
        .iter()
        .find(|i| i.uuid == "UUID_GITHUB")
        .expect("UUID_GITHUB present");
    assert_eq!(gh.title, "GitHub Main (Updated)");
    assert!(gh.is_favorite);
    assert_eq!(gh.folder_path.as_deref(), Some("Work / Dev"));
    assert_eq!(gh.category_name, "Login");
    assert_eq!(gh.primary_url(), Some("https://github.com"));
}

#[test]
fn test_categories_sidebar_counts_and_archive() {
    let fixture = create_synthetic_vault();
    let vault = open_and_decrypt_vault(&fixture.vault_path, &fixture.password).unwrap();

    // Default: Favourites above All Items, hide trash from All/Categories, hide empty categories
    let (cats, archive) = build_sidebar_categories(&vault.items, false, false);
    assert_eq!(cats[0].filter, CategoryFilter::Favourites);
    assert_eq!(cats[0].count, 1); // UUID_GITHUB has fave=1
    assert_eq!(cats[1].filter, CategoryFilter::All);
    assert_eq!(cats[1].count, 4); // 2 active logins + 1 note + 1 card
    assert_eq!(archive.filter, CategoryFilter::Archive);
    assert_eq!(archive.count, 1); // 1 trashed login

    let login_cat = cats
        .iter()
        .find(|c| c.filter == CategoryFilter::Code("001".into()))
        .unwrap();
    assert_eq!(login_cat.count, 2);

    // Show trash included in All & Logins
    let (cats_with_trash, _) = build_sidebar_categories(&vault.items, true, false);
    assert_eq!(cats_with_trash[0].filter, CategoryFilter::Favourites);
    assert_eq!(cats_with_trash[0].count, 1);
    assert_eq!(cats_with_trash[1].filter, CategoryFilter::All);
    assert_eq!(cats_with_trash[1].count, 5);
    let login_with_trash = cats_with_trash
        .iter()
        .find(|c| c.filter == CategoryFilter::Code("001".into()))
        .unwrap();
    assert_eq!(login_with_trash.count, 3);

    // Show empty categories includes Favourites + All + all 18 standard categories
    let (cats_all, _) = build_sidebar_categories(&vault.items, false, true);
    assert!(cats_all.len() >= 20);
}

#[test]
fn test_favourites_category_filtering_and_search() {
    let fixture = create_synthetic_vault();
    let vault = open_and_decrypt_vault(&fixture.vault_path, &fixture.password).unwrap();

    // Blank search in Favourites returns only favourite non-trashed items (UUID_GITHUB)
    let idxs = filter_item_indices(&vault.items, &CategoryFilter::Favourites, "", false);
    assert_eq!(idxs.len(), 1);
    assert_eq!(vault.items[idxs[0]].uuid, "UUID_GITHUB");

    // Search within Favourites finds matching favourite
    let idxs = filter_item_indices(
        &vault.items,
        &CategoryFilter::Favourites,
        "horsebattery",
        false,
    );
    assert_eq!(idxs.len(), 1);
    assert_eq!(vault.items[idxs[0]].uuid, "UUID_GITHUB");

    // Search within Favourites excludes non-favourite items even if they match the query
    let idxs = filter_item_indices(&vault.items, &CategoryFilter::Favourites, "bank", false);
    assert!(idxs.is_empty());
}

#[test]
fn test_full_decrypted_and_search_including_password_fragments_and_quotes() {
    let fixture = create_synthetic_vault();
    let vault = open_and_decrypt_vault(&fixture.vault_path, &fixture.password).unwrap();

    // 1. Search by password fragment across All Items (matches both GitHub password & Note text!)
    let idxs = filter_item_indices(&vault.items, &CategoryFilter::All, "horsebattery", false);
    assert_eq!(idxs.len(), 2);

    // 2. AND search narrows results: "horsebattery" AND "ssh" -> only GitHub!
    let idxs = filter_item_indices(
        &vault.items,
        &CategoryFilter::All,
        "horsebattery ssh",
        false,
    );
    assert_eq!(idxs.len(), 1);
    assert_eq!(vault.items[idxs[0]].uuid, "UUID_GITHUB");

    // 3. AND search where one term doesn't match -> 0 results (proves AND, not OR)
    let idxs = filter_item_indices(
        &vault.items,
        &CategoryFilter::All,
        "github nonexistentterm",
        false,
    );
    assert!(idxs.is_empty());

    // 4. Search by password history fragment
    let idxs = filter_item_indices(&vault.items, &CategoryFilter::All, "alpha77", false);
    assert_eq!(idxs.len(), 1);
    assert_eq!(vault.items[idxs[0]].uuid, "UUID_GITHUB");

    // 5. Search by folder path ("Work / Dev")
    let idxs = filter_item_indices(&vault.items, &CategoryFilter::All, "\"work / dev\"", false);
    assert_eq!(idxs.len(), 1);
    assert_eq!(vault.items[idxs[0]].uuid, "UUID_GITHUB");

    // 6. Search by concealed section field value (PIN 8492) and formatted monthYear (12/2028)
    let idxs = filter_item_indices(
        &vault.items,
        &CategoryFilter::Code("001".into()),
        "8492 12/2028",
        false,
    );
    assert_eq!(idxs.len(), 1);
    assert_eq!(vault.items[idxs[0]].uuid, "UUID_BANK");

    // 7. Category scoping: searching "horsebattery" inside Secure Notes ("003") only returns the Note
    let idxs = filter_item_indices(
        &vault.items,
        &CategoryFilter::Code("003".into()),
        "horsebattery",
        false,
    );
    assert_eq!(idxs.len(), 1);
    assert_eq!(vault.items[idxs[0]].uuid, "UUID_NOTE");

    // 8. Archive scoping: only trashed items appear in Archive
    let idxs = filter_item_indices(&vault.items, &CategoryFilter::Archive, "oldforum", false);
    assert_eq!(idxs.len(), 1);
    assert_eq!(vault.items[idxs[0]].uuid, "UUID_TRASHED");
}

#[test]
fn test_parse_search_terms_quoted_and_unquoted() {
    assert_eq!(
        parse_search_terms(r#"  "bank account"   uk  "my pin" "#),
        vec!["bank account", "uk", "my pin"]
    );
    assert_eq!(parse_search_terms("   "), Vec::<String>::new());
    // Unclosed quote handled gracefully
    assert_eq!(parse_search_terms(r#""open phrase"#), vec!["open phrase"]);
}

#[test]
fn test_folder_cycle_protection_and_missing_fallback() {
    let mut folders = HashMap::new();
    folders.insert(
        "A".to_string(),
        VaultFolder {
            uuid: Some("A".into()),
            parent: Some("B".into()),
            overview: None,
            created: None,
            updated: None,
            tx: None,
            trashed: None,
            decrypted_title: Some("FolderA".into()),
        },
    );
    folders.insert(
        "B".to_string(),
        VaultFolder {
            uuid: Some("B".into()),
            parent: Some("A".into()), // cycle!
            overview: None,
            created: None,
            updated: None,
            tx: None,
            trashed: None,
            decrypted_title: Some("FolderB".into()),
        },
    );

    let resolved = resolve_folder_path(Some("A"), &folders);
    assert_eq!(resolved.as_deref(), Some("FolderB / FolderA"));

    // Unknown UUID returns itself
    assert_eq!(
        resolve_folder_path(Some("UNKNOWN"), &folders).as_deref(),
        Some("UNKNOWN")
    );
    assert_eq!(resolve_folder_path(None, &folders), None);
}

#[test]
fn test_formatters_and_helpers() {
    // monthYear formatting
    let ym_field = ItemSectionField {
        kind: Some("monthYear".into()),
        name: Some("expiry".into()),
        title: Some("Expiry".into()),
        value: Some(json!(202812)),
        ..Default::default()
    };
    assert_eq!(format_section_field_value(&ym_field), "12/2028");

    // Nested address map formatting
    let addr_field = ItemSectionField {
        kind: Some("address".into()),
        value: Some(json!({"city": "London", "country": "UK", "empty": ""})),
        ..Default::default()
    };
    assert_eq!(
        format_section_field_value(&addr_field),
        "{city: London, country: UK}"
    );

    // Date epoch formatting
    let date_field = ItemSectionField {
        kind: Some("date".into()),
        value: Some(json!(1700000000)),
        ..Default::default()
    };
    let formatted_date = format_section_field_value(&date_field);
    assert!(formatted_date.contains("(1700000000)"));

    // Additional value date detection
    let formatted_exp = format_json_value("expires", &json!(1700000000));
    assert!(formatted_exp.contains("(1700000000)"));
    assert_eq!(format_json_value("count", &json!(42)), "42");

    // Internal properties
    assert!(is_internal_overview_property("ps"));
    assert!(!is_internal_overview_property("title"));
    assert!(is_internal_detail_property("htmlForm"));
    assert!(!is_internal_detail_property("notesPlain"));

    // JSONP extraction & category lookup
    assert_eq!(extract_json_object("ld({\"a\":1});"), Some("{\"a\":1}"));
    assert_eq!(extract_json_object("no braces"), None);
    assert_eq!(category_name("001"), "Login");
    assert_eq!(category_name("106"), "Passport");
    assert_eq!(category_name("999"), "999");
}

#[test]
fn test_settings_persistence_permissions_and_no_passwords_stored() {
    let dir = TempDir::new().unwrap();
    let settings_file = dir.path().join("1PasswordViewer").join("settings.json");

    // Missing file returns default
    let mut settings = AppSettings::load_from_path(&settings_file).unwrap();
    assert!(settings.vaults.is_empty());
    assert_eq!(settings.clipboard_clear_seconds, 30);

    // Create a synthetic vault so suggest_vault_name picks up profileName
    let fixture = create_synthetic_vault();
    assert_eq!(
        suggest_vault_name(&fixture.vault_path),
        "Personal Test Vault"
    );

    let canonical = settings.add_or_update_vault(&fixture.vault_path, None);
    assert_eq!(settings.vaults.len(), 1);
    assert_eq!(settings.last_vault_path.as_deref(), Some(canonical.as_str()));

    // Adding the same vault again deduplicates
    settings.add_or_update_vault(&fixture.vault_path, None);
    assert_eq!(settings.vaults.len(), 1);

    // Mark opened sets last_opened
    settings.mark_vault_opened(&fixture.vault_path);
    assert!(settings.vaults[0].last_opened.is_some());

    // Rename & save
    settings.rename_vault(&canonical, "My Renamed Vault");
    settings.save_to_path(&settings_file).unwrap();

    // Verify Unix file permissions (0600 on file, 0700 on dir)
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let file_mode = fs::metadata(&settings_file).unwrap().permissions().mode() & 0o777;
        let dir_mode = fs::metadata(settings_file.parent().unwrap())
            .unwrap()
            .permissions()
            .mode()
            & 0o777;
        assert_eq!(file_mode, 0o600);
        assert_eq!(dir_mode, 0o700);
    }

    // Security invariant: raw JSON must NEVER contain password or masterKey fields
    let raw_json = fs::read_to_string(&settings_file).unwrap();
    assert!(!raw_json.to_lowercase().contains("password"));
    assert!(!raw_json.contains("masterKey"));
    assert!(!raw_json.contains("overviewKey"));

    // Reload and verify round-trip
    let mut reloaded = AppSettings::load_from_path(&settings_file).unwrap();
    assert_eq!(reloaded, settings);
    assert_eq!(reloaded.vaults[0].name, "My Renamed Vault");

    // Remove vault clears last_vault_path
    reloaded.remove_vault(&canonical);
    assert!(reloaded.vaults.is_empty());
    assert_eq!(reloaded.last_vault_path, None);

    // Invalid dir rejected by validate_vault_dir
    assert!(matches!(
        validate_vault_dir(Path::new("/nonexistent/vault.opvault")),
        Err(VaultError::ProfileNotFound(_))
    ));
}

#[test]
fn test_decrypted_item_zeroize_clears_sensitive_fields() {
    let fixture = create_synthetic_vault();
    let mut vault = open_and_decrypt_vault(&fixture.vault_path, &fixture.password).unwrap();

    let gh = vault
        .items
        .iter_mut()
        .find(|i| i.uuid == "UUID_GITHUB")
        .unwrap();
    assert!(gh.searchable_haystack.contains("horsebattery"));
    assert!(gh.raw_details_json.is_some());

    gh.zeroize_secrets();
    assert!(gh.searchable_haystack.is_empty());
    assert!(gh.raw_overview_json.is_empty());
    assert_eq!(gh.raw_details_json.as_deref(), Some(""));
    let details = gh.details.as_ref().unwrap();
    assert_eq!(details.notes_plain.as_deref(), Some(""));
    for f in details.fields.as_ref().unwrap() {
        assert_eq!(f.value.as_deref(), Some(""));
    }
}

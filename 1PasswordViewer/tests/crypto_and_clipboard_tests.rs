use aes::cipher::{block_padding::NoPadding, BlockEncryptMut, KeyIvInit};
use base64::{engine::general_purpose::STANDARD as BASE64, Engine};
use hmac::{Hmac, Mac};
use onepassword_viewer::crypto::{
    decrypt_item_details, decrypt_opdata, derive_keys, unlock_vault_keys, CryptoError,
    OP_DATA_MAGIC,
};
use onepassword_viewer::ui::platform::{ClipboardBackend, ClipboardManager, SecretFingerprint};
use sha2::{Digest, Sha256, Sha512};
use std::cell::RefCell;
use std::rc::Rc;

type Aes256CbcEnc = cbc::Encryptor<aes::Aes256>;
type HmacSha256 = Hmac<Sha256>;

const TEST_ITERATIONS: u32 = 1000;

fn random_bytes<const N: usize>() -> [u8; N] {
    let mut buf = [0u8; N];
    getrandom::fill(&mut buf).expect("OS CSPRNG should succeed");
    buf
}

fn random_password() -> String {
    hex::encode(random_bytes::<16>())
}

fn random_salt_b64() -> String {
    BASE64.encode(random_bytes::<16>())
}

fn encrypt_opdata(plaintext: &[u8], derived_key: &[u8; 64]) -> Vec<u8> {
    let enc_key = &derived_key[0..32];
    let mac_key = &derived_key[32..64];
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
    let ciphertext = encryptor
        .encrypt_padded_mut::<NoPadding>(&mut padded, padded_len)
        .unwrap()
        .to_vec();

    let mut out = Vec::with_capacity(8 + 8 + 16 + ciphertext.len() + 32);
    out.extend_from_slice(OP_DATA_MAGIC);
    out.extend_from_slice(&(plaintext.len() as u64).to_le_bytes());
    out.extend_from_slice(&iv);
    out.extend_from_slice(&ciphertext);

    let mut mac = HmacSha256::new_from_slice(mac_key).unwrap();
    mac.update(&out);
    let tag = mac.finalize().into_bytes();
    out.extend_from_slice(&tag);
    out
}

fn encrypt_item_key(item_key: &[u8; 64], vault_master_key: &[u8; 64]) -> Vec<u8> {
    let enc_key = &vault_master_key[0..32];
    let mac_key = &vault_master_key[32..64];
    let iv = random_bytes::<16>();

    let mut buf = item_key.to_vec();
    let buf_len = buf.len();
    let encryptor = Aes256CbcEnc::new_from_slices(enc_key, &iv).unwrap();
    let ciphertext = encryptor
        .encrypt_padded_mut::<NoPadding>(&mut buf, buf_len)
        .unwrap()
        .to_vec();

    let mut out = Vec::with_capacity(16 + ciphertext.len() + 32);
    out.extend_from_slice(&iv);
    out.extend_from_slice(&ciphertext);

    let mut mac = HmacSha256::new_from_slice(mac_key).unwrap();
    mac.update(&out);
    let tag = mac.finalize().into_bytes();
    out.extend_from_slice(&tag);
    out
}

// =========================================================================
// OpVault Cryptography Tests (with runtime-generated random test vectors)
// =========================================================================

#[test]
fn test_derive_keys_consistency_and_sensitivity() {
    let pw = random_password();
    let other_pw = random_password();
    let salt_b64 = random_salt_b64();

    let k1 = derive_keys(&pw, &salt_b64, TEST_ITERATIONS).unwrap();
    let k2 = derive_keys(&pw, &salt_b64, TEST_ITERATIONS).unwrap();
    assert_eq!(*k1, *k2);

    let k_wrong = derive_keys(&other_pw, &salt_b64, TEST_ITERATIONS).unwrap();
    assert_ne!(*k1, *k_wrong);

    // Non-ASCII UTF-8 password derives deterministically and differs from ASCII
    let utf8_pw = format!("{pw}-{}", char::from_u32(0x1F510).unwrap());
    let k_utf8_a = derive_keys(&utf8_pw, &salt_b64, TEST_ITERATIONS).unwrap();
    let k_utf8_b = derive_keys(&utf8_pw, &salt_b64, TEST_ITERATIONS).unwrap();
    assert_eq!(*k_utf8_a, *k_utf8_b);
    assert_ne!(*k1, *k_utf8_a);
}

#[test]
fn test_derive_keys_validation_errors() {
    let pw = random_password();
    let salt_b64 = random_salt_b64();

    assert_eq!(
        derive_keys(&pw, &salt_b64, 0).unwrap_err(),
        CryptoError::InvalidIterations
    );
    assert!(matches!(
        derive_keys(&pw, "!!!not-base64!!!", 100),
        Err(CryptoError::InvalidBase64(_))
    ));
}

#[test]
fn test_opdata01_roundtrip_various_lengths() {
    let key = derive_keys(&random_password(), &random_salt_b64(), TEST_ITERATIONS).unwrap();

    for msg in [
        "",
        "a",
        "Secret Message",
        "0123456789abcdef", // exact 16-byte block
        "A much longer multi-block UTF-8 secret message with unicode: £€¥🔑",
    ] {
        let blob = encrypt_opdata(msg.as_bytes(), &key);
        let decrypted = decrypt_opdata(&blob, &*key).unwrap();
        assert_eq!(String::from_utf8(decrypted).unwrap(), msg);
    }
}

#[test]
fn test_opdata01_error_conditions() {
    let key = random_bytes::<64>();

    // Too short
    assert!(matches!(
        decrypt_opdata(&[0u8; 32], &key),
        Err(CryptoError::DataTooShort { .. })
    ));

    // Key too short
    let valid = encrypt_opdata(b"hello", &key);
    assert!(matches!(
        decrypt_opdata(&valid, &[0u8; 32]),
        Err(CryptoError::InvalidKeyLength { .. })
    ));

    // Invalid magic
    let mut bad_magic = valid.clone();
    bad_magic[0..8].copy_from_slice(b"invalid!");
    assert!(matches!(
        decrypt_opdata(&bad_magic, &key),
        Err(CryptoError::InvalidMagic(_))
    ));

    // Tampered ciphertext -> HMAC mismatch
    let mut tampered_ct = valid.clone();
    tampered_ct[33] ^= 0xFF;
    assert_eq!(
        decrypt_opdata(&tampered_ct, &key).unwrap_err(),
        CryptoError::HmacMismatch("decrypt_opdata")
    );

    // Tampered HMAC -> HMAC mismatch
    let mut tampered_mac = valid.clone();
    let last = tampered_mac.len() - 1;
    tampered_mac[last] ^= 0x01;
    assert_eq!(
        decrypt_opdata(&tampered_mac, &key).unwrap_err(),
        CryptoError::HmacMismatch("decrypt_opdata")
    );
}

#[test]
fn test_unlock_vault_keys_success_and_wrong_password() {
    let pw = random_password();
    let wrong_pw = random_password();
    let salt_b64 = random_salt_b64();

    let unlock_key = derive_keys(&pw, &salt_b64, TEST_ITERATIONS).unwrap();
    let raw_master = random_bytes::<64>();
    let raw_overview = random_bytes::<64>();

    let enc_master = BASE64.encode(encrypt_opdata(&raw_master, &unlock_key));
    let enc_overview = BASE64.encode(encrypt_opdata(&raw_overview, &unlock_key));

    let keys = unlock_vault_keys(&pw, &salt_b64, TEST_ITERATIONS, &enc_master, &enc_overview)
        .unwrap();

    let expected_master: [u8; 64] = Sha512::digest(raw_master).into();
    let expected_overview: [u8; 64] = Sha512::digest(raw_overview).into();
    assert_eq!(keys.master_key, expected_master);
    assert_eq!(keys.overview_key, expected_overview);

    // Wrong password fails HMAC
    let err = unlock_vault_keys(
        &wrong_pw,
        &salt_b64,
        TEST_ITERATIONS,
        &enc_master,
        &enc_overview,
    );
    assert!(matches!(err, Err(CryptoError::HmacMismatch(_))));
}

#[test]
fn test_decrypt_item_details_variants_and_tamper() {
    let vault_master_key =
        *derive_keys(&random_password(), &random_salt_b64(), TEST_ITERATIONS).unwrap();
    let item_key = random_bytes::<64>();

    let samples = [
        r#"{"fields":[{"name":"username","value":"testuser"},{"name":"password","value":"sample-pass-value"}]}"#,
        r#"{"fields":[{"name":"cardholder","value":"Test User"},{"name":"ccnum","value":"1234-5678-9012-3456"}]}"#,
        r#"{"notesPlain":"This is a very secret note."}"#,
        r#"{"fields":[{"name":"username","value":"testuser"}],"sections":[{"title":"Extra","fields":[{"t":"Pin","v":"1234"}]}],"notesPlain":"Notes"}"#,
    ];

    for json in samples {
        let k_blob = encrypt_item_key(&item_key, &vault_master_key);
        let d_blob = encrypt_opdata(json.as_bytes(), &item_key);
        let decrypted = decrypt_item_details(&k_blob, &d_blob, &vault_master_key).unwrap();
        assert_eq!(decrypted, json);

        // Tampering with k fails
        let mut bad_k = k_blob.clone();
        bad_k[20] ^= 0x55;
        assert!(matches!(
            decrypt_item_details(&bad_k, &d_blob, &vault_master_key),
            Err(CryptoError::HmacMismatch(_))
        ));

        // Tampering with d fails
        let mut bad_d = d_blob.clone();
        bad_d[35] ^= 0x55;
        assert!(matches!(
            decrypt_item_details(&k_blob, &bad_d, &vault_master_key),
            Err(CryptoError::HmacMismatch(_))
        ));
    }
}

// =========================================================================
// Clipboard Secret Fingerprint & Auto-Clear Regression Tests (Alert #20)
// =========================================================================

struct MockClipboard {
    contents: Rc<RefCell<String>>,
}

impl MockClipboard {
    fn new() -> (Self, Rc<RefCell<String>>) {
        let state = Rc::new(RefCell::new(String::new()));
        (
            Self {
                contents: Rc::clone(&state),
            },
            state,
        )
    }
}

impl ClipboardBackend for MockClipboard {
    fn get_text(&mut self) -> Result<String, String> {
        Ok(self.contents.borrow().clone())
    }

    fn set_text(&mut self, text: String) -> Result<(), String> {
        *self.contents.borrow_mut() = text;
        Ok(())
    }
}

#[test]
fn test_secret_fingerprint_matches_and_rejects_mismatch() {
    let secret = random_password();
    let other = random_password();

    let fp1 = SecretFingerprint::from_secret(&secret).unwrap();
    let fp2 = SecretFingerprint::from_secret(&secret).unwrap();

    assert!(fp1.matches(&secret));
    assert!(fp2.matches(&secret));
    assert!(!fp1.matches(&other));
    assert!(!fp1.matches(""));

    // UTF-8 secret works cleanly
    let utf8_secret = format!("{secret}-{}", char::from_u32(0x1F510).unwrap());
    let fp_utf8 = SecretFingerprint::from_secret(&utf8_secret).unwrap();
    assert!(fp_utf8.matches(&utf8_secret));
    assert!(!fp_utf8.matches(&secret));
}

#[test]
fn test_clipboard_copy_secret_and_clear_if_matching() {
    let (mock, state) = MockClipboard::new();
    let mut manager = ClipboardManager::with_backend(Box::new(mock));
    let secret = random_password();

    manager.copy_secret("Password", &secret, 30);
    assert_eq!(*state.borrow(), secret);
    assert!(manager.remaining_clear_seconds().is_some());
    assert!(manager
        .recent_status()
        .unwrap()
        .contains("Copied Password"));

    // Explicit clear wipes clipboard because contents still match the secret fingerprint
    manager.clear_secret_if_matching();
    assert!(state.borrow().is_empty());
    assert!(manager.remaining_clear_seconds().is_none());
    assert_eq!(manager.recent_status(), Some("Clipboard cleared"));
}

#[test]
fn test_clipboard_does_not_wipe_if_user_copied_something_else() {
    let (mock, state) = MockClipboard::new();
    let mut manager = ClipboardManager::with_backend(Box::new(mock));
    let secret = random_password();

    manager.copy_secret("Password", &secret, 30);
    assert_eq!(*state.borrow(), secret);

    // Simulate user copying unrelated text in another app
    *state.borrow_mut() = "unrelated-clipboard-text".to_string();

    // Clearing checks fingerprint, sees mismatch, and leaves user's new clipboard intact
    manager.clear_secret_if_matching();
    assert_eq!(*state.borrow(), "unrelated-clipboard-text");
    assert!(manager.remaining_clear_seconds().is_none());
}

#[test]
fn test_clipboard_copy_plain_cancels_secret_timer() {
    let (mock, state) = MockClipboard::new();
    let mut manager = ClipboardManager::with_backend(Box::new(mock));
    let secret = random_password();

    manager.copy_secret("Password", &secret, 30);
    assert!(manager.remaining_clear_seconds().is_some());

    manager.copy_plain("URL", "https://example.com");
    assert_eq!(*state.borrow(), "https://example.com");
    assert!(manager.remaining_clear_seconds().is_none());

    // clear_secret_if_matching is a no-op after plain copy
    manager.clear_secret_if_matching();
    assert_eq!(*state.borrow(), "https://example.com");
}

#[test]
fn test_clipboard_drop_clears_active_secret() {
    let (mock, state) = MockClipboard::new();
    let secret = random_password();

    {
        let mut manager = ClipboardManager::with_backend(Box::new(mock));
        manager.copy_secret("Password", &secret, 30);
        assert_eq!(*state.borrow(), secret);
    } // Drop runs here

    assert!(
        state.borrow().is_empty(),
        "Dropping ClipboardManager must clear an active secret from the clipboard"
    );
}

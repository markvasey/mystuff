use aes::cipher::{block_padding::NoPadding, BlockDecryptMut, KeyIvInit};
use base64::{engine::general_purpose::STANDARD as BASE64, Engine};
use hmac::{Hmac, Mac};
use pbkdf2::pbkdf2_hmac;
use sha2::{Digest, Sha256, Sha512};
use std::fmt;
use zeroize::{Zeroize, ZeroizeOnDrop, Zeroizing};

type Aes256CbcDec = cbc::Decryptor<aes::Aes256>;
type HmacSha256 = Hmac<Sha256>;

pub const OP_DATA_MAGIC: &[u8; 8] = b"opdata01";

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CryptoError {
    InvalidBase64(String),
    InvalidIterations,
    DataTooShort { context: &'static str, actual: usize, minimum: usize },
    InvalidMagic(Vec<u8>),
    InvalidCiphertextLength(usize),
    HmacMismatch(&'static str),
    DecryptionFailed(&'static str),
    InvalidPlaintextLength { claimed: u64, available: usize },
    InvalidKeyLength { context: &'static str, actual: usize, minimum: usize },
    InvalidUtf8(String),
}

impl fmt::Display for CryptoError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            CryptoError::InvalidBase64(e) => write!(f, "Invalid Base64 encoding: {e}"),
            CryptoError::InvalidIterations => write!(f, "PBKDF2 iterations must be greater than 0"),
            CryptoError::DataTooShort { context, actual, minimum } => {
                write!(f, "{context}: data too short ({actual} bytes, need at least {minimum})")
            }
            CryptoError::InvalidMagic(m) => write!(f, "Invalid opdata01 magic header: {:02x?}", m),
            CryptoError::InvalidCiphertextLength(n) => {
                write!(f, "Ciphertext length ({n}) is not a valid multiple of 16 bytes")
            }
            CryptoError::HmacMismatch(ctx) => {
                write!(f, "{ctx}: HMAC verification failed (wrong password or corrupted data)")
            }
            CryptoError::DecryptionFailed(ctx) => write!(f, "{ctx}: AES-256-CBC decryption failed"),
            CryptoError::InvalidPlaintextLength { claimed, available } => write!(
                f,
                "Plaintext length in header ({claimed}) exceeds decrypted buffer ({available})"
            ),
            CryptoError::InvalidKeyLength { context, actual, minimum } => {
                write!(f, "{context}: key too short ({actual} bytes, need at least {minimum})")
            }
            CryptoError::InvalidUtf8(e) => write!(f, "Decrypted data is not valid UTF-8: {e}"),
        }
    }
}

impl std::error::Error for CryptoError {}

/// Holds the derived 64-byte vault keys and wipes them deterministically on drop.
#[derive(Zeroize, ZeroizeOnDrop)]
pub struct VaultKeys {
    pub master_key: [u8; 64],
    pub overview_key: [u8; 64],
}

/// Derives the 64-byte Master Unlock Key from the master password and salt using PBKDF2-HMAC-SHA512.
pub fn derive_keys(
    password: &str,
    salt_base64: &str,
    iterations: u32,
) -> Result<Zeroizing<[u8; 64]>, CryptoError> {
    if iterations == 0 {
        return Err(CryptoError::InvalidIterations);
    }
    let salt = BASE64
        .decode(salt_base64.trim())
        .map_err(|e| CryptoError::InvalidBase64(e.to_string()))?;

    let mut derived = Zeroizing::new([0u8; 64]);
    pbkdf2_hmac::<Sha512>(password.as_bytes(), &salt, iterations, &mut *derived);
    Ok(derived)
}

/// Decrypts an `opdata01` container using a 64-byte key (first 32B AES-256-CBC, last 32B HMAC-SHA256).
///
/// Layout: `[magic:8 "opdata01"][plain_len:8 LE][iv:16][ciphertext:N*16][hmac:32]`
/// Plaintext occupies the trailing `plain_len` bytes of the decrypted buffer.
pub fn decrypt_opdata(data: &[u8], derived_key: &[u8]) -> Result<Vec<u8>, CryptoError> {
    if derived_key.len() < 64 {
        return Err(CryptoError::InvalidKeyLength {
            context: "decrypt_opdata",
            actual: derived_key.len(),
            minimum: 64,
        });
    }
    if data.len() < 64 {
        return Err(CryptoError::DataTooShort {
            context: "decrypt_opdata",
            actual: data.len(),
            minimum: 64,
        });
    }

    let enc_key = &derived_key[0..32];
    let mac_key = &derived_key[32..64];

    if &data[0..8] != OP_DATA_MAGIC {
        return Err(CryptoError::InvalidMagic(data[0..8].to_vec()));
    }

    let plain_len = u64::from_le_bytes(data[8..16].try_into().unwrap());
    let iv = &data[16..32];

    let hmac_offset = data.len() - 32;
    let ciphertext = &data[32..hmac_offset];
    let expected_mac = &data[hmac_offset..];

    if ciphertext.is_empty() || !ciphertext.len().is_multiple_of(16) {
        return Err(CryptoError::InvalidCiphertextLength(ciphertext.len()));
    }

    // 1. Constant-time HMAC-SHA256 verification over header + IV + ciphertext
    let mut mac =
        HmacSha256::new_from_slice(mac_key).map_err(|_| CryptoError::HmacMismatch("decrypt_opdata"))?;
    mac.update(&data[0..hmac_offset]);
    mac.verify_slice(expected_mac)
        .map_err(|_| CryptoError::HmacMismatch("decrypt_opdata"))?;

    // 2. AES-256-CBC decrypt (NoPadding; opdata01 prepends random padding)
    let mut buf = Zeroizing::new(ciphertext.to_vec());
    let decryptor = Aes256CbcDec::new_from_slices(enc_key, iv)
        .map_err(|_| CryptoError::DecryptionFailed("decrypt_opdata"))?;
    let decrypted = decryptor
        .decrypt_padded_mut::<NoPadding>(&mut buf)
        .map_err(|_| CryptoError::DecryptionFailed("decrypt_opdata"))?;

    if plain_len > decrypted.len() as u64 {
        return Err(CryptoError::InvalidPlaintextLength {
            claimed: plain_len,
            available: decrypted.len(),
        });
    }

    let start = decrypted.len() - (plain_len as usize);
    Ok(decrypted[start..].to_vec())
}

/// Unlocks the Vault Master Key and Vault Overview Key from `profile.js` fields.
pub fn unlock_vault_keys(
    password: &str,
    salt_base64: &str,
    iterations: u32,
    encrypted_master_key_b64: &str,
    encrypted_overview_key_b64: &str,
) -> Result<VaultKeys, CryptoError> {
    let master_unlock_key = derive_keys(password, salt_base64, iterations)?;

    let master_key_blob = BASE64
        .decode(encrypted_master_key_b64.trim())
        .map_err(|e| CryptoError::InvalidBase64(e.to_string()))?;
    let overview_key_blob = BASE64
        .decode(encrypted_overview_key_b64.trim())
        .map_err(|e| CryptoError::InvalidBase64(e.to_string()))?;

    let raw_master = Zeroizing::new(decrypt_opdata(&master_key_blob, &master_unlock_key[..])?);
    let raw_overview = Zeroizing::new(decrypt_opdata(&overview_key_blob, &master_unlock_key[..])?);

    let master_hash = Sha512::digest(&*raw_master);
    let overview_hash = Sha512::digest(&*raw_overview);

    let mut master_key = [0u8; 64];
    let mut overview_key = [0u8; 64];
    master_key.copy_from_slice(&master_hash);
    overview_key.copy_from_slice(&overview_hash);

    Ok(VaultKeys {
        master_key,
        overview_key,
    })
}

/// Decrypts an item's per-item key (`k` field) with the Vault Master Key, then decrypts `d` (`opdata01`).
///
/// `item_key_data` layout: `[iv:16][ciphertext:N*16][hmac:32]`
pub fn decrypt_item_details(
    item_key_data: &[u8],
    detail_data: &[u8],
    vault_master_key: &[u8; 64],
) -> Result<String, CryptoError> {
    if item_key_data.len() < 48 {
        return Err(CryptoError::DataTooShort {
            context: "decrypt_item_details",
            actual: item_key_data.len(),
            minimum: 48,
        });
    }

    let vault_enc_key = &vault_master_key[0..32];
    let vault_mac_key = &vault_master_key[32..64];

    let hmac_offset = item_key_data.len() - 32;
    let iv = &item_key_data[0..16];
    let ciphertext = &item_key_data[16..hmac_offset];
    let stored_mac = &item_key_data[hmac_offset..];

    if ciphertext.is_empty() || !ciphertext.len().is_multiple_of(16) {
        return Err(CryptoError::InvalidCiphertextLength(ciphertext.len()));
    }

    // 1. Verify HMAC-SHA256 over IV + ciphertext
    let mut mac = HmacSha256::new_from_slice(vault_mac_key)
        .map_err(|_| CryptoError::HmacMismatch("decrypt_item_details"))?;
    mac.update(&item_key_data[0..hmac_offset]);
    mac.verify_slice(stored_mac)
        .map_err(|_| CryptoError::HmacMismatch("decrypt_item_details"))?;

    // 2. Decrypt per-item key with vault_enc_key
    let mut buf = Zeroizing::new(ciphertext.to_vec());
    let decryptor = Aes256CbcDec::new_from_slices(vault_enc_key, iv)
        .map_err(|_| CryptoError::DecryptionFailed("decrypt_item_details"))?;
    let item_key = decryptor
        .decrypt_padded_mut::<NoPadding>(&mut buf)
        .map_err(|_| CryptoError::DecryptionFailed("decrypt_item_details"))?;

    if item_key.len() < 64 {
        return Err(CryptoError::InvalidKeyLength {
            context: "decrypt_item_details(item_key)",
            actual: item_key.len(),
            minimum: 64,
        });
    }

    // 3. Decrypt detail `opdata01` blob using the per-item 64-byte key
    let plaintext = Zeroizing::new(decrypt_opdata(detail_data, item_key)?);
    String::from_utf8(plaintext.to_vec()).map_err(|e| CryptoError::InvalidUtf8(e.to_string()))
}

/// Test-only helper to construct valid `opdata01` and `k` blobs for round-trip & vault fixture tests.
#[cfg(test)]
pub mod test_crypto {
    use super::*;
    use aes::cipher::BlockEncryptMut;

    type Aes256CbcEnc = cbc::Encryptor<aes::Aes256>;

    pub fn encrypt_opdata(plaintext: &[u8], derived_key: &[u8; 64], iv: &[u8; 16]) -> Vec<u8> {
        let enc_key = &derived_key[0..32];
        let mac_key = &derived_key[32..64];

        // Pad at the front to a multiple of 16 bytes (at least 16 bytes when empty)
        let rem = plaintext.len() % 16;
        let pad_len = if plaintext.is_empty() || rem == 0 {
            16
        } else {
            16 - rem
        };

        let mut padded = vec![0xAAu8; pad_len];
        padded.extend_from_slice(plaintext);

        let padded_len = padded.len();
        let encryptor = Aes256CbcEnc::new_from_slices(enc_key, iv).unwrap();
        let ciphertext = encryptor
            .encrypt_padded_mut::<NoPadding>(&mut padded, padded_len)
            .unwrap()
            .to_vec();

        let mut out = Vec::with_capacity(8 + 8 + 16 + ciphertext.len() + 32);
        out.extend_from_slice(OP_DATA_MAGIC);
        out.extend_from_slice(&(plaintext.len() as u64).to_le_bytes());
        out.extend_from_slice(iv);
        out.extend_from_slice(&ciphertext);

        let mut mac = HmacSha256::new_from_slice(mac_key).unwrap();
        mac.update(&out);
        let tag = mac.finalize().into_bytes();
        out.extend_from_slice(&tag);
        out
    }

    pub fn encrypt_item_key(
        item_key: &[u8; 64],
        vault_master_key: &[u8; 64],
        iv: &[u8; 16],
    ) -> Vec<u8> {
        let enc_key = &vault_master_key[0..32];
        let mac_key = &vault_master_key[32..64];

        let mut buf = item_key.to_vec();
        let buf_len = buf.len();
        let encryptor = Aes256CbcEnc::new_from_slices(enc_key, iv).unwrap();
        let ciphertext = encryptor
            .encrypt_padded_mut::<NoPadding>(&mut buf, buf_len)
            .unwrap()
            .to_vec();

        let mut out = Vec::with_capacity(16 + ciphertext.len() + 32);
        out.extend_from_slice(iv);
        out.extend_from_slice(&ciphertext);

        let mut mac = HmacSha256::new_from_slice(mac_key).unwrap();
        mac.update(&out);
        let tag = mac.finalize().into_bytes();
        out.extend_from_slice(&tag);
        out
    }
}

#[cfg(test)]
mod tests {
    use super::test_crypto::{encrypt_item_key, encrypt_opdata};
    use super::*;

    const TEST_PASSWORD: &str = "test-password";
    const TEST_SALT_B64: &str = "YmFzZTY0LXNhbHQ="; // "base64-salt"
    const TEST_ITERATIONS: u32 = 1000;

    #[test]
    fn test_derive_keys_consistency_and_sensitivity() {
        let k1 = derive_keys(TEST_PASSWORD, TEST_SALT_B64, TEST_ITERATIONS).unwrap();
        let k2 = derive_keys(TEST_PASSWORD, TEST_SALT_B64, TEST_ITERATIONS).unwrap();
        assert_eq!(*k1, *k2);

        let k_wrong = derive_keys("wrong-password", TEST_SALT_B64, TEST_ITERATIONS).unwrap();
        assert_ne!(*k1, *k_wrong);

        // Non-ASCII UTF-8 password works deterministically
        let k_utf8 = derive_keys("pässwörd-🔐", TEST_SALT_B64, TEST_ITERATIONS).unwrap();
        assert_ne!(*k1, *k_utf8);
    }

    #[test]
    fn test_derive_keys_validation_errors() {
        assert_eq!(
            derive_keys(TEST_PASSWORD, TEST_SALT_B64, 0).unwrap_err(),
            CryptoError::InvalidIterations
        );
        assert!(matches!(
            derive_keys(TEST_PASSWORD, "!!!not-base64!!!", 100),
            Err(CryptoError::InvalidBase64(_))
        ));
    }

    #[test]
    fn test_opdata01_roundtrip_various_lengths() {
        let key = derive_keys(TEST_PASSWORD, TEST_SALT_B64, TEST_ITERATIONS).unwrap();
        let iv = [0x01u8; 16];

        for msg in [
            "",
            "a",
            "Secret Message",
            "0123456789abcdef", // exact 16-byte block
            "A much longer multi-block UTF-8 secret message with unicode: £€¥🔑",
        ] {
            let blob = encrypt_opdata(msg.as_bytes(), &key, &iv);
            let decrypted = decrypt_opdata(&blob, &*key).unwrap();
            assert_eq!(String::from_utf8(decrypted).unwrap(), msg);
        }
    }

    #[test]
    fn test_opdata01_error_conditions() {
        let key = [0x42u8; 64];
        let iv = [0x02u8; 16];

        // Too short
        assert!(matches!(
            decrypt_opdata(&[0u8; 32], &key),
            Err(CryptoError::DataTooShort { .. })
        ));

        // Key too short
        let valid = encrypt_opdata(b"hello", &key, &iv);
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
        let unlock_key = derive_keys(TEST_PASSWORD, TEST_SALT_B64, TEST_ITERATIONS).unwrap();
        let raw_master = [0x11u8; 64];
        let raw_overview = [0x22u8; 64];

        let enc_master = BASE64.encode(encrypt_opdata(&raw_master, &unlock_key, &[0x03u8; 16]));
        let enc_overview = BASE64.encode(encrypt_opdata(&raw_overview, &unlock_key, &[0x04u8; 16]));

        let keys = unlock_vault_keys(
            TEST_PASSWORD,
            TEST_SALT_B64,
            TEST_ITERATIONS,
            &enc_master,
            &enc_overview,
        )
        .unwrap();

        let expected_master: [u8; 64] = Sha512::digest(raw_master).into();
        let expected_overview: [u8; 64] = Sha512::digest(raw_overview).into();
        assert_eq!(keys.master_key, expected_master);
        assert_eq!(keys.overview_key, expected_overview);

        // Wrong password fails HMAC
        let err = unlock_vault_keys(
            "wrong-password",
            TEST_SALT_B64,
            TEST_ITERATIONS,
            &enc_master,
            &enc_overview,
        );
        assert!(matches!(err, Err(CryptoError::HmacMismatch(_))));
    }

    #[test]
    fn test_decrypt_item_details_variants_and_tamper() {
        let vault_master_key = *derive_keys(TEST_PASSWORD, TEST_SALT_B64, TEST_ITERATIONS).unwrap();
        let mut item_key = [0u8; 64];
        for (i, b) in item_key.iter_mut().enumerate() {
            *b = i as u8;
        }

        let samples = [
            r#"{"fields":[{"name":"username","value":"markvasey"},{"name":"password","value":"correct-horse-battery-staple"}]}"#,
            r#"{"fields":[{"name":"cardholder","value":"Mark Vasey"},{"name":"ccnum","value":"1234-5678-9012-3456"}]}"#,
            r#"{"notesPlain":"This is a very secret note."}"#,
            r#"{"fields":[{"name":"username","value":"mark"}],"sections":[{"title":"Extra","fields":[{"t":"Pin","v":"1234"}]}],"notesPlain":"Notes"}"#,
        ];

        for json in samples {
            let k_blob = encrypt_item_key(&item_key, &vault_master_key, &[0xAAu8; 16]);
            let d_blob = encrypt_opdata(json.as_bytes(), &item_key, &[0xBBu8; 16]);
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
}

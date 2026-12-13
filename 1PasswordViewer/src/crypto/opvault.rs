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

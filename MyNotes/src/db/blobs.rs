use sha2::{Digest, Sha256};
use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};

/// Content-addressed, immutable attachment blob store (`blobs/<2-hex>/<sha256>`).
#[derive(Debug, Clone)]
pub struct BlobStore {
    root: PathBuf,
}

impl BlobStore {
    pub fn open(root: impl AsRef<Path>) -> Result<Self, String> {
        let root = root.as_ref().to_path_buf();
        fs::create_dir_all(&root)
            .map_err(|e| format!("Failed to create blob store dir {}: {e}", root.display()))?;
        Ok(Self { root })
    }

    pub fn root(&self) -> &Path {
        &self.root
    }

    /// Validates that a hash is a strict 64-char lowercase hex SHA-256 digest
    /// (prevents path traversal via crafted attachment hashes).
    pub fn validate_sha256(sha256: &str) -> Result<(), String> {
        if sha256.len() != 64
            || !sha256
                .bytes()
                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
        {
            return Err(format!("Invalid SHA-256 blob identifier: {sha256:?}"));
        }
        Ok(())
    }

    pub fn blob_path(&self, sha256: &str) -> Result<PathBuf, String> {
        Self::validate_sha256(sha256)?;
        Ok(self.root.join(&sha256[..2]).join(sha256))
    }

    /// Computes SHA-256 of `data`, writes it atomically if not already present,
    /// and returns the lowercase hex SHA-256 digest.
    pub fn put_bytes(&self, data: &[u8]) -> Result<String, String> {
        let mut hasher = Sha256::new();
        hasher.update(data);
        let sha256 = hex_lower(&hasher.finalize());
        let dest = self.blob_path(&sha256)?;
        if dest.exists() {
            return Ok(sha256);
        }

        if let Some(parent) = dest.parent() {
            fs::create_dir_all(parent)
                .map_err(|e| format!("Failed to create blob shard dir {}: {e}", parent.display()))?;
        }

        let tmp_name = format!(".{sha256}.{}.tmp", uuid::Uuid::new_v4());
        let tmp_path = dest.with_file_name(tmp_name);
        {
            let mut f = fs::File::create(&tmp_path)
                .map_err(|e| format!("Failed to create temp blob {}: {e}", tmp_path.display()))?;
            f.write_all(data)
                .map_err(|e| format!("Failed to write temp blob {}: {e}", tmp_path.display()))?;
            f.sync_all()
                .map_err(|e| format!("Failed to sync temp blob {}: {e}", tmp_path.display()))?;
        }
        fs::rename(&tmp_path, &dest)
            .map_err(|e| format!("Failed to commit blob {}: {e}", dest.display()))?;
        Ok(sha256)
    }

    pub fn get_bytes(&self, sha256: &str) -> Result<Vec<u8>, String> {
        let path = self.blob_path(sha256)?;
        fs::read(&path).map_err(|e| format!("Failed to read blob {sha256}: {e}"))
    }

    pub fn exists(&self, sha256: &str) -> bool {
        self.blob_path(sha256).map(|p| p.exists()).unwrap_or(false)
    }
}

pub fn hex_lower(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0x0f) as usize] as char);
    }
    out
}

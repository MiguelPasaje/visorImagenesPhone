use std::fs;
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use chacha20poly1305::aead::{Aead, KeyInit};
use chacha20poly1305::{ChaCha20Poly1305, Key, Nonce};

use crate::decoder::decode_thumbnail;
use crate::error::PhotoCoreError;
use crate::models::VaultItem;

const MAGIC: &[u8; 4] = b"VRV1";

pub struct VaultStore {
    vault_dir: PathBuf,
}

impl VaultStore {
    pub fn new(vault_dir: &Path) -> Result<Self, PhotoCoreError> {
        fs::create_dir_all(vault_dir)?;
        Ok(Self {
            vault_dir: vault_dir.to_path_buf(),
        })
    }

    pub fn add_item(
        &self,
        key_bytes: &[u8],
        original_name: String,
        mime_type: String,
        raw_bytes: &[u8],
        thumb_rgba_override: Option<(u32, u32, Vec<u8>)>,
    ) -> Result<VaultItem, PhotoCoreError> {
        let cipher = build_cipher(key_bytes)?;
        let now_ms = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis() as i64)
            .unwrap_or(0);

        let mut rand_bytes = [0u8; 8];
        random_bytes(&mut rand_bytes)?;
        let vault_id = format!("{now_ms}_{}", u64::from_le_bytes(rand_bytes));

        let (tw, th, thumb_rgba) = if let Some((w, h, rgba)) = thumb_rgba_override {
            (w, h, rgba)
        } else if let Ok(dec) = decode_thumbnail(raw_bytes, 240) {
            (dec.width, dec.height, dec.rgba_bytes)
        } else {
            (0, 0, Vec::new())
        };

        let meta = VaultItem {
            vault_id: vault_id.clone(),
            original_name,
            mime_type,
            size_bytes: raw_bytes.len() as u64,
            created_ms: now_ms,
            thumb_width: tw,
            thumb_height: th,
            thumb_rgba,
        };

        let meta_plain = bincode::serialize(&meta).map_err(|e| PhotoCoreError::Database {
            detail: format!("Failed to serialize vault metadata: {e}"),
        })?;
        let meta_enc = encrypt_blob(&cipher, &meta_plain)?;
        let data_enc = encrypt_blob(&cipher, raw_bytes)?;

        fs::write(self.meta_path(&vault_id), meta_enc)?;
        fs::write(self.data_path(&vault_id), data_enc)?;
        Ok(meta)
    }

    pub fn list_items(&self, key_bytes: &[u8]) -> Result<Vec<VaultItem>, PhotoCoreError> {
        let cipher = build_cipher(key_bytes)?;
        let mut items = Vec::new();
        for entry in fs::read_dir(&self.vault_dir)?.flatten() {
            let path = entry.path();
            let Some(name) = path.file_name().and_then(|s| s.to_str()) else {
                continue;
            };
            if !name.ends_with(".meta.vlt") {
                continue;
            }
            let Ok(enc) = fs::read(&path) else { continue };
            let Ok(plain) = decrypt_blob(&cipher, &enc) else { continue };
            if let Ok(item) = bincode::deserialize::<VaultItem>(&plain) {
                items.push(item);
            }
        }
        items.sort_by(|a, b| b.created_ms.cmp(&a.created_ms));
        Ok(items)
    }

    pub fn read_item_bytes(&self, key_bytes: &[u8], vault_id: &str) -> Result<Vec<u8>, PhotoCoreError> {
        let cipher = build_cipher(key_bytes)?;
        let enc = fs::read(self.data_path(vault_id))?;
        decrypt_blob(&cipher, &enc)
    }

    pub fn delete_item(&self, vault_id: &str) -> Result<(), PhotoCoreError> {
        let _ = fs::remove_file(self.meta_path(vault_id));
        let _ = fs::remove_file(self.data_path(vault_id));
        Ok(())
    }

    fn meta_path(&self, id: &str) -> PathBuf {
        self.vault_dir.join(format!("{id}.meta.vlt"))
    }

    fn data_path(&self, id: &str) -> PathBuf {
        self.vault_dir.join(format!("{id}.data.vlt"))
    }
}

fn build_cipher(key_bytes: &[u8]) -> Result<ChaCha20Poly1305, PhotoCoreError> {
    if key_bytes.len() != 32 {
        return Err(PhotoCoreError::InvalidArgument {
            detail: "Vault key must be exactly 32 bytes".to_string(),
        });
    }
    let key = Key::from_slice(key_bytes);
    Ok(ChaCha20Poly1305::new(key))
}

fn encrypt_blob(cipher: &ChaCha20Poly1305, plaintext: &[u8]) -> Result<Vec<u8>, PhotoCoreError> {
    let mut nonce_bytes = [0u8; 12];
    random_bytes(&mut nonce_bytes)?;
    let nonce = Nonce::from_slice(&nonce_bytes);
    let ciphertext = cipher
        .encrypt(nonce, plaintext)
        .map_err(|e| PhotoCoreError::Database {
            detail: format!("Encryption failed: {e}"),
        })?;

    let mut out = Vec::with_capacity(4 + 12 + ciphertext.len());
    out.extend_from_slice(MAGIC);
    out.extend_from_slice(&nonce_bytes);
    out.extend_from_slice(&ciphertext);
    Ok(out)
}

fn decrypt_blob(cipher: &ChaCha20Poly1305, blob: &[u8]) -> Result<Vec<u8>, PhotoCoreError> {
    if blob.len() < 16 || &blob[0..4] != MAGIC {
        return Err(PhotoCoreError::Database {
            detail: "Invalid vault blob header".to_string(),
        });
    }
    let nonce = Nonce::from_slice(&blob[4..16]);
    cipher
        .decrypt(nonce, &blob[16..])
        .map_err(|e| PhotoCoreError::Database {
            detail: format!("Decryption failed: {e}"),
        })
}

fn random_bytes(buf: &mut [u8]) -> Result<(), PhotoCoreError> {
    getrandom::fill(buf).map_err(|e| PhotoCoreError::Io {
        detail: format!("RNG failed: {e}"),
    })
}

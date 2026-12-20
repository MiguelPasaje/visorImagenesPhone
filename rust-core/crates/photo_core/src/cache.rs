use std::fs;
use std::num::NonZeroUsize;
use std::path::{Path, PathBuf};
use std::sync::Mutex;

use lru::LruCache;

use crate::error::PhotoCoreError;
use crate::models::DecodedImage;

const RAM_THUMB_CAPACITY: usize = 512;
const RAM_VIEWER_CAPACITY: usize = 7;

pub struct MediaCache {
    thumbs_dir: PathBuf,
    ram_thumbs: Mutex<LruCache<(i64, i64), DecodedImage>>,
    ram_viewer: Mutex<LruCache<(i64, u32), DecodedImage>>,
}

impl MediaCache {
    pub fn new(cache_root: &Path) -> Result<Self, PhotoCoreError> {
        let thumbs_dir = cache_root.join("thumbs");
        fs::create_dir_all(&thumbs_dir)?;

        Ok(Self {
            thumbs_dir,
            ram_thumbs: Mutex::new(LruCache::new(NonZeroUsize::new(RAM_THUMB_CAPACITY).unwrap())),
            ram_viewer: Mutex::new(LruCache::new(NonZeroUsize::new(RAM_VIEWER_CAPACITY).unwrap())),
        })
    }

    pub fn has_thumb(&self, id: i64, date_modified_sec: i64) -> bool {
        if let Ok(guard) = self.ram_thumbs.lock() {
            if guard.contains(&(id, date_modified_sec)) {
                return true;
            }
        }
        self.thumb_path(id, date_modified_sec).exists()
    }

    pub fn get_thumb(&self, id: i64, date_modified_sec: i64) -> Option<DecodedImage> {
        if let Ok(mut guard) = self.ram_thumbs.lock() {
            if let Some(hit) = guard.get(&(id, date_modified_sec)) {
                return Some(hit.clone());
            }
        }

        let path = self.thumb_path(id, date_modified_sec);
        let bytes = fs::read(&path).ok()?;
        let decoded = deserialize_raw_image(&bytes)?;

        if let Ok(mut guard) = self.ram_thumbs.lock() {
            guard.put((id, date_modified_sec), decoded.clone());
        }
        Some(decoded)
    }

    pub fn put_thumb(&self, id: i64, date_modified_sec: i64, image: &DecodedImage) {
        if let Ok(mut guard) = self.ram_thumbs.lock() {
            guard.put((id, date_modified_sec), image.clone());
        }

        let final_path = self.thumb_path(id, date_modified_sec);
        if final_path.exists() {
            return;
        }

        let tmp_path = self
            .thumbs_dir
            .join(format!("{id}_{date_modified_sec}.{}.tmp", std::process::id()));
        if let Ok(blob) = serialize_raw_image(image) {
            if fs::write(&tmp_path, blob).is_ok() {
                let _ = fs::rename(&tmp_path, &final_path);
            }
        }
    }

    pub fn remove_thumb(&self, id: i64) {
        if let Ok(mut guard) = self.ram_thumbs.lock() {
            let keys: Vec<(i64, i64)> = guard
                .iter()
                .filter_map(|(k, _)| if k.0 == id { Some(*k) } else { None })
                .collect();
            for k in keys {
                guard.pop(&k);
            }
        }

        let prefix = format!("{id}_");
        if let Ok(entries) = fs::read_dir(&self.thumbs_dir) {
            for entry in entries.flatten() {
                if let Some(name) = entry.file_name().to_str() {
                    if name.starts_with(&prefix) && name.ends_with(".thumb") {
                        let _ = fs::remove_file(entry.path());
                    }
                }
            }
        }
    }

    pub fn get_viewer(&self, id: i64, max_dim: u32) -> Option<DecodedImage> {
        self.ram_viewer
            .lock()
            .ok()
            .and_then(|mut g| g.get(&(id, max_dim)).cloned())
    }

    pub fn put_viewer(&self, id: i64, max_dim: u32, image: &DecodedImage) {
        if let Ok(mut guard) = self.ram_viewer.lock() {
            guard.put((id, max_dim), image.clone());
        }
    }

    pub fn ram_thumb_count(&self) -> u64 {
        self.ram_thumbs.lock().map(|g| g.len() as u64).unwrap_or(0)
    }

    pub fn disk_thumb_count(&self) -> u64 {
        fs::read_dir(&self.thumbs_dir)
            .map(|rd| {
                rd.flatten()
                    .filter(|e| e.path().extension().and_then(|s| s.to_str()) == Some("thumb"))
                    .count() as u64
            })
            .unwrap_or(0)
    }

    fn thumb_path(&self, id: i64, date_modified_sec: i64) -> PathBuf {
        self.thumbs_dir.join(format!("{id}_{date_modified_sec}.thumb"))
    }
}

fn serialize_raw_image(image: &DecodedImage) -> Result<Vec<u8>, PhotoCoreError> {
    let expected = (image.width as usize)
        .checked_mul(image.height as usize)
        .and_then(|px| px.checked_mul(4))
        .ok_or_else(|| PhotoCoreError::InvalidArgument {
            detail: "Image dimensions overflow".to_string(),
        })?;
    if image.rgba_bytes.len() != expected {
        return Err(PhotoCoreError::InvalidArgument {
            detail: "RGBA byte buffer length mismatch".to_string(),
        });
    }

    let mut out = Vec::with_capacity(8 + expected);
    out.extend_from_slice(&image.width.to_le_bytes());
    out.extend_from_slice(&image.height.to_le_bytes());
    out.extend_from_slice(&image.rgba_bytes);
    Ok(out)
}

fn deserialize_raw_image(bytes: &[u8]) -> Option<DecodedImage> {
    if bytes.len() < 8 {
        return None;
    }
    let width = u32::from_le_bytes(bytes[0..4].try_into().ok()?);
    let height = u32::from_le_bytes(bytes[4..8].try_into().ok()?);
    let expected = (width as usize).checked_mul(height as usize)?.checked_mul(4)?;
    if bytes.len() != 8 + expected {
        return None;
    }
    Some(DecodedImage {
        width,
        height,
        rgba_bytes: bytes[8..].to_vec(),
    })
}

mod cache;
mod decoder;
mod dhash;
mod editor;
mod error;
mod index;
mod models;
mod vault;

use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::PathBuf;
use std::sync::{Arc, RwLock};

use rayon::prelude::*;

use cache::MediaCache;
use decoder::{
    decode_for_viewer, decode_thumbnail, read_exif_details_from_path, strip_image_metadata,
    try_decode_exif_thumbnail_from_path,
};
use dhash::find_duplicate_groups;
use editor::{apply_edits_bytes, compute_histogram, save_edited_jpeg};
pub use error::PhotoCoreError;
use index::{sort_entries_desc, PersistentIndex};
pub use models::{
    AlbumSummary, CacheStats, DecodedImage, DuplicateGroup, EditParams, ExifDetails,
    HistogramData, PhotoEntry, PrefetchItem, VaultItem,
};
use models::UserPrefs;
use vault::VaultStore;

uniffi::setup_scaffolding!();

#[derive(uniffi::Object)]
pub struct PhotoEngine {
    thumb_size: u32,
    index: PersistentIndex,
    photos: RwLock<Vec<PhotoEntry>>,
    prefs: RwLock<UserPrefs>,
    cache: MediaCache,
    vault: VaultStore,
}

#[uniffi::export]
impl PhotoEngine {
    #[uniffi::constructor]
    pub fn new(cache_dir: String, thumb_size: u32) -> Result<Arc<Self>, PhotoCoreError> {
        #[cfg(target_os = "android")]
        {
            android_logger::init_once(
                android_logger::Config::default()
                    .with_max_level(log::LevelFilter::Info)
                    .with_tag("PhotoCoreRust"),
            );
        }

        if thumb_size < 32 {
            return Err(PhotoCoreError::InvalidArgument {
                detail: "thumb_size must be at least 32".to_string(),
            });
        }

        let root = PathBuf::from(&cache_dir);
        fs::create_dir_all(&root)?;

        let index = PersistentIndex::open(&root.join("index.redb"))?;
        let mut initial_photos = index.load_all()?;
        sort_entries_desc(&mut initial_photos);
        let initial_prefs = index.load_prefs()?;

        let cache = MediaCache::new(&root)?;
        let vault = VaultStore::new(&root.join("vault"))?;

        Ok(Arc::new(Self {
            thumb_size,
            index,
            photos: RwLock::new(initial_photos),
            prefs: RwLock::new(initial_prefs),
            cache,
            vault,
        }))
    }

    pub fn get_cached_count(&self) -> u64 {
        self.photos.read().map(|p| p.len() as u64).unwrap_or(0)
    }

    pub fn get_cached_photos(&self, offset: u32, limit: u32) -> Vec<PhotoEntry> {
        let Ok(guard) = self.photos.read() else {
            return Vec::new();
        };
        let start = (offset as usize).min(guard.len());
        let end = start.saturating_add(limit as usize).min(guard.len());
        guard[start..end].to_vec()
    }

    pub fn get_max_date_modified(&self) -> i64 {
        self.photos
            .read()
            .map(|p| p.iter().map(|e| e.date_modified_sec).max().unwrap_or(0))
            .unwrap_or(0)
    }

    pub fn sync_index(&self, mut entries: Vec<PhotoEntry>) -> Result<u64, PhotoCoreError> {
        sort_entries_desc(&mut entries);
        self.index.save_all(&entries)?;
        let count = entries.len() as u64;
        if let Ok(mut guard) = self.photos.write() {
            *guard = entries;
        }
        Ok(count)
    }

    pub fn remove_photo_from_index(&self, id: i64) -> Result<(), PhotoCoreError> {
        self.remove_photos_from_index(vec![id])
    }

    pub fn remove_photos_from_index(&self, ids: Vec<i64>) -> Result<(), PhotoCoreError> {
        let id_set: HashSet<i64> = ids.iter().copied().collect();
        for id in &id_set {
            self.cache.remove_thumb(*id);
        }
        let updated = {
            let mut guard = self.photos.write().map_err(|_| PhotoCoreError::Database {
                detail: "Photo list lock poisoned".to_string(),
            })?;
            guard.retain(|item| !id_set.contains(&item.id));
            guard.clone()
        };
        self.index.save_all(&updated)?;
        Ok(())
    }

    pub fn get_albums(&self, include_hidden: bool) -> Vec<AlbumSummary> {
        let Ok(photos) = self.photos.read() else {
            return Vec::new();
        };
        let prefs = self.prefs.read().map(|p| p.clone()).unwrap_or_default();
        let pinned_set: HashSet<&str> = prefs.pinned_buckets.iter().map(String::as_str).collect();
        let hidden_set: HashSet<&str> = prefs.hidden_buckets.iter().map(String::as_str).collect();

        let mut grouped: HashMap<&str, (u32, &PhotoEntry)> = HashMap::new();
        for entry in photos.iter() {
            let key = if entry.bucket_id.is_empty() {
                "default"
            } else {
                entry.bucket_id.as_str()
            };
            grouped
                .entry(key)
                .and_modify(|(count, _)| *count += 1)
                .or_insert((1, entry));
        }

        let mut albums: Vec<AlbumSummary> = grouped
            .into_iter()
            .filter_map(|(bucket_id, (count, cover))| {
                let is_hidden = hidden_set.contains(bucket_id);
                if is_hidden && !include_hidden {
                    return None;
                }
                let name = if cover.bucket_name.is_empty() {
                    "Almacenamiento".to_string()
                } else {
                    cover.bucket_name.clone()
                };
                Some(AlbumSummary {
                    bucket_id: bucket_id.to_string(),
                    bucket_name: name,
                    photo_count: count,
                    cover_photo: cover.clone(),
                    is_pinned: pinned_set.contains(bucket_id),
                    is_hidden,
                })
            })
            .collect();

        albums.sort_unstable_by(|a, b| {
            b.is_pinned
                .cmp(&a.is_pinned)
                .then_with(|| b.cover_photo.date_taken_ms.cmp(&a.cover_photo.date_taken_ms))
                .then_with(|| a.bucket_name.to_lowercase().cmp(&b.bucket_name.to_lowercase()))
        });
        albums
    }

    pub fn set_bucket_pinned(&self, bucket_id: String, pinned: bool) -> Result<(), PhotoCoreError> {
        let updated = {
            let mut prefs = self.prefs.write().map_err(|_| PhotoCoreError::Database {
                detail: "Prefs lock poisoned".to_string(),
            })?;
            prefs.pinned_buckets.retain(|id| id != &bucket_id);
            if pinned {
                prefs.pinned_buckets.push(bucket_id);
            }
            prefs.clone()
        };
        self.index.save_prefs(&updated)
    }

    pub fn set_bucket_hidden(&self, bucket_id: String, hidden: bool) -> Result<(), PhotoCoreError> {
        let updated = {
            let mut prefs = self.prefs.write().map_err(|_| PhotoCoreError::Database {
                detail: "Prefs lock poisoned".to_string(),
            })?;
            prefs.hidden_buckets.retain(|id| id != &bucket_id);
            if hidden {
                prefs.hidden_buckets.push(bucket_id);
            }
            prefs.clone()
        };
        self.index.save_prefs(&updated)
    }

    pub fn toggle_favorite(&self, id: i64) -> Result<bool, PhotoCoreError> {
        let (is_fav, updated) = {
            let mut prefs = self.prefs.write().map_err(|_| PhotoCoreError::Database {
                detail: "Prefs lock poisoned".to_string(),
            })?;
            let now_fav = if let Some(pos) = prefs.favorite_ids.iter().position(|&x| x == id) {
                prefs.favorite_ids.swap_remove(pos);
                false
            } else {
                prefs.favorite_ids.push(id);
                true
            };
            (now_fav, prefs.clone())
        };
        self.index.save_prefs(&updated)?;
        Ok(is_fav)
    }

    pub fn is_favorite(&self, id: i64) -> bool {
        self.prefs
            .read()
            .map(|p| p.favorite_ids.contains(&id))
            .unwrap_or(false)
    }

    pub fn get_favorite_ids(&self) -> Vec<i64> {
        self.prefs
            .read()
            .map(|p| p.favorite_ids.clone())
            .unwrap_or_default()
    }

    pub fn query_photos(
        &self,
        query: String,
        bucket_id: Option<String>,
        only_favorites: bool,
        include_hidden: bool,
    ) -> Vec<PhotoEntry> {
        let Ok(photos) = self.photos.read() else {
            return Vec::new();
        };
        let prefs = self.prefs.read().map(|p| p.clone()).unwrap_or_default();
        let hidden_set: HashSet<&str> = prefs.hidden_buckets.iter().map(String::as_str).collect();
        let fav_set: HashSet<i64> = prefs.favorite_ids.iter().copied().collect();
        let q = query.trim().to_lowercase();

        photos
            .iter()
            .filter(|entry| {
                let bid = if entry.bucket_id.is_empty() {
                    "default"
                } else {
                    entry.bucket_id.as_str()
                };
                if !include_hidden && bucket_id.is_none() && hidden_set.contains(bid) {
                    return false;
                }
                if let Some(ref target_bucket) = bucket_id {
                    if bid != target_bucket.as_str() {
                        return false;
                    }
                }
                if only_favorites && !fav_set.contains(&entry.id) {
                    return false;
                }
                if !q.is_empty() {
                    let name_match = entry.display_name.to_lowercase().contains(&q);
                    let bucket_match = entry.bucket_name.to_lowercase().contains(&q);
                    let mime_match = entry.mime_type.to_lowercase().contains(&q);
                    if !name_match && !bucket_match && !mime_match {
                        return false;
                    }
                }
                true
            })
            .cloned()
            .collect()
    }

    pub fn get_exif_details_from_path(&self, path: String) -> ExifDetails {
        read_exif_details_from_path(std::path::Path::new(&path))
    }

    pub fn export_clean_copy(
        &self,
        src_path: String,
        dst_path: String,
    ) -> Result<(), PhotoCoreError> {
        let bytes = fs::read(&src_path)?;
        let clean = strip_image_metadata(&bytes)?;
        fs::write(&dst_path, clean)?;
        Ok(())
    }

    pub fn export_clean_copy_from_bytes(
        &self,
        bytes: Vec<u8>,
        dst_path: String,
    ) -> Result<(), PhotoCoreError> {
        let clean = strip_image_metadata(&bytes)?;
        fs::write(&dst_path, clean)?;
        Ok(())
    }

    pub fn compute_histogram_from_path(&self, path: String) -> Result<HistogramData, PhotoCoreError> {
        let bytes = fs::read(&path)?;
        let decoded = decode_for_viewer(&bytes, 640)?;
        Ok(compute_histogram(&decoded))
    }

    pub fn compute_histogram_from_bytes(&self, bytes: Vec<u8>) -> Result<HistogramData, PhotoCoreError> {
        let decoded = decode_for_viewer(&bytes, 640)?;
        Ok(compute_histogram(&decoded))
    }

    pub fn find_duplicates(&self, max_hamming: u32) -> Vec<DuplicateGroup> {
        let Ok(photos) = self.photos.read() else {
            return Vec::new();
        };
        find_duplicate_groups(&photos, &self.cache, self.thumb_size, max_hamming)
    }

    pub fn preview_edit_from_path(
        &self,
        path: String,
        params: EditParams,
        max_dim: u32,
    ) -> Result<DecodedImage, PhotoCoreError> {
        let bytes = fs::read(&path)?;
        apply_edits_bytes(&bytes, &params, Some(max_dim))
    }

    pub fn preview_edit_from_bytes(
        &self,
        bytes: Vec<u8>,
        params: EditParams,
        max_dim: u32,
    ) -> Result<DecodedImage, PhotoCoreError> {
        apply_edits_bytes(&bytes, &params, Some(max_dim))
    }

    pub fn save_edited_from_path(
        &self,
        src_path: String,
        params: EditParams,
        dst_path: String,
    ) -> Result<(), PhotoCoreError> {
        let bytes = fs::read(&src_path)?;
        save_edited_jpeg(&bytes, &params, &dst_path)
    }

    pub fn save_edited_from_bytes(
        &self,
        bytes: Vec<u8>,
        params: EditParams,
        dst_path: String,
    ) -> Result<(), PhotoCoreError> {
        save_edited_jpeg(&bytes, &params, &dst_path)
    }

    pub fn vault_add_from_path(
        &self,
        key_bytes: Vec<u8>,
        src_path: String,
        original_name: String,
        mime_type: String,
    ) -> Result<VaultItem, PhotoCoreError> {
        let bytes = fs::read(&src_path)?;
        self.vault
            .add_item(&key_bytes, original_name, mime_type, &bytes, None)
    }

    pub fn vault_add_from_bytes(
        &self,
        key_bytes: Vec<u8>,
        bytes: Vec<u8>,
        original_name: String,
        mime_type: String,
    ) -> Result<VaultItem, PhotoCoreError> {
        self.vault
            .add_item(&key_bytes, original_name, mime_type, &bytes, None)
    }

    pub fn vault_list_items(&self, key_bytes: Vec<u8>) -> Result<Vec<VaultItem>, PhotoCoreError> {
        self.vault.list_items(&key_bytes)
    }

    pub fn vault_read_viewer_image(
        &self,
        key_bytes: Vec<u8>,
        vault_id: String,
        max_dim: u32,
    ) -> Result<DecodedImage, PhotoCoreError> {
        let plain = self.vault.read_item_bytes(&key_bytes, &vault_id)?;
        decode_for_viewer(&plain, max_dim)
    }

    pub fn vault_read_raw_bytes(
        &self,
        key_bytes: Vec<u8>,
        vault_id: String,
    ) -> Result<Vec<u8>, PhotoCoreError> {
        self.vault.read_item_bytes(&key_bytes, &vault_id)
    }

    pub fn vault_delete_item(&self, vault_id: String) -> Result<(), PhotoCoreError> {
        self.vault.delete_item(&vault_id)
    }

    pub fn has_cached_thumbnail(&self, id: i64, date_modified_sec: i64) -> bool {
        self.cache.has_thumb(id, date_modified_sec)
    }

    pub fn get_cached_thumbnail(&self, id: i64, date_modified_sec: i64) -> Option<DecodedImage> {
        self.cache.get_thumb(id, date_modified_sec)
    }

    pub fn try_exif_thumbnail_from_path(
        &self,
        id: i64,
        date_modified_sec: i64,
        path: String,
    ) -> Option<DecodedImage> {
        if let Some(hit) = self.cache.get_thumb(id, date_modified_sec) {
            return Some(hit);
        }
        let decoded = try_decode_exif_thumbnail_from_path(std::path::Path::new(&path), self.thumb_size)?;
        self.cache.put_thumb(id, date_modified_sec, &decoded);
        Some(decoded)
    }

    pub fn store_cached_thumbnail(
        &self,
        id: i64,
        date_modified_sec: i64,
        width: u32,
        height: u32,
        rgba_bytes: Vec<u8>,
    ) {
        let expected = (width as usize)
            .saturating_mul(height as usize)
            .saturating_mul(4);
        if width == 0 || height == 0 || rgba_bytes.len() != expected {
            return;
        }
        let image = DecodedImage {
            width,
            height,
            rgba_bytes,
        };
        self.cache.put_thumb(id, date_modified_sec, &image);
    }

    pub fn get_thumbnail_from_path(
        &self,
        id: i64,
        date_modified_sec: i64,
        path: String,
    ) -> Result<DecodedImage, PhotoCoreError> {
        if let Some(hit) = self.cache.get_thumb(id, date_modified_sec) {
            return Ok(hit);
        }
        if let Some(exif_thumb) =
            try_decode_exif_thumbnail_from_path(std::path::Path::new(&path), self.thumb_size)
        {
            self.cache.put_thumb(id, date_modified_sec, &exif_thumb);
            return Ok(exif_thumb);
        }
        let bytes = fs::read(&path)?;
        self.decode_and_cache_thumb(id, date_modified_sec, &bytes)
    }

    pub fn get_thumbnail_from_bytes(
        &self,
        id: i64,
        date_modified_sec: i64,
        bytes: Vec<u8>,
    ) -> Result<DecodedImage, PhotoCoreError> {
        if let Some(hit) = self.cache.get_thumb(id, date_modified_sec) {
            return Ok(hit);
        }
        self.decode_and_cache_thumb(id, date_modified_sec, &bytes)
    }

    pub fn prefetch_thumbnails(&self, items: Vec<PrefetchItem>) {
        items.into_par_iter().for_each(|item| {
            if item.path.is_empty() || self.cache.has_thumb(item.id, item.date_modified_sec) {
                return;
            }
            if let Some(exif_thumb) = try_decode_exif_thumbnail_from_path(
                std::path::Path::new(&item.path),
                self.thumb_size,
            ) {
                self.cache.put_thumb(item.id, item.date_modified_sec, &exif_thumb);
                return;
            }
            if let Ok(bytes) = fs::read(&item.path) {
                let _ = self.decode_and_cache_thumb(item.id, item.date_modified_sec, &bytes);
            }
        });
    }

    pub fn get_cached_viewer_image(&self, id: i64, max_dimension: u32) -> Option<DecodedImage> {
        self.cache.get_viewer(id, max_dimension)
    }

    pub fn decode_viewer_image_from_path(
        &self,
        id: i64,
        path: String,
        max_dimension: u32,
    ) -> Result<DecodedImage, PhotoCoreError> {
        if let Some(hit) = self.cache.get_viewer(id, max_dimension) {
            return Ok(hit);
        }
        let bytes = fs::read(&path)?;
        let decoded = decode_for_viewer(&bytes, max_dimension)?;
        self.cache.put_viewer(id, max_dimension, &decoded);
        Ok(decoded)
    }

    pub fn decode_viewer_image_from_bytes(
        &self,
        id: i64,
        bytes: Vec<u8>,
        max_dimension: u32,
    ) -> Result<DecodedImage, PhotoCoreError> {
        if let Some(hit) = self.cache.get_viewer(id, max_dimension) {
            return Ok(hit);
        }
        let decoded = decode_for_viewer(&bytes, max_dimension)?;
        self.cache.put_viewer(id, max_dimension, &decoded);
        Ok(decoded)
    }

    pub fn prefetch_viewer_from_path(&self, id: i64, path: String, max_dimension: u32) {
        if path.is_empty() || self.cache.get_viewer(id, max_dimension).is_some() {
            return;
        }
        if let Ok(bytes) = fs::read(&path) {
            if let Ok(decoded) = decode_for_viewer(&bytes, max_dimension) {
                self.cache.put_viewer(id, max_dimension, &decoded);
            }
        }
    }

    pub fn get_cache_stats(&self) -> CacheStats {
        CacheStats {
            indexed_count: self.get_cached_count(),
            ram_cached_thumbs: self.cache.ram_thumb_count(),
            disk_cached_thumbs: self.cache.disk_thumb_count(),
        }
    }
}

impl PhotoEngine {
    fn decode_and_cache_thumb(
        &self,
        id: i64,
        date_modified_sec: i64,
        bytes: &[u8],
    ) -> Result<DecodedImage, PhotoCoreError> {
        let decoded = decode_thumbnail(bytes, self.thumb_size)?;
        self.cache.put_thumb(id, date_modified_sec, &decoded);
        Ok(decoded)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::{ImageBuffer, Rgba};
    use std::io::Cursor;

    fn sample_png_bytes(width: u32, height: u32) -> Vec<u8> {
        let img: ImageBuffer<Rgba<u8>, Vec<u8>> =
            ImageBuffer::from_fn(width, height, |x, y| Rgba([(x % 255) as u8, (y % 255) as u8, 128, 255]));
        let dyn_img = image::DynamicImage::ImageRgba8(img);
        let mut buf = Cursor::new(Vec::new());
        dyn_img.write_to(&mut buf, image::ImageFormat::Png).unwrap();
        buf.into_inner()
    }

    fn make_entry(id: i64, name: &str, bucket_id: &str, bucket_name: &str, taken: i64) -> PhotoEntry {
        PhotoEntry {
            id,
            uri: format!("content://{id}"),
            path: String::new(),
            display_name: name.into(),
            mime_type: "image/jpeg".into(),
            width: 100,
            height: 100,
            size_bytes: 1000,
            date_taken_ms: taken,
            date_modified_sec: taken / 1000,
            orientation: 1,
            bucket_id: bucket_id.into(),
            bucket_name: bucket_name.into(),
            is_video: false,
            duration_ms: 0,
        }
    }

    #[test]
    fn persistent_index_reloads_sorted() {
        let dir = std::env::temp_dir().join(format!("photo_core_test_idx_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);

        {
            let engine = PhotoEngine::new(dir.to_string_lossy().to_string(), 256).unwrap();
            assert_eq!(engine.get_cached_count(), 0);

            let entries = vec![
                make_entry(1, "old.jpg", "b_cam", "Camera", 1000),
                make_entry(2, "new.jpg", "b_wa", "WhatsApp Images", 5000),
            ];
            assert_eq!(engine.sync_index(entries).unwrap(), 2);
        }

        let reopened = PhotoEngine::new(dir.to_string_lossy().to_string(), 256).unwrap();
        let page = reopened.get_cached_photos(0, 10);
        assert_eq!(page.len(), 2);
        assert_eq!(page[0].id, 2);
        assert_eq!(page[1].id, 1);

        reopened.remove_photo_from_index(2).unwrap();
        assert_eq!(reopened.get_cached_count(), 1);

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn albums_search_favorites_and_hidden_work() {
        let dir = std::env::temp_dir().join(format!("photo_core_test_alb_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);

        let engine = PhotoEngine::new(dir.to_string_lossy().to_string(), 256).unwrap();
        engine
            .sync_index(vec![
                make_entry(1, "IMG_001.jpg", "cam", "Camera", 10_000),
                make_entry(2, "WA_002.jpg", "wa", "WhatsApp Images", 20_000),
                make_entry(3, "ST_003.webp", "stk", "WhatsApp Stickers", 30_000),
            ])
            .unwrap();

        engine.set_bucket_pinned("cam".into(), true).unwrap();
        engine.set_bucket_hidden("stk".into(), true).unwrap();
        assert!(engine.toggle_favorite(2).unwrap());

        let albums = engine.get_albums(false);
        assert_eq!(albums.len(), 2);
        assert_eq!(albums[0].bucket_id, "cam");
        assert!(albums[0].is_pinned);

        let wa_search = engine.query_photos("whatsapp".into(), None, false, false);
        assert_eq!(wa_search.len(), 1);
        assert_eq!(wa_search[0].id, 2);

        let favs = engine.query_photos(String::new(), None, true, true);
        assert_eq!(favs.len(), 1);
        assert_eq!(favs[0].id, 2);

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn strip_jpeg_metadata_removes_app1_losslessly() {
        // Synthetic minimal JPEG: SOI + APP1(EXIF) + SOF0/SOS + EOI
        let fake_jpeg = vec![
            0xFF, 0xD8,
            0xFF, 0xE1, 0x00, 0x08, b'E', b'x', b'i', b'f', 0x00, 0x00,
            0xFF, 0xDA, 0x00, 0x02, 0x11, 0x22,
            0xFF, 0xD9,
        ];
        let clean = strip_image_metadata(&fake_jpeg).unwrap();
        assert_eq!(clean, vec![0xFF, 0xD8, 0xFF, 0xDA, 0x00, 0x02, 0x11, 0x22, 0xFF, 0xD9]);
    }

    #[test]
    fn thumbnail_and_viewer_cache_roundtrip() {
        let dir = std::env::temp_dir().join(format!("photo_core_test_img_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);

        let engine = PhotoEngine::new(dir.to_string_lossy().to_string(), 256).unwrap();
        let png = sample_png_bytes(800, 400);

        let thumb = engine.get_thumbnail_from_bytes(42, 1234, png.clone()).unwrap();
        assert_eq!(thumb.width, 256);
        assert_eq!(thumb.height, 128);
        assert_eq!(thumb.rgba_bytes.len(), 256 * 128 * 4);

        let cached_thumb = engine.get_cached_thumbnail(42, 1234).unwrap();
        assert_eq!(cached_thumb.rgba_bytes.len(), thumb.rgba_bytes.len());

        let viewer = engine.decode_viewer_image_from_bytes(42, png, 600).unwrap();
        assert_eq!(viewer.width, 600);
        assert_eq!(viewer.height, 300);

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn histogram_edit_dhash_and_vault_roundtrip() {
        let dir = std::env::temp_dir().join(format!("photo_core_test_p2b_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);

        let engine = PhotoEngine::new(dir.to_string_lossy().to_string(), 256).unwrap();
        let png = sample_png_bytes(400, 200);

        // Histogram
        let hist = engine.compute_histogram_from_bytes(png.clone()).unwrap();
        assert_eq!(hist.r.len(), 64);
        assert_eq!(hist.luma.iter().sum::<u32>(), 400 * 200);

        // Editor rotate + crop
        let params = EditParams {
            rotate_90_steps: 1,
            flip_h: false,
            flip_v: false,
            crop_left: 0.0,
            crop_top: 0.0,
            crop_right: 1.0,
            crop_bottom: 1.0,
            brightness: 0.05,
            contrast: 1.1,
            saturation: 1.0,
            warmth: 0.1,
            sharpness: 0.2,
            smooth: 0.3,
            vignette: 0.15,
            filter_preset: 1,
        };
        let edited = engine.preview_edit_from_bytes(png.clone(), params, 400).unwrap();
        assert_eq!(edited.width, 200);
        assert_eq!(edited.height, 400);

        // dHash duplicates
        let mut p1 = make_entry(10, "a.png", "cam", "Camera", 10_000);
        let mut p2 = make_entry(11, "b.png", "cam", "Camera", 20_000);
        let img_path = dir.join("dup.png");
        fs::write(&img_path, &png).unwrap();
        p1.path = img_path.to_string_lossy().to_string();
        p2.path = img_path.to_string_lossy().to_string();
        engine.sync_index(vec![p1, p2]).unwrap();
        let dups = engine.find_duplicates(2);
        assert_eq!(dups.len(), 1);
        assert_eq!(dups[0].entries.len(), 2);

        // Vault encryption roundtrip
        let key = vec![7u8; 32];
        let vitem = engine
            .vault_add_from_bytes(key.clone(), png.clone(), "secret.png".into(), "image/png".into())
            .unwrap();
        let listed = engine.vault_list_items(key.clone()).unwrap();
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0].original_name, "secret.png");
        let raw_back = engine.vault_read_raw_bytes(key.clone(), vitem.vault_id.clone()).unwrap();
        assert_eq!(raw_back, png);
        engine.vault_delete_item(vitem.vault_id).unwrap();
        assert!(engine.vault_list_items(key).unwrap().is_empty());

        let _ = fs::remove_dir_all(&dir);
    }
}

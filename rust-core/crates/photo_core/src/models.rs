use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct PhotoEntry {
    pub id: i64,
    pub uri: String,
    pub path: String,
    pub display_name: String,
    pub mime_type: String,
    pub width: u32,
    pub height: u32,
    pub size_bytes: u64,
    pub date_taken_ms: i64,
    pub date_modified_sec: i64,
    pub orientation: u16,
    pub bucket_id: String,
    pub bucket_name: String,
    pub is_video: bool,
    pub duration_ms: u64,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct AlbumSummary {
    pub bucket_id: String,
    pub bucket_name: String,
    pub photo_count: u32,
    pub cover_photo: PhotoEntry,
    pub is_pinned: bool,
    pub is_hidden: bool,
}

#[derive(Debug, Clone, Default, uniffi::Record)]
pub struct ExifDetails {
    pub make: String,
    pub model: String,
    pub date_time: String,
    pub f_number: String,
    pub exposure_time: String,
    pub iso: String,
    pub focal_length: String,
    pub has_gps: bool,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct HistogramData {
    pub r: Vec<u32>,
    pub g: Vec<u32>,
    pub b: Vec<u32>,
    pub luma: Vec<u32>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct DuplicateGroup {
    pub group_id: u32,
    pub entries: Vec<PhotoEntry>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct EditParams {
    pub rotate_90_steps: u8,
    pub flip_h: bool,
    pub flip_v: bool,
    pub crop_left: f32,
    pub crop_top: f32,
    pub crop_right: f32,
    pub crop_bottom: f32,
    pub brightness: f32,
    pub contrast: f32,
    pub saturation: f32,
    pub warmth: f32,
    pub sharpness: f32,
    pub smooth: f32,
    pub vignette: f32,
    pub filter_preset: u8,
}

#[derive(Debug, Clone, Serialize, Deserialize, uniffi::Record)]
pub struct VaultItem {
    pub vault_id: String,
    pub original_name: String,
    pub mime_type: String,
    pub size_bytes: u64,
    pub created_ms: i64,
    pub thumb_width: u32,
    pub thumb_height: u32,
    pub thumb_rgba: Vec<u8>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct DecodedImage {
    pub width: u32,
    pub height: u32,
    pub rgba_bytes: Vec<u8>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct PrefetchItem {
    pub id: i64,
    pub date_modified_sec: i64,
    pub path: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct CacheStats {
    pub indexed_count: u64,
    pub ram_cached_thumbs: u64,
    pub disk_cached_thumbs: u64,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct UserPrefs {
    pub pinned_buckets: Vec<String>,
    pub hidden_buckets: Vec<String>,
    pub favorite_ids: Vec<i64>,
}

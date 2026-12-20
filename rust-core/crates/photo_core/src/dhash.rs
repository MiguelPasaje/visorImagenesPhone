use std::path::Path;

use rayon::prelude::*;

use crate::cache::MediaCache;
use crate::decoder::{decode_thumbnail, try_decode_exif_thumbnail_from_path};
use crate::models::{DecodedImage, DuplicateGroup, PhotoEntry};

/// Computes a 64-bit perceptual difference hash (dHash) from an RGBA8 image.
pub fn compute_dhash(img: &DecodedImage) -> u64 {
    if img.width < 2 || img.height < 2 || img.rgba_bytes.len() < (img.width * img.height * 4) as usize {
        return 0;
    }

    // Sample a 9x8 luma grid using nearest/bilinear area points
    let mut luma = [0u16; 9 * 8];
    for y in 0..8usize {
        let sy = ((y as f32 + 0.5) * img.height as f32 / 8.0) as usize;
        let sy = sy.min(img.height as usize - 1);
        for x in 0..9usize {
            let sx = ((x as f32 + 0.5) * img.width as f32 / 9.0) as usize;
            let sx = sx.min(img.width as usize - 1);
            let idx = (sy * img.width as usize + sx) * 4;
            let r = img.rgba_bytes[idx] as u16;
            let g = img.rgba_bytes[idx + 1] as u16;
            let b = img.rgba_bytes[idx + 2] as u16;
            luma[y * 9 + x] = (r * 77 + g * 150 + b * 29) >> 8;
        }
    }

    let mut hash = 0u64;
    let mut bit = 0u32;
    for y in 0..8usize {
        for x in 0..8usize {
            if luma[y * 9 + x] > luma[y * 9 + x + 1] {
                hash |= 1u64 << bit;
            }
            bit += 1;
        }
    }
    hash
}

pub fn find_duplicate_groups(
    entries: &[PhotoEntry],
    cache: &MediaCache,
    thumb_size: u32,
    max_hamming: u32,
) -> Vec<DuplicateGroup> {
    let hashed: Vec<(usize, u64)> = entries
        .par_iter()
        .enumerate()
        .filter_map(|(idx, entry)| {
            if entry.is_video {
                return None;
            }
            let thumb = if let Some(cached) = cache.get_thumb(entry.id, entry.date_modified_sec) {
                cached
            } else if !entry.path.is_empty() {
                if let Some(exif_thumb) = try_decode_exif_thumbnail_from_path(Path::new(&entry.path), thumb_size) {
                    cache.put_thumb(entry.id, entry.date_modified_sec, &exif_thumb);
                    exif_thumb
                } else {
                    let bytes = std::fs::read(&entry.path).ok()?;
                    let dec = decode_thumbnail(&bytes, thumb_size).ok()?;
                    cache.put_thumb(entry.id, entry.date_modified_sec, &dec);
                    dec
                }
            } else {
                return None;
            };

            Some((idx, compute_dhash(&thumb)))
        })
        .collect();

    if hashed.len() < 2 {
        return Vec::new();
    }

    // Fast exact-bucket pre-pass if max_hamming == 0, else pairwise clustering
    let n = hashed.len();
    let mut visited = vec![false; n];
    let mut groups = Vec::new();
    let mut group_id = 1u32;

    for i in 0..n {
        if visited[i] {
            continue;
        }
        let (idx_i, h_i) = hashed[i];
        let mut cluster = vec![entries[idx_i].clone()];

        for j in (i + 1)..n {
            if visited[j] {
                continue;
            }
            let (idx_j, h_j) = hashed[j];
            if (h_i ^ h_j).count_ones() <= max_hamming {
                visited[j] = true;
                cluster.push(entries[idx_j].clone());
            }
        }

        if cluster.len() >= 2 {
            visited[i] = true;
            // Put highest-resolution / largest file first as recommended "keep"
            cluster.sort_by(|a, b| {
                let px_a = (a.width as u64) * (a.height as u64);
                let px_b = (b.width as u64) * (b.height as u64);
                px_b.cmp(&px_a).then_with(|| b.size_bytes.cmp(&a.size_bytes))
            });
            groups.push(DuplicateGroup {
                group_id,
                entries: cluster,
            });
            group_id += 1;
        }
    }

    groups
}

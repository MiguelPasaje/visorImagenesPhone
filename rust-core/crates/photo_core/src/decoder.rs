use std::fs::File;
use std::io::{BufRead, BufReader, Cursor, Seek};
use std::path::Path;

use exif::{In, Reader as ExifReader, Tag};
use fast_image_resize::{images::Image as ResizeImage, IntoImageView, ResizeAlg, ResizeOptions, Resizer};
use image::{DynamicImage, GenericImageView, ImageFormat};

use crate::error::PhotoCoreError;
use crate::models::{DecodedImage, ExifDetails};

/// Decodes a thumbnail as fast as possible:
/// 1) Parses EXIF orientation & checks for an embedded EXIF JPEG thumbnail.
/// 2) Falls back to full image decode + SIMD resize when no suitable EXIF thumb exists.
pub fn decode_thumbnail(bytes: &[u8], target_size: u32) -> Result<DecodedImage, PhotoCoreError> {
    if bytes.is_empty() {
        return Err(PhotoCoreError::Decode {
            detail: "Empty image buffer".to_string(),
        });
    }

    let (orientation, embedded_thumb) = inspect_exif(bytes);

    if let Some(thumb_bytes) = embedded_thumb {
        if let Some(decoded) = decode_embedded_thumb(orientation, &thumb_bytes, target_size) {
            return Ok(decoded);
        }
    }

    let img = image::load_from_memory(bytes).map_err(|e| PhotoCoreError::Decode {
        detail: format!("Failed to decode image for thumbnail: {e}"),
    })?;
    let oriented = apply_exif_orientation(img, orientation);
    resize_to_rgba(
        oriented,
        target_size,
        ResizeAlg::Convolution(fast_image_resize::FilterType::Bilinear),
    )
}

/// Reads ONLY the file header/EXIF block to extract and decode an embedded thumbnail
/// without reading the entire multi-megabyte image file from storage.
pub fn try_decode_exif_thumbnail_from_path(path: &Path, target_size: u32) -> Option<DecodedImage> {
    let file = File::open(path).ok()?;
    let mut reader = BufReader::with_capacity(64 * 1024, file);
    let (orientation, embedded_thumb) = inspect_exif_reader(&mut reader);
    let thumb_bytes = embedded_thumb?;
    decode_embedded_thumb(orientation, &thumb_bytes, target_size)
}

/// Decodes an image for the full-screen viewer, capping its longest side at `max_dimension`
/// while preserving crispness (Lanczos3 downscale if larger) and applying EXIF orientation.
pub fn decode_for_viewer(bytes: &[u8], max_dimension: u32) -> Result<DecodedImage, PhotoCoreError> {
    if bytes.is_empty() {
        return Err(PhotoCoreError::Decode {
            detail: "Empty image buffer".to_string(),
        });
    }

    let (orientation, _) = inspect_exif(bytes);
    let img = image::load_from_memory(bytes).map_err(|e| PhotoCoreError::Decode {
        detail: format!("Failed to decode image for viewer: {e}"),
    })?;
    let oriented = apply_exif_orientation(img, orientation);
    resize_to_rgba(
        oriented,
        max_dimension,
        ResizeAlg::Convolution(fast_image_resize::FilterType::Lanczos3),
    )
}

/// Reads technical camera EXIF details from the file header without decoding pixels.
pub fn read_exif_details_from_path(path: &Path) -> ExifDetails {
    let Ok(file) = File::open(path) else {
        return ExifDetails::default();
    };
    let mut reader = BufReader::with_capacity(64 * 1024, file);
    let Ok(exif) = ExifReader::new().read_from_container(&mut reader) else {
        return ExifDetails::default();
    };

    let str_tag = |tag: Tag| -> String {
        exif.get_field(tag, In::PRIMARY)
            .map(|f| f.display_value().with_unit(&exif).to_string().trim_matches('"').trim().to_string())
            .unwrap_or_default()
    };

    let has_gps = exif.get_field(Tag::GPSLatitude, In::PRIMARY).is_some()
        || exif.get_field(Tag::GPSLongitude, In::PRIMARY).is_some();

    ExifDetails {
        make: str_tag(Tag::Make),
        model: str_tag(Tag::Model),
        date_time: str_tag(Tag::DateTimeOriginal),
        f_number: str_tag(Tag::FNumber),
        exposure_time: str_tag(Tag::ExposureTime),
        iso: str_tag(Tag::PhotographicSensitivity),
        focal_length: str_tag(Tag::FocalLength),
        has_gps,
    }
}

/// Strips EXIF/GPS/IPTC/XMP metadata before sharing.
/// For JPEGs, strips APP1..APP15 & COM segments losslessly without re-encoding pixels.
/// For other formats, re-encodes as clean JPEG/PNG without metadata chunks.
pub fn strip_image_metadata(bytes: &[u8]) -> Result<Vec<u8>, PhotoCoreError> {
    if bytes.len() >= 2 && bytes[0] == 0xFF && bytes[1] == 0xD8 {
        if let Some(stripped) = strip_jpeg_segments_lossless(bytes) {
            return Ok(stripped);
        }
    }

    let (orientation, _) = inspect_exif(bytes);
    let img = image::load_from_memory(bytes).map_err(|e| PhotoCoreError::Decode {
        detail: format!("Failed to decode image for metadata stripping: {e}"),
    })?;
    let oriented = apply_exif_orientation(img, orientation);
    let mut out = Cursor::new(Vec::new());
    oriented
        .write_to(&mut out, ImageFormat::Png)
        .map_err(|e| PhotoCoreError::Decode {
            detail: format!("Failed to encode clean image: {e}"),
        })?;
    Ok(out.into_inner())
}

fn strip_jpeg_segments_lossless(bytes: &[u8]) -> Option<Vec<u8>> {
    if bytes.len() < 4 || bytes[0] != 0xFF || bytes[1] != 0xD8 {
        return None;
    }

    let mut out = Vec::with_capacity(bytes.len());
    out.extend_from_slice(&[0xFF, 0xD8]);
    let mut pos = 2usize;

    while pos < bytes.len() {
        if bytes[pos] != 0xFF {
            return None;
        }
        while pos < bytes.len() && bytes[pos] == 0xFF {
            pos += 1;
        }
        if pos >= bytes.len() {
            break;
        }
        let marker = bytes[pos];
        pos += 1;

        if marker == 0xD9 {
            // EOI
            out.extend_from_slice(&[0xFF, 0xD9]);
            return Some(out);
        }
        if marker == 0xDA {
            // SOS: copy remaining entropy-coded image stream directly
            out.extend_from_slice(&[0xFF, 0xDA]);
            out.extend_from_slice(&bytes[pos..]);
            return Some(out);
        }
        if marker == 0x00 || (0xD0..=0xD7).contains(&marker) || marker == 0x01 {
            out.extend_from_slice(&[0xFF, marker]);
            continue;
        }

        if pos + 2 > bytes.len() {
            return None;
        }
        let seg_len = u16::from_be_bytes([bytes[pos], bytes[pos + 1]]) as usize;
        if seg_len < 2 || pos + seg_len > bytes.len() {
            return None;
        }

        // Strip APP1..APP13 (EXIF, XMP, ICC/FPXR, IPTC) and COM (0xFE) comments; keep APP0 (JFIF)
        let should_strip = matches!(marker, 0xE1..=0xED | 0xFE);
        if !should_strip {
            out.extend_from_slice(&[0xFF, marker]);
            out.extend_from_slice(&bytes[pos..pos + seg_len]);
        }
        pos += seg_len;
    }

    Some(out)
}

fn decode_embedded_thumb(
    orientation: u16,
    thumb_bytes: &[u8],
    target_size: u32,
) -> Option<DecodedImage> {
    let img = image::load_from_memory_with_format(thumb_bytes, ImageFormat::Jpeg).ok()?;
    let (tw, th) = img.dimensions();
    if tw.max(th) < (target_size / 2).max(120) {
        return None;
    }
    let oriented = apply_exif_orientation(img, orientation);
    resize_to_rgba(
        oriented,
        target_size,
        ResizeAlg::Convolution(fast_image_resize::FilterType::Bilinear),
    )
    .ok()
}

/// Extracts EXIF orientation (1..=8, defaulting to 1) and embedded thumbnail JPEG bytes if present.
pub fn inspect_exif(bytes: &[u8]) -> (u16, Option<Vec<u8>>) {
    let mut cursor = Cursor::new(bytes);
    inspect_exif_reader(&mut cursor)
}

fn inspect_exif_reader<R: BufRead + Seek>(reader: &mut R) -> (u16, Option<Vec<u8>>) {
    let Ok(exif) = ExifReader::new().read_from_container(reader) else {
        return (1, None);
    };

    let orientation = exif
        .get_field(Tag::Orientation, In::PRIMARY)
        .and_then(|f| f.value.get_uint(0))
        .map(|v| v as u16)
        .unwrap_or(1);

    let offset = exif
        .get_field(Tag::JPEGInterchangeFormat, In::THUMBNAIL)
        .and_then(|f| f.value.get_uint(0))
        .map(|v| v as usize);
    let length = exif
        .get_field(Tag::JPEGInterchangeFormatLength, In::THUMBNAIL)
        .and_then(|f| f.value.get_uint(0))
        .map(|v| v as usize);

    let thumb = match (offset, length) {
        (Some(off), Some(len)) if len > 0 => {
            let raw = exif.buf();
            off.checked_add(len)
                .filter(|&end| end <= raw.len())
                .map(|end| raw[off..end].to_vec())
        }
        _ => None,
    };

    (orientation, thumb)
}

fn apply_exif_orientation(img: DynamicImage, orientation: u16) -> DynamicImage {
    match orientation {
        2 => img.fliph(),
        3 => img.rotate180(),
        4 => img.flipv(),
        5 => img.rotate90().fliph(),
        6 => img.rotate90(),
        7 => img.rotate270().fliph(),
        8 => img.rotate270(),
        _ => img,
    }
}

fn resize_to_rgba(
    img: DynamicImage,
    max_side: u32,
    algorithm: ResizeAlg,
) -> Result<DecodedImage, PhotoCoreError> {
    let (src_w, src_h) = img.dimensions();
    if src_w == 0 || src_h == 0 {
        return Err(PhotoCoreError::Decode {
            detail: "Image has zero dimensions".to_string(),
        });
    }

    let longest = src_w.max(src_h);
    if max_side == 0 || longest <= max_side {
        let rgba = img.to_rgba8();
        let (w, h) = rgba.dimensions();
        return Ok(DecodedImage {
            width: w,
            height: h,
            rgba_bytes: rgba.into_raw(),
        });
    }

    let scale = max_side as f64 / longest as f64;
    let dst_w = ((src_w as f64 * scale).round() as u32).max(1);
    let dst_h = ((src_h as f64 * scale).round() as u32).max(1);

    let rgba_src = DynamicImage::ImageRgba8(img.to_rgba8());
    let pixel_type = rgba_src.pixel_type().ok_or_else(|| PhotoCoreError::Decode {
        detail: "Unsupported pixel layout".to_string(),
    })?;

    let mut dst_image = ResizeImage::new(dst_w, dst_h, pixel_type);
    let mut resizer = Resizer::new();
    resizer
        .resize(&rgba_src, &mut dst_image, &ResizeOptions::new().resize_alg(algorithm))
        .map_err(|e| PhotoCoreError::Decode {
            detail: format!("Resize failed: {e}"),
        })?;

    Ok(DecodedImage {
        width: dst_w,
        height: dst_h,
        rgba_bytes: dst_image.into_vec(),
    })
}

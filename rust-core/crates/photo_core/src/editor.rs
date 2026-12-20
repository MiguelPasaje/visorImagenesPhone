use std::io::Cursor;

use fast_image_resize::{images::Image as ResizeImage, IntoImageView, ResizeAlg, ResizeOptions, Resizer};
use image::{DynamicImage, GenericImageView, ImageFormat, RgbaImage};
use rayon::prelude::*;

use crate::decoder::inspect_exif;
use crate::error::PhotoCoreError;
use crate::models::{DecodedImage, EditParams, HistogramData};

pub fn compute_histogram(img: &DecodedImage) -> HistogramData {
    let mut r = vec![0u32; 64];
    let mut g = vec![0u32; 64];
    let mut b = vec![0u32; 64];
    let mut luma = vec![0u32; 64];

    for px in img.rgba_bytes.chunks_exact(4) {
        let rv = px[0] as usize;
        let gv = px[1] as usize;
        let bv = px[2] as usize;
        let lv = (rv * 54 + gv * 183 + bv * 19) >> 8;
        r[rv >> 2] += 1;
        g[gv >> 2] += 1;
        b[bv >> 2] += 1;
        luma[lv.min(255) >> 2] += 1;
    }

    HistogramData { r, g, b, luma }
}

pub fn apply_edits_bytes(
    bytes: &[u8],
    params: &EditParams,
    preview_max_dim: Option<u32>,
) -> Result<DecodedImage, PhotoCoreError> {
    let (orientation, _) = inspect_exif(bytes);
    let img = image::load_from_memory(bytes).map_err(|e| PhotoCoreError::Decode {
        detail: format!("Failed to decode image for editing: {e}"),
    })?;
    let mut current = apply_orientation(img, orientation);

    if let Some(max_dim) = preview_max_dim {
        current = downscale_if_needed(current, max_dim)?;
    }

    current = apply_geometry_and_color(current, params);
    let rgba = current.to_rgba8();
    let (w, h) = rgba.dimensions();
    Ok(DecodedImage {
        width: w,
        height: h,
        rgba_bytes: rgba.into_raw(),
    })
}

pub fn save_edited_jpeg(
    bytes: &[u8],
    params: &EditParams,
    out_path: &str,
) -> Result<(), PhotoCoreError> {
    let edited = apply_edits_bytes(bytes, params, None)?;
    let rgba = RgbaImage::from_raw(edited.width, edited.height, edited.rgba_bytes)
        .ok_or_else(|| PhotoCoreError::Decode {
            detail: "Invalid edited pixel buffer".to_string(),
        })?;
    let rgb = DynamicImage::ImageRgba8(rgba).into_rgb8();
    let mut out = Cursor::new(Vec::new());
    DynamicImage::ImageRgb8(rgb)
        .write_to(&mut out, ImageFormat::Jpeg)
        .map_err(|e| PhotoCoreError::Decode {
            detail: format!("Failed to encode edited JPEG: {e}"),
        })?;
    std::fs::write(out_path, out.into_inner())?;
    Ok(())
}

struct EffectiveTone {
    brightness: f32,
    contrast: f32,
    saturation: f32,
    warmth: f32,
    sharpness: f32,
    smooth: f32,
    vignette: f32,
    fade: f32,
}

fn resolve_tone(params: &EditParams) -> EffectiveTone {
    // Base presets: 0=Normal, 1=Belleza, 2=Vívido, 3=Cálido, 4=Frío, 5=B&N Pro, 6=Cine
    let (pb, pc, ps, pw, psh, psm, pv, pf) = match params.filter_preset {
        1 => (0.04, 1.05, 1.08, 0.12, 0.05, 0.55, 0.05, 0.0),
        2 => (0.02, 1.18, 1.32, 0.05, 0.25, 0.0, 0.0, 0.0),
        3 => (0.02, 1.05, 1.10, 0.36, 0.0, 0.0, 0.05, 0.0),
        4 => (0.0, 1.08, 0.92, -0.34, 0.05, 0.0, 0.08, 0.0),
        5 => (0.0, 1.26, 0.0, 0.0, 0.15, 0.0, 0.12, 0.0),
        6 => (-0.02, 1.14, 0.85, 0.16, 0.0, 0.0, 0.34, 14.0),
        _ => (0.0, 1.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0),
    };

    let sat = if params.filter_preset == 5 {
        0.0
    } else {
        (params.saturation * ps).clamp(0.0, 2.5)
    };

    EffectiveTone {
        brightness: (params.brightness + pb).clamp(-1.0, 1.0),
        contrast: (params.contrast * pc).clamp(0.2, 2.5),
        saturation: sat,
        warmth: (params.warmth + pw).clamp(-1.0, 1.0),
        sharpness: (params.sharpness + psh).clamp(0.0, 1.5),
        smooth: (params.smooth + psm).clamp(0.0, 1.0),
        vignette: (params.vignette + pv).clamp(0.0, 1.0),
        fade: pf,
    }
}

fn apply_geometry_and_color(mut img: DynamicImage, params: &EditParams) -> DynamicImage {
    // 1. Crop normalized [0..1]
    let cl = params.crop_left.clamp(0.0, 0.95);
    let ct = params.crop_top.clamp(0.0, 0.95);
    let cr = params.crop_right.clamp(cl + 0.05, 1.0);
    let cb = params.crop_bottom.clamp(ct + 0.05, 1.0);

    if cl > 0.001 || ct > 0.001 || cr < 0.999 || cb < 0.999 {
        let (w, h) = img.dimensions();
        let x = ((cl * w as f32).round() as u32).min(w.saturating_sub(1));
        let y = ((ct * h as f32).round() as u32).min(h.saturating_sub(1));
        let cw = (((cr - cl) * w as f32).round() as u32).max(1).min(w - x);
        let ch = (((cb - ct) * h as f32).round() as u32).max(1).min(h - y);
        img = img.crop_imm(x, y, cw, ch);
    }

    // 2. Rotate & flip
    img = match params.rotate_90_steps % 4 {
        1 => img.rotate90(),
        2 => img.rotate180(),
        3 => img.rotate270(),
        _ => img,
    };
    if params.flip_h {
        img = img.fliph();
    }
    if params.flip_v {
        img = img.flipv();
    }

    let tone = resolve_tone(params);
    let mut rgba = img.to_rgba8();

    // 3. Edge-preserving beauty smooth (bilateral approximation)
    if tone.smooth > 0.01 {
        rgba = apply_edge_preserving_smooth(&rgba, tone.smooth);
    }

    // 4. Unsharp mask / sharpness
    if tone.sharpness > 0.01 {
        rgba = apply_unsharp(&rgba, tone.sharpness);
    }

    // 5. Parallel tone, warmth, saturation, fade & vignette
    let need_pixel_pass = tone.brightness.abs() > 0.005
        || (tone.contrast - 1.0).abs() > 0.005
        || (tone.saturation - 1.0).abs() > 0.005
        || tone.warmth.abs() > 0.005
        || tone.vignette > 0.005
        || tone.fade > 0.01;

    if need_pixel_pass {
        let (w, h) = rgba.dimensions();
        let w_f = (w as f32).max(1.0);
        let h_f = (h as f32).max(1.0);
        let brightness_offset = tone.brightness * 255.0;
        let warmth_shift = tone.warmth * 36.0;
        let stride = (w as usize) * 4;

        rgba.as_mut()
            .par_chunks_mut(stride)
            .enumerate()
            .for_each(|(y, row)| {
                let ny = (y as f32 / h_f) * 2.0 - 1.0;
                let ny2 = ny * ny;
                for (x, px) in row.chunks_exact_mut(4).enumerate() {
                    let mut r = px[0] as f32 + warmth_shift;
                    let mut g = px[1] as f32 + warmth_shift * 0.15;
                    let mut b = px[2] as f32 - warmth_shift;

                    r = (r - 128.0) * tone.contrast + 128.0 + brightness_offset;
                    g = (g - 128.0) * tone.contrast + 128.0 + brightness_offset;
                    b = (b - 128.0) * tone.contrast + 128.0 + brightness_offset;

                    if (tone.saturation - 1.0).abs() > 0.005 {
                        let luma = 0.2126 * r + 0.7152 * g + 0.0722 * b;
                        r = luma + (r - luma) * tone.saturation;
                        g = luma + (g - luma) * tone.saturation;
                        b = luma + (b - luma) * tone.saturation;
                    }

                    if tone.fade > 0.01 {
                        r = r.max(tone.fade);
                        g = g.max(tone.fade * 0.95);
                        b = b.max(tone.fade * 1.1);
                    }

                    if tone.vignette > 0.005 {
                        let nx = (x as f32 / w_f) * 2.0 - 1.0;
                        let dist2 = (nx * nx + ny2) * 0.5;
                        let vig = (1.0 - dist2 * tone.vignette * 0.85).clamp(0.15, 1.0);
                        r *= vig;
                        g *= vig;
                        b *= vig;
                    }

                    px[0] = r.clamp(0.0, 255.0) as u8;
                    px[1] = g.clamp(0.0, 255.0) as u8;
                    px[2] = b.clamp(0.0, 255.0) as u8;
                }
            });
    }

    DynamicImage::ImageRgba8(rgba)
}

/// Softens skin/surface textures while keeping strong edges sharp.
fn apply_edge_preserving_smooth(src: &RgbaImage, strength: f32) -> RgbaImage {
    let (w, h) = src.dimensions();
    if w < 5 || h < 5 {
        return src.clone();
    }
    let w_usize = w as usize;
    let h_usize = h as usize;
    let raw = src.as_raw();
    let mut out = raw.clone();
    let threshold = 32i32;

    out.par_chunks_mut(w_usize * 4)
        .enumerate()
        .for_each(|(y, dst_row)| {
            if y < 2 || y + 2 >= h_usize {
                return;
            }
            for x in 2..(w_usize - 2) {
                let c_idx = (y * w_usize + x) * 4;
                let cr = raw[c_idx] as i32;
                let cg = raw[c_idx + 1] as i32;
                let cb = raw[c_idx + 2] as i32;

                let mut sum_r = cr * 2;
                let mut sum_g = cg * 2;
                let mut sum_b = cb * 2;
                let mut weight_sum = 2i32;

                for dy in [-2isize, -1, 0, 1, 2] {
                    let ny = (y as isize + dy) as usize;
                    for dx in [-2isize, -1, 0, 1, 2] {
                        if dx == 0 && dy == 0 {
                            continue;
                        }
                        let nx = (x as isize + dx) as usize;
                        let n_idx = (ny * w_usize + nx) * 4;
                        let nr = raw[n_idx] as i32;
                        let ng = raw[n_idx + 1] as i32;
                        let nb = raw[n_idx + 2] as i32;
                        let diff = (cr - nr).abs() + (cg - ng).abs() + (cb - nb).abs();
                        if diff <= threshold * 3 {
                            sum_r += nr;
                            sum_g += ng;
                            sum_b += nb;
                            weight_sum += 1;
                        }
                    }
                }

                let avg_r = (sum_r / weight_sum) as f32;
                let avg_g = (sum_g / weight_sum) as f32;
                let avg_b = (sum_b / weight_sum) as f32;
                let dst_idx = x * 4;
                dst_row[dst_idx] = (cr as f32 + (avg_r - cr as f32) * strength).clamp(0.0, 255.0) as u8;
                dst_row[dst_idx + 1] = (cg as f32 + (avg_g - cg as f32) * strength).clamp(0.0, 255.0) as u8;
                dst_row[dst_idx + 2] = (cb as f32 + (avg_b - cb as f32) * strength).clamp(0.0, 255.0) as u8;
            }
        });

    RgbaImage::from_raw(w, h, out).unwrap_or_else(|| src.clone())
}

fn apply_unsharp(src: &RgbaImage, amount: f32) -> RgbaImage {
    let (w, h) = src.dimensions();
    if w < 3 || h < 3 {
        return src.clone();
    }
    let w_usize = w as usize;
    let h_usize = h as usize;
    let raw = src.as_raw();
    let mut out = raw.clone();
    let k = amount * 0.45;

    out.par_chunks_mut(w_usize * 4)
        .enumerate()
        .for_each(|(y, dst_row)| {
            if y == 0 || y + 1 >= h_usize {
                return;
            }
            for x in 1..(w_usize - 1) {
                let c = (y * w_usize + x) * 4;
                let up = ((y - 1) * w_usize + x) * 4;
                let dn = ((y + 1) * w_usize + x) * 4;
                let lf = (y * w_usize + (x - 1)) * 4;
                let rt = (y * w_usize + (x + 1)) * 4;
                let dst = x * 4;

                for ch in 0..3 {
                    let center = raw[c + ch] as f32;
                    let avg = (raw[up + ch] as f32 + raw[dn + ch] as f32 + raw[lf + ch] as f32 + raw[rt + ch] as f32) * 0.25;
                    let sharp = center + (center - avg) * (k * 4.0);
                    dst_row[dst + ch] = sharp.clamp(0.0, 255.0) as u8;
                }
            }
        });

    RgbaImage::from_raw(w, h, out).unwrap_or_else(|| src.clone())
}

fn downscale_if_needed(img: DynamicImage, max_side: u32) -> Result<DynamicImage, PhotoCoreError> {
    let (w, h) = img.dimensions();
    let longest = w.max(h);
    if max_side == 0 || longest <= max_side {
        return Ok(img);
    }
    let scale = max_side as f64 / longest as f64;
    let dst_w = ((w as f64 * scale).round() as u32).max(1);
    let dst_h = ((h as f64 * scale).round() as u32).max(1);

    let rgba_src = DynamicImage::ImageRgba8(img.to_rgba8());
    let pixel_type = rgba_src.pixel_type().ok_or_else(|| PhotoCoreError::Decode {
        detail: "Unsupported pixel layout".to_string(),
    })?;
    let mut dst = ResizeImage::new(dst_w, dst_h, pixel_type);
    Resizer::new()
        .resize(
            &rgba_src,
            &mut dst,
            &ResizeOptions::new().resize_alg(ResizeAlg::Convolution(fast_image_resize::FilterType::Bilinear)),
        )
        .map_err(|e| PhotoCoreError::Decode {
            detail: format!("Preview resize failed: {e}"),
        })?;

    let buf = RgbaImage::from_raw(dst_w, dst_h, dst.into_vec()).ok_or_else(|| {
        PhotoCoreError::Decode {
            detail: "Invalid resized preview".to_string(),
        }
    })?;
    Ok(DynamicImage::ImageRgba8(buf))
}

fn apply_orientation(img: DynamicImage, orientation: u16) -> DynamicImage {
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

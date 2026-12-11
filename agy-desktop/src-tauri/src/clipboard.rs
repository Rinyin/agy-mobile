use base64::Engine as _;
use chrono::Local;
use serde::Serialize;
use std::io::Read;
use std::path::{Path, PathBuf};

use crate::security::validate_safe_user_path;

/// Maximum per-file clipboard image/attachment size (20 MiB).
pub const MAX_CLIPBOARD_ATTACHMENT_BYTES: usize = 20 * 1024 * 1024;
/// Maximum single bitmap dimension (width or height).
pub const MAX_BITMAP_DIMENSION: u32 = 16_384;
/// Maximum total pixel count (64 MP) to protect against malformed DIB headers.
pub const MAX_BITMAP_PIXELS: u64 = 64_000_000;

const PNG_SIGNATURE: &[u8; 8] = b"\x89PNG\r\n\x1a\n";
const BI_RGB: u32 = 0;
const BI_BITFIELDS: u32 = 3;
const BI_ALPHABITFIELDS: u32 = 6;

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
pub struct ClipboardAttachment {
    pub file_name: String,
    pub mime_type: String,
    pub base64_data: String,
    pub file_path: Option<String>,
}

/// Validates the canonical 8-byte PNG file signature (`\x89PNG\r\n\x1a\n`).
pub fn is_valid_png_signature(bytes: &[u8]) -> bool {
    bytes.len() >= PNG_SIGNATURE.len() && &bytes[..PNG_SIGNATURE.len()] == PNG_SIGNATURE
}

/// Generates a clean timestamped filename such as `pasted-image-20261201-170530.png`.
pub fn timestamped_pasted_image_name(ext: &str) -> String {
    let clean_ext = ext.trim_start_matches('.').to_ascii_lowercase();
    let suffix = if clean_ext.is_empty() {
        "png"
    } else {
        clean_ext.as_str()
    };
    let stamp = Local::now().format("%Y%m%d-%H%M%S");
    format!("pasted-image-{stamp}.{suffix}")
}

/// Maps supported image file extensions (case-insensitive) to canonical MIME types.
pub fn mime_type_for_image_ext(path: &Path) -> Option<&'static str> {
    let ext = path.extension()?.to_str()?.to_ascii_lowercase();
    match ext.as_str() {
        "png" => Some("image/png"),
        "jpg" | "jpeg" => Some("image/jpeg"),
        "webp" => Some("image/webp"),
        "gif" => Some("image/gif"),
        "bmp" => Some("image/bmp"),
        _ => None,
    }
}

/// Pure, cross-platform helper that processes Explorer `CF_HDROP` file paths:
/// 1. STRICT agy ToS compliance: rejects ANY `~/.gemini` / `%USERPROFILE%\.gemini` path
///    via `validate_safe_user_path` BEFORE touching disk.
/// 2. Filters to supported image extensions (`.png`, `.jpg`, `.jpeg`, `.webp`, `.gif`, `.bmp`).
/// 3. Enforces the 20 MiB per-file size cap and encodes each image as base64.
pub fn process_hdrop_paths(paths: &[PathBuf]) -> Result<Vec<ClipboardAttachment>, String> {
    let mut attachments = Vec::new();

    for path in paths {
        let raw_str = path.to_string_lossy().into_owned();
        if raw_str.trim().is_empty() {
            continue;
        }

        // Strict ToS guard BEFORE any filesystem inspection.
        let safe_path = validate_safe_user_path(&raw_str)?;

        let Some(mime_type) = mime_type_for_image_ext(&safe_path) else {
            continue;
        };

        let meta = match std::fs::metadata(&safe_path) {
            Ok(m) => m,
            Err(_) => continue,
        };
        if !meta.is_file() || meta.len() == 0 {
            continue;
        }
        if meta.len() > MAX_CLIPBOARD_ATTACHMENT_BYTES as u64 {
            return Err(format!(
                "Clipboard image {:?} exceeds the 20 MiB limit ({} bytes).",
                safe_path.file_name().unwrap_or_default(),
                meta.len()
            ));
        }

        let file = std::fs::File::open(&safe_path)
            .map_err(|e| format!("Failed to read clipboard image {raw_str:?}: {e}"))?;
        let mut bytes = Vec::with_capacity((meta.len() as usize).min(MAX_CLIPBOARD_ATTACHMENT_BYTES));
        file.take((MAX_CLIPBOARD_ATTACHMENT_BYTES as u64) + 1)
            .read_to_end(&mut bytes)
            .map_err(|e| format!("Failed to read clipboard image {raw_str:?}: {e}"))?;

        if bytes.is_empty() {
            continue;
        }
        if bytes.len() > MAX_CLIPBOARD_ATTACHMENT_BYTES {
            return Err(format!(
                "Clipboard image {:?} exceeds the 20 MiB limit.",
                safe_path.file_name().unwrap_or_default()
            ));
        }

        let file_name = safe_path
            .file_name()
            .and_then(|n| n.to_str())
            .filter(|n| !n.trim().is_empty())
            .map(|n| n.to_string())
            .unwrap_or_else(|| timestamped_pasted_image_name("png"));

        let base64_data = base64::engine::general_purpose::STANDARD.encode(&bytes);
        attachments.push(ClipboardAttachment {
            file_name,
            mime_type: mime_type.to_string(),
            base64_data,
            file_path: Some(raw_str),
        });
    }

    Ok(attachments)
}

/// Validates raw bytes from Windows' registered `"PNG"` clipboard format and wraps
/// them into a `ClipboardAttachment`.
pub fn process_raw_png_bytes(bytes: &[u8]) -> Result<ClipboardAttachment, String> {
    if bytes.is_empty() {
        return Err("Clipboard PNG payload is empty.".to_string());
    }
    if bytes.len() > MAX_CLIPBOARD_ATTACHMENT_BYTES {
        return Err(format!(
            "Clipboard PNG exceeds the 20 MiB limit ({} bytes).",
            bytes.len()
        ));
    }
    if !is_valid_png_signature(bytes) {
        return Err("Clipboard PNG payload has an invalid PNG signature.".to_string());
    }
    Ok(ClipboardAttachment {
        file_name: timestamped_pasted_image_name("png"),
        mime_type: "image/png".to_string(),
        base64_data: base64::engine::general_purpose::STANDARD.encode(bytes),
        file_path: None,
    })
}

/// Pure, cross-platform Windows DIB (`CF_DIB` / `CF_DIBV5`) decoder and PNG encoder.
///
/// Supports:
/// - 32bpp `BI_RGB` and `BI_BITFIELDS` / `BI_ALPHABITFIELDS` (automatically promotes
///   Windows GDI all-zero alpha channels to opaque 255)
/// - 24bpp `BI_RGB`
/// - 16bpp `BI_RGB` (RGB555) and `BI_BITFIELDS` (e.g. RGB565)
/// - 8bpp palette-indexed `BI_RGB`
/// - Both bottom-up (`biHeight > 0`) and top-down (`biHeight < 0`) scanline orders
/// - Safe dimension bounds (`<= 16384` per axis, `<= 64,000,000` pixels)
pub fn parse_dib_to_png(dib: &[u8]) -> Result<Vec<u8>, String> {
    if dib.len() < 40 {
        return Err("DIB payload is smaller than BITMAPINFOHEADER (40 bytes).".to_string());
    }

    let header_size = read_u32_le(dib, 0) as usize;
    if header_size < 40 || header_size > dib.len() {
        return Err(format!("Invalid DIB header size: {header_size}."));
    }

    let raw_width = read_i32_le(dib, 4);
    let raw_height = read_i32_le(dib, 8);
    let planes = read_u16_le(dib, 12);
    let bit_count = read_u16_le(dib, 14);
    let compression = read_u32_le(dib, 16);
    let clr_used = read_u32_le(dib, 32);

    if raw_width <= 0 || raw_height == 0 {
        return Err(format!(
            "Invalid DIB dimensions: width={raw_width}, height={raw_height}."
        ));
    }
    if planes != 1 {
        return Err(format!("Unsupported DIB planes value: {planes}."));
    }

    let width = raw_width as u32;
    let height = raw_height.unsigned_abs();
    let top_down = raw_height < 0;

    if width > MAX_BITMAP_DIMENSION || height > MAX_BITMAP_DIMENSION {
        return Err(format!(
            "DIB dimensions {width}x{height} exceed maximum allowed dimension ({MAX_BITMAP_DIMENSION})."
        ));
    }
    let pixel_count = (width as u64).saturating_mul(height as u64);
    if pixel_count == 0 || pixel_count > MAX_BITMAP_PIXELS {
        return Err(format!(
            "DIB pixel count ({pixel_count}) exceeds safe maximum ({MAX_BITMAP_PIXELS})."
        ));
    }

    let (r_mask, g_mask, b_mask, a_mask, extra_mask_bytes): (u32, u32, u32, u32, usize) =
        match compression {
            BI_RGB => match bit_count {
                8 => (0, 0, 0, 0, 0),
                16 => (0x7C00, 0x03E0, 0x001F, 0, 0),
                24 => (0x00FF_0000, 0x0000_FF00, 0x0000_00FF, 0, 0),
                32 => (0x00FF_0000, 0x0000_FF00, 0x0000_00FF, 0xFF00_0000, 0),
                other => return Err(format!("Unsupported BI_RGB bit depth: {other}bpp.")),
            },
            BI_BITFIELDS | BI_ALPHABITFIELDS => {
                if bit_count != 16 && bit_count != 32 {
                    return Err(format!(
                        "BI_BITFIELDS is only valid for 16bpp or 32bpp DIBs (got {bit_count}bpp)."
                    ));
                }
                if header_size == 40 {
                    let mask_bytes = if compression == BI_ALPHABITFIELDS { 16 } else { 12 };
                    if dib.len() < header_size + mask_bytes {
                        return Err("Truncated DIB bitfield masks.".to_string());
                    }
                    let rm = read_u32_le(dib, 40);
                    let gm = read_u32_le(dib, 44);
                    let bm = read_u32_le(dib, 48);
                    let am = if compression == BI_ALPHABITFIELDS {
                        read_u32_le(dib, 52)
                    } else {
                        0
                    };
                    (rm, gm, bm, am, mask_bytes)
                } else if header_size >= 52 {
                    // BITMAPV2/V3/V4/V5 embed channel masks inside the header itself.
                    let rm = read_u32_le(dib, 40);
                    let gm = read_u32_le(dib, 44);
                    let bm = read_u32_le(dib, 48);
                    let am = if header_size >= 56 {
                        read_u32_le(dib, 52)
                    } else {
                        0
                    };
                    (rm, gm, bm, am, 0)
                } else {
                    return Err(format!(
                        "Invalid DIB header size {header_size} for BI_BITFIELDS."
                    ));
                }
            }
            other => {
                return Err(format!("Unsupported DIB compression method: {other}."));
            }
        };

    let palette_entries: usize = if bit_count == 8 {
        let count = if clr_used > 0 { clr_used as usize } else { 256 };
        if count == 0 || count > 256 {
            return Err(format!("Invalid 8bpp DIB palette entry count: {count}."));
        }
        count
    } else if clr_used > 0 {
        let count = clr_used as usize;
        if count > 4096 {
            return Err(format!("Excessive DIB color table size: {count}."));
        }
        count
    } else {
        0
    };

    let palette_offset = header_size
        .checked_add(extra_mask_bytes)
        .ok_or_else(|| "DIB offset overflow.".to_string())?;
    let palette_bytes = palette_entries
        .checked_mul(4)
        .ok_or_else(|| "DIB palette size overflow.".to_string())?;
    let pixel_offset = palette_offset
        .checked_add(palette_bytes)
        .ok_or_else(|| "DIB pixel offset overflow.".to_string())?;

    if pixel_offset > dib.len() {
        return Err("DIB payload truncated before pixel data.".to_string());
    }

    let bits_per_row = (width as u64)
        .checked_mul(bit_count as u64)
        .ok_or_else(|| "DIB row stride overflow.".to_string())?;
    let row_stride = (((bits_per_row + 31) / 32) * 4) as usize;
    let total_pixel_bytes = row_stride
        .checked_mul(height as usize)
        .ok_or_else(|| "DIB pixel buffer size overflow.".to_string())?;
    let pixel_end = pixel_offset
        .checked_add(total_pixel_bytes)
        .ok_or_else(|| "DIB pixel buffer end overflow.".to_string())?;

    if pixel_end > dib.len() {
        return Err(format!(
            "DIB pixel data truncated: need {pixel_end} bytes, got {}.",
            dib.len()
        ));
    }

    let palette = &dib[palette_offset..palette_offset + palette_bytes];
    let pixel_data = &dib[pixel_offset..pixel_end];

    let rgba_len = (width as usize)
        .checked_mul(height as usize)
        .and_then(|px| px.checked_mul(4))
        .ok_or_else(|| "RGBA buffer allocation overflow.".to_string())?;
    let mut rgba = vec![0u8; rgba_len];

    let mut any_nonzero_alpha = false;

    for y in 0..(height as usize) {
        let src_y = if top_down { y } else { (height as usize) - 1 - y };
        let src_row = &pixel_data[src_y * row_stride..(src_y + 1) * row_stride];
        let dst_row = &mut rgba[y * (width as usize) * 4..(y + 1) * (width as usize) * 4];

        match bit_count {
            32 => {
                if compression == BI_RGB {
                    for x in 0..(width as usize) {
                        let s = x * 4;
                        let d = x * 4;
                        let b = src_row[s];
                        let g = src_row[s + 1];
                        let r = src_row[s + 2];
                        let a = src_row[s + 3];
                        if a != 0 {
                            any_nonzero_alpha = true;
                        }
                        dst_row[d] = r;
                        dst_row[d + 1] = g;
                        dst_row[d + 2] = b;
                        dst_row[d + 3] = a;
                    }
                } else {
                    for x in 0..(width as usize) {
                        let s = x * 4;
                        let d = x * 4;
                        let px = u32::from_le_bytes([
                            src_row[s],
                            src_row[s + 1],
                            src_row[s + 2],
                            src_row[s + 3],
                        ]);
                        let r = extract_masked_channel(px, r_mask);
                        let g = extract_masked_channel(px, g_mask);
                        let b = extract_masked_channel(px, b_mask);
                        let a = if a_mask != 0 {
                            let av = extract_masked_channel(px, a_mask);
                            if av != 0 {
                                any_nonzero_alpha = true;
                            }
                            av
                        } else {
                            255
                        };
                        dst_row[d] = r;
                        dst_row[d + 1] = g;
                        dst_row[d + 2] = b;
                        dst_row[d + 3] = a;
                    }
                }
            }
            24 => {
                for x in 0..(width as usize) {
                    let s = x * 3;
                    let d = x * 4;
                    dst_row[d] = src_row[s + 2];
                    dst_row[d + 1] = src_row[s + 1];
                    dst_row[d + 2] = src_row[s];
                    dst_row[d + 3] = 255;
                }
            }
            16 => {
                for x in 0..(width as usize) {
                    let s = x * 2;
                    let d = x * 4;
                    let px = u16::from_le_bytes([src_row[s], src_row[s + 1]]) as u32;
                    let r = extract_masked_channel(px, r_mask);
                    let g = extract_masked_channel(px, g_mask);
                    let b = extract_masked_channel(px, b_mask);
                    let a = if a_mask != 0 {
                        let av = extract_masked_channel(px, a_mask);
                        if av != 0 {
                            any_nonzero_alpha = true;
                        }
                        av
                    } else {
                        255
                    };
                    dst_row[d] = r;
                    dst_row[d + 1] = g;
                    dst_row[d + 2] = b;
                    dst_row[d + 3] = a;
                }
            }
            8 => {
                for x in 0..(width as usize) {
                    let idx = src_row[x] as usize;
                    let d = x * 4;
                    if idx < palette_entries {
                        let p = idx * 4;
                        dst_row[d] = palette[p + 2];
                        dst_row[d + 1] = palette[p + 1];
                        dst_row[d + 2] = palette[p];
                        dst_row[d + 3] = 255;
                    } else {
                        dst_row[d] = 0;
                        dst_row[d + 1] = 0;
                        dst_row[d + 2] = 0;
                        dst_row[d + 3] = 255;
                    }
                }
            }
            other => {
                return Err(format!("Unsupported DIB bit depth: {other}bpp."));
            }
        }
    }

    // Windows GDI screenshots often populate 32bpp BI_RGB (or BI_BITFIELDS with alpha mask)
    // with alpha == 0 for every single pixel. Promote all-zero alpha to opaque 255.
    let uses_alpha_channel =
        (bit_count == 32 && (compression == BI_RGB || a_mask != 0)) || (bit_count == 16 && a_mask != 0);
    if uses_alpha_channel && !any_nonzero_alpha {
        for px in rgba.chunks_exact_mut(4) {
            px[3] = 255;
        }
    }

    let png_bytes = encode_rgba_to_png(width, height, &rgba)?;
    if png_bytes.len() > MAX_CLIPBOARD_ATTACHMENT_BYTES {
        return Err(format!(
            "Encoded clipboard PNG exceeds the 20 MiB limit ({} bytes).",
            png_bytes.len()
        ));
    }
    Ok(png_bytes)
}

fn encode_rgba_to_png(width: u32, height: u32, rgba: &[u8]) -> Result<Vec<u8>, String> {
    let mut out = Vec::new();
    {
        let mut encoder = png::Encoder::new(&mut out, width, height);
        encoder.set_color(png::ColorType::Rgba);
        encoder.set_depth(png::BitDepth::Eight);
        let mut writer = encoder
            .write_header()
            .map_err(|e| format!("Failed to write PNG header: {e}"))?;
        writer
            .write_image_data(rgba)
            .map_err(|e| format!("Failed to encode PNG pixel data: {e}"))?;
        writer
            .finish()
            .map_err(|e| format!("Failed to finalize PNG stream: {e}"))?;
    }
    Ok(out)
}

fn extract_masked_channel(pixel: u32, mask: u32) -> u8 {
    if mask == 0 {
        return 0;
    }
    let shift = mask.trailing_zeros();
    let max_val = mask >> shift;
    if max_val == 0 {
        return 0;
    }
    let raw = (pixel & mask) >> shift;
    if max_val == 255 {
        raw as u8
    } else {
        (((raw as u64) * 255 + (max_val as u64) / 2) / (max_val as u64)).min(255) as u8
    }
}

fn read_u16_le(buf: &[u8], offset: usize) -> u16 {
    u16::from_le_bytes([buf[offset], buf[offset + 1]])
}

fn read_u32_le(buf: &[u8], offset: usize) -> u32 {
    u32::from_le_bytes([
        buf[offset],
        buf[offset + 1],
        buf[offset + 2],
        buf[offset + 3],
    ])
}

fn read_i32_le(buf: &[u8], offset: usize) -> i32 {
    i32::from_le_bytes([
        buf[offset],
        buf[offset + 1],
        buf[offset + 2],
        buf[offset + 3],
    ])
}

/// Reads image attachments from the native OS clipboard (Windows Win32 implementation).
/// Returns an empty `Vec` when no supported image/file attachment is present on the clipboard.
pub fn read_clipboard_attachments() -> Result<Vec<ClipboardAttachment>, String> {
    #[cfg(windows)]
    {
        win32::read_windows_clipboard_attachments()
    }
    #[cfg(not(windows))]
    {
        Ok(Vec::new())
    }
}

#[cfg(windows)]
mod win32 {
    use super::*;
    use std::ffi::OsString;
    use std::os::windows::ffi::OsStringExt;
    use std::ptr;
    use std::time::Duration;
    use windows_sys::Win32::Foundation::HGLOBAL;
    use windows_sys::Win32::System::DataExchange::{
        CloseClipboard, GetClipboardData, IsClipboardFormatAvailable, OpenClipboard,
        RegisterClipboardFormatW,
    };
    use windows_sys::Win32::System::Memory::{GlobalLock, GlobalSize, GlobalUnlock};
    use windows_sys::Win32::UI::Shell::{DragQueryFileW, HDROP};

    const CF_DIB: u32 = 8;
    const CF_HDROP: u32 = 15;
    const CF_DIBV5: u32 = 17;

    struct ClipboardGuard;

    impl ClipboardGuard {
        fn open() -> Result<Self, String> {
            for attempt in 0..5 {
                let opened = unsafe { OpenClipboard(ptr::null_mut()) };
                if opened != 0 {
                    return Ok(Self);
                }
                if attempt < 4 {
                    std::thread::sleep(Duration::from_millis(15));
                }
            }
            Err("Unable to open Windows clipboard (locked by another application).".to_string())
        }
    }

    impl Drop for ClipboardGuard {
        fn drop(&mut self) {
            unsafe {
                let _ = CloseClipboard();
            }
        }
    }

    struct GlobalLockGuard {
        handle: HGLOBAL,
        ptr: *const u8,
        len: usize,
    }

    impl GlobalLockGuard {
        fn lock(handle: HGLOBAL) -> Result<Self, String> {
            if handle.is_null() {
                return Err("Clipboard handle is null.".to_string());
            }
            let size = unsafe { GlobalSize(handle) };
            if size == 0 {
                return Err("Clipboard global memory block is empty.".to_string());
            }
            let locked = unsafe { GlobalLock(handle) };
            if locked.is_null() {
                return Err("GlobalLock failed on clipboard handle.".to_string());
            }
            Ok(Self {
                handle,
                ptr: locked as *const u8,
                len: size,
            })
        }

        fn as_slice(&self) -> &[u8] {
            unsafe { std::slice::from_raw_parts(self.ptr, self.len) }
        }
    }

    impl Drop for GlobalLockGuard {
        fn drop(&mut self) {
            unsafe {
                let _ = GlobalUnlock(self.handle);
            }
        }
    }

    pub fn read_windows_clipboard_attachments() -> Result<Vec<ClipboardAttachment>, String> {
        let _clip = ClipboardGuard::open()?;

        // 1. Explorer copied files (CF_HDROP)
        if unsafe { IsClipboardFormatAvailable(CF_HDROP) } != 0 {
            let handle = unsafe { GetClipboardData(CF_HDROP) };
            if !handle.is_null() {
                let hdrop = handle as HDROP;
                let count = unsafe { DragQueryFileW(hdrop, 0xFFFF_FFFF, ptr::null_mut(), 0) };
                if count > 0 {
                    let mut paths = Vec::with_capacity(count as usize);
                    for idx in 0..count {
                        let chars = unsafe { DragQueryFileW(hdrop, idx, ptr::null_mut(), 0) };
                        if chars == 0 {
                            continue;
                        }
                        let mut buf = vec![0u16; (chars as usize) + 1];
                        let written =
                            unsafe { DragQueryFileW(hdrop, idx, buf.as_mut_ptr(), buf.len() as u32) };
                        if written > 0 {
                            let os = OsString::from_wide(&buf[..written as usize]);
                            paths.push(PathBuf::from(os));
                        }
                    }
                    let files = process_hdrop_paths(&paths)?;
                    if !files.is_empty() {
                        return Ok(files);
                    }
                }
            }
        }

        // 2. Registered "PNG" clipboard format (Chromium, Edge, Snipaste, Figma, etc.)
        let png_format_name: [u16; 4] = ['P' as u16, 'N' as u16, 'G' as u16, 0];
        let png_fmt = unsafe { RegisterClipboardFormatW(png_format_name.as_ptr()) };
        if png_fmt != 0 && unsafe { IsClipboardFormatAvailable(png_fmt) } != 0 {
            let handle = unsafe { GetClipboardData(png_fmt) };
            if !handle.is_null() {
                if let Ok(lock) = GlobalLockGuard::lock(handle as HGLOBAL) {
                    if let Ok(att) = process_raw_png_bytes(lock.as_slice()) {
                        return Ok(vec![att]);
                    }
                }
            }
        }

        // 3. CF_DIBV5 then CF_DIB (Snipping Tool Win+Shift+S, Snipaste, WeChat/QQ screenshots)
        let mut last_dib_err: Option<String> = None;
        for fmt in [CF_DIBV5, CF_DIB] {
            if unsafe { IsClipboardFormatAvailable(fmt) } != 0 {
                let handle = unsafe { GetClipboardData(fmt) };
                if !handle.is_null() {
                    match GlobalLockGuard::lock(handle as HGLOBAL)
                        .and_then(|lock| parse_dib_to_png(lock.as_slice()))
                    {
                        Ok(png_bytes) => {
                            return Ok(vec![ClipboardAttachment {
                                file_name: timestamped_pasted_image_name("png"),
                                mime_type: "image/png".to_string(),
                                base64_data: base64::engine::general_purpose::STANDARD
                                    .encode(&png_bytes),
                                file_path: None,
                            }]);
                        }
                        Err(err) => {
                            last_dib_err = Some(err);
                        }
                    }
                }
            }
        }
        if let Some(err) = last_dib_err {
            return Err(err);
        }

        Ok(Vec::new())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    fn decode_png_rgba(png_bytes: &[u8]) -> (u32, u32, Vec<u8>) {
        assert!(is_valid_png_signature(png_bytes));
        let decoder = png::Decoder::new(Cursor::new(png_bytes));
        let mut reader = decoder.read_info().expect("valid PNG header");
        let mut buf = vec![0; reader.output_buffer_size().expect("output buffer size")];
        let info = reader.next_frame(&mut buf).expect("valid PNG frame");
        buf.truncate(info.buffer_size());
        (info.width, info.height, buf)
    }

    fn make_bitmap_info_header(
        header_size: u32,
        width: i32,
        height: i32,
        bit_count: u16,
        compression: u32,
        clr_used: u32,
    ) -> Vec<u8> {
        let mut h = vec![0u8; header_size as usize];
        h[0..4].copy_from_slice(&header_size.to_le_bytes());
        h[4..8].copy_from_slice(&width.to_le_bytes());
        h[8..12].copy_from_slice(&height.to_le_bytes());
        h[12..14].copy_from_slice(&1u16.to_le_bytes()); // biPlanes
        h[14..16].copy_from_slice(&bit_count.to_le_bytes());
        h[16..20].copy_from_slice(&compression.to_le_bytes());
        h[32..36].copy_from_slice(&clr_used.to_le_bytes());
        h
    }

    #[test]
    fn decodes_32bpp_bi_rgb_all_zero_alpha_bottom_up_as_opaque() {
        // 2x2 bottom-up 32bpp BI_RGB with Windows GDI all-zero alpha:
        // Bottom row (y=1): Blue, Yellow
        // Top row    (y=0): Red,  Green
        let mut dib = make_bitmap_info_header(40, 2, 2, 32, BI_RGB, 0);
        // Row 0 in DIB = bottom row (y=1): [B, G, R, A=0]
        dib.extend_from_slice(&[255, 0, 0, 0, 0, 255, 255, 0]);
        // Row 1 in DIB = top row (y=0): Red (R=255), Green (G=255)
        dib.extend_from_slice(&[0, 0, 255, 0, 0, 255, 0, 0]);

        let png_bytes = parse_dib_to_png(&dib).expect("32bpp BI_RGB should encode");
        let (w, h, rgba) = decode_png_rgba(&png_bytes);
        assert_eq!((w, h), (2, 2));
        // Top-left (0,0) = Red, opaque
        assert_eq!(&rgba[0..4], &[255, 0, 0, 255]);
        // Top-right (1,0) = Green, opaque
        assert_eq!(&rgba[4..8], &[0, 255, 0, 255]);
        // Bottom-left (0,1) = Blue, opaque
        assert_eq!(&rgba[8..12], &[0, 0, 255, 255]);
        // Bottom-right (1,1) = Yellow, opaque
        assert_eq!(&rgba[12..16], &[255, 255, 0, 255]);
    }

    #[test]
    fn preserves_real_alpha_in_32bpp_bi_rgb_when_present() {
        let mut dib = make_bitmap_info_header(40, 2, -1, 32, BI_RGB, 0); // top-down 2x1
        // Pixel 0: semi-transparent red (a=128), Pixel 1: transparent pixel (a=0)
        dib.extend_from_slice(&[0, 0, 255, 128, 0, 255, 0, 0]);

        let png_bytes = parse_dib_to_png(&dib).expect("32bpp with real alpha");
        let (w, h, rgba) = decode_png_rgba(&png_bytes);
        assert_eq!((w, h), (2, 1));
        assert_eq!(&rgba[0..4], &[255, 0, 0, 128]);
        assert_eq!(&rgba[4..8], &[0, 255, 0, 0]);
    }

    #[test]
    fn decodes_32bpp_bi_bitfields_and_dibv5_top_down() {
        // BITMAPV5HEADER (124 bytes) with BI_BITFIELDS masks embedded inside header (offset 40..56)
        let mut dib = make_bitmap_info_header(124, 2, -1, 32, BI_BITFIELDS, 0);
        // RGBA masks: R=0x000000FF, G=0x0000FF00, B=0x00FF0000, A=0xFF000000
        dib[40..44].copy_from_slice(&0x0000_00FFu32.to_le_bytes());
        dib[44..48].copy_from_slice(&0x0000_FF00u32.to_le_bytes());
        dib[48..52].copy_from_slice(&0x00FF_0000u32.to_le_bytes());
        dib[52..56].copy_from_slice(&0xFF00_0000u32.to_le_bytes());
        // Pixel 0: R=0x12, G=0x34, B=0x56, A=0x00 (all-zero alpha -> promoted to 255)
        // Pixel 1: R=0xAB, G=0xCD, B=0xEF, A=0x00
        dib.extend_from_slice(&[0x12, 0x34, 0x56, 0x00, 0xAB, 0xCD, 0xEF, 0x00]);

        let png_bytes = parse_dib_to_png(&dib).expect("DIBV5 BI_BITFIELDS should encode");
        let (w, h, rgba) = decode_png_rgba(&png_bytes);
        assert_eq!((w, h), (2, 1));
        assert_eq!(&rgba[0..4], &[0x12, 0x34, 0x56, 255]);
        assert_eq!(&rgba[4..8], &[0xAB, 0xCD, 0xEF, 255]);
    }

    #[test]
    fn decodes_24bpp_bi_rgb_with_row_padding() {
        // 3x2 bottom-up 24bpp: each row is 3*3 = 9 bytes -> padded to 12 bytes (3 padding bytes)
        let mut dib = make_bitmap_info_header(40, 3, 2, 24, BI_RGB, 0);
        // Bottom row (y=1): White, Gray, Black + 3 pad bytes
        dib.extend_from_slice(&[255, 255, 255, 128, 128, 128, 0, 0, 0, 0, 0, 0]);
        // Top row (y=0): Red, Green, Blue + 3 pad bytes
        dib.extend_from_slice(&[0, 0, 255, 0, 255, 0, 255, 0, 0, 0, 0, 0]);

        let png_bytes = parse_dib_to_png(&dib).expect("24bpp BI_RGB should encode");
        let (w, h, rgba) = decode_png_rgba(&png_bytes);
        assert_eq!((w, h), (3, 2));
        // Top row
        assert_eq!(&rgba[0..4], &[255, 0, 0, 255]);
        assert_eq!(&rgba[4..8], &[0, 255, 0, 255]);
        assert_eq!(&rgba[8..12], &[0, 0, 255, 255]);
        // Bottom row
        assert_eq!(&rgba[12..16], &[255, 255, 255, 255]);
        assert_eq!(&rgba[16..20], &[128, 128, 128, 255]);
        assert_eq!(&rgba[20..24], &[0, 0, 0, 255]);
    }

    #[test]
    fn decodes_16bpp_rgb565_and_8bpp_palette() {
        // 16bpp BI_BITFIELDS RGB565 (2x1 top-down, row stride = 4 bytes)
        let mut dib16 = make_bitmap_info_header(40, 2, -1, 16, BI_BITFIELDS, 0);
        dib16.extend_from_slice(&0xF800u32.to_le_bytes()); // R
        dib16.extend_from_slice(&0x07E0u32.to_le_bytes()); // G
        dib16.extend_from_slice(&0x001Fu32.to_le_bytes()); // B
        dib16.extend_from_slice(&0xF800u16.to_le_bytes()); // pure red
        dib16.extend_from_slice(&0x001Fu16.to_le_bytes()); // pure blue

        let png16 = parse_dib_to_png(&dib16).expect("16bpp RGB565 should encode");
        let (w, h, rgba) = decode_png_rgba(&png16);
        assert_eq!((w, h), (2, 1));
        assert_eq!(&rgba[0..4], &[255, 0, 0, 255]);
        assert_eq!(&rgba[4..8], &[0, 0, 255, 255]);

        // 8bpp palette (2x1 top-down, 2 palette entries, row stride = 4 bytes)
        let mut dib8 = make_bitmap_info_header(40, 2, -1, 8, BI_RGB, 2);
        // Palette entry 0 = Blue (BGR0), entry 1 = Green (BGR0)
        dib8.extend_from_slice(&[255, 0, 0, 0, 0, 255, 0, 0]);
        // Pixel row: [0, 1] + 2 bytes padding
        dib8.extend_from_slice(&[0, 1, 0, 0]);

        let png8 = parse_dib_to_png(&dib8).expect("8bpp palette should encode");
        let (w8, h8, rgba8) = decode_png_rgba(&png8);
        assert_eq!((w8, h8), (2, 1));
        assert_eq!(&rgba8[0..4], &[0, 0, 255, 255]);
        assert_eq!(&rgba8[4..8], &[0, 255, 0, 255]);
    }

    #[test]
    fn rejects_excessive_dib_dimensions() {
        let dib = make_bitmap_info_header(40, 20_000, 10, 32, BI_RGB, 0);
        assert!(parse_dib_to_png(&dib).is_err());
    }

    #[test]
    fn hdrop_filters_image_extensions_and_blocks_gemini_paths() {
        let dir = tempfile::tempdir().expect("tempdir");
        let png_path = dir.path().join("shot.PNG");
        let jpg_path = dir.path().join("photo.jpeg");
        let txt_path = dir.path().join("notes.txt");

        std::fs::write(&png_path, b"\x89PNG\r\n\x1a\nfake-png").unwrap();
        std::fs::write(&jpg_path, b"\xff\xd8\xff\xe0fake-jpg").unwrap();
        std::fs::write(&txt_path, b"hello world").unwrap();

        let atts = process_hdrop_paths(&[png_path.clone(), txt_path, jpg_path.clone()])
            .expect("safe image paths should succeed");
        assert_eq!(atts.len(), 2);
        assert_eq!(atts[0].file_name, "shot.PNG");
        assert_eq!(atts[0].mime_type, "image/png");
        assert_eq!(atts[0].file_path.as_deref(), Some(png_path.to_string_lossy().as_ref()));
        assert_eq!(atts[1].file_name, "photo.jpeg");
        assert_eq!(atts[1].mime_type, "image/jpeg");

        // Strict ToS guard: any ~/.gemini or %USERPROFILE%\.gemini path MUST be rejected
        let forbidden = PathBuf::from(r"C:\Users\TestUser\.gemini\screenshot.png");
        let err = process_hdrop_paths(&[forbidden]).expect_err(".gemini path must be rejected");
        assert!(err.contains(".gemini"));

        let forbidden_tilde = PathBuf::from("~/.gemini/antigravity/img.png");
        assert!(process_hdrop_paths(&[forbidden_tilde]).is_err());
    }

    #[test]
    fn validates_raw_png_signature() {
        assert!(process_raw_png_bytes(b"not a png").is_err());
        let ok = process_raw_png_bytes(b"\x89PNG\r\n\x1a\nbody").expect("valid PNG sig");
        assert_eq!(ok.mime_type, "image/png");
        assert!(ok.file_name.starts_with("pasted-image-"));
        assert!(ok.file_name.ends_with(".png"));
        assert!(ok.file_path.is_none());
    }
}

//! 零依賴 Netpbm PGM（Portable GrayMap `P5` 二進位灰階格式）序列化與寫檔輔助模組。
//!
//! 產出之 `.pgm` 圖檔可直接於 PC 檢圖工具開啟，或供 Android 測試套件無損讀取驗證。

use std::fs::{self, File};
use std::io::{self, Write};
use std::path::Path;

/// 將 8-bit 灰階像素陣列編碼為標準 Binary PGM (`P5`) 位元組串流。
///
/// # Panics
/// 若 `pixels.len() != width * height` 則會 panic。
pub fn encode_pgm_p5(width: usize, height: usize, pixels: &[u8]) -> Vec<u8> {
    assert_eq!(
        pixels.len(),
        width * height,
        "PGM pixel buffer length {} does not match {}x{}",
        pixels.len(),
        width,
        height
    );
    let header = format!("P5\n{} {}\n255\n", width, height);
    let mut out = Vec::with_capacity(header.len() + pixels.len());
    out.extend_from_slice(header.as_bytes());
    out.extend_from_slice(pixels);
    out
}

/// 將 8-bit 灰階影像直接寫入 `.pgm`（`P5`）檔案（必要時自動建立父目錄）。
///
/// 直接分段寫入標頭與像素切片，避免額外複製整份 `1.55 MB` 畫布記憶體。
pub fn write_pgm_file<P: AsRef<Path>>(
    path: P,
    width: usize,
    height: usize,
    pixels: &[u8],
) -> io::Result<()> {
    assert_eq!(
        pixels.len(),
        width * height,
        "PGM pixel buffer length {} does not match {}x{}",
        pixels.len(),
        width,
        height
    );
    let path_ref = path.as_ref();
    if let Some(parent) = path_ref.parent() {
        if !parent.as_os_str().is_empty() {
            fs::create_dir_all(parent)?;
        }
    }
    let header = format!("P5\n{} {}\n255\n", width, height);
    let mut file = File::create(path_ref)?;
    file.write_all(header.as_bytes())?;
    file.write_all(pixels)?;
    file.flush()
}

/// 解析標準 Binary PGM (`P5`) 位元組串流，回傳 `(width, height, pixels)`（供測試驗證用）。
pub fn parse_pgm_p5(data: &[u8]) -> Result<(usize, usize, Vec<u8>), String> {
    let mut pos = 0usize;

    fn next_token<'a>(data: &'a [u8], pos: &mut usize) -> Result<&'a str, String> {
        // 略過空白與 `#` 註解列
        while *pos < data.len() {
            let b = data[*pos];
            if b.is_ascii_whitespace() {
                *pos += 1;
            } else if b == b'#' {
                while *pos < data.len() && data[*pos] != b'\n' {
                    *pos += 1;
                }
            } else {
                break;
            }
        }
        let start = *pos;
        while *pos < data.len() && !data[*pos].is_ascii_whitespace() {
            *pos += 1;
        }
        if start == *pos {
            return Err("Unexpected EOF while parsing PGM header".to_string());
        }
        std::str::from_utf8(&data[start..*pos])
            .map_err(|e| format!("Invalid UTF-8 in PGM header: {}", e))
    }

    let magic = next_token(data, &mut pos)?;
    if magic != "P5" {
        return Err(format!("Unsupported PGM magic '{}', expected 'P5'", magic));
    }
    let width: usize = next_token(data, &mut pos)?
        .parse()
        .map_err(|_| "Invalid PGM width".to_string())?;
    let height: usize = next_token(data, &mut pos)?
        .parse()
        .map_err(|_| "Invalid PGM height".to_string())?;
    let maxval: usize = next_token(data, &mut pos)?
        .parse()
        .map_err(|_| "Invalid PGM maxval".to_string())?;
    if maxval != 255 {
        return Err(format!("Unsupported PGM maxval {}, expected 255", maxval));
    }

    // maxval 後緊跟單一空白字元（通常為 '\n'）即為原始灰階位元組資料
    if pos >= data.len() || !data[pos].is_ascii_whitespace() {
        return Err("Missing whitespace separator after PGM maxval".to_string());
    }
    pos += 1;

    let expected = width
        .checked_mul(height)
        .ok_or_else(|| "PGM dimensions overflow".to_string())?;
    if data.len() - pos < expected {
        return Err(format!(
            "PGM pixel payload truncated: expected {} bytes, got {}",
            expected,
            data.len() - pos
        ));
    }

    Ok((width, height, data[pos..pos + expected].to_vec()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pgm_p5_encode_and_parse_roundtrip() {
        let pixels = vec![0x00, 0xFF, 0x80, 0xFF, 0x00, 0x40];
        let pgm = encode_pgm_p5(3, 2, &pixels);
        assert!(pgm.starts_with(b"P5\n3 2\n255\n"));
        let (w, h, decoded) = parse_pgm_p5(&pgm).expect("parse should succeed");
        assert_eq!((w, h), (3, 2));
        assert_eq!(decoded, pixels);
    }
}

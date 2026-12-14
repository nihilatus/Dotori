//! # KOTP v1.0 純 Rust 零外部依賴矩陣編碼函式庫（`kotp-encoder`）
//!
//! 專為 Kobo Clara BW（`1072 × 1448 px`，300 PPI 黑白電子紙，如 `momoji` 閱讀器專案）設計，
//! 嚴格僅使用 Rust 標準函式庫 `std`、無任何第三方 Crate 或 C 綁定。
//!
//! ## 協議與格式摘要
//! - **FileContainer**：`[filename_len: u8][filename: UTF-8][raw_size: u32 BE][sha256_prefix: 8B][raw_content]`
//! - **InnerStream**：`[compression_type: u8][payload...]`
//!   - `0x00`：Raw 無壓縮
//!   - `0x01`：RFC 1950 Zlib 封裝之 RFC 1951 Deflate（LZ77 + Fixed Huffman），與 Android `java.util.zip.Inflater` 直接相容
//!   - `0x02`：Zstd（協議保留位）
//! - **Outer Page**：`RS(32, 16)` 32B 標頭 + `RS(255, K)` 區塊交錯主體 + 尾端補零
//! - **輸出畫布**：`1072 × 1448` 8-bit 灰階 `Vec<u8>`（`0x00` = 黑、`0xFF` = 白），
//!   底部 `1072 × 92 px` 狀態列保持純白（`0xFF`）由上層主程式疊加檔名與頁碼。

pub mod checksum;
pub mod deflate;
pub mod pgm;
pub mod reed_solomon;
pub mod renderer;
pub mod spec;
pub mod xorshift32;

use std::fmt;
use std::io;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use crate::checksum::{bytes_to_hex, crc16_ccitt_false, crc32_ieee, sha256_prefix8};
use crate::deflate::zlib_compress;
use crate::pgm::{encode_pgm_p5, write_pgm_file};
use crate::reed_solomon::ReedSolomonEncoder;
use crate::renderer::render_page_pixels;
use crate::spec::{
    CellMode, CompressionType, CANVAS_HEIGHT, CANVAS_WIDTH, DEFAULT_FLAGS, HEADER_DATA_BYTES,
    HEADER_TOTAL_BYTES, MAGIC_BYTE_0, MAGIC_BYTE_1, MAX_TOTAL_PAGES, PROTOCOL_VERSION, RS_BODY_N,
};

pub use crate::spec::{
    CANVAS_BYTES, MATRIX_HEIGHT, MATRIX_MAX_WIDTH, PIXEL_BLACK, PIXEL_WHITE, QUIET_ZONE,
    STATUS_BAR_HEIGHT, STATUS_BAR_Y,
};

/// 編碼過程可能回傳之結構化錯誤。
#[derive(Debug)]
pub enum KotpError {
    /// 檔名 UTF-8 長度必須介於 1 至 255 bytes。
    InvalidFilenameLength(usize),
    /// 原始檔案大小超過 `u32::MAX`。
    PayloadExceedsU32(usize),
    /// 分頁數超過 KOTP v1.0 協議上限（255 頁）。
    TooManyPages { total_pages: usize, max_pages: usize },
    /// 檔案系統讀寫錯誤（僅於匯出 `.pgm` 時發生）。
    Io(io::Error),
}

impl fmt::Display for KotpError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::InvalidFilenameLength(len) => {
                write!(f, "檔名 UTF-8 長度必須介於 1 至 255 bytes（目前為 {}）", len)
            }
            Self::PayloadExceedsU32(len) => {
                write!(f, "原始內容長度 {} 超過 32-bit 上限", len)
            }
            Self::TooManyPages {
                total_pages,
                max_pages,
            } => {
                write!(
                    f,
                    "檔案過大：需要 {} 頁，超過 KOTP v1.0 上限 {} 頁",
                    total_pages, max_pages
                )
            }
            Self::Io(err) => write!(f, "I/O 錯誤：{}", err),
        }
    }
}

impl std::error::Error for KotpError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Io(err) => Some(err),
            _ => None,
        }
    }
}

impl From<io::Error> for KotpError {
    fn from(err: io::Error) -> Self {
        Self::Io(err)
    }
}

/// 編碼端壓縮策略。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CompressionMode {
    /// 自動擇優（預設）：先以純 Rust RFC 1950 Zlib/Deflate 壓縮，若體積小於原始容器則採 `0x01`，否則自動退回 `0x00` Raw。
    Auto,
    /// 強制使用 `0x01`（RFC 1950 Zlib / RFC 1951 Deflate）。
    Deflate,
    /// 強制使用 `0x00`（Raw 無壓縮）。
    Raw,
}

/// KOTP 編碼參數設定。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct EncodeOptions {
    /// 點陣密度檔位（預設 `CellMode::Golden`，4×4 px）。
    pub cell_mode: CellMode,
    /// 內層壓縮策略（預設 `CompressionMode::Auto`）。
    pub compression: CompressionMode,
    /// 可選的 16-bit 傳輸識別碼；若為 `None` 則由純 `std` 時間與內容摘要混合產生。
    pub transfer_id: Option<u16>,
}

impl Default for EncodeOptions {
    fn default() -> Self {
        Self {
            cell_mode: CellMode::Golden,
            compression: CompressionMode::Auto,
            transfer_id: None,
        }
    }
}

impl EncodeOptions {
    /// 指定點陣密度檔位。
    pub const fn with_cell_mode(mut self, cell_mode: CellMode) -> Self {
        self.cell_mode = cell_mode;
        self
    }

    /// 指定壓縮策略。
    pub const fn with_compression(mut self, compression: CompressionMode) -> Self {
        self.compression = compression;
        self
    }

    /// 指定固定 `transfer_id`（適合確定性測試與跨端比對）。
    pub const fn with_transfer_id(mut self, transfer_id: u16) -> Self {
        self.transfer_id = Some(transfer_id);
        self
    }
}

/// 單頁編碼完成之純記憶體點陣影像結構（供 `momoji` 直接渲染至電子紙）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EncodedPageImage {
    /// 當前頁碼（`0`-based，`0 .. total_pages - 1`）
    pub page_index: u8,
    /// 總頁數（`1 ..= 255`）
    pub total_pages: u8,
    /// 本次傳輸之 16-bit 識別碼
    pub transfer_id: u16,
    /// 使用之密度檔位
    pub cell_mode: CellMode,
    /// 畫布寬度（固定 `1072`）
    pub width: usize,
    /// 畫布高度（固定 `1448`）
    pub height: usize,
    /// 本頁承載之有效內層串流位元組數
    pub chunk_len: u16,
    /// 分頁標頭 CRC-16/CCITT-FALSE
    pub header_crc16: u16,
    /// 寫入點陣前之未遮罩 `PageBytes`（Header 32B + Interleaved Body + Tail Padding）
    pub page_bytes: Vec<u8>,
    /// `1072 × 1448` 8-bit 灰階像素緩衝（`0x00` = 黑、`0xFF` = 白，底部 92px 狀態列維持純白）
    pub pixels: Vec<u8>,
}

impl EncodedPageImage {
    /// 轉換為標準 Binary PGM (`P5`) 記憶體位元組串流。
    pub fn to_pgm_bytes(&self) -> Vec<u8> {
        encode_pgm_p5(self.width, self.height, &self.pixels)
    }

    /// 寫出為 `.pgm`（`P5`）灰階圖檔，方便 PC 檢視與 Android APK 實掃驗證。
    pub fn write_pgm<P: AsRef<Path>>(&self, path: P) -> Result<(), KotpError> {
        write_pgm_file(path, self.width, self.height, &self.pixels)?;
        Ok(())
    }
}

/// 整份文件編碼結果。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EncodedDocument {
    /// 原始檔名（UTF-8）
    pub filename: String,
    /// 原始檔案位元組長度
    pub raw_size: usize,
    /// 含 1-byte `compression_type` 標頭在內之內層串流總長度
    pub inner_stream_size: usize,
    /// 實際寫入內層串流第 0 byte 的壓縮型別（`0x00` Raw 或 `0x01` Deflate）
    pub compression_type: CompressionType,
    /// 原始內容 SHA-256 前 8 bytes
    pub sha256_prefix: [u8; 8],
    /// 整個 `InnerStream` 之標準 IEEE CRC-32
    pub stream_crc32: u32,
    /// 本次傳輸 ID
    pub transfer_id: u16,
    /// 使用之密度檔位
    pub cell_mode: CellMode,
    /// 全部分頁之 1072×1448 灰階影像結構
    pub pages: Vec<EncodedPageImage>,
}

impl EncodedDocument {
    /// 取得 SHA-256 前 8 bytes 的 16 字元小寫十六進位字串。
    pub fn sha256_prefix_hex(&self) -> String {
        bytes_to_hex(&self.sha256_prefix)
    }

    /// 將所有分頁依序匯出為 `.pgm` 圖檔至指定資料夾，並回傳所有產出檔案路徑。
    pub fn write_all_pgm_to_dir<P: AsRef<Path>>(
        &self,
        dir: P,
        file_prefix: &str,
    ) -> Result<Vec<PathBuf>, KotpError> {
        let dir_ref = dir.as_ref();
        std::fs::create_dir_all(dir_ref)?;
        let mut paths = Vec::with_capacity(self.pages.len());
        for page in &self.pages {
            let name = format!(
                "{}_m{}_p{:02}_of_{:02}.pgm",
                file_prefix,
                page.cell_mode.code(),
                page.page_index + 1,
                page.total_pages
            );
            let full_path = dir_ref.join(name);
            page.write_pgm(&full_path)?;
            paths.push(full_path);
        }
        Ok(paths)
    }
}

/// 封裝原始檔案容器（SPEC 4.1）：
/// `[filename_len: 1B][filename: UTF-8][raw_size: 4B BE][sha256_prefix: 8B][raw_content]`
pub fn pack_file_container(filename: &str, raw_content: &[u8]) -> Result<Vec<u8>, KotpError> {
    let name_bytes = filename.as_bytes();
    if name_bytes.is_empty() || name_bytes.len() > 255 {
        return Err(KotpError::InvalidFilenameLength(name_bytes.len()));
    }
    let raw_size_u32 =
        u32::try_from(raw_content.len()).map_err(|_| KotpError::PayloadExceedsU32(raw_content.len()))?;
    let sha8 = sha256_prefix8(raw_content);

    let mut out = Vec::with_capacity(1 + name_bytes.len() + 4 + 8 + raw_content.len());
    out.push(name_bytes.len() as u8);
    out.extend_from_slice(name_bytes);
    out.extend_from_slice(&raw_size_u32.to_be_bytes());
    out.extend_from_slice(&sha8);
    out.extend_from_slice(raw_content);
    Ok(out)
}

/// 建構含 1-byte `compression_type` 標頭的內層串流：`[compression_type: 1B] || [payload]`。
pub fn build_inner_stream(
    filename: &str,
    raw_content: &[u8],
    mode: CompressionMode,
) -> Result<(CompressionType, Vec<u8>), KotpError> {
    let container = pack_file_container(filename, raw_content)?;
    match mode {
        CompressionMode::Raw => {
            let mut stream = Vec::with_capacity(1 + container.len());
            stream.push(CompressionType::Raw.as_u8());
            stream.extend_from_slice(&container);
            Ok((CompressionType::Raw, stream))
        }
        CompressionMode::Deflate => {
            let compressed = zlib_compress(&container);
            let mut stream = Vec::with_capacity(1 + compressed.len());
            stream.push(CompressionType::Deflate.as_u8());
            stream.extend_from_slice(&compressed);
            Ok((CompressionType::Deflate, stream))
        }
        CompressionMode::Auto => {
            let compressed = zlib_compress(&container);
            if compressed.len() < container.len() {
                let mut stream = Vec::with_capacity(1 + compressed.len());
                stream.push(CompressionType::Deflate.as_u8());
                stream.extend_from_slice(&compressed);
                Ok((CompressionType::Deflate, stream))
            } else {
                let mut stream = Vec::with_capacity(1 + container.len());
                stream.push(CompressionType::Raw.as_u8());
                stream.extend_from_slice(&container);
                Ok((CompressionType::Raw, stream))
            }
        }
    }
}

/// 核心編碼入口：將任意原始檔案位元組編碼為一至多頁 `1072 × 1448` 灰階點陣圖。
pub fn encode_document(
    filename: &str,
    raw_content: &[u8],
    options: EncodeOptions,
) -> Result<EncodedDocument, KotpError> {
    let sha8 = sha256_prefix8(raw_content);
    let (compression_type, inner_stream) =
        build_inner_stream(filename, raw_content, options.compression)?;
    let stream_crc32 = crc32_ieee(&inner_stream);
    let transfer_id = options
        .transfer_id
        .unwrap_or_else(|| generate_transfer_id(&sha8, stream_crc32));

    let mode = options.cell_mode;
    let max_chunk = mode.max_payload_per_page();
    let total_pages = if inner_stream.is_empty() {
        1
    } else {
        (inner_stream.len() - 1) / max_chunk + 1
    };
    if total_pages > MAX_TOTAL_PAGES {
        return Err(KotpError::TooManyPages {
            total_pages,
            max_pages: MAX_TOTAL_PAGES,
        });
    }

    let header_rs = ReedSolomonEncoder::header_encoder();
    let body_rs = ReedSolomonEncoder::body_encoder_for(mode);
    let mut pages = Vec::with_capacity(total_pages);

    for page_idx in 0..total_pages {
        let start = page_idx * max_chunk;
        let end = (start + max_chunk).min(inner_stream.len());
        let chunk = &inner_stream[start..end];
        let chunk_len = chunk.len() as u16;

        // 1. 建立 16B Header 資料 + 16B RS(32, 16) 校驗碼
        let mut raw_header = [0u8; HEADER_DATA_BYTES];
        raw_header[0] = MAGIC_BYTE_0;
        raw_header[1] = MAGIC_BYTE_1;
        raw_header[2] = ((PROTOCOL_VERSION & 0x0F) << 4) | (mode.code() & 0x0F);
        raw_header[3] = DEFAULT_FLAGS;
        raw_header[4..6].copy_from_slice(&transfer_id.to_be_bytes());
        raw_header[6] = page_idx as u8;
        raw_header[7] = total_pages as u8;
        raw_header[8..10].copy_from_slice(&chunk_len.to_be_bytes());
        raw_header[10..14].copy_from_slice(&stream_crc32.to_be_bytes());
        let header_crc16 = crc16_ccitt_false(&raw_header[0..14]);
        raw_header[14..16].copy_from_slice(&header_crc16.to_be_bytes());

        let encoded_header = header_rs.encode(&raw_header);

        // 2. 補零至 B * K 並切分為 B 個 RS(255, K) 區塊
        let mut padded_payload = vec![0u8; max_chunk];
        if !chunk.is_empty() {
            padded_payload[..chunk.len()].copy_from_slice(chunk);
        }

        let rs_blocks = mode.rs_blocks();
        let rs_k = mode.rs_k();
        let mut codewords = Vec::with_capacity(rs_blocks);
        for b in 0..rs_blocks {
            let block_slice = &padded_payload[b * rs_k..(b + 1) * rs_k];
            codewords.push(body_rs.encode(block_slice));
        }

        // 3. 交錯輸出 BodyStream[i * B + b] = C_b[i] + 尾端補零
        let mut page_bytes = vec![0u8; mode.available_bytes()];
        page_bytes[..HEADER_TOTAL_BYTES].copy_from_slice(&encoded_header);
        let mut out_idx = HEADER_TOTAL_BYTES;
        for i in 0..RS_BODY_N {
            for cw in &codewords {
                page_bytes[out_idx] = cw[i];
                out_idx += 1;
            }
        }
        // 尾端 tail_padding_bytes 預設已為 0x00

        // 4. 繪製 1072×1448 8-bit 灰階點陣畫布（底部 92px 狀態列維持純白 0xFF）
        let pixels = render_page_pixels(mode, &page_bytes);

        pages.push(EncodedPageImage {
            page_index: page_idx as u8,
            total_pages: total_pages as u8,
            transfer_id,
            cell_mode: mode,
            width: CANVAS_WIDTH,
            height: CANVAS_HEIGHT,
            chunk_len,
            header_crc16,
            page_bytes,
            pixels,
        });
    }

    Ok(EncodedDocument {
        filename: filename.to_string(),
        raw_size: raw_content.len(),
        inner_stream_size: inner_stream.len(),
        compression_type,
        sha256_prefix: sha8,
        stream_crc32,
        transfer_id,
        cell_mode: mode,
        pages,
    })
}

/// 便捷入口：直接編碼 UTF-8 Markdown 字串。
pub fn encode_markdown(
    filename: &str,
    markdown: &str,
    options: EncodeOptions,
) -> Result<EncodedDocument, KotpError> {
    encode_document(filename, markdown.as_bytes(), options)
}

static TRANSFER_COUNTER: AtomicU64 = AtomicU64::new(1);

/// 零依賴產生低碰撞率的 16-bit `transfer_id`。
fn generate_transfer_id(sha8: &[u8; 8], stream_crc32: u32) -> u16 {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0x9E37_79B9_7F4A_7C15);
    let seq = TRANSFER_COUNTER.fetch_add(1, Ordering::Relaxed);
    let sha_word = u64::from_be_bytes(*sha8);
    let mut x = nanos ^ sha_word ^ ((stream_crc32 as u64) << 17) ^ seq.wrapping_mul(0x9E37_79B9_7F4A_7C15);
    x ^= x >> 33;
    x = x.wrapping_mul(0xFF51_AFD7_ED55_8CCD);
    x ^= x >> 33;
    (x & 0xFFFF) as u16
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::pgm::parse_pgm_p5;

    fn sample_bilingual_markdown(repeats: usize) -> String {
        let block = "# Kobo Clara BW 離線閱讀筆記\n\n\
            這是一份測試 **KOTP v1.0** 純 Rust 零依賴編碼模組的雙語 Markdown 範例。\n\
            - 支援 `0x00` Raw 與 `0x01` RFC 1951 Deflate / Zlib（對應 Android `java.util.zip.Inflater`）。\n\
            - 畫布固定為 `1072 × 1448` 8-bit 灰階，底部 `92 px` 留白供 `momoji` 疊字。\n\n";
        block.repeat(repeats)
    }

    #[test]
    fn encode_document_all_modes_deflate_and_raw_and_export_pgm() {
        let md = sample_bilingual_markdown(30);
        for mode in [CellMode::Robust, CellMode::Golden, CellMode::Extreme] {
            for comp in [CompressionMode::Deflate, CompressionMode::Raw, CompressionMode::Auto] {
                let doc = encode_markdown(
                    "kobo_notes_2026.md",
                    &md,
                    EncodeOptions::default()
                        .with_cell_mode(mode)
                        .with_compression(comp)
                        .with_transfer_id(0x42A1),
                )
                .expect("encoding must succeed");

                assert_eq!(doc.cell_mode, mode);
                assert_eq!(doc.transfer_id, 0x42A1);
                assert!(!doc.pages.is_empty());

                match comp {
                    CompressionMode::Deflate => assert_eq!(doc.compression_type, CompressionType::Deflate),
                    CompressionMode::Raw => assert_eq!(doc.compression_type, CompressionType::Raw),
                    CompressionMode::Auto => assert_eq!(doc.compression_type, CompressionType::Deflate),
                }

                for (idx, page) in doc.pages.iter().enumerate() {
                    assert_eq!(page.page_index as usize, idx);
                    assert_eq!(page.total_pages as usize, doc.pages.len());
                    assert_eq!(page.width, CANVAS_WIDTH);
                    assert_eq!(page.height, CANVAS_HEIGHT);
                    assert_eq!(page.pixels.len(), CANVAS_BYTES);
                    assert_eq!(page.page_bytes.len(), mode.available_bytes());

                    // 驗證 PGM P5 匯出格式
                    let pgm_bytes = page.to_pgm_bytes();
                    let (w, h, parsed_pixels) = parse_pgm_p5(&pgm_bytes).expect("valid PGM P5");
                    assert_eq!((w, h), (CANVAS_WIDTH, CANVAS_HEIGHT));
                    assert_eq!(parsed_pixels, page.pixels);
                }
            }
        }
    }

    #[test]
    fn auto_compression_falls_back_to_raw_for_tiny_uncompressible_input() {
        let doc = encode_document(
            "a.md",
            b"hi",
            EncodeOptions::default()
                .with_compression(CompressionMode::Auto)
                .with_transfer_id(0x0001),
        )
        .expect("tiny doc should encode");
        // Zlib 至少含 2B 標頭 + 4B Adler32 + 2B deflate，對極短輸入會自動退回 Raw 節省空間
        assert_eq!(doc.compression_type, CompressionType::Raw);
        assert_eq!(doc.pages.len(), 1);
    }

    #[test]
    fn pgm_file_export_to_temp_dir_works() {
        let md = sample_bilingual_markdown(12);
        let doc = encode_markdown(
            "momoji_preview.md",
            &md,
            EncodeOptions::default()
                .with_cell_mode(CellMode::Golden)
                .with_compression(CompressionMode::Deflate)
                .with_transfer_id(0xBEEF),
        )
        .expect("encode should succeed");

        let out_dir = std::env::temp_dir().join("kotp_encoder_unit_test_pgm");
        let files = doc
            .write_all_pgm_to_dir(&out_dir, "sample")
            .expect("PGM file export should succeed");
        assert_eq!(files.len(), doc.pages.len());

        for (page, file_path) in doc.pages.iter().zip(files.iter()) {
            let disk_bytes = std::fs::read(file_path).expect("read exported PGM");
            let (w, h, pixels) = parse_pgm_p5(&disk_bytes).expect("parse exported PGM");
            assert_eq!((w, h), (CANVAS_WIDTH, CANVAS_HEIGHT));
            assert_eq!(pixels, page.pixels);
            let _ = std::fs::remove_file(file_path);
        }
        let _ = std::fs::remove_dir(&out_dir);
    }

    #[test]
    fn invalid_filename_returns_error() {
        let err = encode_document("", b"abc", EncodeOptions::default()).unwrap_err();
        assert!(matches!(err, KotpError::InvalidFilenameLength(0)));

        let long_name = "a".repeat(256);
        let err = encode_document(&long_name, b"abc", EncodeOptions::default()).unwrap_err();
        assert!(matches!(err, KotpError::InvalidFilenameLength(256)));
    }
}

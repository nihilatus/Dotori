//! # KOTP v2.0 純 Rust 零外部依賴矩陣編碼函式庫（`kotp-encoder`）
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
//! - **Outer Page**：`RS(48, 24)` 48B 標頭（含 64-bit `transfer_id` 與 `header_crc32`）+ `RS(255, K)` 區塊交錯主體 + 尾端補零
//! - **輸出畫布**：`1072 × 1448` 8-bit 灰階 `Vec<u8>`（`0x00` = 黑、`0xFF` = 白），
//!   底部 `1072 × 92 px` 狀態列保持純白（`0xFF`）由上層主程式疊加檔名與頁碼。
//!
//! ## 推薦用法（Kobo 端 Lazy Page Rendering）
//! 透過 [`prepare_document`] / [`LazyEncodedDocument`] 一次性壓縮並快取編碼器與遮罩，
//! 翻頁時再以 [`LazyEncodedDocument::render_page_into`] 複用單一 `1.48 MiB` 畫布緩衝區即時繪製，
//! 讓記憶體維持常數 $O(1)$，避免多頁文件在 512 MB RAM 裝置上 OOM。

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

use crate::checksum::{bytes_to_hex, crc32_ieee, sha256_prefix8};
use crate::deflate::zlib_compress;
use crate::pgm::{encode_pgm_p5, write_pgm_file};
use crate::reed_solomon::ReedSolomonEncoder;
use crate::renderer::{render_page_pixels_with_mask, render_page_pixels_with_mask_into};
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
    /// 分頁數超過 KOTP v2.0 協議上限（255 頁）。
    TooManyPages { total_pages: usize, max_pages: usize },
    /// 請求之頁碼超出有效範圍（`0 .. total_pages`）。
    PageIndexOutOfBounds {
        page_index: usize,
        total_pages: usize,
    },
    /// 外部傳入之畫布緩衝區長度不符（須為 `CANVAS_BYTES = 1,552,256`）。
    InvalidCanvasBufferLength { actual: usize, expected: usize },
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
                    "檔案過大：需要 {} 頁，超過 KOTP v2.0 上限 {} 頁",
                    total_pages, max_pages
                )
            }
            Self::PageIndexOutOfBounds {
                page_index,
                total_pages,
            } => {
                write!(
                    f,
                    "頁碼 {} 超出有效範圍（總頁數 {}，允許 0..{}）",
                    page_index, total_pages, total_pages
                )
            }
            Self::InvalidCanvasBufferLength { actual, expected } => {
                write!(
                    f,
                    "畫布緩衝區長度不符：實際 {} bytes，預期 {} bytes",
                    actual, expected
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
    /// 可選的 64-bit 傳輸識別碼；若為 `None` 則由純 `std` 時間與內容摘要混合產生。
    pub transfer_id: Option<u64>,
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

    /// 指定固定 64-bit `transfer_id`（適合確定性測試與跨端比對）。
    pub const fn with_transfer_id(mut self, transfer_id: u64) -> Self {
        self.transfer_id = Some(transfer_id);
        self
    }
}

/// 單頁渲染完成後回傳之輕量級中繼資訊（不含像素緩衝區，供零配置複用畫布時查詢）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct PageRenderMeta {
    /// 當前頁碼（`0`-based，`0 .. total_pages - 1`）
    pub page_index: u8,
    /// 總頁數（`1 ..= 255`）
    pub total_pages: u8,
    /// 本次傳輸之 64-bit 識別碼
    pub transfer_id: u64,
    /// 使用之密度檔位
    pub cell_mode: CellMode,
    /// 畫布寬度（固定 `1072`）
    pub width: usize,
    /// 畫布高度（固定 `1448`）
    pub height: usize,
    /// 本頁承載之有效內層串流位元組數
    pub chunk_len: u16,
    /// 分頁標頭 IEEE 802.3 CRC-32（對未編碼標頭前 20 bytes 計算）
    pub header_crc32: u32,
}

/// 單頁編碼完成之純記憶體點陣影像結構（供 `momoji` 直接渲染至電子紙）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EncodedPageImage {
    /// 當前頁碼（`0`-based，`0 .. total_pages - 1`）
    pub page_index: u8,
    /// 總頁數（`1 ..= 255`）
    pub total_pages: u8,
    /// 本次傳輸之 64-bit 識別碼
    pub transfer_id: u64,
    /// 使用之密度檔位
    pub cell_mode: CellMode,
    /// 畫布寬度（固定 `1072`）
    pub width: usize,
    /// 畫布高度（固定 `1448`）
    pub height: usize,
    /// 本頁承載之有效內層串流位元組數
    pub chunk_len: u16,
    /// 分頁標頭 IEEE 802.3 CRC-32（對未編碼標頭前 20 bytes 計算）
    pub header_crc32: u32,
    /// 寫入點陣前之未遮罩 `PageBytes`（Header 48B + Interleaved Body + Tail Padding）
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

/// 整份文件編碼結果（Eager 一次產出全部分頁影像）。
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
    /// 本次 64-bit 傳輸 ID
    pub transfer_id: u64,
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

/// 延遲分頁渲染工作階段（Lazy Page Rendering）。
///
/// 建立時僅一次性執行 FileContainer 封裝、SHA-256、Deflate 壓縮與 CRC-32 計算，
/// 並預先快取共用的 `ReedSolomonEncoder` 與 `reserved_mask`；
/// 不會預先配置全部分頁的 `1.48 MiB` 灰階畫布，讓 Kobo Clara BW（512 MB RAM）
/// 即使處理高頁數檔案也能以常數記憶體即時翻頁渲染。
#[derive(Debug, Clone)]
pub struct LazyEncodedDocument {
    filename: String,
    raw_size: usize,
    compression_type: CompressionType,
    sha256_prefix: [u8; 8],
    stream_crc32: u32,
    transfer_id: u64,
    cell_mode: CellMode,
    total_pages: usize,
    inner_stream: Vec<u8>,
    header_rs: ReedSolomonEncoder,
    body_rs: ReedSolomonEncoder,
    reserved_mask: Vec<bool>,
}

impl LazyEncodedDocument {
    /// 建立延遲分頁渲染工作階段（僅執行一次性前置壓縮與雜湊，不配置任何頁面的像素緩衝）。
    pub fn prepare(
        filename: &str,
        raw_content: &[u8],
        options: EncodeOptions,
    ) -> Result<Self, KotpError> {
        let name_bytes = filename.as_bytes();
        if name_bytes.is_empty() || name_bytes.len() > 255 {
            return Err(KotpError::InvalidFilenameLength(name_bytes.len()));
        }
        if u32::try_from(raw_content.len()).is_err() {
            return Err(KotpError::PayloadExceedsU32(raw_content.len()));
        }

        // SHA-256 僅計算一次，同時供 FileContainer 與 transfer_id 種子使用
        let sha8 = sha256_prefix8(raw_content);
        let (compression_type, inner_stream) =
            build_inner_stream_with_sha8(filename, raw_content, sha8, options.compression)?;
        let stream_crc32 = crc32_ieee(&inner_stream);
        let transfer_id = options
            .transfer_id
            .unwrap_or_else(|| generate_transfer_id(&sha8, stream_crc32));

        let mode = options.cell_mode;
        let max_chunk = mode.max_payload_per_page();
        let total_pages = if inner_stream.is_empty() {
            1
        } else {
            inner_stream.len().div_ceil(max_chunk)
        };
        if total_pages > MAX_TOTAL_PAGES {
            return Err(KotpError::TooManyPages {
                total_pages,
                max_pages: MAX_TOTAL_PAGES,
            });
        }

        let header_rs = ReedSolomonEncoder::header_encoder();
        let body_rs = ReedSolomonEncoder::body_encoder_for(mode);
        let reserved_mask = mode.build_reserved_mask();

        Ok(Self {
            filename: filename.to_string(),
            raw_size: raw_content.len(),
            compression_type,
            sha256_prefix: sha8,
            stream_crc32,
            transfer_id,
            cell_mode: mode,
            total_pages,
            inner_stream,
            header_rs,
            body_rs,
            reserved_mask,
        })
    }

    /// 便捷入口：以 UTF-8 Markdown 字串建立延遲分頁渲染工作階段。
    pub fn prepare_markdown(
        filename: &str,
        markdown: &str,
        options: EncodeOptions,
    ) -> Result<Self, KotpError> {
        Self::prepare(filename, markdown.as_bytes(), options)
    }

    /// 原始檔名（UTF-8）。
    #[inline]
    pub fn filename(&self) -> &str {
        &self.filename
    }

    /// 原始檔案位元組長度。
    #[inline]
    pub fn raw_size(&self) -> usize {
        self.raw_size
    }

    /// 含 1-byte `compression_type` 標頭在內之內層串流總長度。
    #[inline]
    pub fn inner_stream_size(&self) -> usize {
        self.inner_stream.len()
    }

    /// 取得內層串流位元組切片（`[compression_type: 1B] || [payload]`）。
    #[inline]
    pub fn inner_stream(&self) -> &[u8] {
        &self.inner_stream
    }

    /// 實際採用之壓縮型別（`0x00` Raw 或 `0x01` Deflate）。
    #[inline]
    pub fn compression_type(&self) -> CompressionType {
        self.compression_type
    }

    /// 原始內容 SHA-256 前 8 bytes。
    #[inline]
    pub fn sha256_prefix(&self) -> [u8; 8] {
        self.sha256_prefix
    }

    /// 取得 SHA-256 前 8 bytes 的 16 字元小寫十六進位字串。
    pub fn sha256_prefix_hex(&self) -> String {
        bytes_to_hex(&self.sha256_prefix)
    }

    /// 整個 `InnerStream` 之標準 IEEE CRC-32。
    #[inline]
    pub fn stream_crc32(&self) -> u32 {
        self.stream_crc32
    }

    /// 本次 64-bit 傳輸 ID。
    #[inline]
    pub fn transfer_id(&self) -> u64 {
        self.transfer_id
    }

    /// 使用之密度檔位。
    #[inline]
    pub fn cell_mode(&self) -> CellMode {
        self.cell_mode
    }

    /// 總頁數（`1 ..= 255`）。
    #[inline]
    pub fn total_pages(&self) -> usize {
        self.total_pages
    }

    /// 僅編碼指定分頁的 `PageBytes`（Header 48B + 交錯 Body + 尾端補零），不繪製像素畫布。
    pub fn encode_page_bytes(
        &self,
        page_index: usize,
    ) -> Result<(PageRenderMeta, Vec<u8>), KotpError> {
        let mut page_bytes = Vec::with_capacity(self.cell_mode.available_bytes());
        let meta = self.encode_page_bytes_into(page_index, &mut page_bytes)?;
        Ok((meta, page_bytes))
    }

    /// 即時編碼並渲染單一指定分頁，回傳獨立擁有像素緩衝的 [`EncodedPageImage`]。
    pub fn render_page(&self, page_index: usize) -> Result<EncodedPageImage, KotpError> {
        let (meta, page_bytes) = self.encode_page_bytes(page_index)?;
        let pixels = render_page_pixels_with_mask(self.cell_mode, &page_bytes, &self.reserved_mask);
        Ok(EncodedPageImage {
            page_index: meta.page_index,
            total_pages: meta.total_pages,
            transfer_id: meta.transfer_id,
            cell_mode: meta.cell_mode,
            width: meta.width,
            height: meta.height,
            chunk_len: meta.chunk_len,
            header_crc32: meta.header_crc32,
            page_bytes,
            pixels,
        })
    }

    /// 推薦用於 Kobo (`momoji`) 翻頁顯示：將指定頁即時繪製至呼叫端複用的 `1072 × 1448` 灰階緩衝區。
    ///
    /// 僅會在內部暫存約 6–18 KB 的 `page_bytes`，不配置 `1.48 MiB` 像素畫布。
    pub fn render_page_into(
        &self,
        page_index: usize,
        canvas_buf: &mut [u8],
    ) -> Result<PageRenderMeta, KotpError> {
        let mut page_bytes_scratch = Vec::with_capacity(self.cell_mode.available_bytes());
        self.render_page_into_with_scratch(page_index, canvas_buf, &mut page_bytes_scratch)
    }

    /// 零堆配置熱路徑：同時複用外部 `canvas_buf`（`1,552,256 B`）與 `page_bytes_scratch`（`~10 KB`），
    /// 翻頁渲染全程不產生任何 heap allocation。
    pub fn render_page_into_with_scratch(
        &self,
        page_index: usize,
        canvas_buf: &mut [u8],
        page_bytes_scratch: &mut Vec<u8>,
    ) -> Result<PageRenderMeta, KotpError> {
        if page_index >= self.total_pages {
            return Err(KotpError::PageIndexOutOfBounds {
                page_index,
                total_pages: self.total_pages,
            });
        }
        if canvas_buf.len() != CANVAS_BYTES {
            return Err(KotpError::InvalidCanvasBufferLength {
                actual: canvas_buf.len(),
                expected: CANVAS_BYTES,
            });
        }
        let meta = self.encode_page_bytes_into(page_index, page_bytes_scratch)?;
        render_page_pixels_with_mask_into(
            self.cell_mode,
            page_bytes_scratch,
            &self.reserved_mask,
            canvas_buf,
        );
        Ok(meta)
    }

    /// 串流將所有分頁依序匯出為 `.pgm` 圖檔至指定資料夾。
    ///
    /// 全程僅複用單一張 `1.48 MiB` 畫布緩衝與一份 `page_bytes` 暫存區，不因總頁數增加記憶體峰值。
    pub fn write_all_pgm_to_dir<P: AsRef<Path>>(
        &self,
        dir: P,
        file_prefix: &str,
    ) -> Result<Vec<PathBuf>, KotpError> {
        let dir_ref = dir.as_ref();
        std::fs::create_dir_all(dir_ref)?;
        let mut canvas_buf = vec![PIXEL_WHITE; CANVAS_BYTES];
        let mut page_bytes_scratch = Vec::with_capacity(self.cell_mode.available_bytes());
        let mut paths = Vec::with_capacity(self.total_pages);

        for page_idx in 0..self.total_pages {
            let meta = self.render_page_into_with_scratch(
                page_idx,
                &mut canvas_buf,
                &mut page_bytes_scratch,
            )?;
            let name = format!(
                "{}_m{}_p{:02}_of_{:02}.pgm",
                file_prefix,
                meta.cell_mode.code(),
                meta.page_index + 1,
                meta.total_pages
            );
            let full_path = dir_ref.join(name);
            write_pgm_file(&full_path, meta.width, meta.height, &canvas_buf)?;
            paths.push(full_path);
        }
        Ok(paths)
    }

    /// 一次渲染所有分頁並物化為 [`EncodedDocument`]（與 [`encode_document`] 輸出完全一致）。
    pub fn render_all_pages(&self) -> EncodedDocument {
        let mut pages = Vec::with_capacity(self.total_pages);
        for page_idx in 0..self.total_pages {
            let page = self
                .render_page(page_idx)
                .expect("page_idx within 0..total_pages must succeed");
            pages.push(page);
        }
        EncodedDocument {
            filename: self.filename.clone(),
            raw_size: self.raw_size,
            inner_stream_size: self.inner_stream.len(),
            compression_type: self.compression_type,
            sha256_prefix: self.sha256_prefix,
            stream_crc32: self.stream_crc32,
            transfer_id: self.transfer_id,
            cell_mode: self.cell_mode,
            pages,
        }
    }

    fn encode_page_bytes_into(
        &self,
        page_index: usize,
        page_bytes: &mut Vec<u8>,
    ) -> Result<PageRenderMeta, KotpError> {
        if page_index >= self.total_pages {
            return Err(KotpError::PageIndexOutOfBounds {
                page_index,
                total_pages: self.total_pages,
            });
        }

        let mode = self.cell_mode;
        let max_chunk = mode.max_payload_per_page();
        let start = page_index * max_chunk;
        let end = (start + max_chunk).min(self.inner_stream.len());
        let chunk = &self.inner_stream[start..end];
        let chunk_len = chunk.len() as u16;

        // 1. 建立 24B Header 資料 + 24B RS(48, 24) 校驗碼（零配置寫入前 48B）
        let mut raw_header = [0u8; HEADER_DATA_BYTES];
        raw_header[0] = MAGIC_BYTE_0;
        raw_header[1] = MAGIC_BYTE_1;
        raw_header[2] = ((PROTOCOL_VERSION & 0x0F) << 4) | (mode.code() & 0x0F);
        raw_header[3] = DEFAULT_FLAGS;
        raw_header[4..12].copy_from_slice(&self.transfer_id.to_be_bytes());
        raw_header[12] = page_index as u8;
        raw_header[13] = self.total_pages as u8;
        raw_header[14..16].copy_from_slice(&chunk_len.to_be_bytes());
        raw_header[16..20].copy_from_slice(&self.stream_crc32.to_be_bytes());
        let header_crc32 = crc32_ieee(&raw_header[0..20]);
        raw_header[20..24].copy_from_slice(&header_crc32.to_be_bytes());

        let avail_bytes = mode.available_bytes();
        page_bytes.resize(avail_bytes, 0);
        self.header_rs
            .encode_into(&raw_header, &mut page_bytes[..HEADER_TOTAL_BYTES]);

        // 2. 逐塊執行 RS(255, K) 編碼並直接交錯寫入 BodyStream[i * B + b] = C_b[i]（零堆配置）
        let rs_blocks = mode.rs_blocks();
        let rs_k = mode.rs_k();
        let mut block_buf = [0u8; RS_BODY_N];
        let mut codeword_buf = [0u8; RS_BODY_N];

        for b in 0..rs_blocks {
            let block_start = b * rs_k;
            let block_slice = &mut block_buf[..rs_k];
            if block_start < chunk.len() {
                let copy_len = (chunk.len() - block_start).min(rs_k);
                block_slice[..copy_len]
                    .copy_from_slice(&chunk[block_start..block_start + copy_len]);
                if copy_len < rs_k {
                    block_slice[copy_len..].fill(0);
                }
            } else {
                block_slice.fill(0);
            }

            self.body_rs.encode_into(block_slice, &mut codeword_buf);
            for (i, &byte) in codeword_buf.iter().enumerate() {
                page_bytes[HEADER_TOTAL_BYTES + i * rs_blocks + b] = byte;
            }
        }

        // 3. 尾端補零區強制清零（確保複用緩衝區時不殘留上一頁位元組）
        let body_end = HEADER_TOTAL_BYTES + RS_BODY_N * rs_blocks;
        page_bytes[body_end..avail_bytes].fill(0);

        Ok(PageRenderMeta {
            page_index: page_index as u8,
            total_pages: self.total_pages as u8,
            transfer_id: self.transfer_id,
            cell_mode: mode,
            width: CANVAS_WIDTH,
            height: CANVAS_HEIGHT,
            chunk_len,
            header_crc32,
        })
    }
}

fn pack_file_container_with_sha8(
    filename: &str,
    raw_content: &[u8],
    sha8: [u8; 8],
) -> Result<Vec<u8>, KotpError> {
    let name_bytes = filename.as_bytes();
    if name_bytes.is_empty() || name_bytes.len() > 255 {
        return Err(KotpError::InvalidFilenameLength(name_bytes.len()));
    }
    let raw_size_u32 = u32::try_from(raw_content.len())
        .map_err(|_| KotpError::PayloadExceedsU32(raw_content.len()))?;

    let mut out = Vec::with_capacity(1 + name_bytes.len() + 4 + 8 + raw_content.len());
    out.push(name_bytes.len() as u8);
    out.extend_from_slice(name_bytes);
    out.extend_from_slice(&raw_size_u32.to_be_bytes());
    out.extend_from_slice(&sha8);
    out.extend_from_slice(raw_content);
    Ok(out)
}

/// 封裝原始檔案容器（SPEC 4.1）：
/// `[filename_len: 1B][filename: UTF-8][raw_size: 4B BE][sha256_prefix: 8B][raw_content]`
pub fn pack_file_container(filename: &str, raw_content: &[u8]) -> Result<Vec<u8>, KotpError> {
    let name_bytes = filename.as_bytes();
    if name_bytes.is_empty() || name_bytes.len() > 255 {
        return Err(KotpError::InvalidFilenameLength(name_bytes.len()));
    }
    if u32::try_from(raw_content.len()).is_err() {
        return Err(KotpError::PayloadExceedsU32(raw_content.len()));
    }
    let sha8 = sha256_prefix8(raw_content);
    pack_file_container_with_sha8(filename, raw_content, sha8)
}

fn build_inner_stream_with_sha8(
    filename: &str,
    raw_content: &[u8],
    sha8: [u8; 8],
    mode: CompressionMode,
) -> Result<(CompressionType, Vec<u8>), KotpError> {
    let container = pack_file_container_with_sha8(filename, raw_content, sha8)?;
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

/// 建構含 1-byte `compression_type` 標頭的內層串流：`[compression_type: 1B] || [payload]`。
pub fn build_inner_stream(
    filename: &str,
    raw_content: &[u8],
    mode: CompressionMode,
) -> Result<(CompressionType, Vec<u8>), KotpError> {
    let name_bytes = filename.as_bytes();
    if name_bytes.is_empty() || name_bytes.len() > 255 {
        return Err(KotpError::InvalidFilenameLength(name_bytes.len()));
    }
    if u32::try_from(raw_content.len()).is_err() {
        return Err(KotpError::PayloadExceedsU32(raw_content.len()));
    }
    let sha8 = sha256_prefix8(raw_content);
    build_inner_stream_with_sha8(filename, raw_content, sha8, mode)
}

/// 延遲渲染入口（推薦於 Kobo 裝置使用）：僅完成壓縮與分頁準備，翻頁時再按需繪製單頁影像。
pub fn prepare_document(
    filename: &str,
    raw_content: &[u8],
    options: EncodeOptions,
) -> Result<LazyEncodedDocument, KotpError> {
    LazyEncodedDocument::prepare(filename, raw_content, options)
}

/// 便捷延遲渲染入口：以 UTF-8 Markdown 字串建立 [`LazyEncodedDocument`]。
pub fn prepare_markdown(
    filename: &str,
    markdown: &str,
    options: EncodeOptions,
) -> Result<LazyEncodedDocument, KotpError> {
    LazyEncodedDocument::prepare_markdown(filename, markdown, options)
}

/// 核心編碼入口（Eager 相容層）：一次將任意原始檔案位元組編碼為全部分頁 `1072 × 1448` 灰階點陣圖。
///
/// 在記憶體受限的電子書閱讀器上處理多頁文件時，建議改用 [`prepare_document`] 搭配
/// [`LazyEncodedDocument::render_page_into`]。
pub fn encode_document(
    filename: &str,
    raw_content: &[u8],
    options: EncodeOptions,
) -> Result<EncodedDocument, KotpError> {
    let session = LazyEncodedDocument::prepare(filename, raw_content, options)?;
    Ok(session.render_all_pages())
}

/// 便捷入口：直接編碼 UTF-8 Markdown 字串為全部分頁影像。
pub fn encode_markdown(
    filename: &str,
    markdown: &str,
    options: EncodeOptions,
) -> Result<EncodedDocument, KotpError> {
    encode_document(filename, markdown.as_bytes(), options)
}

static TRANSFER_COUNTER: AtomicU64 = AtomicU64::new(1);

/// 零依賴產生完整 64-bit 低碰撞率 `transfer_id`（SplitMix64 / Murmur3 雪崩攪拌）。
fn generate_transfer_id(sha8: &[u8; 8], stream_crc32: u32) -> u64 {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0x9E37_79B9_7F4A_7C15);
    let seq = TRANSFER_COUNTER.fetch_add(1, Ordering::Relaxed);
    let sha_word = u64::from_be_bytes(*sha8);
    let mut x =
        nanos ^ sha_word ^ ((stream_crc32 as u64) << 17) ^ seq.wrapping_mul(0x9E37_79B9_7F4A_7C15);
    x ^= x >> 30;
    x = x.wrapping_mul(0xBF58_476D_1CE4_E5B9);
    x ^= x >> 27;
    x = x.wrapping_mul(0x94D0_49BB_1331_11EB);
    x ^= x >> 31;
    x
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::pgm::parse_pgm_p5;

    fn sample_bilingual_markdown(repeats: usize) -> String {
        let block = "# Kobo Clara BW 離線閱讀筆記\n\n\
            這是一份測試 **KOTP v2.0** 純 Rust 零依賴編碼模組的雙語 Markdown 範例。\n\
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
                    CompressionMode::Deflate => {
                        assert_eq!(doc.compression_type, CompressionType::Deflate)
                    }
                    CompressionMode::Raw => assert_eq!(doc.compression_type, CompressionType::Raw),
                    CompressionMode::Auto => {
                        assert_eq!(doc.compression_type, CompressionType::Deflate)
                    }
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
    fn lazy_render_matches_eager_bit_for_bit_across_reused_buffers_and_random_order() {
        // 產生多頁無壓縮資料，驗證跳頁與複用單一畫布緩衝不會殘留上一頁像素或 padding
        let md = sample_bilingual_markdown(90);
        for mode in [CellMode::Robust, CellMode::Golden, CellMode::Extreme] {
            let options = EncodeOptions::default()
                .with_cell_mode(mode)
                .with_compression(CompressionMode::Raw)
                .with_transfer_id(0x7C31);

            let eager = encode_markdown("lazy_verify.md", &md, options).expect("eager encode");
            let lazy = prepare_markdown("lazy_verify.md", &md, options).expect("lazy prepare");

            assert_eq!(lazy.filename(), eager.filename);
            assert_eq!(lazy.raw_size(), eager.raw_size);
            assert_eq!(lazy.inner_stream_size(), eager.inner_stream_size);
            assert_eq!(lazy.compression_type(), eager.compression_type);
            assert_eq!(lazy.sha256_prefix(), eager.sha256_prefix);
            assert_eq!(lazy.sha256_prefix_hex(), eager.sha256_prefix_hex());
            assert_eq!(lazy.stream_crc32(), eager.stream_crc32);
            assert_eq!(lazy.transfer_id(), eager.transfer_id);
            assert_eq!(lazy.cell_mode(), eager.cell_mode);
            assert_eq!(lazy.total_pages(), eager.pages.len());
            assert!(lazy.total_pages() >= 2, "Expected multi-page input for {:?}", mode);

            // 刻意以逆序與交錯順序複用同一份 canvas_buf 與 scratch，確認 100% 逐位元組一致
            let mut canvas_buf = vec![0xAAu8; CANVAS_BYTES];
            let mut page_bytes_scratch = vec![0x55u8; mode.available_bytes() + 32];

            let mut order: Vec<usize> = (0..lazy.total_pages()).rev().collect();
            order.push(0);
            order.push(lazy.total_pages() - 1);

            for page_idx in order {
                let expected = &eager.pages[page_idx];
                let meta = lazy
                    .render_page_into_with_scratch(page_idx, &mut canvas_buf, &mut page_bytes_scratch)
                    .expect("lazy render_page_into_with_scratch must succeed");

                assert_eq!(meta.page_index, expected.page_index);
                assert_eq!(meta.total_pages, expected.total_pages);
                assert_eq!(meta.transfer_id, expected.transfer_id);
                assert_eq!(meta.cell_mode, expected.cell_mode);
                assert_eq!(meta.width, expected.width);
                assert_eq!(meta.height, expected.height);
                assert_eq!(meta.chunk_len, expected.chunk_len);
                assert_eq!(meta.header_crc32, expected.header_crc32);
                assert_eq!(page_bytes_scratch, expected.page_bytes);
                assert_eq!(canvas_buf, expected.pixels);

                let owned_page = lazy.render_page(page_idx).expect("lazy render_page");
                assert_eq!(&owned_page, expected);
            }
        }
    }

    #[test]
    fn v2_header_bytes_match_spec_layout_with_64bit_transfer_id_and_crc32() {
        let tid: u64 = 0x9F8E_7D6C_5B4A_3210;
        let doc = encode_markdown(
            "v2_header_check.md",
            "hello kotp v2.0",
            EncodeOptions::default()
                .with_cell_mode(CellMode::Golden)
                .with_compression(CompressionMode::Raw)
                .with_transfer_id(tid),
        )
        .expect("v2 encode");
        assert_eq!(doc.pages.len(), 1);
        let page = &doc.pages[0];
        let h = &page.page_bytes[..HEADER_DATA_BYTES];
        assert_eq!(&h[0..2], b"KT");
        assert_eq!(h[2], (PROTOCOL_VERSION << 4) | CellMode::Golden.code());
        assert_eq!(h[3], DEFAULT_FLAGS);
        assert_eq!(u64::from_be_bytes(h[4..12].try_into().unwrap()), tid);
        assert_eq!(h[12], 0);
        assert_eq!(h[13], 1);
        assert_eq!(u16::from_be_bytes(h[14..16].try_into().unwrap()), page.chunk_len);
        assert_eq!(u32::from_be_bytes(h[16..20].try_into().unwrap()), doc.stream_crc32);
        let expected_hcrc = crc32_ieee(&h[0..20]);
        assert_eq!(u32::from_be_bytes(h[20..24].try_into().unwrap()), expected_hcrc);
        assert_eq!(page.header_crc32, expected_hcrc);
    }

    #[test]
    fn lazy_render_rejects_invalid_page_index_and_buffer_length() {
        let lazy = prepare_markdown(
            "bounds.md",
            "hello lazy renderer",
            EncodeOptions::default().with_transfer_id(0x0010),
        )
        .expect("prepare");
        assert_eq!(lazy.total_pages(), 1);

        let err_oob = lazy.render_page(1).unwrap_err();
        assert!(matches!(
            err_oob,
            KotpError::PageIndexOutOfBounds {
                page_index: 1,
                total_pages: 1
            }
        ));

        let mut short_buf = vec![0u8; 1024];
        let err_buf = lazy.render_page_into(0, &mut short_buf).unwrap_err();
        assert!(matches!(
            err_buf,
            KotpError::InvalidCanvasBufferLength {
                actual: 1024,
                expected: CANVAS_BYTES
            }
        ));
    }

    #[test]
    fn lazy_streaming_pgm_export_matches_eager_pages() {
        let md = sample_bilingual_markdown(45);
        let options = EncodeOptions::default()
            .with_cell_mode(CellMode::Golden)
            .with_compression(CompressionMode::Raw)
            .with_transfer_id(0xCAFE_BABE_0000_0001);
        let lazy = prepare_markdown("stream_export.md", &md, options).expect("prepare");
        let eager = lazy.render_all_pages();

        let out_dir = std::env::temp_dir().join("kotp_encoder_lazy_stream_pgm");
        let files = lazy
            .write_all_pgm_to_dir(&out_dir, "lazy")
            .expect("streaming PGM export");
        assert_eq!(files.len(), eager.pages.len());

        for (page, file_path) in eager.pages.iter().zip(files.iter()) {
            let disk_bytes = std::fs::read(file_path).expect("read exported PGM");
            let (w, h, pixels) = parse_pgm_p5(&disk_bytes).expect("parse exported PGM");
            assert_eq!((w, h), (CANVAS_WIDTH, CANVAS_HEIGHT));
            assert_eq!(pixels, page.pixels);
            let _ = std::fs::remove_file(file_path);
        }
        let _ = std::fs::remove_dir(&out_dir);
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
                .with_transfer_id(0xDEAD_BEEF_1234_5678),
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

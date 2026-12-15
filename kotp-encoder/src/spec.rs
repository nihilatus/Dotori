//! KOTP v2.0 畫布尺寸、三檔密度規格、內層壓縮型別與 ArUco DICT_4X4_50 定義（SPEC 第 2、3、4、5 節）。

/// KOTP 協議版本號
pub const PROTOCOL_VERSION: u8 = 2;
/// 分頁標頭 Magic bytes (`"KT"`)
pub const MAGIC_BYTE_0: u8 = 0x4B; // 'K'
pub const MAGIC_BYTE_1: u8 = 0x54; // 'T'
/// 分頁標頭保留 flags（v2.0 固定為 0x00）
pub const DEFAULT_FLAGS: u8 = 0x00;

/// Kobo Clara BW 原生畫布寬度（像素）
pub const CANVAS_WIDTH: usize = 1072;
/// Kobo Clara BW 原生畫布高度（像素）
pub const CANVAS_HEIGHT: usize = 1448;
/// 全畫布 8-bit 灰階位元組總數（1072 * 1448 = 1,552,256 bytes）
pub const CANVAS_BYTES: usize = CANVAS_WIDTH * CANVAS_HEIGHT;
/// 上／左／右靜區白邊寬度（像素）
pub const QUIET_ZONE: usize = 36;
/// 有效點陣最大寬度（像素）
pub const MATRIX_MAX_WIDTH: usize = 1000;
/// 有效點陣高度（像素）
pub const MATRIX_HEIGHT: usize = 1320;
/// 底部純白狀態列起始 Y 座標（像素）
pub const STATUS_BAR_Y: usize = 1356;
/// 底部純白狀態列高度（像素，由上層閱讀器疊字）
pub const STATUS_BAR_HEIGHT: usize = 92;

/// 灰階純黑像素值（對應位元 `1`）
pub const PIXEL_BLACK: u8 = 0x00;
/// 灰階純白像素值（對應位元 `0`）
pub const PIXEL_WHITE: u8 = 0xFF;

/// 四角保留區邊長（網格數：12x12 標記 + 內側 2 格純白靜區）
pub const CORNER_RESERVED_CELLS: usize = 14;
/// 四角標記本體邊長（網格數：6x6 邏輯格各放大為 2x2）
pub const CORNER_MARKER_CELLS: usize = 12;
/// 內部 7x7 校準錨點半徑（center ± 3）
pub const ANCHOR_HALF_SIZE: isize = 3;

/// 分頁標頭總長度（24B 資料 + 24B RS(48, 24) 校驗）
pub const HEADER_TOTAL_BYTES: usize = 48;
/// 分頁標頭原始資料長度
pub const HEADER_DATA_BYTES: usize = 24;
/// 主體 Reed-Solomon 碼字長度 N
pub const RS_BODY_N: usize = 255;
/// 單次傳輸最大頁數
pub const MAX_TOTAL_PAGES: usize = 255;

/// 內層串流第 0 byte 的壓縮型別識別碼。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum CompressionType {
    /// `0x00`：無壓縮，後續位元組即為原始 FileContainer
    Raw = 0x00,
    /// `0x01`：標準 RFC 1950 Zlib 封裝之 RFC 1951 Deflate（與 Android `java.util.zip.Inflater` 直接互通）
    Deflate = 0x01,
    /// `0x02`：Zstd（協議保留位，純 Rust 零依賴編碼端不產生）
    Zstd = 0x02,
}

impl CompressionType {
    /// 取得對應的協議位元組代碼。
    #[inline]
    pub const fn as_u8(self) -> u8 {
        self as u8
    }

    /// 由位元組代碼反查壓縮型別。
    #[inline]
    pub const fn from_u8(code: u8) -> Option<Self> {
        match code {
            0x00 => Some(Self::Raw),
            0x01 => Some(Self::Deflate),
            0x02 => Some(Self::Zstd),
            _ => None,
        }
    }
}

/// 三檔點陣密度規格（SPEC 2.2 與 5.3）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum CellMode {
    /// Mode 0：穩健檔（5×5 px，200×264 格，每頁淨載荷 5,075 B）
    Robust = 0,
    /// Mode 1：黃金主力預設檔（4×4 px，250×330 格，每頁淨載荷 7,917 B）
    Golden = 1,
    /// Mode 2：極限測試檔（3×3 px，333×440 格，每頁淨載荷 13,370 B）
    Extreme = 2,
}

const ANCHOR_COLS_ROBUST: &[usize] = &[50, 100, 150];
const ANCHOR_ROWS_ROBUST: &[usize] = &[53, 106, 159, 212];

const ANCHOR_COLS_GOLDEN: &[usize] = &[50, 100, 150, 200];
const ANCHOR_ROWS_GOLDEN: &[usize] = &[55, 110, 165, 220, 275];

const ANCHOR_COLS_EXTREME: &[usize] = &[55, 111, 166, 222, 277];
const ANCHOR_ROWS_EXTREME: &[usize] = &[55, 110, 165, 220, 275, 330, 385];

impl CellMode {
    /// 協議代號（`0`, `1`, `2`）。
    #[inline]
    pub const fn code(self) -> u8 {
        self as u8
    }

    /// 由協議代號反查密度檔位。
    #[inline]
    pub const fn from_code(code: u8) -> Option<Self> {
        match code {
            0 => Some(Self::Robust),
            1 => Some(Self::Golden),
            2 => Some(Self::Extreme),
            _ => None,
        }
    }

    /// 單一網格邊長（像素）。
    #[inline]
    pub const fn cell_size_px(self) -> usize {
        match self {
            Self::Robust => 5,
            Self::Golden => 4,
            Self::Extreme => 3,
        }
    }

    /// 水平網格數 C。
    #[inline]
    pub const fn cols(self) -> usize {
        match self {
            Self::Robust => 200,
            Self::Golden => 250,
            Self::Extreme => 333,
        }
    }

    /// 垂直網格數 R。
    #[inline]
    pub const fn rows(self) -> usize {
        match self {
            Self::Robust => 264,
            Self::Golden => 330,
            Self::Extreme => 440,
        }
    }

    /// 總網格數 `C * R`。
    #[inline]
    pub const fn total_cells(self) -> usize {
        self.cols() * self.rows()
    }

    /// 四角與內部校準錨點合計保留格數。
    #[inline]
    pub const fn reserved_cells(self) -> usize {
        match self {
            Self::Robust => 1_372,
            Self::Golden => 1_764,
            Self::Extreme => 2_499,
        }
    }

    /// 可寫入資料的網格數。
    #[inline]
    pub const fn data_cells(self) -> usize {
        self.total_cells() - self.reserved_cells()
    }

    /// 單頁可用總位元組數（含 48B Header + 主體 RS 區 + 尾端補零）。
    #[inline]
    pub const fn available_bytes(self) -> usize {
        match self {
            Self::Robust => 6_428,
            Self::Golden => 10_092,
            Self::Extreme => 18_002,
        }
    }

    /// 扣除 48B Header 後的主體可用位元組數。
    #[inline]
    pub const fn body_available_bytes(self) -> usize {
        self.available_bytes() - HEADER_TOTAL_BYTES
    }

    /// 主體 `RS(255, K)` 的資訊長度 `K`。
    #[inline]
    pub const fn rs_k(self) -> usize {
        match self {
            Self::Robust | Self::Golden => 203,
            Self::Extreme => 191,
        }
    }

    /// 主體交錯區塊數 `B`。
    #[inline]
    pub const fn rs_blocks(self) -> usize {
        match self {
            Self::Robust => 25,
            Self::Golden => 39,
            Self::Extreme => 70,
        }
    }

    /// 主體尾端補零位元組數。
    #[inline]
    pub const fn tail_padding_bytes(self) -> usize {
        match self {
            Self::Robust => 5,
            Self::Golden => 99,
            Self::Extreme => 104,
        }
    }

    /// 單頁淨載荷上限 `B * K`（位元組）。
    #[inline]
    pub const fn max_payload_per_page(self) -> usize {
        self.rs_blocks() * self.rs_k()
    }

    /// 內部校準錨點欄位中心座標集合。
    #[inline]
    pub const fn anchor_cols(self) -> &'static [usize] {
        match self {
            Self::Robust => ANCHOR_COLS_ROBUST,
            Self::Golden => ANCHOR_COLS_GOLDEN,
            Self::Extreme => ANCHOR_COLS_EXTREME,
        }
    }

    /// 內部校準錨點列位中心座標集合。
    #[inline]
    pub const fn anchor_rows(self) -> &'static [usize] {
        match self {
            Self::Robust => ANCHOR_ROWS_ROBUST,
            Self::Golden => ANCHOR_ROWS_GOLDEN,
            Self::Extreme => ANCHOR_ROWS_EXTREME,
        }
    }

    /// 建構長度為 `rows * cols` 的保留格查找表（`true` 表示保留格，不寫入資料位元）。
    pub fn build_reserved_mask(self) -> Vec<bool> {
        let cols = self.cols();
        let rows = self.rows();
        let mut mask = vec![false; rows * cols];

        // 1. 四角 14x14 保留區（TL / TR / BL / BR）
        for r in 0..CORNER_RESERVED_CELLS {
            for c in 0..CORNER_RESERVED_CELLS {
                mask[r * cols + c] = true; // TL
                mask[r * cols + (cols - 1 - c)] = true; // TR
                mask[(rows - 1 - r) * cols + c] = true; // BL
                mask[(rows - 1 - r) * cols + (cols - 1 - c)] = true; // BR
            }
        }

        // 2. 內部 7x7 校準錨點保留區
        let cols_i = cols as isize;
        let rows_i = rows as isize;
        for &ar in self.anchor_rows() {
            let ar_i = ar as isize;
            for &ac in self.anchor_cols() {
                let ac_i = ac as isize;
                for dr in -ANCHOR_HALF_SIZE..=ANCHOR_HALF_SIZE {
                    let rr = ar_i + dr;
                    if !(0..rows_i).contains(&rr) {
                        continue;
                    }
                    for dc in -ANCHOR_HALF_SIZE..=ANCHOR_HALF_SIZE {
                        let cc = ac_i + dc;
                        if (0..cols_i).contains(&cc) {
                            mask[(rr as usize) * cols + (cc as usize)] = true;
                        }
                    }
                }
            }
        }

        mask
    }
}

/// OpenCV 標準 ArUco 字典 `DICT_4X4_50` ID 0..3（SPEC 3.1）。
/// 內部 4×4 位元矩陣，row-major MSB-first，1 = 白，0 = 黑。
pub const ARUCO_DICT_4X4_CODES: [u16; 4] = [
    0xB532, // ID 0 (TL): 1011 / 0101 / 0011 / 0010
    0x40CD, // ID 1 (TR): 0100 / 0000 / 1100 / 1101
    0x88AF, // ID 2 (BR): 1000 / 1000 / 1010 / 1111
    0xC6B7, // ID 3 (BL): 1100 / 0110 / 1011 / 0111
];

/// 判斷 ArUco 標記在 6×6 邏輯格 `(row, col)` 是否為白色（`true` = 白，`false` = 黑）。
#[inline]
pub const fn aruco_is_white_logical_cell(marker_id: usize, row: usize, col: usize) -> bool {
    if row == 0 || row == 5 || col == 0 || col == 5 {
        return false; // 外圍 1 格純黑邊框
    }
    let inner_row = row - 1;
    let inner_col = col - 1;
    let bit_idx = 15 - (inner_row * 4 + inner_col);
    ((ARUCO_DICT_4X4_CODES[marker_id] >> bit_idx) & 1) == 1
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cell_mode_counts_match_spec_2_2_and_5_3() {
        for mode in [CellMode::Robust, CellMode::Golden, CellMode::Extreme] {
            let mask = mode.build_reserved_mask();
            let reserved = mask.iter().filter(|&&v| v).count();
            let data_cells = mask.len() - reserved;
            assert_eq!(reserved, mode.reserved_cells());
            assert_eq!(data_cells, mode.data_cells());
            assert_eq!(data_cells / 8, mode.available_bytes());
            assert_eq!(
                mode.body_available_bytes(),
                mode.rs_blocks() * RS_BODY_N + mode.tail_padding_bytes()
            );
        }
    }

    #[test]
    fn aruco_border_is_black_and_id0_matches_spec() {
        for id in 0..4 {
            for r in 0..6 {
                for c in 0..6 {
                    if r == 0 || r == 5 || c == 0 || c == 5 {
                        assert!(!aruco_is_white_logical_cell(id, r, c));
                    }
                }
            }
        }
        // ID 0 = 0xB532 => row0: 1011, row1: 0101, row2: 0011, row3: 0010
        assert!(aruco_is_white_logical_cell(0, 1, 1));
        assert!(!aruco_is_white_logical_cell(0, 1, 2));
        assert!(aruco_is_white_logical_cell(0, 1, 3));
        assert!(aruco_is_white_logical_cell(0, 1, 4));
        assert!(!aruco_is_white_logical_cell(0, 4, 4));
    }
}

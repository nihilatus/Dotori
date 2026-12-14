//! KOTP v1.0 1072×1448 8-bit 灰階點陣圖繪製引擎（SPEC 第 2、3、6 節）。
//!
//! 輸出為長度 `1072 * 1448 = 1,552,256` bytes 的 8-bit 灰階 `Vec<u8>`：
//! - `0x00` = 純黑（位元 `1`）
//! - `0xFF` = 純白（位元 `0`）
//! - 上／左／右 36 px 靜區嚴格為純白（`0xFF`）
//! - 底部 `1072 × 92 px`（`y = 1356..1447`）狀態列維持純白（`0xFF`），
//!   不內嵌字型或渲染文字，供 `momoji` 主程式字體層疊加檔名與頁碼。

use crate::spec::{
    aruco_is_white_logical_cell, CellMode, CANVAS_BYTES, CANVAS_WIDTH, CORNER_MARKER_CELLS,
    PIXEL_BLACK, PIXEL_WHITE, QUIET_ZONE,
};
use crate::xorshift32::Xorshift32Mask;

/// 將單頁已編碼之 `page_bytes`（32B Header + 交錯 Body + 尾端補零）繪製為 `1072 × 1448` 灰階緩衝。
pub fn render_page_pixels(mode: CellMode, page_bytes: &[u8]) -> Vec<u8> {
    // 整張畫布預設純白（自動涵蓋四邊靜區與底部 1072×92 狀態列）
    let mut pixels = vec![PIXEL_WHITE; CANVAS_BYTES];

    let cols = mode.cols();
    let rows = mode.rows();
    let cell_size = mode.cell_size_px();
    let reserved = mode.build_reserved_mask();

    // 1. 繪製四角 ArUco DICT_4X4_50（每個邏輯格放大為 2×2 網格 -> 12×12 網格）
    draw_corner_marker(&mut pixels, cell_size, 0, 0, 0); // TL (ID 0)
    draw_corner_marker(&mut pixels, cell_size, 1, cols - CORNER_MARKER_CELLS, 0); // TR (ID 1)
    draw_corner_marker(
        &mut pixels,
        cell_size,
        2,
        cols - CORNER_MARKER_CELLS,
        rows - CORNER_MARKER_CELLS,
    ); // BR (ID 2)
    draw_corner_marker(&mut pixels, cell_size, 3, 0, rows - CORNER_MARKER_CELLS); // BL (ID 3)

    // 2. 繪製內部 7×7 校準錨點（中心黑 0、距離 1 白、距離 2 黑、距離 3 白）
    for &ar in mode.anchor_rows() {
        for &ac in mode.anchor_cols() {
            for dr in -2isize..=2 {
                for dc in -2isize..=2 {
                    let dist = dc.abs().max(dr.abs());
                    if dist == 0 || dist == 2 {
                        paint_black_cell(
                            &mut pixels,
                            cell_size,
                            (ac as isize + dc) as usize,
                            (ar as isize + dr) as usize,
                        );
                    }
                }
            }
        }
    }

    // 3. 依 Row-major 順序寫入資料位元（MSB-first），並與鎖定版 Xorshift32 遮罩執行 XOR
    let total_data_bits = page_bytes.len() * 8;
    let mut mask_gen = Xorshift32Mask::default();
    let mut bit_index = 0usize;

    for r in 0..rows {
        let row_base = r * cols;
        for c in 0..cols {
            if reserved[row_base + c] {
                continue;
            }
            let data_bit = if bit_index < total_data_bits {
                let byte_val = page_bytes[bit_index >> 3];
                (byte_val >> (7 - (bit_index & 7))) & 1
            } else {
                0
            };
            let rendered_bit = data_bit ^ mask_gen.next_bit();
            if rendered_bit == 1 {
                paint_black_cell(&mut pixels, cell_size, c, r);
            }
            bit_index += 1;
        }
    }

    pixels
}

#[inline]
fn paint_black_cell(pixels: &mut [u8], cell_size: usize, col: usize, row: usize) {
    let x0 = QUIET_ZONE + col * cell_size;
    let y0 = QUIET_ZONE + row * cell_size;
    for dy in 0..cell_size {
        let row_off = (y0 + dy) * CANVAS_WIDTH + x0;
        for dx in 0..cell_size {
            pixels[row_off + dx] = PIXEL_BLACK;
        }
    }
}

fn draw_corner_marker(
    pixels: &mut [u8],
    cell_size: usize,
    marker_id: usize,
    start_col: usize,
    start_row: usize,
) {
    for lr in 0..6 {
        for lc in 0..6 {
            let is_black = !aruco_is_white_logical_cell(marker_id, lr, lc);
            if is_black {
                let gc = start_col + lc * 2;
                let gr = start_row + lr * 2;
                paint_black_cell(pixels, cell_size, gc, gr);
                paint_black_cell(pixels, cell_size, gc + 1, gr);
                paint_black_cell(pixels, cell_size, gc, gr + 1);
                paint_black_cell(pixels, cell_size, gc + 1, gr + 1);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::spec::{CANVAS_HEIGHT, STATUS_BAR_Y};

    #[test]
    fn rendered_canvas_preserves_quiet_zones_and_blank_white_status_bar() {
        for mode in [CellMode::Robust, CellMode::Golden, CellMode::Extreme] {
            let page_bytes = vec![0xA5u8; mode.available_bytes()];
            let pixels = render_page_pixels(mode, &page_bytes);
            assert_eq!(pixels.len(), CANVAS_BYTES);

            // 頂部 36px 靜區純白
            for y in 0..QUIET_ZONE {
                for x in 0..CANVAS_WIDTH {
                    assert_eq!(pixels[y * CANVAS_WIDTH + x], PIXEL_WHITE);
                }
            }
            // 左右 36px 靜區純白
            for y in 0..CANVAS_HEIGHT {
                for x in 0..QUIET_ZONE {
                    assert_eq!(pixels[y * CANVAS_WIDTH + x], PIXEL_WHITE);
                }
                for x in (CANVAS_WIDTH - QUIET_ZONE)..CANVAS_WIDTH {
                    assert_eq!(pixels[y * CANVAS_WIDTH + x], PIXEL_WHITE);
                }
            }
            // 底部 1072×92px 狀態列嚴格純白（0xFF），不繪製文字
            for y in STATUS_BAR_Y..CANVAS_HEIGHT {
                for x in 0..CANVAS_WIDTH {
                    assert_eq!(
                        pixels[y * CANVAS_WIDTH + x],
                        PIXEL_WHITE,
                        "Bottom status bar pixel ({}, {}) must remain pure white",
                        x,
                        y
                    );
                }
            }
            // 像素僅允許純黑 (0x00) 或純白 (0xFF)
            assert!(pixels.iter().all(|&p| p == PIXEL_BLACK || p == PIXEL_WHITE));
        }
    }

    #[test]
    fn rendered_canvas_exact_data_bit_roundtrip_without_optics() {
        for mode in [CellMode::Robust, CellMode::Golden, CellMode::Extreme] {
            let page_bytes: Vec<u8> = (0..mode.available_bytes())
                .map(|i| ((i * 131 + 17) & 0xFF) as u8)
                .collect();
            let pixels = render_page_pixels(mode, &page_bytes);

            // 從渲染結果直接反解回 page_bytes，驗證網格座標、遮罩與 MSB-first 100% 無損
            let cols = mode.cols();
            let rows = mode.rows();
            let s = mode.cell_size_px();
            let reserved = mode.build_reserved_mask();
            let mut mask_gen = Xorshift32Mask::default();

            let mut recovered = vec![0u8; page_bytes.len()];
            let total_bits = page_bytes.len() * 8;
            let mut bit_idx = 0usize;

            for r in 0..rows {
                for c in 0..cols {
                    if reserved[r * cols + c] {
                        continue;
                    }
                    if bit_idx >= total_bits {
                        break;
                    }
                    let px = QUIET_ZONE + c * s + s / 2;
                    let py = QUIET_ZONE + r * s + s / 2;
                    let rendered_bit = if pixels[py * CANVAS_WIDTH + px] == PIXEL_BLACK {
                        1u8
                    } else {
                        0u8
                    };
                    let data_bit = rendered_bit ^ mask_gen.next_bit();
                    if data_bit == 1 {
                        recovered[bit_idx >> 3] |= 1u8 << (7 - (bit_idx & 7));
                    }
                    bit_idx += 1;
                }
            }

            assert_eq!(recovered, page_bytes, "Grid bit roundtrip failed for {:?}", mode);
        }
    }
}

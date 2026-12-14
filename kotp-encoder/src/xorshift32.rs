//! KOTP v1.0 SPEC 6.2 鎖定版 Xorshift32 確定性偽隨機遮罩產生器：
//! 1. Advance-first（先推進再取值）：初始狀態 `0x5A3C96A5`，產生第一組 k=0..31 前先推進取得 `w0`。
//! 2. 標準無號 32-bit Marsaglia (13 / 17 / 5) 移位：`x ^= x << 13; x ^= x >> 17; x ^= x << 5`。
//! 3. LSB-first 取位元：`mask_bit(k) = (w >> (k % 32)) & 1`。

/// SPEC 6.2 鎖定預設種子（不可為 0）
pub const DEFAULT_SEED: u32 = 0x5A3C_96A5;

/// 跨端位元鎖定之 Xorshift32 遮罩位元流產生器。
#[derive(Debug, Clone)]
pub struct Xorshift32Mask {
    state: u32,
    current_word: u32,
    bit_offset: u8,
}

impl Default for Xorshift32Mask {
    fn default() -> Self {
        Self::new(DEFAULT_SEED)
    }
}

impl Xorshift32Mask {
    /// 以指定非零種子建立產生器（預設請使用 [`DEFAULT_SEED`]）。
    ///
    /// # Panics
    /// 若 `seed == 0` 則會 panic（Xorshift32 不可為全零狀態）。
    pub fn new(seed: u32) -> Self {
        assert!(seed != 0, "Xorshift32 seed must be non-zero");
        Self {
            state: seed,
            current_word: 0,
            bit_offset: 32, // 設為 32 確保 k = 0 時先執行 Advance-first 推進取得 w0
        }
    }

    /// 執行一次標準無號 Marsaglia (13, 17, 5) 狀態推進並回傳 32-bit 字組。
    #[inline]
    pub fn next_word(&mut self) -> u32 {
        let mut x = self.state;
        x ^= x << 13;
        x ^= x >> 17;
        x ^= x << 5;
        self.state = x;
        x
    }

    /// 依序取得下一個遮罩位元（`0` 或 `1`），嚴格遵循 Advance-first 與 LSB-first。
    #[inline]
    pub fn next_bit(&mut self) -> u8 {
        if self.bit_offset >= 32 {
            self.current_word = self.next_word();
            self.bit_offset = 0;
        }
        let bit = ((self.current_word >> self.bit_offset) & 1) as u8;
        self.bit_offset += 1;
        bit
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn golden_test_vectors_match_spec_6_2() {
        let mut gen = Xorshift32Mask::default();
        assert_eq!(gen.next_word(), 0xD5E2_08F1);
        assert_eq!(gen.next_word(), 0x0B70_336F);
        assert_eq!(gen.next_word(), 0xAEA7_69C1);
        assert_eq!(gen.next_word(), 0x3072_69CE);
    }

    #[test]
    fn lsb_first_bit_extraction_matches_first_128_bits() {
        let expected_words = [0xD5E2_08F1u32, 0x0B70_336Fu32, 0xAEA7_69C1u32, 0x3072_69CEu32];
        let mut gen = Xorshift32Mask::default();
        for (w_idx, &word) in expected_words.iter().enumerate() {
            for bit_idx in 0..32u32 {
                let expected = ((word >> bit_idx) & 1) as u8;
                assert_eq!(
                    gen.next_bit(),
                    expected,
                    "Mismatch at word {} bit {}",
                    w_idx,
                    bit_idx
                );
            }
        }
    }
}

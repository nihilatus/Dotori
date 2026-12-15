//! KOTP v2.0 SPEC 5.1 統一參數之純 Rust Reed-Solomon 系統碼編碼器：
//! - 有限體：`GF(2^8)`，本原多項式 `P(x) = x^8 + x^4 + x^3 + x^2 + 1`（`0x11D`）
//! - 本原元：`alpha = 2`，First Consecutive Root (`FCR`) = `0`
//! - 生成多項式：`G(x) = prod_{i=0}^{2t-1} (x - alpha^i)`
//! - 系統碼（Systematic）：原始資料 `k` bytes 在前，校驗碼 `n - k` bytes 在後。
//!
//! 支援完整碼（`RS(255, 203)`、`RS(255, 191)`）與縮短碼（`RS(48, 24)`），
//! 與 Android Kotlin 端 `ReedSolomonCodec` 位元組完全一致。

use crate::spec::CellMode;

const PRIMITIVE_POLY: usize = 0x11D;

/// 編譯期建構 `GF(2^8)` 指數表與對數表（零執行期初始化成本）。
struct Gf256Tables {
    exp: [u8; 512],
    log: [u8; 256],
}

const GF256: Gf256Tables = {
    let mut exp = [0u8; 512];
    let mut log = [0u8; 256];
    let mut x: usize = 1;
    let mut i: usize = 0;
    while i < 255 {
        exp[i] = x as u8;
        log[x] = i as u8;
        x <<= 1;
        if (x & 0x100) != 0 {
            x ^= PRIMITIVE_POLY;
        }
        i += 1;
    }
    let mut j: usize = 255;
    while j < 512 {
        exp[j] = exp[j - 255];
        j += 1;
    }
    Gf256Tables { exp, log }
};

/// `GF(2^8)` 乘法。
#[inline]
pub const fn gf_mul(a: u8, b: u8) -> u8 {
    if a == 0 || b == 0 {
        return 0;
    }
    GF256.exp[GF256.log[a as usize] as usize + GF256.log[b as usize] as usize]
}

/// 系統碼 Reed-Solomon 編碼器。
#[derive(Debug, Clone)]
pub struct ReedSolomonEncoder {
    n: usize,
    k: usize,
    parity_len: usize,
    /// 生成多項式係數（高次到低次，`generator[0] == 1`）。
    generator: Vec<u8>,
}

impl ReedSolomonEncoder {
    /// 建立 `RS(n, k)` 編碼器（`2 <= n <= 255`，`1 <= k < n`，`n - k` 須為偶數）。
    pub fn new(n: usize, k: usize) -> Self {
        assert!((2..=255).contains(&n), "RS n must be in 2..=255");
        assert!(k >= 1 && k < n, "RS k must be in 1..n");
        let parity_len = n - k;
        assert!(parity_len % 2 == 0, "RS parity length must be even");
        let generator = build_generator(parity_len);
        Self {
            n,
            k,
            parity_len,
            generator,
        }
    }

    /// 分頁標頭專用 `RS(48, 24)` 編碼器。
    pub fn header_encoder() -> Self {
        Self::new(48, 24)
    }

    /// 依密度檔位建立主體專用 `RS(255, K)` 編碼器。
    pub fn body_encoder_for(mode: CellMode) -> Self {
        Self::new(255, mode.rs_k())
    }

    /// 系統碼零配置編碼：輸入長度須等於 `k`，輸出切片長度須等於 `n`，
    /// 直接寫入完整碼字 `[data | parity]` 至 `out`。
    pub fn encode_into(&self, data: &[u8], out: &mut [u8]) {
        assert_eq!(
            data.len(),
            self.k,
            "RS({}, {}) requires exact {} input bytes, got {}",
            self.n,
            self.k,
            self.k,
            data.len()
        );
        assert_eq!(
            out.len(),
            self.n,
            "RS({}, {}) requires exact {} output bytes, got {}",
            self.n,
            self.k,
            self.n,
            out.len()
        );

        out[..self.k].copy_from_slice(data);
        let remainder = &mut out[self.k..self.n];
        remainder.fill(0);

        for &byte in data {
            let feedback = byte ^ remainder[0];
            if feedback != 0 {
                for j in 0..(self.parity_len - 1) {
                    remainder[j] = remainder[j + 1] ^ gf_mul(self.generator[j + 1], feedback);
                }
                remainder[self.parity_len - 1] =
                    gf_mul(self.generator[self.parity_len], feedback);
            } else {
                for j in 0..(self.parity_len - 1) {
                    remainder[j] = remainder[j + 1];
                }
                remainder[self.parity_len - 1] = 0;
            }
        }
    }

    /// 系統碼編碼：輸入長度須等於 `k`，回傳長度為 `n` 的完整碼字 `[data | parity]`。
    pub fn encode(&self, data: &[u8]) -> Vec<u8> {
        let mut out = vec![0u8; self.n];
        self.encode_into(data, &mut out);
        out
    }

    /// 取得碼字總長 `n`。
    #[inline]
    pub fn n(&self) -> usize {
        self.n
    }

    /// 取得原始資料長度 `k`。
    #[inline]
    pub fn k(&self) -> usize {
        self.k
    }

    /// 取得校驗碼長度 `n - k`。
    #[inline]
    pub fn parity_len(&self) -> usize {
        self.parity_len
    }
}

fn build_generator(parity_len: usize) -> Vec<u8> {
    let mut poly = vec![1u8];
    for i in 0..parity_len {
        let root = GF256.exp[i]; // FCR = 0 => alpha^i
        let mut next = vec![0u8; poly.len() + 1];
        for (j, &coeff) in poly.iter().enumerate() {
            next[j] ^= coeff;
            next[j + 1] ^= gf_mul(coeff, root);
        }
        poly = next;
    }
    poly
}

#[cfg(test)]
mod tests {
    use super::*;

    fn eval_syndromes(codeword: &[u8], parity_len: usize) -> Vec<u8> {
        let mut syndromes = Vec::with_capacity(parity_len);
        for i in 0..parity_len {
            let root = GF256.exp[i];
            let mut acc = 0u8;
            for &b in codeword {
                acc = gf_mul(acc, root) ^ b;
            }
            syndromes.push(acc);
        }
        syndromes
    }

    #[test]
    fn all_kotp_rs_codewords_have_zero_syndromes() {
        let configs = [(48, 24), (255, 203), (255, 191)];
        for (n, k) in configs {
            let enc = ReedSolomonEncoder::new(n, k);
            let msg: Vec<u8> = (0..k).map(|i| ((i * 37 + 11) & 0xFF) as u8).collect();
            let cw = enc.encode(&msg);
            assert_eq!(cw.len(), n);
            assert_eq!(&cw[..k], msg.as_slice());

            let syndromes = eval_syndromes(&cw, n - k);
            assert!(
                syndromes.iter().all(|&s| s == 0),
                "RS({}, {}) produced non-zero syndrome: {:?}",
                n,
                k,
                syndromes
            );
        }
    }

    #[test]
    fn corrupted_codeword_triggers_nonzero_syndrome() {
        let enc = ReedSolomonEncoder::header_encoder();
        let msg = [
            0x4B, 0x54, 0x21, 0x00, 0x12, 0x34, 0x56, 0x78, 0x9A, 0xBC, 0xDE, 0xF0, 0x00, 0x01,
            0x00, 0x80, 0xAA, 0xBB, 0xCC, 0xDD, 0x11, 0x22, 0x33, 0x44,
        ];
        let mut cw = enc.encode(&msg);
        cw[5] ^= 0x42;
        let syndromes = eval_syndromes(&cw, 24);
        assert!(syndromes.iter().any(|&s| s != 0));
    }

    #[test]
    fn encode_into_matches_encode_and_overwrites_dirty_buffer() {
        for (n, k) in [(48, 24), (255, 203), (255, 191)] {
            let enc = ReedSolomonEncoder::new(n, k);
            let mut dirty = vec![0xFFu8; n];

            // 1. 全零訊息（驗證 feedback == 0 快速路徑）
            let zeros = vec![0u8; k];
            enc.encode_into(&zeros, &mut dirty);
            assert_eq!(dirty, vec![0u8; n]);

            // 2. 混合訊息覆寫同一份髒緩衝區
            let msg: Vec<u8> = (0..k).map(|i| if i % 5 == 0 { 0 } else { ((i * 53 + 7) & 0xFF) as u8 }).collect();
            dirty.fill(0xAA);
            enc.encode_into(&msg, &mut dirty);
            assert_eq!(dirty, enc.encode(&msg));
            assert!(eval_syndromes(&dirty, n - k).iter().all(|&s| s == 0));
        }
    }
}

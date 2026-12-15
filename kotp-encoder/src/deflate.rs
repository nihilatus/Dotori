//! 純 Rust 零依賴 RFC 1951 Deflate（LZ77 雜湊鏈 + Fixed Huffman）與 RFC 1950 Zlib 封裝實作。
//!
//! 輸出之 Zlib 串流（`0x78 0x9C` + RFC 1951 Deflate + Big-Endian Adler-32）可直接由
//! Android 內建之 `java.util.zip.Inflater`（預設 `nowrap = false`）無縫解壓。

use crate::checksum::adler32;

const WINDOW_SIZE: usize = 32_768;
const WINDOW_MASK: usize = WINDOW_SIZE - 1;
const HASH_SIZE: usize = 32_768;
const HASH_MASK: usize = HASH_SIZE - 1;
const MIN_MATCH: usize = 3;
const MAX_MATCH: usize = 258;
// UTF-8 中日文單字固定佔 3 bytes，常見字元（如「の」「的」「、」「。」）在 32KiB 視窗內
// 雜湊鏈較長；提高至 256（對齊 zlib level 7）可在涵蓋大部分視窗與 Kobo ARM 效能間取得平衡。
const MAX_CHAIN_LEN: usize = 256;
const LAZY_THRESHOLD: usize = 32;

/// RFC 1951 Section 3.2.5：Length 符號 `257..=285` 對應 `(base_len, extra_bits)`。
const LENGTH_TABLE: [(u16, u8); 29] = [
    (3, 0), (4, 0), (5, 0), (6, 0), (7, 0), (8, 0), (9, 0), (10, 0),
    (11, 1), (13, 1), (15, 1), (17, 1),
    (19, 2), (23, 2), (27, 2), (31, 2),
    (35, 3), (43, 3), (51, 3), (59, 3),
    (67, 4), (83, 4), (99, 4), (115, 4),
    (131, 5), (163, 5), (195, 5), (227, 5),
    (258, 0),
];

/// RFC 1951 Section 3.2.5：Distance 符號 `0..=29` 對應 `(base_dist, extra_bits)`。
const DIST_TABLE: [(u16, u8); 30] = [
    (1, 0), (2, 0), (3, 0), (4, 0),
    (5, 1), (7, 1),
    (9, 2), (13, 2),
    (17, 3), (25, 3),
    (33, 4), (49, 4),
    (65, 5), (97, 5),
    (129, 6), (193, 6),
    (257, 7), (385, 7),
    (513, 8), (769, 8),
    (1025, 9), (1537, 9),
    (2049, 10), (3073, 10),
    (4097, 11), (6145, 11),
    (8193, 12), (12289, 12),
    (16385, 13), (24577, 13),
];

/// 以標準 RFC 1950 Zlib 封裝壓縮資料（可直接由 `java.util.zip.Inflater()` 解壓）。
///
/// 內部採用 RFC 1951 Fixed Huffman + LZ77 雜湊鏈比對；若輸入屬於高熵不可壓縮資料，
/// 自動切換為 RFC 1951 Stored Block 避免體積膨脹。
pub fn zlib_compress(input: &[u8]) -> Vec<u8> {
    let deflate = deflate_compress(input);
    let mut out = Vec::with_capacity(2 + deflate.len() + 4);
    // RFC 1950 Zlib Header: CMF = 0x78 (Deflate, 32K window), FLG = 0x9C ((0x789C % 31) == 0)
    out.push(0x78);
    out.push(0x9C);
    out.extend_from_slice(&deflate);
    out.extend_from_slice(&adler32(input).to_be_bytes());
    out
}

/// 純 RFC 1951 Deflate 壓縮（LZ77 + Fixed Huffman，於無法縮減時自動改採 Stored Block）。
pub fn deflate_compress(input: &[u8]) -> Vec<u8> {
    if input.is_empty() {
        // BFINAL=1, BTYPE=01 (Fixed Huffman), EOB (256 = 7 zero bits) => 0b0000_0011, 0b0000_0000
        return vec![0x03, 0x00];
    }

    let fixed = deflate_fixed_huffman(input);
    let stored_len = estimate_stored_size(input.len());
    if fixed.len() <= stored_len {
        fixed
    } else {
        deflate_stored(input)
    }
}

fn estimate_stored_size(len: usize) -> usize {
    if len == 0 {
        return 5;
    }
    let blocks = (len - 1) / 65_535 + 1;
    len + blocks * 5
}

fn deflate_stored(input: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(estimate_stored_size(input.len()));
    if input.is_empty() {
        out.extend_from_slice(&[0x01, 0x00, 0x00, 0xFF, 0xFF]);
        return out;
    }
    let mut offset = 0usize;
    while offset < input.len() {
        let chunk_len = (input.len() - offset).min(65_535);
        let is_final = offset + chunk_len >= input.len();
        out.push(if is_final { 0x01 } else { 0x00 }); // BFINAL + BTYPE=00 (aligned)
        let len_u16 = chunk_len as u16;
        let nlen_u16 = !len_u16;
        out.extend_from_slice(&len_u16.to_le_bytes());
        out.extend_from_slice(&nlen_u16.to_le_bytes());
        out.extend_from_slice(&input[offset..offset + chunk_len]);
        offset += chunk_len;
    }
    out
}

fn deflate_fixed_huffman(input: &[u8]) -> Vec<u8> {
    let mut bw = BitWriter::with_capacity(input.len() / 2 + 16);
    // Block Header: BFINAL = 1 (1 bit), BTYPE = 01 (2 bits LSB-first -> 0b01)
    bw.write_bits_lsb(1, 1);
    bw.write_bits_lsb(0b01, 2);

    let len = input.len();
    let mut head = vec![-1i32; HASH_SIZE];
    let mut prev = vec![-1i32; WINDOW_SIZE];

    let mut pos = 0usize;
    while pos < len {
        if pos + MIN_MATCH <= len {
            let (best_len, best_dist) = find_best_match(input, pos, &head, &prev);
            insert_hash(input, pos, &mut head, &mut prev);

            if best_len >= MIN_MATCH {
                // 單步 Lazy Matching：若下一個位置能找到更長的比對，則改輸出當前位元組為 Literal
                if best_len < LAZY_THRESHOLD && pos + 1 + MIN_MATCH <= len {
                    let (next_len, _) = find_best_match(input, pos + 1, &head, &prev);
                    if next_len > best_len {
                        write_literal(&mut bw, input[pos]);
                        pos += 1;
                        continue;
                    }
                }

                write_match(&mut bw, best_len, best_dist);
                // 將比對區間內的後續位置補寫入雜湊鏈以維持後續壓縮率
                let end = (pos + best_len).min(len);
                let mut k = pos + 1;
                while k < end {
                    if k + MIN_MATCH <= len {
                        insert_hash(input, k, &mut head, &mut prev);
                    }
                    k += 1;
                }
                pos += best_len;
                continue;
            }
        }

        write_literal(&mut bw, input[pos]);
        pos += 1;
    }

    // End-of-Block 符號 256（Fixed Huffman 7-bit 0b000_0000）
    write_litlen_symbol(&mut bw, 256);
    bw.finish()
}

#[inline]
fn hash3(input: &[u8], pos: usize) -> usize {
    let v = ((input[pos] as u32) << 16) | ((input[pos + 1] as u32) << 8) | (input[pos + 2] as u32);
    ((v.wrapping_mul(0x1E35_A7BD)) >> 17) as usize & HASH_MASK
}

#[inline]
fn insert_hash(input: &[u8], pos: usize, head: &mut [i32], prev: &mut [i32]) {
    let h = hash3(input, pos);
    prev[pos & WINDOW_MASK] = head[h];
    head[h] = pos as i32;
}

fn find_best_match(input: &[u8], pos: usize, head: &[i32], prev: &[i32]) -> (usize, usize) {
    let remaining = input.len() - pos;
    if remaining < MIN_MATCH {
        return (0, 0);
    }
    let max_len = remaining.min(MAX_MATCH);
    let h = hash3(input, pos);
    let mut cand = head[h];
    let min_pos = pos.saturating_sub(WINDOW_SIZE) as i32;

    let mut best_len = 0usize;
    let mut best_dist = 0usize;
    let mut steps = 0usize;

    let b0 = input[pos];
    let b1 = input[pos + 1];
    let b2 = input[pos + 2];

    while cand >= min_pos && cand >= 0 && steps < MAX_CHAIN_LEN {
        let cpos = cand as usize;
        // 必須嚴格在 pos 之前，確保距離 >= 1
        if cpos < pos {
            // 先比對當前最佳尾端位元組與前 3 bytes 快速剪枝
            if (best_len < MIN_MATCH || input[cpos + best_len] == input[pos + best_len])
                && input[cpos] == b0
                && input[cpos + 1] == b1
                && input[cpos + 2] == b2
            {
                let mut mlen = 3usize;
                while mlen < max_len && input[cpos + mlen] == input[pos + mlen] {
                    mlen += 1;
                }
                if mlen > best_len {
                    best_len = mlen;
                    best_dist = pos - cpos;
                    if best_len == max_len {
                        break;
                    }
                }
            }
        }

        let next_cand = prev[cpos & WINDOW_MASK];
        // 若 prev 槽位已被超過 32KiB 的新資料覆寫導致指標不再嚴格遞減，立即終止避免迴圈
        if next_cand >= cand {
            break;
        }
        cand = next_cand;
        steps += 1;
    }

    (best_len, best_dist)
}

#[inline]
fn reverse_bits(mut v: u32, count: u32) -> u32 {
    let mut r = 0u32;
    for _ in 0..count {
        r = (r << 1) | (v & 1);
        v >>= 1;
    }
    r
}

#[inline]
fn write_litlen_symbol(bw: &mut BitWriter, sym: u16) {
    let (code, bits) = match sym {
        0..=143 => (0x30 + sym as u32, 8),
        144..=255 => (0x190 + (sym - 144) as u32, 9),
        256..=279 => ((sym - 256) as u32, 7),
        280..=287 => (0xC0 + (sym - 280) as u32, 8),
        _ => unreachable!("Invalid RFC 1951 lit/len symbol"),
    };
    bw.write_huffman_msb(code, bits);
}

#[inline]
fn write_literal(bw: &mut BitWriter, byte: u8) {
    write_litlen_symbol(bw, byte as u16);
}

fn write_match(bw: &mut BitWriter, length: usize, distance: usize) {
    debug_assert!((MIN_MATCH..=MAX_MATCH).contains(&length));
    debug_assert!((1..=WINDOW_SIZE).contains(&distance));

    // 1. 編碼 Length 符號與 Extra Bits
    let (len_idx, len_extra_bits, len_extra_val) = if length == 258 {
        (28usize, 0u8, 0u32)
    } else {
        let mut idx = 0usize;
        for i in 0..28 {
            let base = LENGTH_TABLE[i].0 as usize;
            let next_base = LENGTH_TABLE[i + 1].0 as usize;
            if length >= base && length < next_base {
                idx = i;
                break;
            }
            if i == 27 {
                idx = 27;
            }
        }
        let (base, extra_bits) = LENGTH_TABLE[idx];
        (idx, extra_bits, (length - base as usize) as u32)
    };

    write_litlen_symbol(bw, 257 + len_idx as u16);
    if len_extra_bits > 0 {
        bw.write_bits_lsb(len_extra_val, len_extra_bits as u32);
    }

    // 2. 編碼 Distance 符號（Fixed Huffman 為 5-bit MSB-first）與 Extra Bits
    let mut dist_idx = 29usize;
    for i in 0..29 {
        let base = DIST_TABLE[i].0 as usize;
        let next_base = DIST_TABLE[i + 1].0 as usize;
        if distance >= base && distance < next_base {
            dist_idx = i;
            break;
        }
    }
    let (dist_base, dist_extra_bits) = DIST_TABLE[dist_idx];
    bw.write_huffman_msb(dist_idx as u32, 5);
    if dist_extra_bits > 0 {
        bw.write_bits_lsb((distance - dist_base as usize) as u32, dist_extra_bits as u32);
    }
}

struct BitWriter {
    buf: Vec<u8>,
    acc: u64,
    bit_count: u32,
}

impl BitWriter {
    fn with_capacity(cap: usize) -> Self {
        Self {
            buf: Vec::with_capacity(cap),
            acc: 0,
            bit_count: 0,
        }
    }

    #[inline]
    fn write_bits_lsb(&mut self, value: u32, count: u32) {
        if count == 0 {
            return;
        }
        let mask = (1u64 << count) - 1;
        self.acc |= ((value as u64) & mask) << self.bit_count;
        self.bit_count += count;
        while self.bit_count >= 8 {
            self.buf.push((self.acc & 0xFF) as u8);
            self.acc >>= 8;
            self.bit_count -= 8;
        }
    }

    #[inline]
    fn write_huffman_msb(&mut self, code: u32, count: u32) {
        let rev = reverse_bits(code, count);
        self.write_bits_lsb(rev, count);
    }

    fn finish(mut self) -> Vec<u8> {
        if self.bit_count > 0 {
            self.buf.push((self.acc & 0xFF) as u8);
        }
        self.buf
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 測試專用純 Rust RFC 1950 Zlib + RFC 1951 Inflate（支援 Stored 與 Fixed Huffman 區塊）
    fn test_zlib_decompress(zlib: &[u8]) -> Vec<u8> {
        assert!(zlib.len() >= 6, "Zlib stream too short");
        let cmf = zlib[0];
        let flg = zlib[1];
        assert_eq!(cmf & 0x0F, 8, "Expected Deflate compression method");
        assert_eq!(((cmf as u16) * 256 + (flg as u16)) % 31, 0, "Invalid Zlib FCHECK");
        assert_eq!(flg & 0x20, 0, "Unexpected preset dictionary");

        let body = &zlib[2..zlib.len() - 4];
        let expected_adler = u32::from_be_bytes([
            zlib[zlib.len() - 4],
            zlib[zlib.len() - 3],
            zlib[zlib.len() - 2],
            zlib[zlib.len() - 1],
        ]);

        let out = test_inflate(body);
        assert_eq!(adler32(&out), expected_adler, "Adler-32 mismatch");
        out
    }

    struct BitReader<'a> {
        data: &'a [u8],
        byte_pos: usize,
        bit_buf: u64,
        bit_count: u32,
    }

    impl<'a> BitReader<'a> {
        fn new(data: &'a [u8]) -> Self {
            Self {
                data,
                byte_pos: 0,
                bit_buf: 0,
                bit_count: 0,
            }
        }

        fn ensure(&mut self, n: u32) {
            while self.bit_count < n {
                assert!(self.byte_pos < self.data.len(), "Unexpected EOF in deflate stream");
                self.bit_buf |= (self.data[self.byte_pos] as u64) << self.bit_count;
                self.byte_pos += 1;
                self.bit_count += 8;
            }
        }

        fn read_lsb(&mut self, n: u32) -> u32 {
            if n == 0 {
                return 0;
            }
            self.ensure(n);
            let val = (self.bit_buf & ((1u64 << n) - 1)) as u32;
            self.bit_buf >>= n;
            self.bit_count -= n;
            val
        }

        fn align_byte(&mut self) {
            let discard = self.bit_count % 8;
            self.bit_buf >>= discard;
            self.bit_count -= discard;
        }

        fn read_u16_aligned(&mut self) -> u16 {
            let lo = self.read_lsb(8) as u16;
            let hi = self.read_lsb(8) as u16;
            lo | (hi << 8)
        }

        fn read_fixed_litlen(&mut self) -> u16 {
            let mut code = 0u32;
            for bits in 1..=9u32 {
                code = (code << 1) | self.read_lsb(1);
                if bits == 7 && code <= 0x17 {
                    return (256 + code) as u16;
                }
                if bits == 8 {
                    if (0x30..=0xBF).contains(&code) {
                        return (code - 0x30) as u16;
                    }
                    if (0xC0..=0xC7).contains(&code) {
                        return (280 + (code - 0xC0)) as u16;
                    }
                }
                if bits == 9 && (0x190..=0x1FF).contains(&code) {
                    return (144 + (code - 0x190)) as u16;
                }
            }
            panic!("Invalid Fixed Huffman code: 0x{:X}", code);
        }

        fn read_fixed_dist(&mut self) -> usize {
            let mut code = 0u32;
            for _ in 0..5 {
                code = (code << 1) | self.read_lsb(1);
            }
            code as usize
        }
    }

    fn test_inflate(deflate: &[u8]) -> Vec<u8> {
        let mut br = BitReader::new(deflate);
        let mut out = Vec::new();
        loop {
            let bfinal = br.read_lsb(1);
            let btype = br.read_lsb(2);
            match btype {
                0 => {
                    br.align_byte();
                    let len = br.read_u16_aligned();
                    let nlen = br.read_u16_aligned();
                    assert_eq!(len, !nlen, "Stored block LEN/NLEN mismatch");
                    for _ in 0..len {
                        out.push(br.read_lsb(8) as u8);
                    }
                }
                1 => loop {
                    let sym = br.read_fixed_litlen();
                    if sym < 256 {
                        out.push(sym as u8);
                    } else if sym == 256 {
                        break;
                    } else {
                        let (base_len, extra_l) = LENGTH_TABLE[(sym - 257) as usize];
                        let length = base_len as usize + br.read_lsb(extra_l as u32) as usize;
                        let dist_sym = br.read_fixed_dist();
                        let (base_dist, extra_d) = DIST_TABLE[dist_sym];
                        let dist = base_dist as usize + br.read_lsb(extra_d as u32) as usize;
                        assert!(dist <= out.len(), "Invalid LZ77 back-reference distance");
                        for _ in 0..length {
                            let b = out[out.len() - dist];
                            out.push(b);
                        }
                    }
                },
                _ => panic!("Unsupported test btype {}", btype),
            }
            if bfinal == 1 {
                break;
            }
        }
        out
    }

    #[test]
    fn zlib_roundtrip_edge_cases_and_compression_ratio() {
        let cases: Vec<Vec<u8>> = vec![
            vec![],
            vec![b'A'],
            b"hello world".to_vec(),
            b"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa".to_vec(),
            "KOTP v1.0 繁體中文與 English 混合測試筆記，重複段落能顯著提升 LZ77 壓縮比。\n"
                .repeat(120)
                .into_bytes(),
        ];
        for raw in cases {
            let compressed = zlib_compress(&raw);
            let restored = test_zlib_decompress(&compressed);
            assert_eq!(restored, raw);
        }

        // 確認重複文字確實大幅壓縮
        let md = "# Kobo Clara BW 離線筆記\n- 支援純 Rust 零依賴 RFC 1951 Deflate 壓縮。\n"
            .repeat(80)
            .into_bytes();
        let compressed = zlib_compress(&md);
        assert!(
            compressed.len() < md.len() / 5,
            "Expected strong compression on repetitive Markdown, got {} -> {}",
            md.len(),
            compressed.len()
        );
        assert_eq!(test_zlib_decompress(&compressed), md);
    }

    #[test]
    fn zlib_roundtrip_incompressible_and_large_payload() {
        // 偽隨機高熵資料（超過 65,535 bytes 以測試多 Stored Block 切分）
        let mut state: u32 = 0x1234_5678;
        let mut random_bytes = Vec::with_capacity(70_000);
        for _ in 0..70_000 {
            state ^= state << 13;
            state ^= state >> 17;
            state ^= state << 5;
            random_bytes.push((state & 0xFF) as u8);
        }
        let compressed = zlib_compress(&random_bytes);
        // 高熵資料不得過度膨脹（Stored block 僅增加極少檔頭）
        assert!(compressed.len() <= random_bytes.len() + 32);
        assert_eq!(test_zlib_decompress(&compressed), random_bytes);
    }
}

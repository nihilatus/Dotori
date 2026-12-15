//! KOTP v2.0 跨語言（Rust Encoder → Android Kotlin Decoder）固定測試產物生成器。
//!
//! 嚴格零外部依賴（僅使用 Rust `std`）。
//! 負責將 5 類情境、共 9 組固定 64-bit `transfer_id` 案例（完整涵蓋 Mode 0/1/2 與 Raw/Deflate/Auto 回退）
//! 編碼並輸出至固定交接目錄（預設 `cross_test_artifacts/`）：
//! - `inputs/<case_id>.bin`：原始未編碼檔案（供 Android 端逐 byte 比對）
//! - `pgms/<case_id>_pXX_of_YY.pgm`：Rust 真實渲染之 `1072×1448` Binary PGM (`P5`)
//! - `manifest.json`：完整契約清單（schema_version = 2，含 64-bit `transfer_id_hex` 等欄位）
//!
//! 用法：
//! `cargo run --manifest-path kotp-encoder/Cargo.toml --example generate_cross_test_artifacts -- [output_dir]`

use std::env;
use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::process;

use kotp_encoder::checksum::{bytes_to_hex, sha256};
use kotp_encoder::pgm::parse_pgm_p5;
use kotp_encoder::spec::{CellMode, CompressionType, CANVAS_HEIGHT, CANVAS_WIDTH};
use kotp_encoder::{encode_document, CompressionMode, EncodeOptions};

struct CaseSpec {
    case_id: &'static str,
    category: &'static str,
    filename: &'static str,
    cell_mode: CellMode,
    compression: CompressionMode,
    expected_compression: CompressionType,
    transfer_id: u64,
    min_expected_pages: usize,
    shuffle_pages: bool,
    verify_glare_whiteout: bool,
    raw_content: Vec<u8>,
}

struct GeneratedCaseRecord {
    case_id: String,
    category: String,
    filename: String,
    source_path: String,
    raw_size: usize,
    inner_stream_size: usize,
    sha256: String,
    sha256_prefix: String,
    cell_mode: u8,
    requested_compression: String,
    actual_compression_type: u8,
    transfer_id: u64,
    stream_crc32: u32,
    expected_pages: usize,
    shuffle_pages: bool,
    verify_glare_whiteout: bool,
    pgm_files: Vec<String>,
}

fn main() {
    let output_dir = resolve_output_dir();
    if let Err(err) = generate_all(&output_dir) {
        eprintln!("產生跨語言測試產物失敗: {}", err);
        process::exit(1);
    }
}

fn resolve_output_dir() -> PathBuf {
    if let Some(arg) = env::args().nth(1) {
        return PathBuf::from(arg);
    }
    // 若使用者直接在 kotp-encoder/ 目錄內執行且上層存在 Android app/，則輸出至專案根目錄的 cross_test_artifacts/
    if Path::new("Cargo.toml").is_file() && Path::new("../app").is_dir() {
        PathBuf::from("../cross_test_artifacts")
    } else {
        PathBuf::from("cross_test_artifacts")
    }
}

fn generate_all(output_dir: &Path) -> Result<(), String> {
    let inputs_dir = output_dir.join("inputs");
    let pgms_dir = output_dir.join("pgms");
    let manifest_path = output_dir.join("manifest.json");

    // 清理舊產物，確保每次產出乾淨且無殘留舊檔
    clean_dir_if_exists(&inputs_dir).map_err(|e| format!("清理 {:?} 失敗: {}", inputs_dir, e))?;
    clean_dir_if_exists(&pgms_dir).map_err(|e| format!("清理 {:?} 失敗: {}", pgms_dir, e))?;
    if manifest_path.exists() {
        fs::remove_file(&manifest_path)
            .map_err(|e| format!("移除舊 {:?} 失敗: {}", manifest_path, e))?;
    }

    fs::create_dir_all(&inputs_dir).map_err(|e| format!("建立 {:?} 失敗: {}", inputs_dir, e))?;
    fs::create_dir_all(&pgms_dir).map_err(|e| format!("建立 {:?} 失敗: {}", pgms_dir, e))?;

    let specs = build_case_specs();
    let mut records = Vec::with_capacity(specs.len());
    let mut seen_transfer_ids = Vec::with_capacity(specs.len());

    println!(
        "開始產生 KOTP v2.0 Rust 跨語言測試產物 -> {}",
        output_dir.display()
    );
    println!(
        "{:<28} {:<6} {:<14} {:<18} {:<7} {:<8} {:<6}",
        "CASE_ID", "MODE", "COMP(req->act)", "TID(64b)", "RAW_B", "STREAM_B", "PAGES"
    );

    for spec in specs {
        if seen_transfer_ids.contains(&spec.transfer_id) {
            return Err(format!(
                "重複的固定 transfer_id: 0x{:016X} (case={})",
                spec.transfer_id, spec.case_id
            ));
        }
        seen_transfer_ids.push(spec.transfer_id);

        let doc = encode_document(
            spec.filename,
            &spec.raw_content,
            EncodeOptions::default()
                .with_cell_mode(spec.cell_mode)
                .with_compression(spec.compression)
                .with_transfer_id(spec.transfer_id),
        )
        .map_err(|e| format!("案例 {} 編碼失敗: {}", spec.case_id, e))?;

        if doc.compression_type != spec.expected_compression {
            return Err(format!(
                "案例 {} 壓縮型別不符：預期 {:?}，實際 {:?}",
                spec.case_id, spec.expected_compression, doc.compression_type
            ));
        }
        if doc.transfer_id != spec.transfer_id {
            return Err(format!(
                "案例 {} transfer_id 不符：預期 0x{:016X}，實際 0x{:016X}",
                spec.case_id, spec.transfer_id, doc.transfer_id
            ));
        }
        if doc.pages.len() < spec.min_expected_pages {
            return Err(format!(
                "案例 {} 頁數不足：預期至少 {} 頁，實際僅 {} 頁（inner_stream={} B）",
                spec.case_id,
                spec.min_expected_pages,
                doc.pages.len(),
                doc.inner_stream_size
            ));
        }

        // 1. 寫出原始未編碼檔案供 Android 端逐 byte 比對
        let source_rel = format!("inputs/{}.bin", spec.case_id);
        let source_abs = output_dir.join(&source_rel);
        fs::write(&source_abs, &spec.raw_content)
            .map_err(|e| format!("寫入原始檔 {:?} 失敗: {}", source_abs, e))?;

        // 2. 寫出所有分頁 PGM P5 並以 parse_pgm_p5 自我驗收
        let mut pgm_files = Vec::with_capacity(doc.pages.len());
        for page in &doc.pages {
            let pgm_rel = format!(
                "pgms/{}_m{}_p{:02}_of_{:02}.pgm",
                spec.case_id,
                page.cell_mode.code(),
                page.page_index + 1,
                page.total_pages
            );
            let pgm_abs = output_dir.join(&pgm_rel);
            page.write_pgm(&pgm_abs)
                .map_err(|e| format!("寫入 PGM {:?} 失敗: {}", pgm_abs, e))?;

            let written = fs::read(&pgm_abs)
                .map_err(|e| format!("回讀 PGM {:?} 失敗: {}", pgm_abs, e))?;
            let (w, h, parsed_pixels) = parse_pgm_p5(&written)
                .map_err(|e| format!("PGM {:?} 格式自我檢查失敗: {}", pgm_abs, e))?;
            if w != CANVAS_WIDTH || h != CANVAS_HEIGHT || parsed_pixels != page.pixels {
                return Err(format!(
                    "PGM {:?} 像素內容與記憶體緩衝不符（{}x{}）",
                    pgm_abs, w, h
                ));
            }
            pgm_files.push(pgm_rel);
        }

        let full_sha256 = bytes_to_hex(&sha256(&spec.raw_content));
        let sha256_prefix = doc.sha256_prefix_hex();
        let expected_pages = doc.pages.len();
        let req_comp_str = compression_mode_name(spec.compression);
        let act_comp_str = compression_type_name(doc.compression_type);

        println!(
            "{:<28} m{:<5} {:<14} 0x{:016X} {:<7} {:<8} {:<6}",
            spec.case_id,
            doc.cell_mode.code(),
            format!("{}->{}", req_comp_str, act_comp_str),
            doc.transfer_id,
            doc.raw_size,
            doc.inner_stream_size,
            expected_pages
        );

        records.push(GeneratedCaseRecord {
            case_id: spec.case_id.to_string(),
            category: spec.category.to_string(),
            filename: doc.filename,
            source_path: source_rel,
            raw_size: doc.raw_size,
            inner_stream_size: doc.inner_stream_size,
            sha256: full_sha256,
            sha256_prefix,
            cell_mode: doc.cell_mode.code(),
            requested_compression: req_comp_str.to_string(),
            actual_compression_type: doc.compression_type.as_u8(),
            transfer_id: doc.transfer_id,
            stream_crc32: doc.stream_crc32,
            expected_pages,
            shuffle_pages: spec.shuffle_pages,
            verify_glare_whiteout: spec.verify_glare_whiteout,
            pgm_files,
        });
    }

    let manifest_json = serialize_manifest_json(&records);
    fs::write(&manifest_path, manifest_json.as_bytes())
        .map_err(|e| format!("寫入 {:?} 失敗: {}", manifest_path, e))?;

    println!(
        "完成！共產生 {} 個跨語言測試案例，清單路徑：{}",
        records.len(),
        manifest_path.display()
    );
    Ok(())
}

fn clean_dir_if_exists(dir: &Path) -> io::Result<()> {
    if dir.exists() {
        fs::remove_dir_all(dir)?;
    }
    Ok(())
}

fn compression_mode_name(mode: CompressionMode) -> &'static str {
    match mode {
        CompressionMode::Raw => "raw",
        CompressionMode::Deflate => "deflate",
        CompressionMode::Auto => "auto",
    }
}

fn compression_type_name(comp: CompressionType) -> &'static str {
    match comp {
        CompressionType::Raw => "raw",
        CompressionType::Deflate => "deflate",
        CompressionType::Zstd => "zstd",
    }
}

/// 建立 5 類情境、共 9 組固定 `transfer_id` 案例，完整覆蓋 Mode 0/1/2 × Raw/Deflate/Auto。
fn build_case_specs() -> Vec<CaseSpec> {
    let tiny_raw_text = "KOTP tiny 邊界測試! 0123456789\n".as_bytes().to_vec(); // 33 bytes
    let tiny_deflate_text = "KOTP 短文 Deflate 驗證 0123!\n".as_bytes().to_vec(); // 31 bytes
    let cjk_single_md = build_cjk_single_page_markdown().into_bytes();
    let multipage_deflate_md = build_multipage_cjk_markdown_low_redundancy().into_bytes();
    let multipage_raw_md = build_multipage_raw_cjk_markdown().into_bytes();
    let incompressible_9k = build_deterministic_high_entropy_bytes(0x9E37_79B9_7F4A_7C15, 9_200);
    let incompressible_14k = build_deterministic_high_entropy_bytes(0xD1B5_4A32_D192_ED03, 14_000);

    vec![
        // 1. case_tiny: Mode 0 + Raw（短資料與 padding 邊界）
        CaseSpec {
            case_id: "case_tiny_m0_raw",
            category: "tiny",
            filename: "tiny_pad.md",
            cell_mode: CellMode::Robust,
            compression: CompressionMode::Raw,
            expected_compression: CompressionType::Raw,
            transfer_id: 0x1001_A1B2_C3D4_0001,
            min_expected_pages: 1,
            shuffle_pages: false,
            verify_glare_whiteout: false,
            raw_content: tiny_raw_text,
        },
        // 2. case_tiny: Mode 1 + Deflate（極短文字強制 Deflate）
        CaseSpec {
            case_id: "case_tiny_m1_deflate",
            category: "tiny",
            filename: "tiny_deflate.md",
            cell_mode: CellMode::Golden,
            compression: CompressionMode::Deflate,
            expected_compression: CompressionType::Deflate,
            transfer_id: 0x9002_B2C3_D4E5_0002,
            min_expected_pages: 1,
            shuffle_pages: false,
            verify_glare_whiteout: false,
            raw_content: tiny_deflate_text,
        },
        // 3. case_cjk_md: 主力 Standard 4x4 (Mode 1) + Deflate + UTF-8 中日文檔名 + 5% 反光塗白
        CaseSpec {
            case_id: "case_cjk_md_m1_deflate",
            category: "cjk_md",
            filename: "筆記_テスト_2026.md",
            cell_mode: CellMode::Golden,
            compression: CompressionMode::Deflate,
            expected_compression: CompressionType::Deflate,
            transfer_id: 0x2001_CAFE_BABE_1001,
            min_expected_pages: 1,
            shuffle_pages: false,
            verify_glare_whiteout: true,
            raw_content: cjk_single_md.clone(),
        },
        // 4. case_cjk_md: Robust 5x5 (Mode 0) + Deflate + 5% 反光塗白
        CaseSpec {
            case_id: "case_cjk_md_m0_deflate",
            category: "cjk_md",
            filename: "穩健模式_筆記.md",
            cell_mode: CellMode::Robust,
            compression: CompressionMode::Deflate,
            expected_compression: CompressionType::Deflate,
            transfer_id: 0xA002_DEAD_BEEF_1002,
            min_expected_pages: 1,
            shuffle_pages: false,
            verify_glare_whiteout: true,
            raw_content: cjk_single_md.clone(),
        },
        // 5. case_cjk_md: Dense 3x3 (Mode 2) + Deflate
        CaseSpec {
            case_id: "case_cjk_md_m2_deflate",
            category: "cjk_md",
            filename: "極限模式_テスト.md",
            cell_mode: CellMode::Extreme,
            compression: CompressionMode::Deflate,
            expected_compression: CompressionType::Deflate,
            transfer_id: 0x2003_1357_9BDF_2468,
            min_expected_pages: 1,
            shuffle_pages: false,
            verify_glare_whiteout: false,
            raw_content: cjk_single_md,
        },
        // 6. case_multipage: ~24 KB 低重複度中／日文 Markdown，Mode 1 + Deflate 穩定跨 3+ 頁並亂序重組
        CaseSpec {
            case_id: "case_multipage_m1_deflate",
            category: "multipage",
            filename: "長文筆記_マルチページ_2026.md",
            cell_mode: CellMode::Golden,
            compression: CompressionMode::Deflate,
            expected_compression: CompressionType::Deflate,
            transfer_id: 0xB001_2468_ACE0_3001,
            min_expected_pages: 3,
            shuffle_pages: true,
            verify_glare_whiteout: false,
            raw_content: multipage_deflate_md,
        },
        // 7. case_multipage: Mode 0 + Raw 強制無壓縮跨 3 頁並亂序重組
        CaseSpec {
            case_id: "case_multipage_m0_raw",
            category: "multipage",
            filename: "多頁無壓縮_筆記.md",
            cell_mode: CellMode::Robust,
            compression: CompressionMode::Raw,
            expected_compression: CompressionType::Raw,
            transfer_id: 0x3002_9E37_79B9_7F4A,
            min_expected_pages: 3,
            shuffle_pages: true,
            verify_glare_whiteout: false,
            raw_content: multipage_raw_md,
        },
        // 8. case_incompressible: Mode 1 + Auto（驗證壓縮無效自動回退 Raw 0x00 與 0x00..0xFF 逐 byte 無損）
        CaseSpec {
            case_id: "case_incompressible_m1_auto",
            category: "incompressible",
            filename: "entropy_fallback.bin",
            cell_mode: CellMode::Golden,
            compression: CompressionMode::Auto,
            expected_compression: CompressionType::Raw,
            transfer_id: 0xC001_F0E1_D2C3_B4A5,
            min_expected_pages: 2,
            shuffle_pages: true,
            verify_glare_whiteout: false,
            raw_content: incompressible_9k,
        },
        // 9. case_incompressible: Mode 2 + Raw（驗證 Dense 3x3 跨越 13,370 B 單頁 RS(255,191) 邊界）
        CaseSpec {
            case_id: "case_incompressible_m2_raw",
            category: "incompressible",
            filename: "dense_raw_boundary.bin",
            cell_mode: CellMode::Extreme,
            compression: CompressionMode::Raw,
            expected_compression: CompressionType::Raw,
            transfer_id: 0xFFFF_0000_AAAA_5555,
            min_expected_pages: 2,
            shuffle_pages: true,
            verify_glare_whiteout: false,
            raw_content: incompressible_14k,
        },
    ]
}

/// 產生約 3.8 KB 之典型中／日文單頁 Markdown（含標題、清單、表格、全形符號與 Emoji）。
fn build_cjk_single_page_markdown() -> String {
    let mut s = String::with_capacity(4_200);
    s.push_str("# 📚 Kobo Clara BW 離線閱讀筆記（日本語・繁體中文混排）\n\n");
    s.push_str("> 測試目的：確認純 Rust `kotp-encoder` 與 Android Kotlin 解碼端在 UTF-8 多位元組字元、全形標點「『』！？：；」與 Emoji（✨📝🔍✅🚀）下 100% 逐 byte 還原。\n\n");
    s.push_str("## 1. 協議核心檢查清單\n\n");
    s.push_str("- **畫布解析度**：`1072 × 1448 px`（300 PPI 黑白電子紙，上／左／右靜區 `36 px`）。\n");
    s.push_str("- **四角定位標記**：OpenCV `DICT_4X4_50`（`ID = 0, 1, 2, 3`），外加內部 `7×7` 回字校準錨點。\n");
    s.push_str("- **遮罩鎖定規則**：`Xorshift32`（`SEED = 0x5A3C96A5`，Advance-first、LSB-first）。\n");
    s.push_str("- **內層壓縮格式**：`0x00` Raw 與 `0x01` RFC 1950 Zlib / RFC 1951 Deflate。\n\n");
    s.push_str("## 2. 日本語メモ（電子ペーパー転送ログ）\n\n");
    s.push_str("1. 画面のフルリフレッシュ（GC16）を実行し、残像を完全に除去する。\n");
    s.push_str("2. 記号テスト：「カギ括弧」、『二重括弧』、【墨付き括弧】、〜・…！？\n");
    s.push_str("3. 改行コード（LF）とタブ文字：\tインデント保持を確認済み ✅\n\n");
    s.push_str("## 3. 參數對照表\n\n");
    s.push_str("| 檔位 | 名稱 | 格數 | 單頁淨載荷 | RS 區塊 |\n");
    s.push_str("| --- | --- | --- | ---: | --- |\n");
    s.push_str("| Mode 0 | 穩健檔 5×5 | 200×264 | 5,075 B | 25 × RS(255, 203) |\n");
    s.push_str("| Mode 1 | 主力檔 4×4 | 250×330 | 7,917 B | 39 × RS(255, 203) |\n");
    s.push_str("| Mode 2 | 極限檔 3×3 | 333×440 | 13,370 B | 70 × RS(255, 191) |\n\n");
    s.push_str("## 4. 摘錄與校驗紀錄\n\n");
    let entries = [
        ("清晨閱讀", "窗外光線柔和，電子紙對比清晰；記錄下關鍵段落與頁碼索引。📖"),
        ("通勤筆記", "電車の中で思いついた設計案を整理：光学マーカの誤検出を防ぐ工夫。🚃"),
        ("夜間複習", "無網路環境下將 Markdown 筆記以點陣傳輸回手機備份，全程零雲端依賴。🌙"),
        ("幾何校正", "分區單應性矩陣（Piecewise Homography）有效消弭廣角鏡頭邊緣桶狀畸變。📐"),
        ("抗反光驗證", "交錯 Reed-Solomon 碼讓單一局部白斑分散至所有區塊，確保無損修補。🛡️"),
        ("字元邊界", "混合 ASCII `~` `!` `@` `#` `$` `%` `^` `&` `*` 與 4-byte UTF-8 Emoji 🎌🧪🔋。"),
        ("排版細節", "保留空行、縮排、行內程式碼與引用區塊，確認解碼後與原檔一字不差。🧩"),
        ("日文補遺", "漢字・ひらがな・カタカナ・半角英数字の混在テキストをそのまま無劣化復元する。🗾"),
        ("終端驗證", "透過 SHA-256 完整摘要與逐 byte 比對雙重把關，杜絕任何靜默位元翻轉。🔒"),
    ];
    for (idx, (title, body)) in entries.iter().enumerate() {
        s.push_str(&format!(
            "### 4.{} {}\n\n{}\n\n```text\nrecord_id=CJK-{:02} | status=VERIFIED | note=\"跨語言互通測試 #{}\"\n```\n\n",
            idx + 1,
            title,
            body,
            idx + 1,
            idx + 1
        ));
    }
    s
}

/// 產生約 24.5 KB 低重複度中／日文 Markdown，確保在 Mode 1 經 Deflate 壓縮後依然穩定跨越 3 頁以上（> 15,834 B）。
fn build_multipage_cjk_markdown_low_redundancy() -> String {
    let mut s = String::with_capacity(28_000);
    s.push_str("# 📖 KOTP v2.0 多頁亂序重組驗收長文（中／日文混合・低重複度語料）\n\n");
    s.push_str("> 本檔案包含 30 個獨立章節與不可壓縮的光學校準遙測雜湊摘要，確保經 RFC 1951 Deflate 壓縮後仍穩定跨越 3 頁以上，用於驗證跨語言多頁亂序重組與逐 byte 還原。\n\n");

    let cjk_topics = [
        "電子紙波形全刷與殘影抑制策略",
        "廣角相機鏡頭桶狀畸變補償紀錄",
        "光學四角標記亞像素邊緣擬合實驗",
        "局部自適應二值化積分圖門檻分析",
        "リードソロモン符号のインターリーブ検証",
        "日本語縦書きノートからの抜粋メモ",
        "室內偏斜照明與高光反光實拍評估",
        "純離線知識庫雙向同步工作流筆記",
    ];
    let jp_notes = [
        "焦点距離と被写界深度のバランスを調整し、モジュール境界の滲みを最小化する。",
        "ページ番号が逆順やランダム順で読み込まれても、transfer_id ごとに安全に再構築する。",
        "全角記号「」『』・絵文字（🔍✨📦）とバイナリ境界が一切崩れないことを確認した。",
        "コントラスト低下環境でも、局所平均しきい値によって黒白ビットを安定判別できる。",
    ];
    let emojis = ["📝", "🔬", "📐", "🛰️", "📚", "🧩", "⚡", "🎯"];

    // 確定性偽隨機狀態，用來產生高熵遙測簽章，防止 Deflate 把長文壓回 1~2 頁
    let mut prng: u64 = 0x243F_6A88_85A3_08D3;
    const ALPHABET: &[u8] = b"0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz-_";

    for chapter in 0..30usize {
        let topic = cjk_topics[chapter % cjk_topics.len()];
        let jp = jp_notes[chapter % jp_notes.len()];
        let emoji = emojis[chapter % emojis.len()];

        s.push_str(&format!(
            "## {} 第 {:02} 章：{}\n\n",
            emoji,
            chapter + 1,
            topic
        ));
        s.push_str(&format!(
            "- **章節編號**：`CH-{:02}`｜**取樣溫度**：`{}.{}°C`｜**評估索引**：`#{}`\n",
            chapter + 1,
            20 + (chapter % 9),
            (chapter * 7) % 10,
            1000 + chapter * 37
        ));
        s.push_str(&format!("- **日文備註**：{}\n\n", jp));

        // 每個章節附上 9×64 = 576 bytes 高熵校準日誌（總計 17,280 B 低重複度 ASCII），
        // 確保整份 ~24.5 KB 檔案經 Deflate 後仍 > 18 KB，於 Mode 1（7,917 B/頁）穩定跨越 3 頁以上
        s.push_str("```audit\n");
        for line in 0..9usize {
            s.push_str(&format!("seg{:02}_{}: ", chapter, line));
            for _ in 0..64 {
                prng = xorshift64(prng);
                let ch = ALPHABET[(prng as usize) & 63] as char;
                s.push(ch);
            }
            s.push('\n');
        }
        s.push_str("```\n\n");
    }
    s
}

/// 產生約 12 KB 中／日文 Markdown，供 Mode 0 + Raw（單頁 5,075 B）穩定跨越 3 頁亂序重組測試。
fn build_multipage_raw_cjk_markdown() -> String {
    let mut s = String::with_capacity(12_800);
    s.push_str("# 🗂️ Mode 0 穩健檔無壓縮（Raw 0x00）多頁傳輸測試\n\n");
    for i in 0..42usize {
        s.push_str(&format!(
            "### 條目 {:02}：離線筆記段落（日本語テスト #{:02}）\n\
             - 內容摘要：本段落驗證 `cell_mode = 0`（5×5 px）搭配 `compression_type = 0x00 (Raw)` 跨越多頁時的分塊切分、RS(255, 203) 交錯與亂序重組。\n\
             - 符號與表情：「測試順利」『問題なし』✨✅（頁序索引檢查碼 `RAW-{:04X}`）\n\n",
            i + 1,
            i + 1,
            0xA000u32 + (i as u32) * 19
        ));
    }
    s
}

/// 以固定種子 Xorshift64 產生不可壓縮高熵位元組，並確保前 256 bytes 完整包含 `0x00..=0xFF` 所有位元組值。
fn build_deterministic_high_entropy_bytes(seed: u64, len: usize) -> Vec<u8> {
    let mut out = Vec::with_capacity(len);
    // 先放入全部 256 種位元組值並以固定種子 Fisher-Yates 洗牌，確保 0x00..0xFF 邊界值皆被驗證
    let mut all_bytes: [u8; 256] = [0u8; 256];
    for (i, slot) in all_bytes.iter_mut().enumerate() {
        *slot = i as u8;
    }
    let mut state = seed;
    for i in (1..256).rev() {
        state = xorshift64(state);
        let j = (state as usize) % (i + 1);
        all_bytes.swap(i, j);
    }
    out.extend_from_slice(&all_bytes[..len.min(256)]);

    while out.len() < len {
        state = xorshift64(state);
        for b in state.to_be_bytes() {
            if out.len() >= len {
                break;
            }
            out.push(b);
        }
    }
    out
}

#[inline]
fn xorshift64(mut x: u64) -> u64 {
    x ^= x << 13;
    x ^= x >> 7;
    x ^= x << 17;
    x
}

fn json_escape(input: &str) -> String {
    let mut out = String::with_capacity(input.len() + 2);
    out.push('"');
    for ch in input.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => {
                out.push_str(&format!("\\u{:04x}", c as u32));
            }
            c => out.push(c),
        }
    }
    out.push('"');
    out
}

fn serialize_manifest_json(records: &[GeneratedCaseRecord]) -> String {
    let mut out = String::with_capacity(4_096);
    out.push_str("{\n");
    out.push_str("  \"schema_version\": 2,\n");
    out.push_str("  \"generator\": \"kotp-encoder\",\n");
    out.push_str("  \"cases\": [\n");
    for (idx, r) in records.iter().enumerate() {
        out.push_str("    {\n");
        out.push_str(&format!("      \"case_id\": {},\n", json_escape(&r.case_id)));
        out.push_str(&format!("      \"category\": {},\n", json_escape(&r.category)));
        out.push_str(&format!("      \"filename\": {},\n", json_escape(&r.filename)));
        out.push_str(&format!("      \"source_path\": {},\n", json_escape(&r.source_path)));
        out.push_str(&format!("      \"raw_size\": {},\n", r.raw_size));
        out.push_str(&format!("      \"inner_stream_size\": {},\n", r.inner_stream_size));
        out.push_str(&format!("      \"sha256\": {},\n", json_escape(&r.sha256)));
        out.push_str(&format!("      \"sha256_prefix\": {},\n", json_escape(&r.sha256_prefix)));
        out.push_str(&format!("      \"cell_mode\": {},\n", r.cell_mode));
        out.push_str(&format!(
            "      \"requested_compression\": {},\n",
            json_escape(&r.requested_compression)
        ));
        out.push_str(&format!(
            "      \"actual_compression_type\": {},\n",
            r.actual_compression_type
        ));
        out.push_str(&format!(
            "      \"transfer_id_hex\": \"{:016X}\",\n",
            r.transfer_id
        ));
        out.push_str(&format!("      \"stream_crc32\": {},\n", r.stream_crc32));
        out.push_str(&format!("      \"expected_pages\": {},\n", r.expected_pages));
        out.push_str(&format!("      \"shuffle_pages\": {},\n", r.shuffle_pages));
        out.push_str(&format!(
            "      \"verify_glare_whiteout\": {},\n",
            r.verify_glare_whiteout
        ));
        out.push_str("      \"pgm_files\": [");
        for (p_idx, p) in r.pgm_files.iter().enumerate() {
            if p_idx > 0 {
                out.push_str(", ");
            }
            out.push_str(&json_escape(p));
        }
        out.push_str("]\n");
        if idx + 1 < records.len() {
            out.push_str("    },\n");
        } else {
            out.push_str("    }\n");
        }
    }
    out.push_str("  ]\n");
    out.push_str("}\n");
    out
}

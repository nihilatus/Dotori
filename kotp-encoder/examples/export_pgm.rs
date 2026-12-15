//! 零依賴範例工具：將任意 `.md` 檔案編碼為多頁 `1072×1448` `.pgm`（P5 灰階圖檔），
//! 方便於 PC 檢視並直接以 Android KOTP APK 實掃驗證。
//!
//! 用法：
//! `cargo run --example export_pgm -- <input.md> <output_dir> [mode:0|1|2] [comp:auto|deflate|raw] [transfer_id:0x0123456789ABCDEF|4660]`

use std::env;
use std::fs;
use std::path::Path;
use std::process;

use kotp_encoder::spec::CellMode;
use kotp_encoder::{prepare_document, CompressionMode, EncodeOptions};

fn parse_transfer_id(raw: &str) -> Result<u64, String> {
    if let Some(hex) = raw.strip_prefix("0x").or_else(|| raw.strip_prefix("0X")) {
        u64::from_str_radix(hex, 16).map_err(|_| format!("無效的十六進位 transfer_id: '{}'", raw))
    } else {
        raw.parse::<u64>()
            .map_err(|_| format!("無效的 transfer_id: '{}'（須為 64-bit 無號整數或 0x 十六進位）", raw))
    }
}

fn main() {
    let args: Vec<String> = env::args().collect();
    if args.len() < 3 {
        eprintln!(
            "用法：{} <input.md> <output_dir> [mode: 0|1|2 (預設 1)] [comp: auto|deflate|raw (預設 auto)] [transfer_id: 0x0123456789ABCDEF]",
            args[0]
        );
        process::exit(1);
    }

    let input_path = Path::new(&args[1]);
    let output_dir = Path::new(&args[2]);

    let mode = match args.get(3).map(String::as_str) {
        None | Some("1") => CellMode::Golden,
        Some("0") => CellMode::Robust,
        Some("2") => CellMode::Extreme,
        Some(other) => {
            eprintln!("不支援的 mode: '{}'（請輸入 0、1 或 2）", other);
            process::exit(1);
        }
    };

    let compression = match args.get(4).map(String::as_str) {
        None | Some("auto") => CompressionMode::Auto,
        Some("deflate") => CompressionMode::Deflate,
        Some("raw") => CompressionMode::Raw,
        Some(other) => {
            eprintln!("不支援的壓縮模式: '{}'（請輸入 auto、deflate 或 raw）", other);
            process::exit(1);
        }
    };

    let fixed_transfer_id = match args.get(5).map(String::as_str) {
        None => None,
        Some(raw) => match parse_transfer_id(raw) {
            Ok(id) => Some(id),
            Err(msg) => {
                eprintln!("{}", msg);
                process::exit(1);
            }
        },
    };

    let raw_content = fs::read(input_path).unwrap_or_else(|e| {
        eprintln!("無法讀取輸入檔 {:?}: {}", input_path, e);
        process::exit(1);
    });
    let filename = input_path
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("note.md");

    let mut options = EncodeOptions::default()
        .with_cell_mode(mode)
        .with_compression(compression);
    if let Some(tid) = fixed_transfer_id {
        options = options.with_transfer_id(tid);
    }

    let doc = prepare_document(filename, &raw_content, options).unwrap_or_else(|e| {
        eprintln!("編碼失敗: {}", e);
        process::exit(1);
    });

    let stem = input_path
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("kotp");
    let files = doc
        .write_all_pgm_to_dir(output_dir, stem)
        .unwrap_or_else(|e| {
            eprintln!("寫出 PGM 失敗: {}", e);
            process::exit(1);
        });

    println!(
        "KOTP v2.0 編碼完成：檔名={} | 原始={} B | 內層串流={} B ({:?}) | TID=0x{:016X} | CRC32=0x{:08X} | 頁數={} | Mode={}",
        doc.filename(),
        doc.raw_size(),
        doc.inner_stream_size(),
        doc.compression_type(),
        doc.transfer_id(),
        doc.stream_crc32(),
        doc.total_pages(),
        doc.cell_mode().code()
    );
    for f in files {
        println!("  -> {}", f.display());
    }
}

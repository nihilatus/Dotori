# KOTP — Kobo Optical Transfer Protocol v2.0

**KOTP（Kobo Optical Transfer Protocol）** 是一套專為 **Kobo Clara BW（`1072 × 1448 px`，300 PPI 黑白電子紙）** 與 **Android 拍照／相簿解碼端** 設計的高密度全螢幕光學點陣傳輸協議與雙端參考實作。無需 Wi-Fi、藍牙或傳輸線，即可離線、無損地將 Markdown（`.md`）或任意二進位檔案從電子書閱讀器傳輸至手機。

> 完整協議位元組格式、Galois Field / Reed-Solomon 參數、Golden Test Vectors 與實作防踩雷清單，請參閱 **[`SPEC.md`](./SPEC.md)**。

---

## 核心特色

- **100% 離線無損傳輸與強抗干擾能力**
  - 內層採用 `FileContainer`（UTF-8 檔名 + 原始長度 + 內容 SHA-256 前 8 bytes）搭配自動壓縮策略（`0x01` RFC 1950 Zlib/Deflate 或 `0x00` Raw，解碼端亦支援 `0x02` Zstd）。
  - 外層每頁使用 `RS(48, 24)` 保護 64-bit `transfer_id` 與 `header_crc32` 標頭，並以交錯式 `RS(255, K)` 保護主體資料，搭配每頁重置的 Xorshift32 偽隨機遮罩打散大面積黑白區塊。
  - 通過合成失真（透視傾斜 $\pm 15^\circ$、桶狀畸變 $k_1 = -0.15$、光線漸層、高斯失焦與反光白斑）及 **5% 有效點陣面積局部塗白** 無損還原驗證。
- **單一真相來源：純 Rust 零依賴編碼核心（`kotp-encoder/`）**
  - 嚴格僅使用 Rust 標準函式庫 `std`，零第三方 crate 依賴，方便交叉編譯並直接整合至 Kobo 閱讀器（如 `momoji`）。
  - 提供 `LazyEncodedDocument` 延遲分頁渲染 API，翻頁時複用單一 `1.48 MiB` 灰階緩衝區與暫存區，實現**常數 $O(1)$ 記憶體峰值與零堆配置**，避免在 512 MB RAM 裝置上 OOM。
  - 透過薄層 JNI 橋接 `kotp-encoder-jni/` 編譯為 `arm64-v8a` / `x86_64` 原生 `.so`，讓 Android 端與 Kobo 端共用同一套 Rust 生圖引擎。
- **純 Kotlin 零 OpenCV 光學解碼 App（`app/`）**
  - **拍照與批次匯入**：整合 CameraX 高畫質靜態拍攝（點擊對焦、手電筒補光）與零權限 Android Photo Picker 單張／多張批次匯入，亦支援直接讀取 Binary PGM（`P5`）。
  - **6 階段光學還原管線**：四角 ArUco `DICT_4X4_50` 亞像素偵測 → 自動密度判斷與徑向畸變預估 → 內部校準錨點精修與無畸變分區單應性（Piecewise Homography）→ 排除保留區之局部自適應二值化 → RS 糾錯 → 亂序多頁重組與複合指紋防混頁保護。
  - **完整閱讀與生圖體驗**：內建 Markdown 預覽／原始碼切換、一鍵複製、匯出 `.md`、分享、Room 本機紀錄保存，以及在手機上直接將 `.md` 生成 `1072 × 1448` 點陣圖存至相簿或分享。

---

## 三檔點陣密度規格

畫布固定為 `1072 × 1448 px`（8-bit 灰階），含上／左／右 `36 px` 純白靜區與底部 `92 px` 狀態列保留區：

| `cell_mode` | 檔位名稱 | 模組大小 | 網格數 ($C \times R$) | 內部錨點 | 主體 RS 規格 × 區塊數 | 單頁淨載荷上限 |
| :---: | --- | :---: | :---: | :---: | --- | ---: |
| `0` | 穩健檔 (`Robust`) | `5 × 5 px` | `200 × 264` | 12 | `RS(255, 203)` × 25 | `5,075 B` |
| `1` | **黃金主力預設 (`Golden`)** | `4 × 4 px` | `250 × 330` | 20 | `RS(255, 203)` × 39 | **`7,917 B`** |
| `2` | 極限測試 (`Extreme`) | `3 × 3 px` | `333 × 440` | 35 | `RS(255, 191)` × 70 | `13,370 B` |

> 單次傳輸最多支援 `255` 頁；搭配壓縮後，一般純文字 Markdown 單頁可承載約 15–25 KB 原文。

---

## 專案結構

```text
.
├── SPEC.md                                 # KOTP v2.0 完整技術規格書
├── kotp-encoder/                           # 純 Rust 零外部依賴編碼核心（供 Kobo / CLI / JNI 共用）
│   ├── src/                                # 協議規格、Deflate/Zlib、RS、Xorshift32、渲染器與 PGM P5
│   └── examples/
│       ├── export_pgm.rs                   # CLI 工具：將任意檔案編碼輸出為多頁 1072×1448 .pgm
│       └── generate_cross_test_artifacts.rs# 產出跨語言自動化驗證交接包（manifest + PGM）
├── kotp-encoder-jni/                       # 薄層 Rust JNI 橋接（編譯為 libkotp_encoder_jni.so）
├── app/                                    # Android Jetpack Compose 應用程式
│   └── src/main/java/com/example/kotp/
│       ├── protocol/                       # 協議解碼、RS、遮罩與 KotpEncoderEngine 統一入口
│       ├── nativebridge/                   # Rust JNI 宣告（RustKotpJni）
│       ├── vision/                         # 純 Kotlin 光學解碼管線與狀態列疊加渲染
│       ├── data/                           # Room 本機還原歷史紀錄資料庫
│       ├── storage/                        # 相簿／檔案匯入匯出與 FileProvider 分享
│       └── ui/                             # 解碼、相機拍攝、Markdown 閱讀與點陣生成畫面
├── scripts/
│   └── build-rust-jni.sh                   # 一鍵建置 Android (arm64-v8a, x86_64) 與 Host JVM 動態庫
└── .github/workflows/
    ├── build-debug-apk.yml                 # 自動編譯 Rust JNI + 測試並上傳 Debug APK Artifact
    └── cross-lang-verify.yml               # Rust 編碼 → Android Kotlin 光學解碼跨語言 CI 驗證
```

---

## 快速開始

### 1. 下載 Android Debug APK（免本機編譯）

前往倉庫的 **GitHub Actions → `Build Debug APK`**，選擇最新的成功執行紀錄並下載 `kotp-debug-apk-*` 產物即可安裝（APK 已內建 `arm64-v8a` 與 `x86_64` 的 `libkotp_encoder_jni.so` 原生引擎）。

### 2. 使用 Rust CLI 生成 KOTP `.pgm` 點陣圖

```bash
cargo run --manifest-path kotp-encoder/Cargo.toml --example export_pgm -- \
  <input.md> <output_dir> [mode:0|1|2] [comp:auto|deflate|raw] [transfer_id]
```

範例（使用預設黃金檔位 `1` 與 `auto` 壓縮）：

```bash
cargo run --manifest-path kotp-encoder/Cargo.toml --example export_pgm -- \
  notes.md ./out_pgms 1 auto
```

### 3. 在 Kobo / Rust 專案中整合常數記憶體延遲渲染

將 `kotp-encoder` 作為 path dependency 加入 `Cargo.toml`，翻頁時複用單一畫布緩衝區：

```rust
use kotp_encoder::spec::CellMode;
use kotp_encoder::{
    prepare_markdown, CompressionMode, EncodeOptions, CANVAS_BYTES, PIXEL_WHITE,
};

let options = EncodeOptions::default()
    .with_cell_mode(CellMode::Golden)
    .with_compression(CompressionMode::Auto);

let doc = prepare_markdown("notes.md", "# Hello Kobo\n離線無損傳輸測試", options)?;

// 全程複用單一 1072×1448 (1.48 MiB) 灰階畫布與 ~10 KB 暫存緩衝
let mut canvas_buf = vec![PIXEL_WHITE; CANVAS_BYTES];
let mut page_bytes_scratch = Vec::with_capacity(doc.cell_mode().available_bytes());

for page_idx in 0..doc.total_pages() {
    let meta = doc.render_page_into_with_scratch(
        page_idx,
        &mut canvas_buf,
        &mut page_bytes_scratch,
    )?;
    // 將 canvas_buf (0x00=黑, 0xFF=白) 刷上電子紙，並於底部 y >= 1368 處疊加頁碼狀態列
    println!("Page {}/{} ready", meta.page_index + 1, meta.total_pages);
}
```

### 4. 本機建置 Android APK（含 Rust 原生引擎）

**環境需求**
- JDK 21、Android SDK（Compile SDK `36.1`）與 Android NDK（建議 `27.2.12479018`）
- Rust stable 工具鏈與 Android target：
  ```bash
  rustup target add aarch64-linux-android x86_64-linux-android
  cargo install cargo-ndk
  ```

**編譯原生 `.so` 並打包 Debug APK**

```bash
# 建置 Android (arm64-v8a / x86_64) 與 Host JVM 測試用 libkotp_encoder_jni.so
bash scripts/build-rust-jni.sh

# 打包 Debug APK（輸出位於 app/build/outputs/apk/debug/app-debug.apk）
./gradlew :app:assembleDebug
```

> 若於未安裝 Rust/NDK 的環境中開發預覽，`KotpEncoderEngine` 會自動安全退回內建的 Kotlin 相容備援引擎；正式建置與 CI 透過 `KOTP_REQUIRE_RUST_ENCODER=1` 強制驗證原生 Rust 引擎載入成功。

---

## 測試與跨語言驗證

所有驗證皆於本機 JVM / Rust 執行，**無需實體裝置或 Android 模擬器**：

```bash
# 1. Rust 編碼核心與 JNI 橋接單元測試
cargo test --manifest-path kotp-encoder/Cargo.toml --all-targets
cargo test --manifest-path kotp-encoder-jni/Cargo.toml --all-targets

# 2. 編譯主機端 JNI 動態庫並產出跨語言測試交接包（9 組固定 transfer_id 案例）
bash scripts/build-rust-jni.sh --host
cargo run --manifest-path kotp-encoder/Cargo.toml \
  --example generate_cross_test_artifacts -- cross_test_artifacts

# 3. 執行 Android 全套 JVM 測試（含 T1–T7 合成失真、Rust JNI 一致性與 5% 塗白抗性驗證）
KOTP_REQUIRE_CROSS_ARTIFACTS=1 \
KOTP_REQUIRE_RUST_ENCODER=1 \
./gradlew :app:testDebugUnitTest \
  -Dkotp.requireRustEncoder=true \
  -Dkotp.requireCrossArtifacts=true
```

---

## CI 自動化流程

當涉及 APK 建置、Rust 編碼核心、JNI 橋接或相關組態的變更推送至 `main` / `master` 或建立 Pull Request 時，GitHub Actions 會自動執行對應工作流（純文件如 `README.md`、`SPEC.md` 或其他無關 APK 產出之異動不會觸發，亦隨時可透過 `workflow_dispatch` 手動觸發）：

1. **`Cross-Language Verify (Rust -> Android)`**：執行 Rust 測試 → 生成 9 組覆蓋全密度與壓縮策略的 PGM 交接包 → 以 Android Kotlin 光學解碼器完整還原並逐 byte 驗證（含 5% 反光塗白 RS 糾錯）。
2. **`Build Debug APK`**：僅於影響最終 APK 的程式碼、原生庫或建置腳本異動時觸發；交叉編譯 `arm64-v8a` / `x86_64` Rust JNI 動態庫 → 強制啟用 Rust 引擎跑過所有 Android 單元測試 → 驗證 `.so` 正確封裝進 APK 並上傳可下載的 Debug APK Artifact。

---

## 授權條款

`kotp-encoder` 與 `kotp-encoder-jni` 採用 **MIT License** 釋出；詳細協議定義請參閱 [`SPEC.md`](./SPEC.md)。

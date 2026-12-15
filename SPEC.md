# Kobo Optical Transfer Protocol (KOTP) v2.0 技術規格書

本規格書定義一套專為 **Kobo Clara BW（1072×1448 px，300 PPI 黑白電子紙）** 與 **Android 靜態拍照／相簿解碼端** 設計的高密度全螢幕矩形點陣傳輸協議，目標為離線、無損傳輸純文字 Markdown（`.md`）或其他任意二進位檔案。

> **實作對齊說明**：本文件已與倉庫內雙端參考實作 100% 同步（全面升級至 **KOTP v2.0**，不保留 v1.0 標頭讀取相容）：
> * **Kobo 與 Android 共用純 Rust 零依賴編碼核心**：`kotp-encoder/`（嚴格僅使用 Rust `std`，支援 `LazyEncodedDocument` 常數記憶體翻頁渲染與 Binary PGM `P5` 匯出），另透過薄層 JNI 橋接 `kotp-encoder-jni/` 編譯為 `arm64-v8a` / `x86_64` 原生動態庫供 Android APK 直接呼叫，避免維護兩份生圖引擎。
> * **Android 端 Kotlin 光學解碼與 UI 殼層**：`app/`（純 Kotlin 光學解碼管線、透過 `KotpEncoderEngine` 優先呼叫 Rust 生圖並於底部 92px 疊加狀態列、Room 本機紀錄）。
> * **閱讀警示**：若您要從零實作編碼器或解碼器，請務必先掃描文末 **[第 9 節：實作防踩雷速查表](#9-實作防踩雷速查表implementer-pitfalls-checklist)**，避免因極性反轉、位元序差異或縮短 RS 碼多項式順序而導致跨端互通失敗。

---

## 1. 系統總覽與全域約定

* **位元組序（Endianness）**：協議中所有多字節整數（`raw_size`、64-bit `transfer_id`、`chunk_len`、`stream_crc32`、`header_crc32`、Zlib Adler-32）一律採用 **Big-Endian（網路位元組序）**。
* **位元序（Bit Order）**：
  * **資料位元串流（`PageBytes` → 網格）**：一律採用 **MSB-first**（每個 byte 的 Bit 7 先寫，Bit 0 最後寫）。
  * **Xorshift32 遮罩位元流**：一律採用 **LSB-first**（每個 32-bit word 的 Bit 0 先取，Bit 31 最後取）。詳見第 6.2 節。
* **色彩映射（注意資料格與 ArUco 極性相反！）**：
  * **資料格與內部校準錨點**：位元 `1` = **純黑**（`#000000` / 灰階 `0x00`），位元 `0` = **純白**（`#FFFFFF` / 灰階 `0xFF`）。
  * **四角 ArUco `DICT_4X4_50` 碼字**：沿用 OpenCV 慣例，位元 `1` = **純白**（`0xFF`），位元 `0` = **純黑**（`0x00`）。詳見第 3.1 節。
* **顯示刷新要求**：Kobo 端渲染每一頁前，必須執行一次全刷（Full Refresh / GC16 或清殘影波形），確保背景純白無殘影。

---

## 2. 畫布座標與三檔密度規格

### 2.1 螢幕區域劃分（原點 `(0, 0)` 位於左上角）

| 區域 | 座標範圍 $(x, y)$ | 尺寸 $(W \times H)$ | 說明 |
| --- | --- | --- | --- |
| **整張畫布** | `(0, 0)` 至 `(1071, 1447)` | `1072 × 1448 px` | Kobo Clara BW 原生解析度（8-bit 灰階共 `1,552,256 B`） |
| **靜區白邊** | 左 36 / 右 36 / 上 36 | — | 強制填滿純白（`0xFF`），確保四角 ArUco 外框獨立成連通暗區 |
| **有效點陣區** | `(36, 36)` 至 `(1035, 1355)` | `1000 × 1320 px` | 放置定位標記、錨點與資料格（Mode 2 寬 `999 px`，`x = 1035` 為純白） |
| **底部狀態列** | `(0, 1356)` 至 `(1071, 1447)` | `1072 × 92 px` | 僅供人類閱讀；詳見下方靜區緩衝規範 |

> **底部狀態列實作規範與防踩雷**：
> * **純灰階編碼輸出**（Rust `kotp-encoder` 與 Android `KotpRenderer.renderPageToGrayImage`）：底部 `1072 × 92 px` 維持**全純白（`0xFF`）**留白，不內嵌字型，交由閱讀器主程式（如 `momoji`）疊加檔名與頁碼。
> * **疊加人類可讀狀態列時**（如 Android `KotpRenderer.renderPageToBitmap` 或閱讀器 UI 層）：**切勿緊貼 `y = 1356` 繪製黑線或文字**，否則會與底部四角 ArUco（`ID = 2, 3`）黑框黏連，導致 8-連通暗區偵測失效！參考實作將 2 px 分隔線下移至 `y = 1368`（與點陣底緣 `y = 1355` 保留 `12 px` 純白緩衝），文字基線置於 `y = 1418`，右側顯示 `P {pageIndex+1}/{totalPages}  {shortLabel}  #{transferId:016X}`。

### 2.2 密度檔位定義（`cell_mode`）

| `cell_mode` | 名稱 | 模組大小 ($S$) | 網格數 ($C \times R$) | 總格數 | 保留格數 | 可用資料格 | 可用位元組 | 尾端零頭格 (`data_cells % 8`) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `0` | 穩健檔 (`Robust`) | `5×5 px` | `200 × 264` | 52,800 | 1,372 | 51,428 | 6,428 B | **4 格** |
| `1` | **黃金主力預設 (`Golden`)** | `4×4 px` | `250 × 330` | 82,500 | 1,764 | 80,736 | **10,092 B** | 0 格 |
| `2` | 極限測試 (`Extreme`) | `3×3 px` | `333 × 440` | 146,520 | 2,499 | 144,021 | 18,002 B | **5 格** |

* **座標映射與連續網格座標系**：
  * 網格 $(c, r)$（$0 \le c < C,\; 0 \le r < R$）對應畫布像素矩形左上角為：
    $$x_0 = 36 + c \times S, \quad y_0 = 36 + r \times S$$
    涵蓋像素 $[x_0, x_0 + S - 1] \times [y_0, y_0 + S - 1]$。
  * 在光學幾何校正（Homography）使用的**連續網格座標系** $[0, C] \times [0, R]$ 中，網格 $(c, r)$ 覆蓋 $[c, c+1] \times [r, r+1]$，**網格中心位於 $(c + 0.5,\; r + 0.5)$**（不可誤用整數 $(c, r)$，否則會系統性偏移半格！）。
  * `cell_mode = 2` 時，有效點陣區寬度為 $333 \times 3 = 999\text{ px}$（`x = 36..1034`），右側多出的 `x = 1035`（`1 px`）填純白歸入右靜區。
* **尾端零頭資料格處理規則（Mode 0 的 4 格、Mode 2 的 5 格）**：
  * `PageBytes` 總長度為 `available_bytes = floor(data_cells / 8)`。
  * 編碼端寫完 `available_bytes * 8` 個有效位元後，對剩餘的 4 格（Mode 0）或 5 格（Mode 2）一律填入 `data_bit = 0`，**並同樣與 `Xorshift32` 下一位元做 XOR**（`rendered_bit = 0 ^ next_bit()`）再上色，以維持邊角黑白統計平衡。
  * 解碼端讀滿 `available_bytes * 8` bits 後直接停止並忽略尾端零頭格。

---

## 3. 四角定位標記與內部校準錨點

為消除手機廣角鏡頭的桶狀畸變與透視傾斜，點陣區內必須保留以下兩類光學標記。**所有保留區均不寫入資料位元，且掃描跳過保留格時不得推進 Xorshift32 遮罩狀態**。

### 3.1 四角定位標記（Corner Markers）

* **字典規格**：OpenCV 標準 ArUco 字典 **`DICT_4X4_50`** 的前 4 個標記（`ID = 0, 1, 2, 3`）：
  * 內部為 4×4 位元矩陣，**row-major MSB-first**（bit 15 對應內部左上 `(0, 0)`，bit 0 對應內部右下 `(3, 3)`）。
  * **極性注意（與資料格相反！）**：碼字 bit `1` = **純白（`0xFF`）**、bit `0` = **純黑（`0x00`）**；外圍包覆 1 格純黑（`0x00`）邊框形成 6×6 邏輯格。
  * 6×6 邏輯格 `(lr, lc)`（$0 \le lr, lc < 6$）之白格判斷式：
    ```text
    if lr == 0 || lr == 5 || lc == 0 || lc == 5 -> BLACK (0x00)
    else bit_idx = 15 - ((lr - 1) * 4 + (lc - 1))
         is_white = ((code16 >>> bit_idx) & 1) == 1
    ```
  * 四個 ID 碼字定義（所有 4 個 ID × 4 種 90° 旋轉共 16 種狀態，兩兩 Hamming 距離皆 $\ge 4$）：
    * `ID = 0`（左上 TL）：`0xB532`（`1011 / 0101 / 0011 / 0010`）
    * `ID = 1`（右上 TR）：`0x40CD`（`0100 / 0000 / 1100 / 1101`）
    * `ID = 2`（右下 BR）：`0x88AF`（`1000 / 1000 / 1010 / 1111`）
    * `ID = 3`（左下 BL）：`0xC6B7`（`1100 / 0110 / 1011 / 0111`）
* **尺寸與朝向規則**：
  * **四個標記本身皆以正向 `0°` 繪製（不額外旋轉）**。
  * 每個邏輯格放大為 **`2×2` 網格**，因此標記本體為 **`12×12` 網格**；靠向點陣內部的兩側各加 **`2` 網格純白靜區（`0xFF`）**，每個角落總計佔用 **`14×14` 網格**（`196` 格）。
* **四個角落的保留範圍與連續網格對齊點**：
  * **左上（TL）**：`ID = 0`，保留 $c \in [0, 13],\; r \in [0, 13]$，標記畫在 $[0, 11] \times [0, 11]$，其正向 `TL` 角對應連續網格 `(0.0, 0.0)`。
  * **右上（TR）**：`ID = 1`，保留 $c \in [C-14, C-1],\; r \in [0, 13]$，標記畫在 $[C-12, C-1] \times [0, 11]$，其正向 `TR` 角對應連續網格 `(C, 0.0)`。
  * **右下（BR）**：`ID = 2`，保留 $c \in [C-14, C-1],\; r \in [R-14, R-1]$，標記畫在 $[C-12, C-1] \times [R-12, R-1]$，其正向 `BR` 角對應連續網格 `(C, R)`。
  * **左下（BL）**：`ID = 3`，保留 $c \in [0, 13],\; r \in [R-14, R-1]$，標記畫在 $[0, 11] \times [R-12, R-1]$，其正向 `BL` 角對應連續網格 `(0.0, R)`。

### 3.2 內部網格校準點（Internal Alignment Anchors）

* **圖案定義（切比雪夫距離）**：以中心格 $(c_0, r_0)$ 為基準，佔用 **`7×7` 網格保留區**（$c \in [c_0-3, c_0+3],\; r \in [r_0-3, r_0+3]$，共 `49` 格），令切比雪夫距離 $d = \max(|c - c_0|, |r - r_0|)$：
  * $d = 3$（外圈 `7×7` 邊）：純白靜區（`0` / `0xFF`）
  * $d = 2$（黑框 `5×5` 邊）：純黑回字框（`1` / `0x00`）
  * $d = 1$（內圈 `3×3` 邊）：純白（`0` / `0xFF`）
  * $d = 0$（中心格 $(c_0, r_0)$）：純黑（`1` / `0x00`）
* **光學中心座標**：於連續網格座標系中，錨點精確中心位於 **$(c_0 + 0.5,\; r_0 + 0.5)$**。
* **各模式中心點座標集合**（所有 $c_0$ 與 $r_0$ 的笛卡兒積，均不與四角 `14×14` 保留區重疊，故保留總格數恆等於 $4 \times 196 + N_{\text{anchor}} \times 49$）：
  * `cell_mode = 0`（12 個，切分 $4 \times 5 = 20$ 子區塊）：$c_0 \in \{50, 100, 150\}$，$r_0 \in \{53, 106, 159, 212\}$
  * `cell_mode = 1`（20 個，切分 $5 \times 6 = 30$ 子區塊）：$c_0 \in \{50, 100, 150, 200\}$，$r_0 \in \{55, 110, 165, 220, 275\}$
  * `cell_mode = 2`（35 個，切分 $6 \times 8 = 48$ 子區塊）：$c_0 \in \{55, 111, 166, 222, 277\}$，$r_0 \in \{55, 110, 165, 220, 275, 330, 385\}$

---

## 4. 資料封裝與壓縮（內層協議）

所有待傳送的檔案先封裝為 `FileContainer`，再視壓縮策略加上 1-byte `compression_type` 前綴組成 **`InnerStream`**，最後才進行分頁與 `stream_crc32` 計算。

### 4.1 原始檔案容器（`FileContainer`）

| 欄位 | 長度 | 型別 | 說明 |
| --- | --- | --- | --- |
| `filename_len` | 1 B | `uint8` | UTF-8 檔名字節數（嚴格要求 $1 \le L \le 255$） |
| `filename` | $L$ B | `utf8` | 原始檔名（支援任意 UTF-8 字元，含中／日文） |
| `raw_size` | 4 B | `uint32` (BE) | 原始檔案內容位元組長度（Android 解碼端以有號 `Int` 檢查並拒絕 `< 0`） |
| `sha256_prefix` | 8 B | `bytes` | **僅對 `raw_content`**（不含容器標頭與檔名）計算 FIPS 180-4 SHA-256 取前 8 bytes |
| `raw_content` | `raw_size` B | `bytes` | 原始檔案位元組內容（無編碼限制，可為 UTF-8 Markdown 或任意二進位檔） |

### 4.2 內層串流（`InnerStream`）與壓縮規則

完整內層串流格式固定為：

$$\text{InnerStream} = [\text{compression\_type}: 1\text{ B}] \;\|\; [\text{Payload}]$$

外層標頭之 `stream_crc32` 與各頁 `chunk_len` 均針對**包含第 0 byte `compression_type` 在內的完整 `InnerStream`** 計算。

| `compression_type` | 名稱 | Payload 格式說明 |
| --- | --- | --- |
| `0x00` | **Raw（無壓縮）** | `Payload` 直接為原始 `FileContainer`（適用極短、高熵或不可壓縮資料） |
| `0x01` | **Deflate / Zlib（純 Rust 零依賴預設）** | 標準 **RFC 1950 Zlib** 封裝之 **RFC 1951 Deflate**（2 B Zlib 標頭 `0x78 0x9C` + Deflate 串流 + 4 B Big-Endian Adler-32） |
| `0x02` | **Zstd（Android 內建編碼端支援）** | 標準 Zstandard Frame（建議壓縮等級 `15`～`19`，Android 預設 `16`，`dict_id = 0`） |

#### 雙端壓縮實作與解壓相容細節

1. **Kobo 與 Android 共用純 Rust 編碼核心（`kotp-encoder` / `kotp-encoder-jni`）**：
   * 僅使用 `std`，支援 `CompressionMode::Auto`（預設）、`Deflate`、`Raw`，**不產生 `0x02` Zstd**。
   * `Auto` 策略：先以內建純 Rust LZ77 雜湊鏈 + Fixed Huffman（高熵時自動改為 RFC 1951 Stored Block）產出 RFC 1950 Zlib；若壓縮後長度**嚴格小於**原始 `FileContainer` 長度則寫入 `0x01`，否則自動退回 `0x00` Raw（避免極短檔案因 Zlib 標頭與 Adler-32 反而膨脹）。
2. **Android 端生圖入口（`KotpEncoderEngine`）**：
   * 預設透過薄層 JNI 呼叫 Rust `kotp-encoder`（採統一 `Auto` 策略產出 `0x01` Deflate 或 `0x00` Raw），僅於缺少 `.so` 的預覽容器環境安全退回凍結版 Kotlin 相容備援；解碼端仍完整保留 `Zstd (0x02)` 與舊版無前綴 Zstd 支援。
3. **Android 解碼端（`KotpProtocol.decompressInnerStream`）**：
   * **向後相容分支（僅供舊版無前綴 Zstd 測試檔）**：若 `InnerStream.size >= 4` 且前 4 bytes 精確等於 Zstd Frame Magic **`0x28 0xB5 0x2F 0xFD`**，直接將整條 `InnerStream` 當作 Zstd 解壓（因標準前綴僅 `0x00..0x02`，首字節 `0x28` 不會產生歧義；**新編碼端切勿省略前綴**）。
   * **標準分派**：讀取 `InnerStream[0]` 並取 `InnerStream[1..]` 作為 `Payload`：
     * `0x00`：直接回傳 `Payload`。
     * `0x01`：優先使用 `java.util.zip.Inflater(nowrap = false)` 解壓標準 RFC 1950 Zlib；若拋出 `DataFormatException`，自動回退 `Inflater(nowrap = true)` 嘗試解壓裸 RFC 1951 Deflate。
     * `0x02`：使用 `Zstd.decompress` 解壓。
     * 其餘值：拋出不支援之壓縮型別錯誤。
   * **防炸彈安全上限**：解壓後長度嚴格限制 $\le 64\text{ MiB}$（`67,108,864 B`），超過立即中止。

---

## 5. 分頁封包與 Reed-Solomon 交錯（外層協議）

將 `InnerStream` 以單頁淨載荷上限 $P_{\max} = B \times K$ 切分為 $N = \max(1,\; \lceil \text{len}(\text{InnerStream}) / P_{\max} \rceil)$ 頁（上限 $N \le 255$）。每一頁的可用位元組（例如 `cell_mode = 1` 為 `10,092 B`）依序由 **分頁標頭區（48 B）** + **交錯資料主體區（$255 \times B$ B）** + **尾端補零區** 組成。

### 5.1 Galois Field 與 Reed-Solomon 統一參數（嚴格跨端鎖定）

為確保 Rust、Kotlin、C++ 等不同實作 100% 位元組互通，所有 RS 編解碼必須嚴格遵守以下數學約定：

* **有限體**：$GF(2^8)$
* **本原多項式**：$P(x) = x^8 + x^4 + x^3 + x^2 + 1$（十六進位 `0x11D`）
* **本原元與連續根起點**：$\alpha = 2$，First Consecutive Root **`FCR = 0`**
* **生成多項式**：$G(x) = \prod_{i=0}^{2t-1} (x - \alpha^i)$（其中 $2t = n - k$ 為校驗位元組數）
* **系統碼與多項式排列順序（關鍵！）**：
  * 碼字陣列 $C = [c_0, c_1, \dots, c_{n-1}]$ 前 $k$ bytes 為原始資料、後 $n - k$ bytes 為校驗碼（Parity）。
  * 對應多項式為**降冪排列（Big-Endian polynomial order）**：
    $$C(x) = c_0 x^{n-1} + c_1 x^{n-2} + \dots + c_{n-2} x + c_{n-1}$$
  * 合法碼字對每個根 $\alpha^i$（$i = 0 \dots 2t-1$）必滿足症狀子為零（Horner 求值）：
    $$S_i = C(\alpha^i) = \sum_{j=0}^{n-1} c_j (\alpha^i)^{n-1-j} = 0$$
* **縮短碼 `RS(48, 24)` 規約**：
  * 直接以 $2t = 24$ 之生成多項式 $G(x) = \prod_{i=0}^{23} (x - \alpha^i)$ 對 24 bytes 資料做 LFSR 除餘（等價於 `RS(255, 231)` 前端補 207 個 `0x00`）。
  * 解碼端 Chien Search 僅搜尋 `power ∈ [0, n-1]`（對應陣列索引 **`byte_index = n - 1 - power`**）；因 `FCR = 0`，Forney 錯誤幅值公式為：
    $$e_k = X_k \cdot \frac{\Omega(X_k^{-1})}{\Lambda'(X_k^{-1})}$$
    （**切勿誤用 `FCR = 1` 省略 $X_k$ 的版本**！修正完成後應再次驗證所有症狀子全為 0 以杜絕誤修）。

### 5.2 分頁標頭區（Page Header Block — 固定 48 Bytes）

位於每頁 `PageBytes[0..47]`，採用 **`RS(48, 24)`**（24 B 資料 + 24 B 校驗，可無損修補多達 **12 B** 錯誤）：

| Offset | 長度 | 欄位 | 說明 |
| --- | --- | --- | --- |
| `0` | 2 B | `magic` | 固定為 `0x4B 0x54`（ASCII `"KT"`） |
| `2` | 1 B | `ver_mode` | 高 4 bits：**`version = 2`**（嚴格拒絕 v1）；低 4 bits：`cell_mode`（`0`, `1`, `2`） |
| `3` | 1 B | `flags` | 保留位；v2.0 編碼固定填 `0x00`，解碼端嚴格要求 `flags == 0x00` |
| `4` | **8 B** | **`transfer_id`** | 本次傳輸的 **64-bit 無號隨機識別碼**（`uint64` BE，同檔所有分頁相同） |
| `12` | 1 B | `page_index` | 當前頁碼（`0`-based，`0` 至 `total_pages - 1`） |
| `13` | 1 B | `total_pages` | 總頁數（$1 \le N \le 255$） |
| `14` | 2 B | `chunk_len` | 本頁實際承載的 **`InnerStream`** 有效位元組數（`uint16` BE；非末頁必須嚴格等於 $B \times K$，末頁須滿足 $1 \le \text{chunk\_len} \le B \times K$） |
| `16` | 4 B | `stream_crc32` | 整個 **`InnerStream`**（含第 0 byte `compression_type`）的標準 IEEE 802.3 CRC-32 |
| `20` | **4 B** | **`header_crc32`** | 對未編碼 Header 之 Offset `0..=19`（20 B）計算之標準 **IEEE 802.3 CRC-32**（Big-Endian） |
| `24` | 24 B | `header_parity` | 對 Offset `0..=23`（含 `header_crc32` 共 24 B）計算之 `RS(48, 24)` 校驗碼 |

> **解碼順序提醒**：解碼端讀取前 48 bytes 後，**必須先執行 `RS(48, 24)` 糾錯還原 24 B 標頭**，再依序嚴格檢查 `magic == "KT"`、`header_crc32`、`version == 2`、`cell_mode`、`flags == 0x00`、`total_pages >= 1 && page_index < total_pages`，以及 `chunk_len` 合法性（非末頁必須滿載 `B * K`、末頁介於 `1..=B * K`）。

### 5.3 資料主體區（Body Blocks）與交錯規則

各模式的主體區採用固定數量的 **`RS(255, K)`** 區塊（多出的 16 B 標頭由原閒置尾端補零空間吸收，三檔單頁淨載荷容量維持 **100% 不變**）：

| `cell_mode` | 主體可用空間 | RS 規格 | 單塊糾錯力 ($t$) | 區塊數 ($B$) | 單頁淨載荷上限 ($B \times K$) | 尾端補零 |
| --- | --- | --- | --- | --- | --- | --- |
| `0` | 6,380 B | `RS(255, 203)` | 26 B / 塊 | `25` | **5,075 B** | 5 B |
| `1` | 10,044 B | `RS(255, 203)` | 26 B / 塊 | `39` | **7,917 B** | 99 B |
| `2` | 17,954 B | `RS(255, 191)` | 32 B / 塊 | `70` | **13,370 B** | 104 B |

**編碼與交錯（Interleaving）步驟**：

1. 從 `InnerStream` 取出本頁片段（偏移 `page_index * (B * K)`，長度為 `chunk_len`），若不足 $B \times K$ 位元組，尾端補 `0x00` 至長度 $B \times K$。
2. 依序切分為 $B$ 個長度為 $K$ 的區塊：$M_0, M_1, \dots, M_{B-1}$（其中 $M_b = \text{Padded}[b \cdot K \dots (b+1)\cdot K - 1]$）。
3. 對每個區塊 $M_b$ 執行 `RS(255, K)` 系統碼編碼，得到長度 `255` 的碼字 $C_b[0 \dots 254]$。
4. **交錯輸出至 `PageBytes`（偏移自 `48` 起算）**：
   $$\text{PageBytes}[48 + i \times B + b] = C_b[i], \quad \text{for } i \in [0, 254],\; b \in [0, B-1]$$
5. 尾端剩餘的 `tail_padding_bytes`（`PageBytes[48 + 255 * B .. available_bytes - 1]`）全數填 `0x00`。

**解交錯與裁切**：解碼端對每個 $b \in [0, B-1]$ 收集 $C_b[i] = \text{PageBytes}[48 + i \times B + b]$，逐塊執行 `RS(255, K)` 糾錯並拼回長度 $B \times K$ 的陣列，最後**僅保留前 `header.chunk_len` bytes** 作為本頁有效片段。

---

## 6. 網格映射與 XOR 遮罩演算法

### 6.1 網格掃描順序

將 `PageBytes`（長度為 `available_bytes`）依 **MSB-first** 拆成位元流，並以 **Row-major** 順序（$r$ 從 `0` 到 $R-1$，每列中 $c$ 從 `0` 到 $C-1$）掃描整個 $C \times R$ 網格：

* 遇到第 3 節定義的四角 `14×14` 保留區或內部 `7×7` 錨點保留區時直接跳過（**不消耗資料位元，也不推進 Xorshift32**）。
* 其餘為資料格，依序編號 $k = 0, 1, 2, \dots, \text{data\_cells} - 1$：
  * 若 $k < \text{available\_bytes} \times 8$：`data_bit = (PageBytes[k >> 3] >>> (7 - (k & 7))) & 1`
  * 若 $k \ge \text{available\_bytes} \times 8$（Mode 0 尾端 4 格、Mode 2 尾端 5 格）：`data_bit = 0`
  * 繪製位元：`rendered_bit = data_bit ^ mask_bit(k)`（`1` 畫純黑 `0x00`，`0` 留純白 `0xFF`）。

### 6.2 確定性偽隨機 XOR 遮罩（跨端鎖定規範）

為打散大面積純黑／純白區塊（並使解碼端局部自適應二值化可假設鄰域黑白比例約 1:1），每個資料格必須與固定遮罩位元執行 XOR：

$$\text{RenderedBit}(k) = \text{DataBit}(k) \oplus \text{MaskBit}(k)$$

`MaskBit(k)` 由跨語言完全一致的 **Xorshift32** 產生器生成，**每一頁渲染／解碼時皆獨立重置**，並嚴格鎖定以下規則：

1. **演進順序（Advance-first，先推進再取值）**：
   * 每頁初始狀態固定為 `uint32 state = 0x5A3C96A5`（不可為 `0`，**不可跨頁延續**）。
   * 產生第一組 $k = 0 \dots 31$ 之前，**必須先執行一次** Xorshift32 狀態更新，以更新後的 `state` 作為第 0 組 32-bit 字組 `w0`（不使用原始 SEED）。
   * 之後每消耗完 32 個 bit，再執行一次更新取得下一組 `w1`、`w2`…。
2. **移位公式（32-bit 無號整數，標準 Marsaglia 13 / 17 / 5）**：
   ```text
   x ^= x << 13
   x ^= x >>> 17   // 必須為無號邏輯右移（Rust u32 >> / Kotlin UInt.shr 或 Int.ushr）
   x ^= x << 5
   state = x
   ```
3. **位元取出順序（LSB-first，低位優先 — 注意與資料位元 MSB-first 不同！）**：
   ```text
   mask_bit(k) = (w >>> (k % 32)) & 1
   ```
   亦即 $k = 0$ 對應 `w0` 的 bit 0（最低位元），$k = 31$ 對應 `w0` 的 bit 31（最高位元）。

### 6.3 跨端 Golden Test Vectors（單元測試鎖定標準）

所有實作均應以單元測試驗證以下完全確定之測試向量：

* **Xorshift32（`SEED = 0x5A3C96A5`）前 4 組字組**：

  | 字組 | 對應資料格序號 $k$ | Hex（32-bit 無號） |
  | --- | --- | --- |
  | `w0` | `0 .. 31` | `0xD5E208F1` |
  | `w1` | `32 .. 63` | `0x0B70336F` |
  | `w2` | `64 .. 95` | `0xAEA769C1` |
  | `w3` | `96 .. 127` | `0x307269CE` |

* **校驗演算法標準向量**：

  | 演算法 | 測試輸入（ASCII） | 預期結果 |
  | --- | --- | --- |
  | CRC-16/CCITT-FALSE | `""` / `"123456789"` | `0xFFFF` / `0x29B1` |
  | IEEE 802.3 CRC-32 | `""` / `"123456789"` | `0x00000000` / `0xCBF43926` |
  | RFC 1950 Adler-32 | `""` / `"Wikipedia"` | `0x00000001` / `0x11E60398` |
  | FIPS 180-4 SHA-256（前 8B） | `"abc"` | `ba7816bf8f01cfea` |

---

## 7. Android 光學解碼管線（參考實作架構）

Android 端（`app/src/main/java/com/example/kotp/vision/`）採用純 Kotlin 零 OpenCV 依賴之 6 階段光學解碼管線：

1. **高畫質影像擷取與前處理（`CameraCaptureScreen` / `KotpStorageHelper` / `GrayImage`）**：
   * 相機拍照使用 CameraX `ImageCapture`（`CAPTURE_MODE_MAXIMIZE_QUALITY`），依 `ImageProxy.imageInfo.rotationDegrees` 轉正為直立 Bitmap，支援點擊對焦與手電筒補光。
   * 相簿選圖採用零權限 Android Photo Picker（支援單張或多張批次匯入）；超大型相片以 `ImageDecoder`（強制 `ALLOCATOR_SOFTWARE`）等比縮放至長邊上限 `3600 px` 防止 OOM。
   * 以整數近似 Rec.601 公式轉為 8-bit 灰階：`Y = (77*R + 150*G + 29*B) >>> 8`；亦支援直接解析 Binary PGM (`P5`, `maxval = 255`)。
2. **四角 ArUco 偵測與亞像素邊線擬合（`ArucoCornerDetector`）**：
   * 依長邊動態降採樣搜尋候選暗區連通元件（`>= 2800 px` 降 3×、`>= 1700 px` 降 2×、其餘 1×），輪詢 4 組自適應積分圖視窗與偏置參數，收齊 4 角即提前中止。
   * 回到**原始解析度**以 4 點單應性對 6×6 邏輯格各做中心 $3\times 3$（偏移 `±0.18` 格）雙線性取樣、36 格 Otsu 門檻二值化（黑白差 `< 20` 淘汰、20 格黑外框容錯 $\le 2$ 格），比對 `DICT_4X4_50` 4 方向旋轉（容錯 Hamming $\le 1$ 且嚴格要求 `bestDist < secondBest`）。
   * 對四條外邊沿法線搜尋白到黑最大梯度點，以正交最小二乘直線擬合求交點（偏離原角點 `< 6.0 px` 才採用），取得正向排序 `[TL, TR, BR, BL]` 亞像素外角點。
3. **自動密度排序與徑向畸變預估（`KotpOpticalDecoder`）**：
   * 計算四角標記平均寬度與矩陣上下總寬度之比值（理論值：Mode 0 = `0.060`、Mode 1 = `0.048`、Mode 2 = `0.036`），將三種 `CellMode` 依接近度排序後逐一嘗試（保底涵蓋全部三檔）。
   * 徑向畸變模型以影像中心 $(W/2, H/2)$ 與半對角線 $R = \text{hypot}(W/2, H/2)$ 正規化：$p_d = c + (p_u - c)(1 + k_1 r^2)$，反畸變 `undistort` 以 6 次牛頓迭代求解。
   * 先粗掃 $k_1 \in \{0.0, -0.03, -0.06, -0.09, -0.12, -0.15, -0.18, -0.21, +0.03\}$，再於最佳值附近 `±0.015`（步長 `0.005`）細調，以各內部錨點預測處 `±6 px` 內 7×7 零均值模板最大 NCC 平均值作為目標函式（Mode 2 棋盤抽樣一半加速）。
4. **內部錨點精修與無畸變空間分區單應性（Piecewise Homography）**：
   * 於每個內部錨點 $(c_0 + 0.5, r_0 + 0.5)$ 預測處執行粗搜（2 px）→ 細搜（1 px）→ 亞像素拋物線精修（0.5 px）。
   * **反光遮蔽剔除**：峰值 **`NCC < 0.48`** 視為受強反光遮蔽，剔除後在無畸變空間以鄰域有效錨點殘差做反距離加權內插（`w = 1 / (dist^2 + 0.5)`）。
   * 矩陣四邊界控制點以全域預測加最近有效錨點殘差的 `0.65` 倍補償。
   * 在無畸變空間切分規則子區塊（Mode 0 為 20 區、Mode 1 為 30 區、Mode 2 為 48 區），逐區建立 `localH`，每個網格中心 $(c + 0.5, r + 0.5)$ 取 $3\times 3$（偏移 `±0.18` 格）經 `localH → radial.distort → sampleBilinear` 單次取樣原圖求平均灰階。
5. **排除保留區之局部自適應二值化與多門檻重試**：
   * 建立**排除所有保留格**的 2D 積分圖（`sum` 與 `count`），依序嘗試 5 組 `(windowRadius, bias)` 門檻：`(9, 0.0)`、`(6, 0.0)`、`(12, 0.0)`、`(9, -3.0)`、`(9, +3.0)`。
   * 亮度 `< localMean + bias` 判為 `renderedBit = 1`（黑），與重置後之 `Xorshift32` 反 XOR 還原 `PageBytes`，交由 `KotpProtocol.decodePage` 驗證；通過且 `header.cellMode == mode` 即成功回傳。
6. **多頁亂序重組、嚴謹複合 Session 識別與完整性驗證（`DecodeViewModel` / `KotpProtocol`）**：
   * 支援任意頁序掃描，以不可變複合指紋 **`TransferSessionKey(version, cellMode, flags, transferId [64-bit], totalPages, streamCrc32)`** 隔離暫存工作階段；六個欄位任一不符即觸發衝突提示（切換新檔案或忽略本次掃描）避免混頁。
   * 同 Session 內重複掃描到已接收頁碼時，逐位元組比對 `chunkBytes`：內容完全一致則保留原頁並提示重複（不中斷批次）；內容不一致則拒絕覆寫並回報異常錯誤。
   * 收齊 `0 .. total_pages - 1` 後，於協議層二次驗證所有分頁的 `TransferSessionKey`、頁數與 `chunkLen` 皆嚴格一致，拼接為 `InnerStream` → 驗證 `stream_crc32` → 依第 4.2 節解壓（支援 `0x00` / `0x01` / `0x02` 及舊版無前綴 Zstd）→ 解封 `FileContainer` → 驗證 `sha256_prefix`。

---

## 8. 驗收測試套件與跨語言 CI 契約

### 8.1 合成失真驗收測試（Synthetic Round-Trip T1–T7）

實作於 `app/src/test/java/com/example/kotp/KotpSyntheticRoundTripTest.kt`。**統一驗收標準**：所有測試均須完成 `KotpProtocol.reassembleAndDecode`，並驗證檔名與原始檔案完整 bytes 100% 一致：

| 測試編號 | 失真項目 | 參數設定（對應實作） | 驗收標準 |
| --- | --- | --- | --- |
| **T1** | 無失真基準 | `500 B`、`6 KB`、`20 KB` 雙語 `.md`，原始影像直接解碼 | `mode 0 / 1 / 2` 100% 完整 bytes 一致 |
| **T2** | 透視傾斜與旋轉 | `6 KB`，旋轉 $0^\circ, 90^\circ, 180^\circ, 270^\circ$ + 隨機 3D 透視傾斜 $\pm 15^\circ$ | `mode 0 / 1` 100% 完整 bytes 一致 |
| **T3** | 鏡頭桶狀畸變 | `6 KB`，徑向畸變係數 $k_1 = -0.15$ | `mode 0 / 1` 100% 完整 bytes 一致 |
| **T4** | 室內光線漸層 | `6 KB`，對比度壓縮至 40%，對角線明暗差 100 灰階 | `mode 0 / 1` 100% 完整 bytes 一致 |
| **T5** | 局部強反光白斑 | `6 KB`，於資料區隨機疊加 2 個 FWHM 直徑 `60 px` 的純白高斯光斑 | `mode 0 / 1` 100% 完整 bytes 一致 |
| **T6** | 輕微失焦與雜訊 | `6 KB`，高斯模糊 $\sigma = 1.2\text{ px}$ + 高斯雜訊 $\sigma = 8$ | `mode 0 / 1` 100% 完整 bytes 一致 |
| **T7** | 綜合地獄測資 | `6 KB`，同時套用 T2（$\pm 10^\circ$）+ T3（$k_1=-0.10$）+ T4 + T5（1 個 60 px 光斑）+ T6（$\sigma=0.8$、雜訊 $\sigma=8$） | `mode 1` 連續 20 次隨機種子（`70001..70020`），成功率 $\ge 95\%$（$\ge 19/20$） |

### 8.2 Rust 編碼端 → Android 解碼端跨語言端到端驗證（CI 契約）

為確保兩端不同語言實作永不飄移，倉庫內建完整跨語言自動化驗收鏈（CI 定義於 `.github/workflows/cross-lang-verify.yml`）：

1. **Rust 端產出固定測試交接包**：
   ```bash
   cargo test --manifest-path kotp-encoder/Cargo.toml --all-targets
   cargo run --manifest-path kotp-encoder/Cargo.toml --example generate_cross_test_artifacts -- cross_test_artifacts
   ```
   產出 `cross_test_artifacts/`（含 `manifest.json` `schema_version = 2` 與 16 字元大寫十六進位 `transfer_id_hex`、`inputs/*.bin` 與 `pgms/*.pgm` P5），固定涵蓋 5 類情境、9 組唯一 64-bit `transfer_id` 案例：
   * 完整覆蓋 `mode 0 / 1 / 2` × `Raw (0x00)` / `Deflate (0x01)`，以及高熵資料 `Auto → Raw` 自動回退。
   * 涵蓋極短 padding 邊界、UTF-8 中／日文檔名與 Emoji 內容、3 頁以上亂序餵入重組、高熵全位元組 `0x00..=0xFF` 覆蓋。
2. **Android 端純 JVM 光學解碼驗收（不需模擬器）**：
   ```bash
   KOTP_REQUIRE_CROSS_ARTIFACTS=1 ./gradlew :app:testDebugUnitTest --tests com.example.kotp.RustCrossDecodeTest
   ```
   * 逐頁讀取 Rust 產出之 `1072×1448` Binary PGM，完整跑過 `KotpOpticalDecoder.decodeGrayImage` 與 `KotpProtocol.reassembleAndDecode`，比對檔名、完整 SHA-256 與逐 byte 一致性。
   * 對標記 `verify_glare_whiteout = true` 之案例，於有效點陣中央（`x = 161..910, y = 650..737`）人為塗白 `750 × 88 = 66,000 px`（**精確 5.00% 有效點陣面積**），驗證 RS 交錯能實際觸發糾錯（`bodyCorrectedBytes > 0`）且無損還原原始檔。

### 8.3 Kobo 端記憶體受限環境實作指引（`kotp-encoder`）

Kobo Clara BW 實體記憶體僅 512 MB，多頁文件若一次配置全部頁面的 `1072 × 1448`（約 `1.48 MiB`/頁）畫布容易導致 OOM。整合至閱讀器（如 `momoji`）時，**應使用 `LazyEncodedDocument`**：

* `prepare_document` / `prepare_markdown` 僅一次性完成 FileContainer 打包、SHA-256、壓縮、CRC-32，並快取共用 `ReedSolomonEncoder` 與 `reserved_mask`。
* 翻頁時呼叫 `render_page_into_with_scratch(page_index, &mut canvas_buf, &mut page_bytes_scratch)`，全程複用單一 `1,552,256 B` 畫布緩衝與約 `6–18 KB` 暫存區，實現**翻頁零堆配置（Zero-allocation）與 $O(1)$ 記憶體峰值**。

---

## 9. 實作防踩雷速查表（Implementer Pitfalls Checklist）

只看規格書進行獨立實作或改動時，以下 **10 個細節**是最容易造成跨端解碼失敗的雷區：

| # | 常見踩雷點 | 正確實作約定（已鎖定） |
| --- | --- | --- |
| **1** | **資料格與 ArUco 黑白極性寫反** | 資料格與內部錨點：`1 = 黑 (0x00)`、`0 = 白 (0xFF)`；**ArUco `DICT_4X4_50` 相反**：`1 = 白 (0xFF)`、`0 = 黑 (0x00)`，外框 1 格恆黑。 |
| **2** | **資料位元序與遮罩位元序混用** | `PageBytes` 取位元用 **MSB-first** `(b >>> (7 - (k & 7))) & 1`；`Xorshift32` 取遮罩用 **LSB-first** `(w >>> (k % 32)) & 1`。 |
| **3** | **Xorshift32 忘記 Advance-first 或跨頁未重置** | 每頁皆獨立從 `0x5A3C96A5` 啟動，取 `k = 0` 前**先推進一次**得 `w0 = 0xD5E208F1`；右移必為**無號邏輯右移**。 |
| **4** | **跳過保留格時誤呼叫 `next_bit()`** | 四角 `14×14` 與內部 `7×7` 保留格必須直接跳過，**不可消耗遮罩位元**；但 Mode 0 尾端 4 格、Mode 2 尾端 5 格編碼時須以 `0 ^ next_bit()` 繪製。 |
| **5** | **忘記 `InnerStream` 前綴或算錯 `stream_crc32`** | `InnerStream = [compression_type: 1B] \|\| [Payload]`；`chunk_len` 與 `stream_crc32` 皆**包含**第 0 byte `compression_type`。 |
| **6** | **只實作 Zstd 而無法解 Rust 輸出** | Rust 編碼端預設輸出 `0x01`（RFC 1950 Zlib/Deflate）或 `0x00`（Raw）；解碼端必須支援 `0x00` / `0x01` / `0x02`（並保留舊版無前綴 Zstd Magic `28 B5 2F FD` 相容分支）。 |
| **7** | **`sha256_prefix` 算到整個容器** | `sha256_prefix` 僅針對 `raw_content` 計算 SHA-256 取前 8 bytes，**不含** `filename_len`、`filename`、`raw_size`。 |
| **8** | **RS 縮短碼索引或 Forney 公式弄錯** | 碼字為降冪排列 $c_0 x^{n-1} + \dots + c_{n-1}$、`FCR = 0`；`RS(48, 24)` 的 Chien 錯誤位置對應 `byte_index = n - 1 - power`，Forney 須乘 $X_k$；解標頭時**先 RS 糾錯再驗 `magic` 與 `header_crc32`**（且嚴格要求 `version == 2` 與 `flags == 0x00`）。 |
| **9** | **網格／錨點中心漏加 `0.5`** | 連續網格座標系為 $[0, C] \times [0, R]$，四角標記外頂點對齊 `(0,0),(C,0),(C,R),(0,R)`，而資料格與錨點中心為 **`(c + 0.5, r + 0.5)`**。 |
| **10** | **底部狀態列貼緊矩陣底緣繪製** | 狀態列分隔線或文字不可貼緊 `y = 1356`，須保留純白緩衝（參考實作線條於 `y = 1368`），否則會破壞底部 ArUco `ID = 2, 3` 的外框連通元件偵測。 |

package com.example.kotp.protocol

/**
 * KOTP v2.0 畫布尺寸與三檔密度規格定義（SPEC 第 2、3、5 節）。
 */
object KotpSpec {
    const val PROTOCOL_VERSION: Int = 2
    const val MAGIC_BYTE_0: Byte = 0x4B // 'K'
    const val MAGIC_BYTE_1: Byte = 0x54 // 'T'
    const val DEFAULT_FLAGS: Byte = 0x00

    const val CANVAS_WIDTH: Int = 1072
    const val CANVAS_HEIGHT: Int = 1448
    const val QUIET_ZONE: Int = 36
    const val MATRIX_MAX_WIDTH: Int = 1000
    const val MATRIX_HEIGHT: Int = 1320
    const val STATUS_BAR_Y: Int = 1356
    const val STATUS_BAR_HEIGHT: Int = 92

    const val CORNER_RESERVED_CELLS: Int = 14
    const val CORNER_MARKER_CELLS: Int = 12
    const val ANCHOR_HALF_SIZE: Int = 3 // 7x7 reserved (center +/- 3)

    const val HEADER_TOTAL_BYTES: Int = 48
    const val HEADER_DATA_BYTES: Int = 24
    const val RS_BODY_N: Int = 255
    const val ZSTD_COMPRESSION_LEVEL: Int = 16 // SPEC 建議 15~19

    fun formatTransferId(transferId: Long): String = "%016X".format(transferId)
}

enum class CellMode(
    val code: Int,
    val displayName: String,
    val shortLabel: String,
    val cellSizePx: Int,
    val cols: Int,
    val rows: Int,
    val reservedCells: Int,
    val availableBytes: Int,
    val rsK: Int,
    val rsBlocks: Int,
    val tailPaddingBytes: Int,
    val anchorCols: IntArray,
    val anchorRows: IntArray
) {
    ROBUST(
        code = 0,
        displayName = "穩健檔",
        shortLabel = "M0 · 5×5",
        cellSizePx = 5,
        cols = 200,
        rows = 264,
        reservedCells = 1_372,
        availableBytes = 6_428,
        rsK = 203,
        rsBlocks = 25,
        tailPaddingBytes = 5,
        anchorCols = intArrayOf(50, 100, 150),
        anchorRows = intArrayOf(53, 106, 159, 212)
    ),
    GOLDEN(
        code = 1,
        displayName = "黃金主力",
        shortLabel = "M1 · 4×4",
        cellSizePx = 4,
        cols = 250,
        rows = 330,
        reservedCells = 1_764,
        availableBytes = 10_092,
        rsK = 203,
        rsBlocks = 39,
        tailPaddingBytes = 99,
        anchorCols = intArrayOf(50, 100, 150, 200),
        anchorRows = intArrayOf(55, 110, 165, 220, 275)
    ),
    EXTREME(
        code = 2,
        displayName = "極限測試",
        shortLabel = "M2 · 3×3",
        cellSizePx = 3,
        cols = 333,
        rows = 440,
        reservedCells = 2_499,
        availableBytes = 18_002,
        rsK = 191,
        rsBlocks = 70,
        tailPaddingBytes = 104,
        anchorCols = intArrayOf(55, 111, 166, 222, 277),
        anchorRows = intArrayOf(55, 110, 165, 220, 275, 330, 385)
    );

    val totalCells: Int get() = cols * rows
    val dataCells: Int get() = totalCells - reservedCells
    val bodyAvailableBytes: Int get() = availableBytes - KotpSpec.HEADER_TOTAL_BYTES
    val maxPayloadPerPage: Int get() = rsBlocks * rsK
    val matrixWidthPx: Int get() = cols * cellSizePx
    val matrixHeightPx: Int get() = rows * cellSizePx

    /**
     * 建構快速查找表：回傳長度為 rows * cols 的 BooleanArray，true 表示保留格（不寫入資料）。
     */
    fun buildReservedMask(): BooleanArray {
        val mask = BooleanArray(rows * cols)
        val corner = KotpSpec.CORNER_RESERVED_CELLS

        // 四角 14x14 保留區
        for (r in 0 until corner) {
            for (c in 0 until corner) {
                mask[r * cols + c] = true // TL
                mask[r * cols + (cols - 1 - c)] = true // TR
                mask[(rows - 1 - r) * cols + c] = true // BL
                mask[(rows - 1 - r) * cols + (cols - 1 - c)] = true // BR
            }
        }

        // 內部 7x7 校準錨點保留區
        val half = KotpSpec.ANCHOR_HALF_SIZE
        for (ar in anchorRows) {
            for (ac in anchorCols) {
                for (dr in -half..half) {
                    val rr = ar + dr
                    for (dc in -half..half) {
                        val cc = ac + dc
                        if (rr in 0 until rows && cc in 0 until cols) {
                            mask[rr * cols + cc] = true
                        }
                    }
                }
            }
        }
        return mask
    }

    companion object {
        fun fromCode(code: Int): CellMode? = entries.firstOrNull { it.code == code }
    }
}

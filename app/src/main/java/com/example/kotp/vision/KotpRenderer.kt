package com.example.kotp.vision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import com.example.kotp.protocol.CellMode
import com.example.kotp.protocol.EncodedPage
import com.example.kotp.protocol.KotpSpec
import com.example.kotp.protocol.Xorshift32Mask
import kotlin.math.max
import kotlin.math.abs

/**
 * KOTP v2.0 1072×1448 點陣圖繪製引擎（SPEC 第 2、3、6 節）。
 * - 靜區白邊：左 36 / 右 36 / 上 36 px 純白（0xFF）
 * - 有效點陣區：(36, 36) 至 (1035, 1355)
 * - 四角 DICT_4X4_50 標記（ID 0, 1, 2, 3），每格 2×2 網格共 12×12 + 2 格靜區
 * - 內部 7×7 校準錨點（外白框 → 黑框 → 白框 → 中心黑點）
 * - Row-major MSB-first 寫入資料格並套用鎖定版 Advance-first / LSB-first Xorshift32 遮罩
 * - 底部狀態列：(0, 1356) 至 (1071, 1447) 白底黑字顯示檔名、頁碼與模式
 */
object KotpRenderer {

    /**
     * 純 Kotlin 繪製 1072×1448 灰階影像（不依賴 Android Canvas，可直接於 JVM 單元測試執行）。
     */
    fun renderPageToGrayImage(page: EncodedPage): GrayImage {
        val mode = page.header.cellMode
        val img = GrayImage(KotpSpec.CANVAS_WIDTH, KotpSpec.CANVAS_HEIGHT)
        // 背景已預設為全純白 0xFF

        val cols = mode.cols
        val rows = mode.rows
        val cellSize = mode.cellSizePx
        val reserved = mode.buildReservedMask()

        fun paintCell(c: Int, r: Int, isBlack: Boolean) {
            if (!isBlack) return // 畫布底色已為純白 0xFF
            val x0 = KotpSpec.QUIET_ZONE + c * cellSize
            val y0 = KotpSpec.QUIET_ZONE + r * cellSize
            val pixels = img.pixels
            val stride = img.width
            for (dy in 0 until cellSize) {
                val rowOff = (y0 + dy) * stride + x0
                for (dx in 0 until cellSize) {
                    pixels[rowOff + dx] = 0
                }
            }
        }

        // 1. 繪製四角 ArUco DICT_4X4_50（每個邏輯格放大為 2×2 網格 -> 12×12 網格）
        fun drawCornerMarker(markerId: Int, startCol: Int, startRow: Int) {
            for (lr in 0 until 6) {
                for (lc in 0 until 6) {
                    val isBlack = !ArucoDict4x4.isWhiteLogicalCell(markerId, lr, lc)
                    if (isBlack) {
                        val gc = startCol + lc * 2
                        val gr = startRow + lr * 2
                        paintCell(gc, gr, true)
                        paintCell(gc + 1, gr, true)
                        paintCell(gc, gr + 1, true)
                        paintCell(gc + 1, gr + 1, true)
                    }
                }
            }
        }

        drawCornerMarker(0, 0, 0) // TL
        drawCornerMarker(1, cols - KotpSpec.CORNER_MARKER_CELLS, 0) // TR
        drawCornerMarker(2, cols - KotpSpec.CORNER_MARKER_CELLS, rows - KotpSpec.CORNER_MARKER_CELLS) // BR
        drawCornerMarker(3, 0, rows - KotpSpec.CORNER_MARKER_CELLS) // BL

        // 2. 繪製內部 7×7 校準錨點（中心黑 0、距離 1 白、距離 2 黑、距離 3 白）
        for (ar in mode.anchorRows) {
            for (ac in mode.anchorCols) {
                for (dr in -2..2) {
                    for (dc in -2..2) {
                        val dist = max(abs(dc), abs(dr))
                        if (dist == 0 || dist == 2) {
                            paintCell(ac + dc, ar + dr, true)
                        }
                    }
                }
            }
        }

        // 3. 依 Row-major 順序填入資料位元（MSB-first）並與鎖定版 Xorshift32 遮罩做 XOR
        val pageBytes = page.pageBytes
        val totalDataBits = pageBytes.size * 8
        val maskGen = Xorshift32Mask()
        var bitIndex = 0

        for (r in 0 until rows) {
            val rowBase = r * cols
            for (c in 0 until cols) {
                if (reserved[rowBase + c]) continue
                val dataBit = if (bitIndex < totalDataBits) {
                    val byteVal = pageBytes[bitIndex ushr 3].toInt() and 0xFF
                    (byteVal ushr (7 - (bitIndex and 7))) and 1
                } else {
                    0
                }
                val renderedBit = dataBit xor maskGen.nextBit()
                if (renderedBit == 1) {
                    paintCell(c, r, true)
                }
                bitIndex++
            }
        }

        return img
    }

    /**
     * 繪製含底部狀態列之完整 1072×1448 Android Bitmap（供畫面預覽與 PNG 匯出）。
     */
    fun renderPageToBitmap(page: EncodedPage): Bitmap {
        val gray = renderPageToGrayImage(page)
        return composeBitmapWithStatusBar(
            gray = gray,
            header = page.header,
            filename = page.filename
        )
    }

    /**
     * 將已繪製完成的 1072×1448 灰階矩陣（可來自 Rust `kotp-encoder` 或 Kotlin 備援）
     * 轉為可寫入 Android Bitmap，並於底部 92px 留白處疊加人類可讀狀態列與分隔線（y = 1368）。
     */
    fun composeBitmapWithStatusBar(
        gray: GrayImage,
        header: com.example.kotp.protocol.KotpPageHeader,
        filename: String
    ): Bitmap {
        val rawBitmap = gray.toBitmap()
        val bitmap = if (rawBitmap.isMutable) {
            rawBitmap
        } else {
            rawBitmap.copy(Bitmap.Config.ARGB_8888, true).also { rawBitmap.recycle() }
        }
        val canvas = Canvas(bitmap)

        // 確保底部狀態列為純白底
        val bgPaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        canvas.drawRect(
            0f,
            KotpSpec.STATUS_BAR_Y.toFloat(),
            KotpSpec.CANVAS_WIDTH.toFloat(),
            KotpSpec.CANVAS_HEIGHT.toFloat(),
            bgPaint
        )

        // 細分隔線（距離點陣底部留足白邊，置於 y = 1368）
        val rulePaint = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
        canvas.drawLine(36f, 1368f, (KotpSpec.CANVAS_WIDTH - 36).toFloat(), 1368f, rulePaint)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 30f
            typeface = Typeface.MONOSPACE
        }

        val rightLabel = "P ${header.pageIndex + 1}/${header.totalPages}  ${header.cellMode.shortLabel}  #${KotpSpec.formatTransferId(header.transferId)}"
        val rightWidth = textPaint.measureText(rightLabel)
        val maxLeftWidth = (KotpSpec.CANVAS_WIDTH - 72f) - rightWidth - 28f

        var displayName = filename
        if (textPaint.measureText(displayName) > maxLeftWidth) {
            while (displayName.length > 4 && textPaint.measureText("$displayName…") > maxLeftWidth) {
                displayName = displayName.dropLast(1)
            }
            displayName = "$displayName…"
        }

        val baselineY = 1418f
        canvas.drawText(displayName, 36f, baselineY, textPaint)
        canvas.drawText(rightLabel, (KotpSpec.CANVAS_WIDTH - 36f) - rightWidth, baselineY, textPaint)

        return bitmap
    }
}

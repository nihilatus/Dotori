package com.example.kotp.vision

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.floor

/**
 * 輕量級 8-bit 灰階影像容器（0 = 純黑，255 = 純白），可於 Android 與純 JVM 單元測試共用。
 */
class GrayImage(
    val width: Int,
    val height: Int,
    val pixels: ByteArray = ByteArray(width * height) { 0xFF.toByte() }
) {
    init {
        require(pixels.size == width * height) { "Pixel buffer size mismatch" }
    }

    fun get(x: Int, y: Int): Int {
        val cx = x.coerceIn(0, width - 1)
        val cy = y.coerceIn(0, height - 1)
        return pixels[cy * width + cx].toInt() and 0xFF
    }

    fun set(x: Int, y: Int, value: Int) {
        if (x in 0 until width && y in 0 until height) {
            pixels[y * width + x] = value.coerceIn(0, 255).toByte()
        }
    }

    /**
     * 雙線性內插取樣，避免重複重採樣造成模糊失真。
     */
    fun sampleBilinear(x: Double, y: Double): Double {
        val cx = x.coerceIn(0.0, (width - 1).toDouble())
        val cy = y.coerceIn(0.0, (height - 1).toDouble())
        val x0 = floor(cx).toInt()
        val y0 = floor(cy).toInt()
        val x1 = (x0 + 1).coerceAtMost(width - 1)
        val y1 = (y0 + 1).coerceAtMost(height - 1)
        val fx = cx - x0
        val fy = cy - y0

        val row0 = y0 * width
        val row1 = y1 * width
        val p00 = pixels[row0 + x0].toInt() and 0xFF
        val p10 = pixels[row0 + x1].toInt() and 0xFF
        val p01 = pixels[row1 + x0].toInt() and 0xFF
        val p11 = pixels[row1 + x1].toInt() and 0xFF

        val top = p00 + (p10 - p00) * fx
        val bot = p01 + (p11 - p01) * fx
        return top + (bot - top) * fy
    }

    /**
     * 建立降採樣灰階圖（用於快速定位候選四邊形，角點精修仍回到原解析度）。
     */
    fun downscale(factor: Int): GrayImage {
        if (factor <= 1) return this
        val newW = width / factor
        val newH = height / factor
        val out = ByteArray(newW * newH)
        val area = factor * factor
        for (y in 0 until newH) {
            val syBase = y * factor
            for (x in 0 until newW) {
                val sxBase = x * factor
                var sum = 0
                for (dy in 0 until factor) {
                    val rowOff = (syBase + dy) * width + sxBase
                    for (dx in 0 until factor) {
                        sum += pixels[rowOff + dx].toInt() and 0xFF
                    }
                }
                out[y * newW + x] = (sum / area).toByte()
            }
        }
        return GrayImage(newW, newH, out)
    }

    /**
     * 轉換為可寫入之 Android ARGB_8888 Bitmap。
     */
    fun toBitmap(): Bitmap {
        val argb = IntArray(width * height)
        for (i in pixels.indices) {
            val v = pixels[i].toInt() and 0xFF
            argb[i] = Color.rgb(v, v, v)
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(argb, 0, width, 0, 0, width, height)
        return bitmap
    }

    companion object {
        /**
         * 從 Android Bitmap 轉為 8-bit 灰階影像（Rec.601 亮度公式）。
         */
        fun fromBitmap(bitmap: Bitmap): GrayImage {
            val isHardware = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                bitmap.config == Bitmap.Config.HARDWARE
            val readable = if (isHardware) {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                bitmap
            }
            try {
                val w = readable.width
                val h = readable.height
                val argb = IntArray(w * h)
                readable.getPixels(argb, 0, w, 0, 0, w, h)
                val gray = ByteArray(w * h)
                for (i in argb.indices) {
                    val c = argb[i]
                    val r = (c ushr 16) and 0xFF
                    val g = (c ushr 8) and 0xFF
                    val b = c and 0xFF
                    val y = (77 * r + 150 * g + 29 * b) ushr 8
                    gray[i] = y.toByte()
                }
                return GrayImage(w, h, gray)
            } finally {
                if (readable !== bitmap) {
                    readable.recycle()
                }
            }
        }

        /**
         * 讀取標準 Binary PGM (`P5`) 8-bit 灰階影像（供直接驗證純 Rust `kotp-encoder` 輸出）。
         */
        fun fromPgmBytes(data: ByteArray): GrayImage {
            var pos = 0
            fun nextToken(): String {
                while (pos < data.size) {
                    val b = data[pos].toInt() and 0xFF
                    if (b == ' '.code || b == '\n'.code || b == '\r'.code || b == '\t'.code) {
                        pos++
                    } else if (b == '#'.code) {
                        while (pos < data.size && (data[pos].toInt() and 0xFF) != '\n'.code) {
                            pos++
                        }
                    } else {
                        break
                    }
                }
                val start = pos
                while (pos < data.size) {
                    val b = data[pos].toInt() and 0xFF
                    if (b == ' '.code || b == '\n'.code || b == '\r'.code || b == '\t'.code) break
                    pos++
                }
                require(pos > start) { "PGM header truncated" }
                return String(data, start, pos - start, Charsets.US_ASCII)
            }

            val magic = nextToken()
            require(magic == "P5") { "Unsupported PGM magic: $magic" }
            val w = nextToken().toInt()
            val h = nextToken().toInt()
            val maxVal = nextToken().toInt()
            require(maxVal == 255) { "Unsupported PGM maxval: $maxVal" }
            require(pos < data.size) { "Missing separator after PGM maxval" }
            pos++ // skip single whitespace byte before raw pixels

            val expected = w * h
            require(data.size - pos >= expected) {
                "PGM pixel payload truncated: expected $expected, got ${data.size - pos}"
            }
            val pixels = data.copyOfRange(pos, pos + expected)
            return GrayImage(w, h, pixels)
        }
    }
}

package com.example.kotp

import com.example.kotp.protocol.CellMode
import com.example.kotp.protocol.DecodedPage
import com.example.kotp.protocol.KotpProtocol
import com.example.kotp.vision.GrayImage
import com.example.kotp.vision.Homography
import com.example.kotp.vision.KotpOpticalDecoder
import com.example.kotp.vision.KotpRenderer
import com.example.kotp.vision.Point2D
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * KOTP v1.0 第 8 節合成失真驗收測試（Synthetic Round-Trip T1–T7）。
 *
 * 統一驗收標準：所有測試最後都必須完成 [KotpProtocol.reassembleAndDecode]，
 * 並比對原始檔案的完整 bytes。
 */
class KotpSyntheticRoundTripTest {

    private fun assertReassembledBytesEqual(
        decodedPages: Map<Int, DecodedPage>,
        expectedFilename: String,
        expectedRawBytes: ByteArray,
        contextLabel: String
    ) {
        val restored = KotpProtocol.reassembleAndDecode(decodedPages)
        assertEquals("$contextLabel filename mismatch", expectedFilename, restored.filename)
        assertArrayEquals("$contextLabel full raw bytes mismatch", expectedRawBytes, restored.content)
    }

    @Test
    fun `T1 lossless baseline across mode 0, 1, 2 for 500B, 6KB, 20KB`() {
        val payloads = listOf(
            "t1_500b.md" to KotpProtocolTest.buildSampleMarkdown(500).toByteArray(Charsets.UTF_8),
            "t1_6kb.md" to KotpProtocolTest.buildSampleMarkdown(6_000).toByteArray(Charsets.UTF_8),
            "t1_20kb.md" to KotpProtocolTest.buildSampleMarkdown(20_000).toByteArray(Charsets.UTF_8)
        )
        for ((name, raw) in payloads) {
            for (mode in CellMode.entries) {
                val doc = KotpProtocol.encodeDocument(name, raw, mode)
                val decodedMap = doc.pages.associate { page ->
                    val img = KotpRenderer.renderPageToGrayImage(page)
                    val out = KotpOpticalDecoder.decodeGrayImage(img)
                    out.decodedPage.header.pageIndex to out.decodedPage
                }
                assertReassembledBytesEqual(
                    decodedPages = decodedMap,
                    expectedFilename = name,
                    expectedRawBytes = raw,
                    contextLabel = "T1 ($name, mode=${mode.code})"
                )
            }
        }
    }

    @Test
    fun `T2 rotation 0 90 180 270 and perspective tilt up to 15 degrees`() {
        val filename = "t2_tilt.md"
        val raw = KotpProtocolTest.buildSampleMarkdown(6_000).toByteArray(Charsets.UTF_8)
        val rng = Random(1002)
        for (mode in listOf(CellMode.ROBUST, CellMode.GOLDEN)) {
            val doc = KotpProtocol.encodeDocument(filename, raw, mode)
            val cleanPages = doc.pages.map { KotpRenderer.renderPageToGrayImage(it) }

            for (rotDeg in listOf(0, 90, 180, 270)) {
                val decodedMap = cleanPages.associate { clean ->
                    val distorted = applyPerspectiveAndRotation(
                        src = clean,
                        rotDeg = rotDeg,
                        tiltXDeg = rng.nextDouble(-15.0, 15.0),
                        tiltYDeg = rng.nextDouble(-15.0, 15.0)
                    )
                    val out = KotpOpticalDecoder.decodeGrayImage(distorted)
                    out.decodedPage.header.pageIndex to out.decodedPage
                }
                assertReassembledBytesEqual(
                    decodedPages = decodedMap,
                    expectedFilename = filename,
                    expectedRawBytes = raw,
                    contextLabel = "T2 (mode=${mode.code}, rot=$rotDeg)"
                )
            }
        }
    }

    @Test
    fun `T3 radial barrel lens distortion k1 equals -0_15`() {
        val filename = "t3_barrel.md"
        val raw = KotpProtocolTest.buildSampleMarkdown(6_000).toByteArray(Charsets.UTF_8)
        for (mode in listOf(CellMode.ROBUST, CellMode.GOLDEN)) {
            val doc = KotpProtocol.encodeDocument(filename, raw, mode)
            val decodedMap = doc.pages.associate { page ->
                val clean = KotpRenderer.renderPageToGrayImage(page)
                val barrel = applyBarrelDistortion(clean, k1 = -0.15)
                val out = KotpOpticalDecoder.decodeGrayImage(barrel)
                out.decodedPage.header.pageIndex to out.decodedPage
            }
            assertReassembledBytesEqual(
                decodedPages = decodedMap,
                expectedFilename = filename,
                expectedRawBytes = raw,
                contextLabel = "T3 (mode=${mode.code})"
            )
        }
    }

    @Test
    fun `T4 indoor diagonal brightness gradient with 40 percent contrast and 100 gray delta`() {
        val filename = "t4_grad.md"
        val raw = KotpProtocolTest.buildSampleMarkdown(6_000).toByteArray(Charsets.UTF_8)
        for (mode in listOf(CellMode.ROBUST, CellMode.GOLDEN)) {
            val doc = KotpProtocol.encodeDocument(filename, raw, mode)
            val decodedMap = doc.pages.associate { page ->
                val clean = KotpRenderer.renderPageToGrayImage(page)
                val graded = applyDiagonalLightingGradient(clean, contrastScale = 0.40, gradientSwing = 100.0)
                val out = KotpOpticalDecoder.decodeGrayImage(graded)
                out.decodedPage.header.pageIndex to out.decodedPage
            }
            assertReassembledBytesEqual(
                decodedPages = decodedMap,
                expectedFilename = filename,
                expectedRawBytes = raw,
                contextLabel = "T4 (mode=${mode.code})"
            )
        }
    }

    @Test
    fun `T5 two 60px diameter Gaussian specular glare spots`() {
        val filename = "t5_glare.md"
        val raw = KotpProtocolTest.buildSampleMarkdown(6_000).toByteArray(Charsets.UTF_8)
        val rng = Random(5005)
        for (mode in listOf(CellMode.ROBUST, CellMode.GOLDEN)) {
            val doc = KotpProtocol.encodeDocument(filename, raw, mode)
            val decodedMap = doc.pages.associate { page ->
                val clean = KotpRenderer.renderPageToGrayImage(page)
                val glared = applyGaussianGlareSpots(clean, spotCount = 2, diameterPx = 60.0, rng = rng)
                val out = KotpOpticalDecoder.decodeGrayImage(glared)
                out.decodedPage.header.pageIndex to out.decodedPage
            }
            assertReassembledBytesEqual(
                decodedPages = decodedMap,
                expectedFilename = filename,
                expectedRawBytes = raw,
                contextLabel = "T5 (mode=${mode.code})"
            )
        }
    }

    @Test
    fun `T6 Gaussian blur sigma 1_2px and Gaussian noise sigma 8`() {
        val filename = "t6_blur_noise.md"
        val raw = KotpProtocolTest.buildSampleMarkdown(6_000).toByteArray(Charsets.UTF_8)
        val rng = Random(6006)
        for (mode in listOf(CellMode.ROBUST, CellMode.GOLDEN)) {
            val doc = KotpProtocol.encodeDocument(filename, raw, mode)
            val decodedMap = doc.pages.associate { page ->
                val clean = KotpRenderer.renderPageToGrayImage(page)
                val blurred = applyGaussianBlur(clean, sigma = 1.2)
                val noisy = applyGaussianNoise(blurred, sigma = 8.0, rng = rng)
                val out = KotpOpticalDecoder.decodeGrayImage(noisy)
                out.decodedPage.header.pageIndex to out.decodedPage
            }
            assertReassembledBytesEqual(
                decodedPages = decodedMap,
                expectedFilename = filename,
                expectedRawBytes = raw,
                contextLabel = "T6 (mode=${mode.code})"
            )
        }
    }

    @Test
    fun `T7 combined torture test across 20 random seeds achieves at least 95 percent pass rate`() {
        val filename = "t7_torture.md"
        val raw = KotpProtocolTest.buildSampleMarkdown(6_000).toByteArray(Charsets.UTF_8)
        val doc = KotpProtocol.encodeDocument(filename, raw, CellMode.GOLDEN)
        val cleanPages = doc.pages.map { KotpRenderer.renderPageToGrayImage(it) }

        val totalTrials = 20
        var passed = 0
        val failures = mutableListOf<String>()

        for (seed in 1..totalTrials) {
            val rng = Random(70_000 + seed)
            try {
                val decodedMap = cleanPages.associate { clean ->
                    val rot = listOf(0, 90, 180, 270)[rng.nextInt(4)]
                    val tiltX = rng.nextDouble(-10.0, 10.0)
                    val tiltY = rng.nextDouble(-10.0, 10.0)

                    var img = applyPerspectiveAndRotation(clean, rot, tiltX, tiltY)
                    img = applyBarrelDistortion(img, k1 = -0.10)
                    img = applyDiagonalLightingGradient(img, contrastScale = 0.40, gradientSwing = 100.0)
                    img = applyGaussianGlareSpots(img, spotCount = 1, diameterPx = 60.0, rng = rng)
                    img = applyGaussianBlur(img, sigma = 0.8)
                    img = applyGaussianNoise(img, sigma = 8.0, rng = rng)

                    val out = KotpOpticalDecoder.decodeGrayImage(img)
                    out.decodedPage.header.pageIndex to out.decodedPage
                }
                assertReassembledBytesEqual(
                    decodedPages = decodedMap,
                    expectedFilename = filename,
                    expectedRawBytes = raw,
                    contextLabel = "T7 (seed=$seed)"
                )
                passed++
            } catch (e: Throwable) {
                failures.add("seed=$seed (${e.message})")
            }
        }

        println("T7_TORTURE_RESULT=$passed/$totalTrials failures=$failures")
        assertTrue(
            "T7 pass rate $passed/$totalTrials < 95% (failures: $failures)",
            passed >= 19
        )
    }

    // ==================== 合成失真模擬輔助函式 ====================

    private fun applyPerspectiveAndRotation(
        src: GrayImage,
        rotDeg: Int,
        tiltXDeg: Double,
        tiltYDeg: Double
    ): GrayImage {
        // 先將 src 旋轉 0/90/180/270 度到擴充畫布，再施加 3D 透視傾斜
        val rotated = rotateImage90Multiple(src, rotDeg)
        val w = rotated.width
        val h = rotated.height
        val margin = 120
        val outW = w + margin * 2
        val outH = h + margin * 2

        val cx = w * 0.5
        val cy = h * 0.5
        val focal = max(w, h) * 2.2
        val rx = Math.toRadians(tiltXDeg)
        val ry = Math.toRadians(tiltYDeg)

        fun project(x: Double, y: Double): Point2D {
            val px = x - cx
            val py = y - cy
            // 繞 Y 軸再繞 X 軸旋轉
            val x1 = px * cos(ry)
            val z1 = -px * sin(ry)
            val y2 = py * cos(rx) - z1 * sin(rx)
            val z2 = py * sin(rx) + z1 * cos(rx)
            val scale = focal / (focal + z2)
            return Point2D(outW * 0.5 + x1 * scale, outH * 0.5 + y2 * scale)
        }

        val srcCorners = listOf(
            Point2D(0.0, 0.0),
            Point2D(w.toDouble(), 0.0),
            Point2D(w.toDouble(), h.toDouble()),
            Point2D(0.0, h.toDouble())
        )
        val dstCorners = srcCorners.map { project(it.x, it.y) }
        val hInv = Homography.fromFourPoints(dstCorners, srcCorners)!!

        val out = GrayImage(outW, outH)
        for (y in 0 until outH) {
            for (x in 0 until outW) {
                val sp = hInv.map(x.toDouble(), y.toDouble())
                val v = if (sp.x >= 0.0 && sp.x < w - 1 && sp.y >= 0.0 && sp.y < h - 1) {
                    rotated.sampleBilinear(sp.x, sp.y).toInt()
                } else {
                    235 // 模擬電子紙外框與背景
                }
                out.set(x, y, v)
            }
        }
        return out
    }

    private fun rotateImage90Multiple(src: GrayImage, deg: Int): GrayImage {
        val norm = ((deg % 360) + 360) % 360
        if (norm == 0) return src
        val w = src.width
        val h = src.height
        return when (norm) {
            90 -> {
                val out = GrayImage(h, w)
                for (y in 0 until h) for (x in 0 until w) out.set(h - 1 - y, x, src.get(x, y))
                out
            }
            180 -> {
                val out = GrayImage(w, h)
                for (y in 0 until h) for (x in 0 until w) out.set(w - 1 - x, h - 1 - y, src.get(x, y))
                out
            }
            270 -> {
                val out = GrayImage(h, w)
                for (y in 0 until h) for (x in 0 until w) out.set(y, w - 1 - x, src.get(x, y))
                out
            }
            else -> src
        }
    }

    private fun applyBarrelDistortion(src: GrayImage, k1: Double): GrayImage {
        val w = src.width
        val h = src.height
        val cx = w * 0.5
        val cy = h * 0.5
        val normR = hypot(cx, cy)
        val out = GrayImage(w, h)

        for (y in 0 until h) {
            for (x in 0 until w) {
                // 目標點為畸變座標 r_d，反推原始無畸變座標 r_u（滿足 r_d = r_u * (1 + k1 * r_u^2)）
                val rxD = (x - cx) / normR
                val ryD = (y - cy) / normR
                val rd = hypot(rxD, ryD)
                val sx: Double
                val sy: Double
                if (rd < 1e-9) {
                    sx = x.toDouble()
                    sy = y.toDouble()
                } else {
                    var ru = rd
                    for (it in 0 until 6) {
                        val f = ru * (1.0 + k1 * ru * ru) - rd
                        val df = 1.0 + 3.0 * k1 * ru * ru
                        if (kotlin.math.abs(df) < 1e-9) break
                        ru -= f / df
                    }
                    val scale = ru / rd
                    sx = cx + (x - cx) * scale
                    sy = cy + (y - cy) * scale
                }
                val v = if (sx >= 0.0 && sx < w - 1 && sy >= 0.0 && sy < h - 1) {
                    src.sampleBilinear(sx, sy).toInt()
                } else {
                    230
                }
                out.set(x, y, v)
            }
        }
        return out
    }

    private fun applyDiagonalLightingGradient(
        src: GrayImage,
        contrastScale: Double,
        gradientSwing: Double
    ): GrayImage {
        val w = src.width
        val h = src.height
        val out = GrayImage(w, h)
        val baseOffset = 128.0 - 128.0 * contrastScale
        for (y in 0 until h) {
            val ny = y.toDouble() / h
            for (x in 0 until w) {
                val nx = x.toDouble() / w
                val diag = 0.5 * (nx + ny) - 0.5 // -0.5 .. +0.5
                val compressed = src.get(x, y) * contrastScale + baseOffset
                val lit = compressed + diag * gradientSwing
                out.set(x, y, lit.toInt())
            }
        }
        return out
    }

    private fun applyGaussianGlareSpots(
        src: GrayImage,
        spotCount: Int,
        diameterPx: Double,
        rng: Random
    ): GrayImage {
        val out = GrayImage(src.width, src.height, src.pixels.copyOf())
        val sigma = diameterPx / 2.355
        val invTwoSigma2 = 1.0 / (2.0 * sigma * sigma)
        val rad = (sigma * 3.0).toInt()

        // 放置於有效點陣資料區內（避開極外緣靜區，確保確實打在資料或錨點上測試容錯力）
        val minX = (src.width * 0.18).toInt()
        val maxX = (src.width * 0.82).toInt()
        val minY = (src.height * 0.18).toInt()
        val maxY = (src.height * 0.80).toInt()

        repeat(spotCount) {
            val gx = rng.nextInt(minX, maxX)
            val gy = rng.nextInt(minY, maxY)
            for (y in max(0, gy - rad)..min(src.height - 1, gy + rad)) {
                val dy = (y - gy).toDouble()
                for (x in max(0, gx - rad)..min(src.width - 1, gx + rad)) {
                    val dx = (x - gx).toDouble()
                    val g = exp(-(dx * dx + dy * dy) * invTwoSigma2)
                    val cur = out.get(x, y)
                    val blended = cur + (255.0 - cur) * (g * 1.15).coerceAtMost(1.0)
                    out.set(x, y, blended.toInt())
                }
            }
        }
        return out
    }

    private fun applyGaussianBlur(src: GrayImage, sigma: Double): GrayImage {
        val radius = max(1, (sigma * 2.5).toInt())
        val kernel = DoubleArray(radius * 2 + 1)
        var sum = 0.0
        for (i in -radius..radius) {
            val v = exp(-(i * i) / (2.0 * sigma * sigma))
            kernel[i + radius] = v
            sum += v
        }
        for (i in kernel.indices) kernel[i] /= sum

        val w = src.width
        val h = src.height
        val temp = DoubleArray(w * h)

        // 水平卷積
        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                var acc = 0.0
                for (k in -radius..radius) {
                    val sx = (x + k).coerceIn(0, w - 1)
                    acc += (src.pixels[rowOff + sx].toInt() and 0xFF) * kernel[k + radius]
                }
                temp[rowOff + x] = acc
            }
        }

        // 垂直卷積
        val out = GrayImage(w, h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var acc = 0.0
                for (k in -radius..radius) {
                    val sy = (y + k).coerceIn(0, h - 1)
                    acc += temp[sy * w + x] * kernel[k + radius]
                }
                out.set(x, y, acc.toInt())
            }
        }
        return out
    }

    private fun applyGaussianNoise(src: GrayImage, sigma: Double, rng: Random): GrayImage {
        val out = GrayImage(src.width, src.height)
        for (i in src.pixels.indices) {
            // Box-Muller 常態分佈雜訊
            val u1 = rng.nextDouble().coerceAtLeast(1e-9)
            val u2 = rng.nextDouble()
            val z = sqrt(-2.0 * ln(u1)) * cos(2.0 * PI * u2)
            val v = (src.pixels[i].toInt() and 0xFF) + z * sigma
            out.pixels[i] = v.toInt().coerceIn(0, 255).toByte()
        }
        return out
    }
}

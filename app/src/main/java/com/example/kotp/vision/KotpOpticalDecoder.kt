package com.example.kotp.vision

import com.example.kotp.protocol.CellMode
import com.example.kotp.protocol.DecodedPage
import com.example.kotp.protocol.KotpProtocol
import com.example.kotp.protocol.Xorshift32Mask
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class KotpOpticalDecodeException(message: String) : Exception(message)

data class OpticalDecodeOutcome(
    val decodedPage: DecodedPage,
    val detectedAnchors: Int,
    val totalAnchors: Int,
    val estimatedK1: Double,
    val elapsedMs: Long
)

/**
 * KOTP v1.0 完整光學解碼管線（SPEC 第 7 節）：
 * 1. 四角 ArUco DICT_4X4_50（ID 0, 1, 2, 3）定位
 * 2. 自動推斷並依序嘗試密度檔位（優先依標記比例排序，並涵蓋 Mode 1 → 0 → 2）
 * 3. 徑向桶狀畸變粗估（支援廣角鏡頭 k1 = -0.15 等劇烈桶狀畸變）
 * 4. 內部 5×5 回字校準錨點模板匹配（NCC 精準定位 + 亞像素拋物線精修 + 反光遮擋剔除）
 * 5. 分區單應性取樣（Piecewise Homography）：原解析度單次雙線性中心 3×3 採樣
 * 6. 積分圖局部自適應二值化 → 反鎖定版 Xorshift32 遮罩 → Header RS(32,16) + Body RS(255,K) 還原
 */
object KotpOpticalDecoder {

    // 7×7 內部校準錨點標準模板（+1.0 = 白，-1.0 = 黑），零均值化供 NCC 使用
    private val anchorTemplate7x7: DoubleArray = DoubleArray(49) { idx ->
        val dr = (idx / 7) - 3
        val dc = (idx % 7) - 3
        val d = max(abs(dc), abs(dr))
        if (d == 0 || d == 2) -1.0 else 1.0
    }
    private val anchorTemplateMean = anchorTemplate7x7.average()
    private val anchorTemplateNorm = sqrt(anchorTemplate7x7.sumOf { (it - anchorTemplateMean) * (it - anchorTemplateMean) })

    fun decodeGrayImage(image: GrayImage): OpticalDecodeOutcome {
        val tStart = System.currentTimeMillis()
        val markers = ArucoCornerDetector.detectCornerMarkers(image)
        val m0 = markers[0]
        val m1 = markers[1]
        val m2 = markers[2]
        val m3 = markers[3]
        if (m0 == null || m1 == null || m2 == null || m3 == null) {
            val missing = (0..3).filter { !markers.containsKey(it) }.joinToString(", ") { "ID $it" }
            throw KotpOpticalDecodeException("未完整偵測到四角定位碼（缺少 $missing），請保持畫面完整並避免強烈反光。")
        }

        // 依四角標記寬度佔矩陣寬度的比例，推測最可能的模式順序（仍保底嘗試全部三種模式）
        val rankedModes = rankCandidateModes(m0, m1, m2, m3)

        var lastError: Throwable? = null
        for (mode in rankedModes) {
            try {
                val outcome = tryDecodeForMode(image, mode, m0, m1, m2, m3, tStart)
                if (outcome != null) return outcome
            } catch (e: Throwable) {
                lastError = e
            }
        }

        val reason = lastError?.message ?: "無法通過標頭或 Reed-Solomon 驗證"
        throw KotpOpticalDecodeException("點陣解碼失敗：$reason")
    }

    private fun rankCandidateModes(
        m0: DetectedMarker,
        m1: DetectedMarker,
        m2: DetectedMarker,
        m3: DetectedMarker
    ): List<CellMode> {
        val topSpan = hypot(m1.corners[1].x - m0.corners[0].x, m1.corners[1].y - m0.corners[0].y).coerceAtLeast(1.0)
        val botSpan = hypot(m2.corners[2].x - m3.corners[3].x, m2.corners[2].y - m3.corners[3].y).coerceAtLeast(1.0)
        val markerWidths = listOf(
            hypot(m0.corners[1].x - m0.corners[0].x, m0.corners[1].y - m0.corners[0].y),
            hypot(m1.corners[1].x - m1.corners[0].x, m1.corners[1].y - m1.corners[0].y),
            hypot(m2.corners[2].x - m2.corners[3].x, m2.corners[2].y - m2.corners[3].y),
            hypot(m3.corners[2].x - m3.corners[3].x, m3.corners[2].y - m3.corners[3].y)
        )
        val observedRatio = markerWidths.average() / ((topSpan + botSpan) * 0.5)
        // 每個標記固定 12 格：Mode 0 -> 12/200=0.060，Mode 1 -> 12/250=0.048，Mode 2 -> 12/333=0.036
        return CellMode.entries.sortedBy { abs(observedRatio - (12.0 / it.cols)) }
    }

    /**
     * 鏡頭徑向畸變模型：相對於影像中心 (cx, cy)，以半對角線 R 正規化，
     * 畸變座標 (x_d, y_d) 經反向補償近似回到無畸變座標 (x_u, y_u)，再由 H_global 映射。
     */
    private class RadialDistortionModel(
        val cx: Double,
        val cy: Double,
        val normR: Double,
        val k1: Double
    ) {
        /**
         * 將未畸變影像座標 (ux, uy) 套用徑向畸變 k1 映射到實際照片座標 (dx, dy)。
         */
        fun distort(ux: Double, uy: Double): Point2D {
            if (abs(k1) < 1e-6) return Point2D(ux, uy)
            val rx = (ux - cx) / normR
            val ry = (uy - cy) / normR
            val r2 = rx * rx + ry * ry
            val factor = 1.0 + k1 * r2
            return Point2D(cx + (ux - cx) * factor, cy + (uy - cy) * factor)
        }

        /**
         * 將實際照片座標 (dx, dy) 以牛頓迭代反算未畸變座標 (ux, uy)。
         */
        fun undistort(dx: Double, dy: Double): Point2D {
            if (abs(k1) < 1e-6) return Point2D(dx, dy)
            val rxD = (dx - cx) / normR
            val ryD = (dy - cy) / normR
            val rd = hypot(rxD, ryD)
            if (rd < 1e-9) return Point2D(dx, dy)
            var r = rd
            for (iter in 0 until 6) {
                val f = r * (1.0 + k1 * r * r) - rd
                val df = 1.0 + 3.0 * k1 * r * r
                if (abs(df) < 1e-9) break
                r -= f / df
            }
            val scale = r / rd
            return Point2D(cx + (dx - cx) * scale, cy + (dy - cy) * scale)
        }
    }

    private fun tryDecodeForMode(
        image: GrayImage,
        mode: CellMode,
        m0: DetectedMarker,
        m1: DetectedMarker,
        m2: DetectedMarker,
        m3: DetectedMarker,
        tStart: Long
    ): OpticalDecodeOutcome? {
        val cols = mode.cols.toDouble()
        val rows = mode.rows.toDouble()
        val gridOuterCorners = listOf(
            Point2D(0.0, 0.0),
            Point2D(cols, 0.0),
            Point2D(cols, rows),
            Point2D(0.0, rows)
        )
        val rawOuterCorners = listOf(
            m0.corners[0],
            m1.corners[1],
            m2.corners[2],
            m3.corners[3]
        )

        val cx = image.width * 0.5
        val cy = image.height * 0.5
        val normR = hypot(cx, cy)

        // 1. 快速掃描最佳徑向畸變係數 k1（克服 T3 / T7 之 k1 = -0.15 廣角桶狀畸變）
        // 在每個候選 k1 的預測錨點周圍做 ±6 px 小範圍峰值搜尋，避免 1-2 px 誤差落入回字反相谷底
        fun scoreK1(k1: Double): Double {
            val radial = RadialDistortionModel(cx, cy, normR, k1)
            val undistortedCorners = rawOuterCorners.map { radial.undistort(it.x, it.y) }
            val hGridToUndist = Homography.fromFourPoints(gridOuterCorners, undistortedCorners) ?: return -1.0

            var totalNcc = 0.0
            var count = 0
            for (ri in mode.anchorRows.indices) {
                val ar = mode.anchorRows[ri]
                for (ci in mode.anchorCols.indices) {
                    // 均勻抽樣加速（全量若 <= 20 則全測，Mode 2 抽樣一半）
                    if (mode == CellMode.EXTREME && (ri + ci) % 2 != 0) continue
                    val ac = mode.anchorCols[ci]
                    val predImg = radial.distort(hGridToUndist.map(ac + 0.5, ar + 0.5))
                    val pxPerCell = estimateCellScale(radial, hGridToUndist, ac + 0.5, ar + 0.5)
                    var localBest = -1.0
                    var dy = -6
                    while (dy <= 6) {
                        var dx = -6
                        while (dx <= 6) {
                            val v = evaluateAnchorNcc(image, predImg.x + dx, predImg.y + dy, pxPerCell)
                            if (v > localBest) localBest = v
                            dx += 2
                        }
                        dy += 2
                    }
                    totalNcc += localBest
                    count++
                }
            }
            return if (count > 0) totalNcc / count else -1.0
        }

        val k1Candidates = doubleArrayOf(0.0, -0.03, -0.06, -0.09, -0.12, -0.15, -0.18, -0.21, 0.03)
        var bestK1 = 0.0
        var bestScore = Double.NEGATIVE_INFINITY
        for (k1 in k1Candidates) {
            val s = scoreK1(k1)
            if (s > bestScore) {
                bestScore = s
                bestK1 = k1
            }
        }
        // 在最佳 k1 附近做精細微調（±0.015，步長 0.005）
        val coarseBest = bestK1
        for (dk in doubleArrayOf(-0.015, -0.010, -0.005, 0.005, 0.010, 0.015)) {
            val k1 = coarseBest + dk
            val s = scoreK1(k1)
            if (s > bestScore) {
                bestScore = s
                bestK1 = k1
            }
        }

        val radial = RadialDistortionModel(cx, cy, normR, bestK1)
        val undistortedCorners = rawOuterCorners.map { radial.undistort(it.x, it.y) }
        val hGridToUndist = Homography.fromFourPoints(gridOuterCorners, undistortedCorners) ?: return null

        // 2. 精準定位所有內部 5×5 回字錨點中心（在預測位置周圍做模板匹配 + 亞像素拋物線精修）
        // 並將偵測結果反畸變至無畸變空間，於無畸變空間建構分區單應性以徹底消除曲率弓形誤差
        val nColsA = mode.anchorCols.size
        val nRowsA = mode.anchorRows.size
        val detectedUndistAnchors = Array(nRowsA) { arrayOfNulls<Point2D>(nColsA) }
        val anchorResUndistX = Array(nRowsA) { DoubleArray(nColsA) }
        val anchorResUndistY = Array(nRowsA) { DoubleArray(nColsA) }
        var detectedCount = 0

        for (ri in 0 until nRowsA) {
            val ar = mode.anchorRows[ri]
            for (ci in 0 until nColsA) {
                val ac = mode.anchorCols[ci]
                val predUndist = hGridToUndist.map(ac + 0.5, ar + 0.5)
                val predImg = radial.distort(predUndist)
                val pxPerCell = estimateCellScale(radial, hGridToUndist, ac + 0.5, ar + 0.5)
                val searchRadiusPx = max(10, (pxPerCell * 3.5).toInt()).coerceAtMost(26)

                val refinedImg = searchAnchorPeak(image, predImg.x, predImg.y, pxPerCell, searchRadiusPx)
                if (refinedImg != null) {
                    val refinedUndist = radial.undistort(refinedImg.x, refinedImg.y)
                    detectedUndistAnchors[ri][ci] = refinedUndist
                    anchorResUndistX[ri][ci] = refinedUndist.x - predUndist.x
                    anchorResUndistY[ri][ci] = refinedUndist.y - predUndist.y
                    detectedCount++
                }
            }
        }

        // 3. 於無畸變空間建立規則控制網格（四角 + 邊界點 + 內部錨點）
        val gridCols = IntArray(nColsA + 2).apply {
            this[0] = 0
            for (i in 0 until nColsA) this[i + 1] = mode.anchorCols[i]
            this[nColsA + 1] = mode.cols
        }
        val gridRows = IntArray(nRowsA + 2).apply {
            this[0] = 0
            for (i in 0 until nRowsA) this[i + 1] = mode.anchorRows[i]
            this[nRowsA + 1] = mode.rows
        }

        val gridColCoord = DoubleArray(gridCols.size) { idx ->
            when (idx) {
                0 -> 0.0
                gridCols.lastIndex -> cols
                else -> gridCols[idx] + 0.5
            }
        }
        val gridRowCoord = DoubleArray(gridRows.size) { idx ->
            when (idx) {
                0 -> 0.0
                gridRows.lastIndex -> rows
                else -> gridRows[idx] + 0.5
            }
        }

        val undistControlPoints = Array(gridRows.size) { gy ->
            Array(gridCols.size) { gx ->
                when {
                    gy == 0 && gx == 0 -> undistortedCorners[0]
                    gy == 0 && gx == gridCols.lastIndex -> undistortedCorners[1]
                    gy == gridRows.lastIndex && gx == gridCols.lastIndex -> undistortedCorners[2]
                    gy == gridRows.lastIndex && gx == 0 -> undistortedCorners[3]
                    gy in 1..nRowsA && gx in 1..nColsA -> {
                        detectedUndistAnchors[gy - 1][gx - 1]
                            ?: interpolateUndistFallback(
                                hGridToUndist, gridColCoord[gx], gridRowCoord[gy],
                                detectedUndistAnchors, anchorResUndistX, anchorResUndistY, gy - 1, gx - 1
                            )
                    }
                    else -> {
                        val pred = hGridToUndist.map(gridColCoord[gx], gridRowCoord[gy])
                        val nearR = (gy - 1).coerceIn(0, nRowsA - 1)
                        val nearC = (gx - 1).coerceIn(0, nColsA - 1)
                        if (detectedUndistAnchors[nearR][nearC] != null) {
                            Point2D(
                                pred.x + anchorResUndistX[nearR][nearC] * 0.65,
                                pred.y + anchorResUndistY[nearR][nearC] * 0.65
                            )
                        } else {
                            pred
                        }
                    }
                }
            }
        }

        // 4. 分區單應性取樣：先在無畸變空間由 localH 映射，再經 radial.distort 單次雙線性採樣原圖
        val cellIntensities = DoubleArray(mode.rows * mode.cols)
        for (by in 0 until gridRows.size - 1) {
            val rStart = gridRows[by]
            val rEnd = gridRows[by + 1]
            val gR0 = gridRowCoord[by]
            val gR1 = gridRowCoord[by + 1]

            for (bx in 0 until gridCols.size - 1) {
                val cStart = gridCols[bx]
                val cEnd = gridCols[bx + 1]
                val gC0 = gridColCoord[bx]
                val gC1 = gridColCoord[bx + 1]

                val srcBlock = listOf(
                    Point2D(gC0, gR0),
                    Point2D(gC1, gR0),
                    Point2D(gC1, gR1),
                    Point2D(gC0, gR1)
                )
                val dstBlock = listOf(
                    undistControlPoints[by][bx],
                    undistControlPoints[by][bx + 1],
                    undistControlPoints[by + 1][bx + 1],
                    undistControlPoints[by + 1][bx]
                )
                val localH = Homography.fromFourPoints(srcBlock, dstBlock) ?: continue

                for (r in rStart until rEnd) {
                    val rowOff = r * mode.cols
                    val gcY = r + 0.5
                    for (c in cStart until cEnd) {
                        val gcX = c + 0.5
                        var sum = 0.0
                        for (oy in -1..1) {
                            val sy = gcY + oy * 0.18
                            for (ox in -1..1) {
                                val undistPt = localH.map(gcX + ox * 0.18, sy)
                                val imgPt = radial.distort(undistPt)
                                sum += image.sampleBilinear(imgPt.x, imgPt.y)
                            }
                        }
                        cellIntensities[rowOff + c] = sum / 9.0
                    }
                }
            }
        }

        // 5. 局部自適應二值化（利用 Xorshift32 遮罩後局部黑白各半的特性）+ RS 解碼
        // 若標準視窗失敗，自動嘗試數組微調門檻以提升極端失真（T7）通過率
        val reserved = mode.buildReservedMask()
        val thresholdConfigs = listOf(
            Pair(9, 0.0),   // 19×19 格局部平均
            Pair(6, 0.0),   // 13×13 格局部平均（應對劇烈光線漸層）
            Pair(12, 0.0),  // 25×25 格局部平均（應對大面積光斑邊緣）
            Pair(9, -3.0),  // 偏暗門檻微調
            Pair(9, 3.0)    // 偏亮門檻微調
        )

        val (cellSumIntegral, cellCountIntegral) = buildMaskedIntegral(cellIntensities, reserved, mode.cols, mode.rows)
        var lastException: Throwable? = null

        for ((radius, bias) in thresholdConfigs) {
            val pageBytes = extractPageBytes(
                mode = mode,
                cellIntensities = cellIntensities,
                cellSumIntegral = cellSumIntegral,
                cellCountIntegral = cellCountIntegral,
                reserved = reserved,
                windowRadius = radius,
                bias = bias
            )
            try {
                val decoded = KotpProtocol.decodePage(pageBytes)
                if (decoded.header.cellMode == mode) {
                    return OpticalDecodeOutcome(
                        decodedPage = decoded,
                        detectedAnchors = detectedCount,
                        totalAnchors = nColsA * nRowsA,
                        estimatedK1 = bestK1,
                        elapsedMs = System.currentTimeMillis() - tStart
                    )
                }
            } catch (e: Throwable) {
                lastException = e
            }
        }

        if (lastException != null) throw lastException
        return null
    }

    private fun RadialDistortionModel.distort(p: Point2D): Point2D = distort(p.x, p.y)

    private fun estimateCellScale(
        radial: RadialDistortionModel,
        h: Homography,
        gx: Double,
        gy: Double
    ): Double {
        val p0 = radial.distort(h.map(gx, gy))
        val px = radial.distort(h.map(gx + 1.0, gy))
        val py = radial.distort(h.map(gx, gy + 1.0))
        return 0.5 * (hypot(px.x - p0.x, px.y - p0.y) + hypot(py.x - p0.x, py.y - p0.y))
    }

    private fun evaluateAnchorNcc(
        image: GrayImage,
        cx: Double,
        cy: Double,
        pxPerCell: Double
    ): Double {
        val samples = DoubleArray(49)
        var sum = 0.0
        var idx = 0
        for (dr in -3..3) {
            val sy = cy + dr * pxPerCell
            for (dc in -3..3) {
                val sx = cx + dc * pxPerCell
                val v = image.sampleBilinear(sx, sy)
                samples[idx++] = v
                sum += v
            }
        }
        val mean = sum / 49.0
        var num = 0.0
        var denImg = 0.0
        for (i in 0 until 49) {
            val di = samples[i] - mean
            val dt = anchorTemplate7x7[i] - anchorTemplateMean
            num += di * dt
            denImg += di * di
        }
        val denom = sqrt(denImg) * anchorTemplateNorm
        if (denom < 1e-6) return -1.0
        return num / denom
    }

    /**
     * 在預測中心周圍搜尋 7×7 回字錨點之 NCC 最大值，並進行亞像素二次擬合精修。
     * 若相關係數過低（例如被強反光白斑覆蓋），回傳 null 以改採鄰域內插。
     */
    private fun searchAnchorPeak(
        image: GrayImage,
        predX: Double,
        predY: Double,
        pxPerCell: Double,
        radiusPx: Int
    ): Point2D? {
        var bestX = predX
        var bestY = predY
        var bestNcc = -1.0

        // 粗搜（步長 2 px）
        val coarseStep = if (radiusPx >= 10) 2 else 1
        var dy = -radiusPx
        while (dy <= radiusPx) {
            var dx = -radiusPx
            while (dx <= radiusPx) {
                val ncc = evaluateAnchorNcc(image, predX + dx, predY + dy, pxPerCell)
                if (ncc > bestNcc) {
                    bestNcc = ncc
                    bestX = predX + dx
                    bestY = predY + dy
                }
                dx += coarseStep
            }
            dy += coarseStep
        }

        // 細搜（步長 1 px，周圍 ±2 px）
        val cx0 = bestX
        val cy0 = bestY
        for (fy in -2..2) {
            for (fx in -2..2) {
                val ncc = evaluateAnchorNcc(image, cx0 + fx, cy0 + fy, pxPerCell)
                if (ncc > bestNcc) {
                    bestNcc = ncc
                    bestX = cx0 + fx
                    bestY = cy0 + fy
                }
            }
        }

        // 若錨點被強反光遮蔽導致相關係數低於門檻，剔除此錨點改由周邊平滑內插
        if (bestNcc < 0.48) return null

        // 亞像素拋物線精修（步長 0.5 px）
        val left = evaluateAnchorNcc(image, bestX - 0.5, bestY, pxPerCell)
        val right = evaluateAnchorNcc(image, bestX + 0.5, bestY, pxPerCell)
        val up = evaluateAnchorNcc(image, bestX, bestY - 0.5, pxPerCell)
        val down = evaluateAnchorNcc(image, bestX, bestY + 0.5, pxPerCell)

        val denomX = left - 2.0 * bestNcc + right
        val denomY = up - 2.0 * bestNcc + down
        val subX = if (abs(denomX) > 1e-6) (0.25 * (left - right) / denomX).coerceIn(-0.5, 0.5) else 0.0
        val subY = if (abs(denomY) > 1e-6) (0.25 * (up - down) / denomY).coerceIn(-0.5, 0.5) else 0.0

        return Point2D(bestX + subX, bestY + subY)
    }

    private fun interpolateUndistFallback(
        h: Homography,
        gx: Double,
        gy: Double,
        detected: Array<Array<Point2D?>>,
        resX: Array<DoubleArray>,
        resY: Array<DoubleArray>,
        ri: Int,
        ci: Int
    ): Point2D {
        val pred = h.map(gx, gy)
        var sumW = 0.0
        var sumDx = 0.0
        var sumDy = 0.0
        for (r in detected.indices) {
            for (c in detected[r].indices) {
                if (detected[r][c] != null) {
                    val dist2 = ((r - ri) * (r - ri) + (c - ci) * (c - ci)).toDouble()
                    val w = 1.0 / (dist2 + 0.5)
                    sumW += w
                    sumDx += w * resX[r][c]
                    sumDy += w * resY[r][c]
                }
            }
        }
        return if (sumW > 0.0) {
            Point2D(pred.x + sumDx / sumW, pred.y + sumDy / sumW)
        } else {
            pred
        }
    }

    private fun buildMaskedIntegral(
        vals: DoubleArray,
        reserved: BooleanArray,
        cols: Int,
        rows: Int
    ): Pair<DoubleArray, IntArray> {
        val sumInt = DoubleArray((cols + 1) * (rows + 1))
        val cntInt = IntArray((cols + 1) * (rows + 1))
        for (r in 0 until rows) {
            var rowSum = 0.0
            var rowCnt = 0
            val srcOff = r * cols
            val curOff = (r + 1) * (cols + 1)
            val prevOff = r * (cols + 1)
            for (c in 0 until cols) {
                if (!reserved[srcOff + c]) {
                    rowSum += vals[srcOff + c]
                    rowCnt++
                }
                sumInt[curOff + c + 1] = sumInt[prevOff + c + 1] + rowSum
                cntInt[curOff + c + 1] = cntInt[prevOff + c + 1] + rowCnt
            }
        }
        return sumInt to cntInt
    }

    private fun extractPageBytes(
        mode: CellMode,
        cellIntensities: DoubleArray,
        cellSumIntegral: DoubleArray,
        cellCountIntegral: IntArray,
        reserved: BooleanArray,
        windowRadius: Int,
        bias: Double
    ): ByteArray {
        val cols = mode.cols
        val rows = mode.rows
        val pageBytes = ByteArray(mode.availableBytes)
        val totalBits = pageBytes.size * 8
        val maskGen = Xorshift32Mask()

        var bitIndex = 0
        var currentByte = 0

        for (r in 0 until rows) {
            val r0 = max(0, r - windowRadius)
            val r1 = min(rows - 1, r + windowRadius)
            val iR0 = r0 * (cols + 1)
            val iR1 = (r1 + 1) * (cols + 1)
            val rowOff = r * cols

            for (c in 0 until cols) {
                if (reserved[rowOff + c]) continue
                if (bitIndex >= totalBits) return pageBytes

                val c0 = max(0, c - windowRadius)
                val c1 = min(cols - 1, c + windowRadius)
                val localSum = cellSumIntegral[iR1 + c1 + 1] - cellSumIntegral[iR0 + c1 + 1] -
                    cellSumIntegral[iR1 + c0] + cellSumIntegral[iR0 + c0]
                val localCnt = cellCountIntegral[iR1 + c1 + 1] - cellCountIntegral[iR0 + c1 + 1] -
                    cellCountIntegral[iR1 + c0] + cellCountIntegral[iR0 + c0]
                val thresh = (if (localCnt > 0) localSum / localCnt else 128.0) + bias

                // 位元 1 = 黑（暗），位元 0 = 白（亮）
                val renderedBit = if (cellIntensities[rowOff + c] < thresh) 1 else 0
                val dataBit = renderedBit xor maskGen.nextBit()

                currentByte = (currentByte shl 1) or dataBit
                bitIndex++
                if ((bitIndex and 7) == 0) {
                    pageBytes[(bitIndex ushr 3) - 1] = currentByte.toByte()
                    currentByte = 0
                }
            }
        }
        return pageBytes
    }
}

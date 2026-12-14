package com.example.kotp.vision

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class DetectedMarker(
    val id: Int,
    /**
     * 依標記正向（0°）排序之四個外角點：[TL, TR, BR, BL]。
     */
    val corners: List<Point2D>,
    val hammingDistance: Int
)

/**
 * 純 Kotlin ArUco DICT_4X4_50 四角定位標記偵測器（ID 0, 1, 2, 3）：
 * 1. 積分圖局部自適應二值化（抗光線漸層與局部反光）
 * 2. 連通暗區輪廓擷取與四邊形角點擬合
 * 3. 原解析度 6×6 區塊採樣 + Otsu 局部門檻 + 4 方向旋轉比對（容錯 Hamming <= 1）
 * 4. 梯度線擬合亞像素角點精修
 */
object ArucoCornerDetector {

    fun detectCornerMarkers(image: GrayImage): Map<Int, DetectedMarker> {
        val longEdge = max(image.width, image.height)
        val downFactor = when {
            longEdge >= 2800 -> 3
            longEdge >= 1700 -> 2
            else -> 1
        }
        val workImg = if (downFactor > 1) image.downscale(downFactor) else image

        // 多組自適應視窗與偏置參數，兼顧清晰原圖、強烈漸層與失焦影像
        val minSide = min(workImg.width, workImg.height)
        val configs = listOf(
            Pair(max(41, (minSide / 18) or 1), 8),
            Pair(max(65, (minSide / 12) or 1), 6),
            Pair(max(25, (minSide / 30) or 1), 4),
            Pair(max(85, (minSide / 9) or 1), 12)
        )

        val found = HashMap<Int, DetectedMarker>()
        for ((winSize, bias) in configs) {
            val candidates = detectWithParams(image, workImg, downFactor, winSize, bias)
            for ((id, marker) in candidates) {
                val existing = found[id]
                if (existing == null || marker.hammingDistance < existing.hammingDistance) {
                    found[id] = marker
                }
            }
            if (found.size == 4) break
        }
        return found
    }

    private fun detectWithParams(
        fullImg: GrayImage,
        workImg: GrayImage,
        scale: Int,
        windowSize: Int,
        bias: Int
    ): Map<Int, DetectedMarker> {
        val w = workImg.width
        val h = workImg.height

        // 1. 2D 積分圖（size (w+1)*(h+1)）
        val integral = LongArray((w + 1) * (h + 1))
        val pixels = workImg.pixels
        for (y in 0 until h) {
            var rowSum = 0L
            val srcOff = y * w
            val curOff = (y + 1) * (w + 1)
            val prevOff = y * (w + 1)
            for (x in 0 until w) {
                rowSum += pixels[srcOff + x].toInt() and 0xFF
                integral[curOff + x + 1] = integral[prevOff + x + 1] + rowSum
            }
        }

        // 2. 局部自適應二值化（1 = 黑 / 前景，0 = 白 / 背景）
        val half = windowSize / 2
        val binary = ByteArray(w * h)
        for (y in 0 until h) {
            val y0 = max(0, y - half)
            val y1 = min(h - 1, y + half)
            val r0 = y0 * (w + 1)
            val r1 = (y1 + 1) * (w + 1)
            val dy = y1 - y0 + 1
            val rowOff = y * w
            for (x in 0 until w) {
                val x0 = max(0, x - half)
                val x1 = min(w - 1, x + half)
                val area = (x1 - x0 + 1) * dy
                val sum = integral[r1 + x1 + 1] - integral[r0 + x1 + 1] - integral[r1 + x0] + integral[r0 + x0]
                val mean = sum / area
                val px = pixels[rowOff + x].toInt() and 0xFF
                val thresh = mean - bias
                if (px < thresh || (px <= 24 && mean <= 48)) {
                    binary[rowOff + x] = 1
                }
            }
        }

        // 3. 8-連通暗區元件搜尋（ArUco 標記外框因靜區隔離，恆為獨立暗區連通元件）
        val visited = ByteArray(w * h)
        val queue = IntArray(w * h)
        val minDim = max(14, min(w, h) / 48)
        val maxDim = (min(w, h) * 0.35).toInt()
        val found = HashMap<Int, DetectedMarker>()

        val boundaryX = IntArray(4096)
        val boundaryY = IntArray(4096)

        for (sy in 1 until h - 1) {
            val rowOff = sy * w
            for (sx in 1 until w - 1) {
                val startIdx = rowOff + sx
                if (binary[startIdx].toInt() == 0 || visited[startIdx].toInt() != 0) continue

                var qHead = 0
                var qTail = 0
                queue[qTail++] = startIdx
                visited[startIdx] = 1

                var minX = sx; var maxX = sx
                var minY = sy; var maxY = sy
                var count = 0
                var bCount = 0

                while (qHead < qTail) {
                    val idx = queue[qHead++]
                    val cx = idx % w
                    val cy = idx / w
                    count++
                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy

                    var isBoundary = false
                    for (ny in max(0, cy - 1)..min(h - 1, cy + 1)) {
                        val nRow = ny * w
                        for (nx in max(0, cx - 1)..min(w - 1, cx + 1)) {
                            val nIdx = nRow + nx
                            if (binary[nIdx].toInt() == 0) {
                                isBoundary = true
                            } else if (visited[nIdx].toInt() == 0) {
                                visited[nIdx] = 1
                                queue[qTail++] = nIdx
                            }
                        }
                    }
                    if (isBoundary && bCount < boundaryX.size) {
                        boundaryX[bCount] = cx
                        boundaryY[bCount] = cy
                        bCount++
                    }
                }

                val bw = maxX - minX + 1
                val bh = maxY - minY + 1
                if (bw < minDim || bh < minDim || bw > maxDim || bh > maxDim) continue
                val aspect = bw.toDouble() / bh.toDouble()
                if (aspect < 0.45 || aspect > 2.2) continue
                val fillRatio = count.toDouble() / (bw * bh).toDouble()
                if (fillRatio < 0.22 || fillRatio > 0.96) continue
                if (bCount < 16) continue

                // 4. 由邊界點擬合凸四邊形四角
                val quad = fitQuadFromBoundary(boundaryX, boundaryY, bCount) ?: continue
                val scaledQuad = quad.map { Point2D((it.x + 0.5) * scale, (it.y + 0.5) * scale) }

                // 檢查四邊形合理性（邊長比例與面積）
                if (!isPlausibleQuad(scaledQuad)) continue

                // 5. 於原圖取樣 6×6 邏輯格並比對 DICT_4X4_50
                val matched = decodeQuadMarker(fullImg, scaledQuad) ?: continue
                val refinedCorners = refineQuadEdges(fullImg, matched.corners)
                val finalMarker = matched.copy(corners = refinedCorners)

                val prev = found[finalMarker.id]
                if (prev == null || finalMarker.hammingDistance < prev.hammingDistance) {
                    found[finalMarker.id] = finalMarker
                }
            }
        }
        return found
    }

    /**
     * 從連通暗區的邊界點集快速找出 4 個極值角點，並以邊線交點精準化（支援任意旋轉與透視傾斜）。
     */
    private fun fitQuadFromBoundary(bx: IntArray, by: IntArray, n: Int): List<Point2D>? {
        var meanX = 0.0
        var meanY = 0.0
        for (i in 0 until n) {
            meanX += bx[i]
            meanY += by[i]
        }
        meanX /= n
        meanY /= n

        // 角點 0：距離質心最遠的點
        var idx0 = 0
        var maxD0 = -1.0
        for (i in 0 until n) {
            val dx = bx[i] - meanX
            val dy = by[i] - meanY
            val d = dx * dx + dy * dy
            if (d > maxD0) {
                maxD0 = d
                idx0 = i
            }
        }
        val p0 = Point2D(bx[idx0].toDouble(), by[idx0].toDouble())

        // 角點 2：距離 p0 最遠的點（對角頂點）
        var idx2 = 0
        var maxD2 = -1.0
        for (i in 0 until n) {
            val dx = bx[i] - p0.x
            val dy = by[i] - p0.y
            val d = dx * dx + dy * dy
            if (d > maxD2) {
                maxD2 = d
                idx2 = i
            }
        }
        val p2 = Point2D(bx[idx2].toDouble(), by[idx2].toDouble())

        // 角點 1 與 3：分別位於對角線 (p0 -> p2) 左右兩側距離最遠的點
        val vx = p2.x - p0.x
        val vy = p2.y - p0.y
        var idx1 = -1; var maxPos = 0.0
        var idx3 = -1; var maxNeg = 0.0
        for (i in 0 until n) {
            val cross = vx * (by[i] - p0.y) - vy * (bx[i] - p0.x)
            if (cross > maxPos) {
                maxPos = cross
                idx1 = i
            } else if (cross < maxNeg) {
                maxNeg = cross
                idx3 = i
            }
        }
        if (idx1 < 0 || idx3 < 0) return null

        val p1 = Point2D(bx[idx1].toDouble(), by[idx1].toDouble())
        val p3 = Point2D(bx[idx3].toDouble(), by[idx3].toDouble())

        // 確保順時針排序（影像座標 y 向下，順時針時 (p1-p0)x(p2-p0) > 0）
        val ordered = listOf(p0, p1, p2, p3)
        val area2 = (ordered[1].x - ordered[0].x) * (ordered[2].y - ordered[0].y) -
            (ordered[1].y - ordered[0].y) * (ordered[2].x - ordered[0].x)
        return if (area2 > 0) ordered else listOf(p0, p3, p2, p1)
    }

    private fun isPlausibleQuad(q: List<Point2D>): Boolean {
        val e0 = hypot(q[1].x - q[0].x, q[1].y - q[0].y)
        val e1 = hypot(q[2].x - q[1].x, q[2].y - q[1].y)
        val e2 = hypot(q[3].x - q[2].x, q[3].y - q[2].y)
        val e3 = hypot(q[0].x - q[3].x, q[0].y - q[3].y)
        val minE = min(min(e0, e1), min(e2, e3))
        val maxE = max(max(e0, e1), max(e2, e3))
        if (minE < 14.0 || maxE / minE > 2.2) return false
        return true
    }

    /**
     * 驗證四邊形內是否為合法的 DICT_4X4_50 標記（ID 0..3）並將角點對齊至正向 [TL, TR, BR, BL]。
     */
    private fun decodeQuadMarker(img: GrayImage, quad: List<Point2D>): DetectedMarker? {
        val canonical = listOf(
            Point2D(0.0, 0.0),
            Point2D(6.0, 0.0),
            Point2D(6.0, 6.0),
            Point2D(0.0, 6.0)
        )
        val h = Homography.fromFourPoints(canonical, quad) ?: return null

        val cells = DoubleArray(36)
        var minVal = 255.0
        var maxVal = 0.0
        for (r in 0 until 6) {
            for (c in 0 until 6) {
                var sum = 0.0
                for (sy in -1..1) {
                    for (sx in -1..1) {
                        val pt = h.map(c + 0.5 + sx * 0.18, r + 0.5 + sy * 0.18)
                        sum += img.sampleBilinear(pt.x, pt.y)
                    }
                }
                val v = sum / 9.0
                cells[r * 6 + c] = v
                if (v < minVal) minVal = v
                if (v > maxVal) maxVal = v
            }
        }
        // 對比度過低直接淘汰（即使是 T4 40% 對比度，黑白差仍有 ~80 灰階）
        if (maxVal - minVal < 20.0) return null

        // 在 36 格上以 Otsu 門檻決定二值分界（對亮度漸層完全不變）
        val thresh = computeOtsuThreshold(cells)

        // 確認外框 20 格為黑（容許最多 2 格雜訊）
        var badBorder = 0
        for (r in 0 until 6) {
            for (c in 0 until 6) {
                if (r == 0 || r == 5 || c == 0 || c == 5) {
                    if (cells[r * 6 + c] >= thresh) badBorder++
                }
            }
        }
        if (badBorder > 2) return null

        // 取出內部 4×4 位元（1 = 白，0 = 黑）
        var code16 = 0
        for (ir in 0 until 4) {
            for (ic in 0 until 4) {
                val v = cells[(ir + 1) * 6 + (ic + 1)]
                val bit = if (v >= thresh) 1 else 0
                code16 = (code16 shl 1) or bit
            }
        }

        val match = ArucoDict4x4.match(code16, maxDistance = 1) ?: return null

        // 依 match.rotation 將 quad 角點對齊到正向 [TL, TR, BR, BL]
        // 若觀察到的標記為正向順時針旋轉 rot 次，代表正向的 TL (0,0) 落於 quad[rot]
        val aligned = List(4) { i -> quad[(i + match.rotation) % 4] }
        return DetectedMarker(id = match.id, corners = aligned, hammingDistance = match.hammingDistance)
    }

    /**
     * 針對四條外邊做梯度線擬合並求交點，取得亞像素級精準外角點。
     */
    private fun refineQuadEdges(img: GrayImage, corners: List<Point2D>): List<Point2D> {
        val lines = Array(4) { e ->
            val a = corners[e]
            val b = corners[(e + 1) % 4]
            fitEdgeLine(img, a, b)
        }
        val refined = ArrayList<Point2D>(4)
        for (i in 0 until 4) {
            val lPrev = lines[(i + 3) % 4]
            val lCurr = lines[i]
            val inter = intersectLines(lPrev, lCurr)
            if (inter != null && hypot(inter.x - corners[i].x, inter.y - corners[i].y) < 6.0) {
                refined.add(inter)
            } else {
                refined.add(corners[i])
            }
        }
        return refined
    }

    // 直線表示為 ax + by + c = 0 (a^2 + b^2 = 1)
    private data class Line2D(val a: Double, val b: Double, val c: Double)

    private fun fitEdgeLine(img: GrayImage, p0: Point2D, p1: Point2D): Line2D {
        val dx = p1.x - p0.x
        val dy = p1.y - p0.y
        val len = hypot(dx, dy).coerceAtLeast(1.0)
        // 外法線（順時針邊的左側為外部白靜區，右側為內部黑邊框）
        val nx = dy / len
        val ny = -dx / len

        val sampleXs = ArrayList<Double>()
        val sampleYs = ArrayList<Double>()
        val numSamples = 14

        for (i in 2..numSamples - 2) {
            val t = i.toDouble() / numSamples
            val bx = p0.x + dx * t
            val by = p0.y + dy * t

            // 沿法線方向 -4.0..+4.0 px 搜尋由白(外)到黑(內)的最大負梯度位置
            var bestOff = 0.0
            var bestGrad = -1.0
            val steps = 16 // step 0.5 px
            for (s in -steps / 2..steps / 2) {
                val off = s * 0.5
                val vOut = img.sampleBilinear(bx + nx * (off + 0.75), by + ny * (off + 0.75))
                val vIn = img.sampleBilinear(bx + nx * (off - 0.75), by + ny * (off - 0.75))
                val grad = vOut - vIn // 外部亮減內部暗 > 0
                if (grad > bestGrad) {
                    bestGrad = grad
                    bestOff = off
                }
            }
            if (bestGrad > 12.0) {
                sampleXs.add(bx + nx * bestOff)
                sampleYs.add(by + ny * bestOff)
            }
        }

        if (sampleXs.size < 4) {
            // 退回原始兩點直線
            val a = -dy / len
            val b = dx / len
            val c = -(a * p0.x + b * p0.y)
            return Line2D(a, b, c)
        }

        // 正交距離最小二乘直線擬合（2×2 協方差最小特徵向量）
        val mx = sampleXs.average()
        val my = sampleYs.average()
        var sxx = 0.0; var syy = 0.0; var sxy = 0.0
        for (i in sampleXs.indices) {
            val ux = sampleXs[i] - mx
            val uy = sampleYs[i] - my
            sxx += ux * ux
            syy += uy * uy
            sxy += ux * uy
        }
        val diff = sxx - syy
        val disc = sqrt(diff * diff + 4.0 * sxy * sxy)
        val lambdaMin = 0.5 * (sxx + syy - disc)
        var la = sxy
        var lb = lambdaMin - sxx
        if (hypot(la, lb) < 1e-10) {
            la = lambdaMin - syy
            lb = sxy
        }
        val norm = hypot(la, lb).coerceAtLeast(1e-12)
        la /= norm
        lb /= norm
        val lc = -(la * mx + lb * my)
        return Line2D(la, lb, lc)
    }

    private fun intersectLines(l1: Line2D, l2: Line2D): Point2D? {
        val det = l1.a * l2.b - l2.a * l1.b
        if (abs(det) < 1e-9) return null
        val x = (l1.b * l2.c - l2.b * l1.c) / det
        val y = (l2.a * l1.c - l1.a * l2.c) / det
        return Point2D(x, y)
    }

    private fun computeOtsuThreshold(values: DoubleArray): Double {
        val hist = IntArray(256)
        for (v in values) {
            hist[v.toInt().coerceIn(0, 255)]++
        }
        val total = values.size.toDouble()
        var sumAll = 0.0
        for (i in 0..255) sumAll += i * hist[i]

        var sumB = 0.0
        var wB = 0.0
        var bestFirst = 128
        var bestLast = 128
        var maxVar = -1.0

        for (t in 0..255) {
            wB += hist[t]
            if (wB == 0.0) continue
            val wF = total - wB
            if (wF == 0.0) break
            sumB += t * hist[t]
            val mB = sumB / wB
            val mF = (sumAll - sumB) / wF
            val between = wB * wF * (mB - mF) * (mB - mF)
            if (between > maxVar + 1e-6) {
                maxVar = between
                bestFirst = t
                bestLast = t
            } else if (abs(between - maxVar) <= 1e-6) {
                bestLast = t
            }
        }
        return (bestFirst + bestLast) * 0.5 + 0.5
    }
}

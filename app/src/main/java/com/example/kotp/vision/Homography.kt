package com.example.kotp.vision

import kotlin.math.abs

data class Point2D(val x: Double, val y: Double)

/**
 * 3×3 平面射影單應性矩陣（Homography），支援精確 4 點 DLT 求解與反矩陣運算。
 */
class Homography(val m: DoubleArray) {
    init {
        require(m.size == 9) { "Homography requires 9 elements" }
    }

    fun map(x: Double, y: Double): Point2D {
        val w = m[6] * x + m[7] * y + m[8]
        if (abs(w) < 1e-12) return Point2D(0.0, 0.0)
        val nx = (m[0] * x + m[1] * y + m[2]) / w
        val ny = (m[3] * x + m[4] * y + m[5]) / w
        return Point2D(nx, ny)
    }

    fun map(p: Point2D): Point2D = map(p.x, p.y)

    fun invert(): Homography {
        val a = m[0]; val b = m[1]; val c = m[2]
        val d = m[3]; val e = m[4]; val f = m[5]
        val g = m[6]; val h = m[7]; val i = m[8]

        val c00 = e * i - f * h
        val c01 = -(d * i - f * g)
        val c02 = d * h - e * g
        val c10 = -(b * i - c * h)
        val c11 = a * i - c * g
        val c12 = -(a * h - b * g)
        val c20 = b * f - c * e
        val c21 = -(a * f - c * d)
        val c22 = a * e - b * d

        val det = a * c00 + b * c01 + c * c02
        require(abs(det) > 1e-12) { "Singular homography matrix" }
        val invDet = 1.0 / det
        return Homography(
            doubleArrayOf(
                c00 * invDet, c10 * invDet, c20 * invDet,
                c01 * invDet, c11 * invDet, c21 * invDet,
                c02 * invDet, c12 * invDet, c22 * invDet
            )
        )
    }

    companion object {
        /**
         * 由 4 組對應點 (src -> dst) 求解單應性矩陣（8×8 高斯消去含主元選取）。
         */
        fun fromFourPoints(src: List<Point2D>, dst: List<Point2D>): Homography? {
            if (src.size != 4 || dst.size != 4) return null
            val a = Array(8) { DoubleArray(9) }
            for (i in 0 until 4) {
                val sx = src[i].x
                val sy = src[i].y
                val dx = dst[i].x
                val dy = dst[i].y

                val r1 = 2 * i
                a[r1][0] = sx; a[r1][1] = sy; a[r1][2] = 1.0
                a[r1][3] = 0.0; a[r1][4] = 0.0; a[r1][5] = 0.0
                a[r1][6] = -dx * sx; a[r1][7] = -dx * sy; a[r1][8] = dx

                val r2 = r1 + 1
                a[r2][0] = 0.0; a[r2][1] = 0.0; a[r2][2] = 0.0
                a[r2][3] = sx; a[r2][4] = sy; a[r2][5] = 1.0
                a[r2][6] = -dy * sx; a[r2][7] = -dy * sy; a[r2][8] = dy
            }

            // 部分主元高斯-約旦消去法
            for (col in 0 until 8) {
                var pivotRow = col
                var maxVal = abs(a[col][col])
                for (row in col + 1 until 8) {
                    val v = abs(a[row][col])
                    if (v > maxVal) {
                        maxVal = v
                        pivotRow = row
                    }
                }
                if (maxVal < 1e-12) return null
                if (pivotRow != col) {
                    val tmp = a[col]
                    a[col] = a[pivotRow]
                    a[pivotRow] = tmp
                }
                val piv = a[col][col]
                for (j in col..8) a[col][j] /= piv
                for (row in 0 until 8) {
                    if (row != col) {
                        val factor = a[row][col]
                        if (abs(factor) > 1e-15) {
                            for (j in col..8) {
                                a[row][j] -= factor * a[col][j]
                            }
                        }
                    }
                }
            }

            return Homography(
                doubleArrayOf(
                    a[0][8], a[1][8], a[2][8],
                    a[3][8], a[4][8], a[5][8],
                    a[6][8], a[7][8], 1.0
                )
            )
        }
    }
}

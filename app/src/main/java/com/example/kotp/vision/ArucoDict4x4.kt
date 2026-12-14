package com.example.kotp.vision

/**
 * OpenCV 標準 ArUco 字典 DICT_4X4_50 前 4 個標記（ID 0, 1, 2, 3）定義（SPEC 3.1）。
 * 每個標記內部為 4×4 位元矩陣（1 = 白色，0 = 黑色），外圍包覆 1 格純黑邊框形成 6×6 邏輯格。
 */
object ArucoDict4x4 {

    /**
     * 4×4 內部資料位元（row-major MSB-first，bit 15 為 (row=0, col=0)，1 = 白色，0 = 黑色）。
     * ID 0: 1011 / 0101 / 0011 / 0010 (0xB532)
     * ID 1: 0100 / 0000 / 1100 / 1101 (0x40CD)
     * ID 2: 1000 / 1000 / 1010 / 1111 (0x88AF)
     * ID 3: 1100 / 0110 / 1011 / 0111 (0xC6B7)
     */
    val MARKER_CODES: IntArray = intArrayOf(
        0xB532, // ID 0 (TL)
        0x40CD, // ID 1 (TR)
        0x88AF, // ID 2 (BR)
        0xC6B7  // ID 3 (BL)
    )

    // 預先計算每個 ID 在 4 種順時針旋轉角度（0°, 90°, 180°, 270°）下的 16-bit 碼字
    private val rotatedCodes: Array<IntArray> = Array(MARKER_CODES.size) { id ->
        val rots = IntArray(4)
        var code = MARKER_CODES[id]
        for (rot in 0 until 4) {
            rots[rot] = code
            code = rotate90CW(code)
        }
        rots
    }

    /**
     * 取得標記在 6×6 邏輯格 (row, col) 是否為白色（true = 白，false = 黑）。
     */
    fun isWhiteLogicalCell(markerId: Int, row: Int, col: Int): Boolean {
        if (row == 0 || row == 5 || col == 0 || col == 5) return false // 1 格純黑外框
        val innerRow = row - 1
        val innerCol = col - 1
        val bitIdx = 15 - (innerRow * 4 + innerCol)
        return ((MARKER_CODES[markerId] ushr bitIdx) and 1) == 1
    }

    data class MatchResult(
        val id: Int,
        /**
         * 觀測到的標記相對於正向 0° 的順時針旋轉次數（0=0°, 1=90°, 2=180°, 3=270°）。
         * 若觀測四角為 [c0, c1, c2, c3]，則正向頂點為 c[(k + rotation) % 4]（或反推對齊）。
         */
        val rotation: Int,
        val hammingDistance: Int
    )

    /**
     * 比對取樣出的 16-bit 內部碼字（1 = 白，0 = 黑），容許最多 maxDistance 個位元錯誤。
     */
    fun match(observedCode16: Int, maxDistance: Int = 1): MatchResult? {
        var bestId = -1
        var bestRot = 0
        var bestDist = Int.MAX_VALUE
        var secondBest = Int.MAX_VALUE

        for (id in rotatedCodes.indices) {
            for (rot in 0 until 4) {
                val dist = Integer.bitCount((observedCode16 xor rotatedCodes[id][rot]) and 0xFFFF)
                if (dist < bestDist) {
                    secondBest = bestDist
                    bestDist = dist
                    bestId = id
                    bestRot = rot
                } else if (dist < secondBest) {
                    secondBest = dist
                }
            }
        }

        if (bestId >= 0 && bestDist <= maxDistance && bestDist < secondBest) {
            return MatchResult(id = bestId, rotation = bestRot, hammingDistance = bestDist)
        }
        return null
    }

    /**
     * 將 4×4 位元矩陣順時針旋轉 90 度：dst[c][3 - r] = src[r][c]。
     */
    fun rotate90CW(code16: Int): Int {
        var out = 0
        for (r in 0 until 4) {
            for (c in 0 until 4) {
                val srcBit = (code16 ushr (15 - (r * 4 + c))) and 1
                val dstR = c
                val dstC = 3 - r
                out = out or (srcBit shl (15 - (dstR * 4 + dstC)))
            }
        }
        return out
    }
}

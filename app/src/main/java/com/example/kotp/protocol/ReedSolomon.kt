package com.example.kotp.protocol

/**
 * KOTP v1.0 SPEC 5.1 統一參數之 Reed-Solomon 編解碼器：
 * - 有限體：GF(2^8)，本原多項式 P(x) = x^8 + x^4 + x^3 + x^2 + 1 (0x11D)
 * - 本原元：alpha = 2，First Consecutive Root (FCR) = 0
 * - 生成多項式：G(x) = prod_{i=0}^{2t-1} (x - alpha^i)
 * - 系統碼（Systematic）：原始資料在前，校驗碼（Parity）在後。
 * 支援完整碼（如 RS(255, 203)、RS(255, 191)）與縮短碼（如 RS(32, 16)）。
 */
class RsUncorrectableException(message: String) : Exception(message)

data class RsDecodeResult(
    val data: ByteArray,
    val correctedErrors: Int
)

object GaloisField256 {
    private const val PRIMITIVE_POLY = 0x11D
    val expTable = IntArray(512)
    val logTable = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            expTable[i] = x
            logTable[x] = i
            x = x shl 1
            if ((x and 0x100) != 0) {
                x = x xor PRIMITIVE_POLY
            }
        }
        for (i in 255 until 512) {
            expTable[i] = expTable[i - 255]
        }
    }

    fun add(a: Int, b: Int): Int = a xor b

    fun mul(a: Int, b: Int): Int {
        if (a == 0 || b == 0) return 0
        return expTable[logTable[a] + logTable[b]]
    }

    fun div(a: Int, b: Int): Int {
        require(b != 0) { "Division by zero in GF(2^8)" }
        if (a == 0) return 0
        var diff = logTable[a] - logTable[b]
        if (diff < 0) diff += 255
        return expTable[diff]
    }

    fun pow(base: Int, exponent: Int): Int {
        if (exponent == 0) return 1
        if (base == 0) return 0
        var e = (logTable[base] * exponent) % 255
        if (e < 0) e += 255
        return expTable[e]
    }

    fun inv(a: Int): Int {
        require(a != 0) { "Inverse of zero in GF(2^8)" }
        return expTable[255 - logTable[a]]
    }
}

class ReedSolomonCodec(
    val n: Int,
    val k: Int
) {
    val parityLen: Int = n - k
    val maxCorrectableErrors: Int = parityLen / 2

    // 生成多項式 G(x) 係數（由高次到低次：generator[0] = 1 為 x^{2t} 係數）
    private val generator: IntArray = buildGenerator(parityLen)

    init {
        require(n in 2..255) { "RS n must be in 2..255, got $n" }
        require(k in 1 until n) { "RS k must be in 1..${n - 1}, got $k" }
        require(parityLen % 2 == 0) { "RS parity length must be even, got $parityLen" }
    }

    /**
     * 系統碼編碼：回傳長度為 n 的碼字（前 k bytes 為原資料，後 parityLen bytes 為校驗碼）。
     */
    fun encode(data: ByteArray, offset: Int = 0): ByteArray {
        require(data.size - offset >= k) { "Need at least $k bytes for RS($n, $k)" }
        val remainder = IntArray(parityLen)
        for (i in 0 until k) {
            val feedback = (data[offset + i].toInt() and 0xFF) xor remainder[0]
            for (j in 0 until parityLen - 1) {
                remainder[j] = remainder[j + 1] xor GaloisField256.mul(generator[j + 1], feedback)
            }
            remainder[parityLen - 1] = GaloisField256.mul(generator[parityLen], feedback)
        }
        val out = ByteArray(n)
        System.arraycopy(data, offset, out, 0, k)
        for (j in 0 until parityLen) {
            out[k + j] = remainder[j].toByte()
        }
        return out
    }

    /**
     * 解碼長度為 n 的碼字並自動糾錯，回傳還原後的 k bytes 資料與修正錯誤數。
     */
    fun decode(received: ByteArray, offset: Int = 0): RsDecodeResult {
        require(received.size - offset >= n) { "Need at least $n bytes for RS($n, $k)" }

        // 1. 計算症狀子 S_i = R(alpha^i), i = 0 .. parityLen-1 (FCR = 0)
        val syndromes = IntArray(parityLen)
        var hasError = false
        for (i in 0 until parityLen) {
            val root = GaloisField256.expTable[i]
            var acc = 0
            for (j in 0 until n) {
                acc = GaloisField256.mul(acc, root) xor (received[offset + j].toInt() and 0xFF)
            }
            syndromes[i] = acc
            if (acc != 0) hasError = true
        }

        if (!hasError) {
            return RsDecodeResult(received.copyOfRange(offset, offset + k), 0)
        }

        // 2. Berlekamp-Massey 演算法求錯誤定位多項式 Lambda(z) = 1 + L_1 z + ... + L_v z^v
        var lambda = IntArray(parityLen + 1)
        var prevLambda = IntArray(parityLen + 1)
        lambda[0] = 1
        prevLambda[0] = 1
        var l = 0
        var m = 1
        var b = 1

        for (step in 0 until parityLen) {
            var discrepancy = syndromes[step]
            for (i in 1..l) {
                discrepancy = discrepancy xor GaloisField256.mul(lambda[i], syndromes[step - i])
            }
            if (discrepancy == 0) {
                m++
            } else {
                val temp = lambda.copyOf()
                val scale = GaloisField256.div(discrepancy, b)
                for (i in 0..parityLen - m) {
                    if (prevLambda[i] != 0) {
                        lambda[i + m] = lambda[i + m] xor GaloisField256.mul(scale, prevLambda[i])
                    }
                }
                if (2 * l <= step) {
                    l = step + 1 - l
                    prevLambda = temp
                    b = discrepancy
                    m = 1
                } else {
                    m++
                }
            }
        }

        if (l > maxCorrectableErrors) {
            throw RsUncorrectableException("RS($n,$k) 錯誤數 $l 超過上限 $maxCorrectableErrors")
        }

        // 3. Chien Search 找出所有位於 [0, n-1] 內的錯誤位置
        val errorPositions = IntArray(l)
        var found = 0
        for (power in 0 until n) {
            // 檢查 z = alpha^{-power}
            val zInv = if (power == 0) 1 else GaloisField256.expTable[255 - power]
            var eval = lambda[0]
            var zPow = zInv
            for (i in 1..l) {
                if (lambda[i] != 0) {
                    eval = eval xor GaloisField256.mul(lambda[i], zPow)
                }
                zPow = GaloisField256.mul(zPow, zInv)
            }
            if (eval == 0) {
                if (found >= l) {
                    throw RsUncorrectableException("RS($n,$k) Chien Search 根數異常")
                }
                errorPositions[found++] = power
            }
        }

        if (found != l) {
            throw RsUncorrectableException("RS($n,$k) 無法定位所有錯誤（找到 $found / 預期 $l）")
        }

        // 4. 計算錯誤求值多項式 Omega(z) = (S(z) * Lambda(z)) mod z^{parityLen}
        val omega = IntArray(parityLen)
        for (i in 0 until parityLen) {
            var acc = 0
            val maxJ = minOf(i, l)
            for (j in 0..maxJ) {
                acc = acc xor GaloisField256.mul(syndromes[i - j], lambda[j])
            }
            omega[i] = acc
        }

        // 5. Forney 演算法求錯誤值並修正（FCR = 0 => e_k = X_k * Omega(X_k^-1) / Lambda'(X_k^-1)）
        val corrected = received.copyOfRange(offset, offset + n)
        for (idx in 0 until l) {
            val power = errorPositions[idx]
            val xk = GaloisField256.expTable[power]
            val xkInv = if (power == 0) 1 else GaloisField256.expTable[255 - power]

            // 計算 Omega(xkInv)
            var num = 0
            var zPow = 1
            for (i in 0 until parityLen) {
                if (omega[i] != 0) {
                    num = num xor GaloisField256.mul(omega[i], zPow)
                }
                zPow = GaloisField256.mul(zPow, xkInv)
            }

            // 計算形式導數 Lambda'(xkInv)（GF(2^8) 僅奇數次項存活）
            var den = 0
            val xkInvSq = GaloisField256.mul(xkInv, xkInv)
            var oddPow = 1
            var i = 1
            while (i <= l) {
                if (lambda[i] != 0) {
                    den = den xor GaloisField256.mul(lambda[i], oddPow)
                }
                oddPow = GaloisField256.mul(oddPow, xkInvSq)
                i += 2
            }

            if (den == 0) {
                throw RsUncorrectableException("RS($n,$k) Forney 分母為零")
            }

            val magnitude = GaloisField256.mul(xk, GaloisField256.div(num, den))
            val byteIndex = n - 1 - power
            corrected[byteIndex] = ((corrected[byteIndex].toInt() and 0xFF) xor magnitude).toByte()
        }

        // 6. 二次驗證修正後症狀子全為零，杜絕誤修
        for (i in 0 until parityLen) {
            val root = GaloisField256.expTable[i]
            var acc = 0
            for (j in 0 until n) {
                acc = GaloisField256.mul(acc, root) xor (corrected[j].toInt() and 0xFF)
            }
            if (acc != 0) {
                throw RsUncorrectableException("RS($n,$k) 修正後症狀子驗證失敗")
            }
        }

        return RsDecodeResult(corrected.copyOfRange(0, k), l)
    }

    companion object {
        val HEADER_CODEC = ReedSolomonCodec(n = 32, k = 16)
        val BODY_CODEC_203 = ReedSolomonCodec(n = 255, k = 203)
        val BODY_CODEC_191 = ReedSolomonCodec(n = 255, k = 191)

        fun bodyCodecFor(mode: CellMode): ReedSolomonCodec = when (mode) {
            CellMode.ROBUST, CellMode.GOLDEN -> BODY_CODEC_203
            CellMode.EXTREME -> BODY_CODEC_191
        }

        private fun buildGenerator(parityLen: Int): IntArray {
            var poly = intArrayOf(1)
            for (i in 0 until parityLen) {
                val root = GaloisField256.expTable[i] // FCR = 0 -> alpha^i
                val next = IntArray(poly.size + 1)
                for (j in poly.indices) {
                    next[j] = next[j] xor poly[j]
                    next[j + 1] = next[j + 1] xor GaloisField256.mul(poly[j], root)
                }
                poly = next
            }
            return poly
        }
    }
}

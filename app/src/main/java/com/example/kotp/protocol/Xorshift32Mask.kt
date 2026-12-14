package com.example.kotp.protocol

/**
 * KOTP v1.0 SPEC 6.2 鎖定版 Xorshift32 確定性偽隨機遮罩產生器：
 * 1. Advance-first（先推進再取值）：初始化 state = 0x5A3C96A5u，
 *    產生第一組 k = 0..31 前先執行一次狀態推進作為 w0。
 * 2. 標準無號 32-bit Marsaglia (13 / 17 / 5) 移位：
 *    x ^= x shl 13; x ^= x shr 17; x ^= x shl 5 (UInt 邏輯右移)。
 * 3. LSB-first 取位元：mask_bit(k) = (w shr (k % 32)) & 1。
 */
class Xorshift32Mask(seed: UInt = DEFAULT_SEED) {
    private var state: UInt = seed
    private var currentWord: UInt = 0u
    private var bitOffsetInWord: Int = 32 // 設為 32 確保 k = 0 時先執行一次推進（Advance-first）

    init {
        require(seed != 0u) { "Xorshift32 seed must be non-zero" }
    }

    /**
     * 執行一次標準無號 Xorshift32 狀態推進並回傳新的 32-bit 字組。
     */
    fun nextWord(): UInt {
        var x = state
        x = x xor (x shl 13)
        x = x xor (x shr 17)
        x = x xor (x shl 5)
        state = x
        return x
    }

    /**
     * 依序取得下一個遮罩位元（0 或 1），採 Advance-first 與 LSB-first。
     */
    fun nextBit(): Int {
        if (bitOffsetInWord >= 32) {
            currentWord = nextWord()
            bitOffsetInWord = 0
        }
        val bit = ((currentWord shr bitOffsetInWord) and 1u).toInt()
        bitOffsetInWord++
        return bit
    }

    companion object {
        const val DEFAULT_SEED: UInt = 0x5A3C96A5u

        /**
         * Golden Test Vector 前 4 組 32-bit 字組（w0..w3），供跨端單元測試比對。
         */
        fun generateWords(count: Int, seed: UInt = DEFAULT_SEED): UIntArray {
            val gen = Xorshift32Mask(seed)
            return UIntArray(count) { gen.nextWord() }
        }
    }
}

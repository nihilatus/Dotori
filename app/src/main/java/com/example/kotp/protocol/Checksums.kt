package com.example.kotp.protocol

import java.security.MessageDigest
import java.util.zip.CRC32

/**
 * KOTP v1.0 校驗演算法集合：
 * - CRC-16/CCITT-FALSE（init = 0xFFFF, poly = 0x1021, 無反轉、無最終 XOR）
 * - IEEE CRC-32
 * - SHA-256 前 8 bytes 摘要
 */
object KotpChecksums {

    fun crc16CcittFalse(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        var crc = 0xFFFF
        for (i in offset until offset + length) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 8)
            for (bit in 0 until 8) {
                crc = if ((crc and 0x8000) != 0) {
                    ((crc shl 1) xor 0x1021) and 0xFFFF
                } else {
                    (crc shl 1) and 0xFFFF
                }
            }
        }
        return crc and 0xFFFF
    }

    fun crc32Ieee(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Long {
        val crc = CRC32()
        crc.update(data, offset, length)
        return crc.value and 0xFFFF_FFFFL
    }

    fun sha256Prefix8(data: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        return digest.copyOfRange(0, 8)
    }

    fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString(separator = "") { b -> "%02x".format(b.toInt() and 0xFF) }
}

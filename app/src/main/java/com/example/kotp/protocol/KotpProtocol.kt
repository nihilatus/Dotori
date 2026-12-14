package com.example.kotp.protocol

import com.github.luben.zstd.Zstd
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

class KotpProtocolException(message: String) : Exception(message)

data class KotpFilePayload(
    val filename: String,
    val content: ByteArray,
    val sha256Prefix: ByteArray
) {
    val contentUtf8: String get() = content.toString(Charsets.UTF_8)
    val sha256PrefixHex: String get() = KotpChecksums.bytesToHex(sha256Prefix)
}

data class KotpPageHeader(
    val version: Int,
    val cellMode: CellMode,
    val flags: Int,
    val transferId: Int,
    val pageIndex: Int,
    val totalPages: Int,
    val chunkLen: Int,
    val streamCrc32: Long,
    val headerCrc16: Int
)

data class EncodedPage(
    val header: KotpPageHeader,
    val pageBytes: ByteArray,
    val filename: String
)

data class EncodedDocument(
    val filename: String,
    val rawSizeBytes: Int,
    val compressedSizeBytes: Int,
    val sha256PrefixHex: String,
    val transferId: Int,
    val cellMode: CellMode,
    val pages: List<EncodedPage>
)

data class DecodedPage(
    val header: KotpPageHeader,
    val chunkBytes: ByteArray,
    val headerCorrectedBytes: Int,
    val bodyCorrectedBytes: Int
) {
    val totalCorrectedBytes: Int get() = headerCorrectedBytes + bodyCorrectedBytes
}

/**
 * KOTP v1.0 內層與外層協議編解碼器（SPEC 第 4、5、6 節）。
 */
object KotpProtocol {
    private val random = SecureRandom()

    /**
     * 封裝原始檔案容器（SPEC 4.1）。
     */
    fun packFileContainer(filename: String, rawContent: ByteArray): ByteArray {
        val nameBytes = filename.toByteArray(Charsets.UTF_8)
        if (nameBytes.isEmpty() || nameBytes.size > 255) {
            throw KotpProtocolException("檔名 UTF-8 長度必須介於 1 至 255 bytes（目前為 ${nameBytes.size}）")
        }
        val sha8 = KotpChecksums.sha256Prefix8(rawContent)
        val buffer = ByteBuffer.allocate(1 + nameBytes.size + 4 + 8 + rawContent.size)
            .order(ByteOrder.BIG_ENDIAN)
        buffer.put(nameBytes.size.toByte())
        buffer.put(nameBytes)
        buffer.putInt(rawContent.size)
        buffer.put(sha8)
        buffer.put(rawContent)
        return buffer.array()
    }

    /**
     * 解開原始檔案容器並驗證 SHA-256 前 8 bytes（SPEC 4.1）。
     */
    fun unpackFileContainer(containerBytes: ByteArray): KotpFilePayload {
        if (containerBytes.size < 1 + 1 + 4 + 8) {
            throw KotpProtocolException("檔案容器長度不足")
        }
        val buf = ByteBuffer.wrap(containerBytes).order(ByteOrder.BIG_ENDIAN)
        val nameLen = buf.get().toInt() and 0xFF
        if (nameLen < 1 || containerBytes.size < 1 + nameLen + 4 + 8) {
            throw KotpProtocolException("檔案容器檔名長度無效：$nameLen")
        }
        val nameBytes = ByteArray(nameLen)
        buf.get(nameBytes)
        val filename = nameBytes.toString(Charsets.UTF_8)

        val rawSize = buf.int
        if (rawSize < 0 || rawSize > buf.remaining() - 8) {
            throw KotpProtocolException("檔案容器 raw_size 異常：$rawSize")
        }
        val expectedSha8 = ByteArray(8)
        buf.get(expectedSha8)
        val rawContent = ByteArray(rawSize)
        buf.get(rawContent)

        val actualSha8 = KotpChecksums.sha256Prefix8(rawContent)
        if (!expectedSha8.contentEquals(actualSha8)) {
            throw KotpProtocolException(
                "SHA-256 前 8 bytes 校驗失敗（預期 ${KotpChecksums.bytesToHex(expectedSha8)}，實際 ${KotpChecksums.bytesToHex(actualSha8)}）"
            )
        }
        return KotpFilePayload(filename = filename, content = rawContent, sha256Prefix = actualSha8)
    }

    /**
     * 將檔案壓縮、分頁並執行 RS 編碼與交錯，產生各頁完整 PageBytes。
     */
    fun encodeDocument(
        filename: String,
        rawContent: ByteArray,
        mode: CellMode = CellMode.GOLDEN,
        transferId: Int = random.nextInt(0x10000),
        compressionLevel: Int = KotpSpec.ZSTD_COMPRESSION_LEVEL
    ): EncodedDocument {
        val container = packFileContainer(filename, rawContent)
        val compressed = Zstd.compress(container, compressionLevel)
        val streamCrc32 = KotpChecksums.crc32Ieee(compressed)
        val sha8Hex = KotpChecksums.bytesToHex(KotpChecksums.sha256Prefix8(rawContent))

        val maxChunk = mode.maxPayloadPerPage
        val totalPages = maxOf(1, (compressed.size + maxChunk - 1) / maxChunk)
        if (totalPages > 255) {
            throw KotpProtocolException("檔案過大：需要 $totalPages 頁，超過 KOTP v1.0 上限 255 頁")
        }

        val bodyCodec = ReedSolomonCodec.bodyCodecFor(mode)
        val pages = ArrayList<EncodedPage>(totalPages)

        for (pageIndex in 0 until totalPages) {
            val start = pageIndex * maxChunk
            val end = minOf(compressed.size, start + maxChunk)
            val chunkLen = end - start

            // 1. 建立 16B Header 資料 + 16B RS(32, 16) Parity
            val headerData = ByteBuffer.allocate(KotpSpec.HEADER_DATA_BYTES)
                .order(ByteOrder.BIG_ENDIAN)
            headerData.put(KotpSpec.MAGIC_BYTE_0)
            headerData.put(KotpSpec.MAGIC_BYTE_1)
            val verMode = ((KotpSpec.PROTOCOL_VERSION and 0x0F) shl 4) or (mode.code and 0x0F)
            headerData.put(verMode.toByte())
            headerData.put(KotpSpec.DEFAULT_FLAGS)
            headerData.putShort((transferId and 0xFFFF).toShort())
            headerData.put(pageIndex.toByte())
            headerData.put(totalPages.toByte())
            headerData.putShort((chunkLen and 0xFFFF).toShort())
            headerData.putInt(streamCrc32.toInt())
            val rawHeaderArr = headerData.array()
            val headerCrc16 = KotpChecksums.crc16CcittFalse(rawHeaderArr, 0, 14)
            rawHeaderArr[14] = ((headerCrc16 ushr 8) and 0xFF).toByte()
            rawHeaderArr[15] = (headerCrc16 and 0xFF).toByte()

            val encodedHeader = ReedSolomonCodec.HEADER_CODEC.encode(rawHeaderArr)

            // 2. 補齊本頁主體至 B * K，切塊並執行 RS(255, K)
            val paddedPayload = ByteArray(maxChunk)
            if (chunkLen > 0) {
                System.arraycopy(compressed, start, paddedPayload, 0, chunkLen)
            }
            val codewords = Array(mode.rsBlocks) { blockIndex ->
                bodyCodec.encode(paddedPayload, blockIndex * mode.rsK)
            }

            // 3. 交錯輸出 BodyStream[i * B + b] = C_b[i] + 尾端補零
            val pageBytes = ByteArray(mode.availableBytes)
            System.arraycopy(encodedHeader, 0, pageBytes, 0, KotpSpec.HEADER_TOTAL_BYTES)
            var outIdx = KotpSpec.HEADER_TOTAL_BYTES
            for (i in 0 until KotpSpec.RS_BODY_N) {
                for (b in 0 until mode.rsBlocks) {
                    pageBytes[outIdx++] = codewords[b][i]
                }
            }
            // 剩餘 tailPaddingBytes 預設即為 0x00

            val headerObj = KotpPageHeader(
                version = KotpSpec.PROTOCOL_VERSION,
                cellMode = mode,
                flags = 0,
                transferId = transferId and 0xFFFF,
                pageIndex = pageIndex,
                totalPages = totalPages,
                chunkLen = chunkLen,
                streamCrc32 = streamCrc32,
                headerCrc16 = headerCrc16
            )
            pages.add(EncodedPage(header = headerObj, pageBytes = pageBytes, filename = filename))
        }

        return EncodedDocument(
            filename = filename,
            rawSizeBytes = rawContent.size,
            compressedSizeBytes = compressed.size,
            sha256PrefixHex = sha8Hex,
            transferId = transferId and 0xFFFF,
            cellMode = mode,
            pages = pages
        )
    }

    /**
     * 快速試算給定內容在三種模式下的預估壓縮大小與頁數。
     */
    fun estimatePages(filename: String, rawContent: ByteArray, mode: CellMode): Pair<Int, Int> {
        val safeName = filename.ifBlank { "note.md" }.take(80)
        val container = packFileContainer(safeName, rawContent)
        val compressed = Zstd.compress(container, 3) // 快速預估使用低等級，避免主執行緒卡頓
        val pages = maxOf(1, (compressed.size + mode.maxPayloadPerPage - 1) / mode.maxPayloadPerPage)
        return compressed.size to pages
    }

    /**
     * 僅解碼並驗證前 32 bytes 的分頁標頭（用於自動判斷 cell_mode）。
     */
    fun decodeHeader(pageBytes: ByteArray): Pair<KotpPageHeader, Int> {
        if (pageBytes.size < KotpSpec.HEADER_TOTAL_BYTES) {
            throw KotpProtocolException("頁面位元組長度不足 32 bytes")
        }
        val rsResult = ReedSolomonCodec.HEADER_CODEC.decode(pageBytes, 0)
        val h = rsResult.data

        if (h[0] != KotpSpec.MAGIC_BYTE_0 || h[1] != KotpSpec.MAGIC_BYTE_1) {
            throw KotpProtocolException("無效的 KOTP Magic Header")
        }
        val expectedCrc16 = ((h[14].toInt() and 0xFF) shl 8) or (h[15].toInt() and 0xFF)
        val actualCrc16 = KotpChecksums.crc16CcittFalse(h, 0, 14)
        if (expectedCrc16 != actualCrc16) {
            throw KotpProtocolException("Header CRC-16 驗證失敗")
        }

        val verMode = h[2].toInt() and 0xFF
        val version = (verMode ushr 4) and 0x0F
        if (version != KotpSpec.PROTOCOL_VERSION) {
            throw KotpProtocolException("不支援的協議版本：v$version")
        }
        val modeCode = verMode and 0x0F
        val mode = CellMode.fromCode(modeCode)
            ?: throw KotpProtocolException("無效的密度檔位：$modeCode")

        val flags = h[3].toInt() and 0xFF
        val buf = ByteBuffer.wrap(h).order(ByteOrder.BIG_ENDIAN)
        val transferId = buf.getShort(4).toInt() and 0xFFFF
        val pageIndex = h[6].toInt() and 0xFF
        val totalPages = h[7].toInt() and 0xFF
        val chunkLen = buf.getShort(8).toInt() and 0xFFFF
        val streamCrc32 = buf.getInt(10).toLong() and 0xFFFF_FFFFL

        if (totalPages < 1 || pageIndex >= totalPages) {
            throw KotpProtocolException("分頁索引異常：$pageIndex / $totalPages")
        }
        if (chunkLen > mode.maxPayloadPerPage) {
            throw KotpProtocolException("chunk_len ($chunkLen) 超過模式上限 (${mode.maxPayloadPerPage})")
        }

        val header = KotpPageHeader(
            version = version,
            cellMode = mode,
            flags = flags,
            transferId = transferId,
            pageIndex = pageIndex,
            totalPages = totalPages,
            chunkLen = chunkLen,
            streamCrc32 = streamCrc32,
            headerCrc16 = expectedCrc16
        )
        return header to rsResult.correctedErrors
    }

    /**
     * 解碼單頁完整 PageBytes（Header RS + 解交錯 + Body RS 糾錯）。
     */
    fun decodePage(pageBytes: ByteArray): DecodedPage {
        val (header, headerErrors) = decodeHeader(pageBytes)
        val mode = header.cellMode
        if (pageBytes.size < mode.availableBytes) {
            throw KotpProtocolException("頁面位元組數不足（需要 ${mode.availableBytes}，實際 ${pageBytes.size}）")
        }

        val bodyCodec = ReedSolomonCodec.bodyCodecFor(mode)
        val blockBuf = ByteArray(KotpSpec.RS_BODY_N)
        val fullPayload = ByteArray(mode.maxPayloadPerPage)
        var bodyErrors = 0

        for (b in 0 until mode.rsBlocks) {
            for (i in 0 until KotpSpec.RS_BODY_N) {
                blockBuf[i] = pageBytes[KotpSpec.HEADER_TOTAL_BYTES + i * mode.rsBlocks + b]
            }
            val decoded = bodyCodec.decode(blockBuf, 0)
            bodyErrors += decoded.correctedErrors
            System.arraycopy(decoded.data, 0, fullPayload, b * mode.rsK, mode.rsK)
        }

        val chunkBytes = fullPayload.copyOfRange(0, header.chunkLen)
        return DecodedPage(
            header = header,
            chunkBytes = chunkBytes,
            headerCorrectedBytes = headerErrors,
            bodyCorrectedBytes = bodyErrors
        )
    }

    /**
     * 將已收齊之全部分頁拼接、驗證 IEEE CRC-32、Zstd 解壓並解封 File Container（含 SHA-256 驗證）。
     */
    fun reassembleAndDecode(pagesByIndex: Map<Int, DecodedPage>): KotpFilePayload {
        val first = pagesByIndex[0]
            ?: throw KotpProtocolException("缺少第 1 頁（index 0）")
        val totalPages = first.header.totalPages
        val expectedCrc32 = first.header.streamCrc32
        val expectedTransferId = first.header.transferId

        val streamOut = ByteArrayOutputStream()
        for (idx in 0 until totalPages) {
            val page = pagesByIndex[idx]
                ?: throw KotpProtocolException("尚缺第 ${idx + 1}/$totalPages 頁")
            if (page.header.transferId != expectedTransferId) {
                throw KotpProtocolException("偵測到不同 transfer_id 混頁")
            }
            streamOut.write(page.chunkBytes)
        }

        val compressedStream = streamOut.toByteArray()
        val actualCrc32 = KotpChecksums.crc32Ieee(compressedStream)
        if (actualCrc32 != expectedCrc32) {
            throw KotpProtocolException(
                "壓縮串流 CRC-32 驗證失敗（預期 0x%08X，實際 0x%08X）".format(expectedCrc32, actualCrc32)
            )
        }

        val decompressedSize = Zstd.decompressedSize(compressedStream).toInt()
        if (decompressedSize <= 0 || decompressedSize > 64 * 1024 * 1024) {
            throw KotpProtocolException("Zstd 解壓長度無效：$decompressedSize")
        }
        val containerBytes = Zstd.decompress(compressedStream, decompressedSize)
        return unpackFileContainer(containerBytes)
    }
}

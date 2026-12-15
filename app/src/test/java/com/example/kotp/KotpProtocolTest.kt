package com.example.kotp

import com.example.kotp.protocol.CellMode
import com.example.kotp.protocol.CompressionType
import com.example.kotp.protocol.DecodedPage
import com.example.kotp.protocol.KotpChecksums
import com.example.kotp.protocol.KotpPageHeader
import com.example.kotp.protocol.KotpProtocol
import com.example.kotp.protocol.KotpProtocolException
import com.example.kotp.protocol.KotpSpec
import com.example.kotp.protocol.ReedSolomonCodec
import com.example.kotp.protocol.RsUncorrectableException
import com.example.kotp.protocol.Xorshift32Mask
import com.example.kotp.ui.SessionPageEvaluation
import com.example.kotp.ui.evaluateIncomingSessionPage
import com.example.kotp.vision.ArucoDict4x4
import com.example.kotp.vision.GrayImage
import com.example.kotp.vision.KotpOpticalDecoder
import com.example.kotp.vision.KotpRenderer
import com.github.luben.zstd.Zstd
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class KotpProtocolTest {

    @Test
    fun `xorshift32 locked golden test vectors w0 to w3 and LSB-first bits`() {
        val words = Xorshift32Mask.generateWords(4, seed = 0x5A3C96A5u)

        // 手動驗證標準無號 Marsaglia (13, 17, 5) Advance-first 演進結果
        var s = 0x5A3C96A5u
        val expected = UIntArray(4) {
            s = s xor (s shl 13)
            s = s xor (s shr 17)
            s = s xor (s shl 5)
            s
        }

        // 印出供跨端 Rust 同步之 Golden Test Vector
        val hexList = words.joinToString(", ") { "0x%08X".format(it.toInt()) }
        println("GOLDEN_XORSHIFT32_WORDS=[$hexList]")

        assertEquals(0xD5E208F1u, words[0])
        for (i in 0 until 4) {
            assertEquals("Word w$i mismatch", expected[i], words[i])
        }

        // 驗證前 128 個遮罩位元皆嚴格遵循 LSB-first: (w >>> (k % 32)) & 1
        val maskGen = Xorshift32Mask(seed = 0x5A3C96A5u)
        for (k in 0 until 128) {
            val word = expected[k / 32]
            val expectedBit = ((word shr (k % 32)) and 1u).toInt()
            assertEquals("Bit $k mismatch", expectedBit, maskGen.nextBit())
        }
    }

    @Test
    fun `cell mode reserved and data cell counts match SPEC 2_2 exactly`() {
        for (mode in CellMode.entries) {
            val mask = mode.buildReservedMask()
            val reserved = mask.count { it }
            val dataCells = mask.size - reserved
            assertEquals("Mode ${mode.code} reserved cells", mode.reservedCells, reserved)
            assertEquals("Mode ${mode.code} data cells", mode.dataCells, dataCells)
            assertEquals("Mode ${mode.code} available bytes", mode.availableBytes, dataCells / 8)
            assertEquals(
                "Mode ${mode.code} body byte accounting",
                mode.bodyAvailableBytes,
                mode.rsBlocks * 255 + mode.tailPaddingBytes
            )
        }
    }

    @Test
    fun `aruco dictionary DICT_4X4_50 ids 0 to 3 have pairwise hamming distance at least 4`() {
        val allRotations = Array(4) { id ->
            val arr = IntArray(4)
            var code = ArucoDict4x4.MARKER_CODES[id]
            for (r in 0 until 4) {
                arr[r] = code
                code = ArucoDict4x4.rotate90CW(code)
            }
            arr
        }

        for (idA in 0 until 4) {
            for (rA in 0 until 4) {
                val matched = ArucoDict4x4.match(allRotations[idA][rA], maxDistance = 1)
                assertNotNull(matched)
                assertEquals(idA, matched!!.id)
                assertEquals(rA, matched.rotation)
                assertEquals(0, matched.hammingDistance)

                for (idB in 0 until 4) {
                    for (rB in 0 until 4) {
                        if (idA == idB && rA == rB) continue
                        val dist = Integer.bitCount((allRotations[idA][rA] xor allRotations[idB][rB]) and 0xFFFF)
                        assertTrue("Distance between ($idA,$rA) and ($idB,$rB) was $dist", dist >= 4)
                    }
                }
            }
        }
    }

    @Test
    fun `reed solomon codecs correct up to t errors and detect excess errors`() {
        val rng = Random(20261214)

        // RS(48, 24) -> 12 bytes max
        verifyRsCodec(ReedSolomonCodec.HEADER_CODEC, rng)
        // RS(255, 203) -> 26 bytes max
        verifyRsCodec(ReedSolomonCodec.BODY_CODEC_203, rng)
        // RS(255, 191) -> 32 bytes max
        verifyRsCodec(ReedSolomonCodec.BODY_CODEC_191, rng)
    }

    private fun verifyRsCodec(codec: ReedSolomonCodec, rng: Random) {
        val msg = ByteArray(codec.k) { rng.nextInt(256).toByte() }
        val encoded = codec.encode(msg)

        // 0 錯誤
        val clean = codec.decode(encoded)
        assertArrayEquals(msg, clean.data)
        assertEquals(0, clean.correctedErrors)

        // 滿載 t 個隨機位置錯誤
        val corrupted = encoded.copyOf()
        val positions = (0 until codec.n).shuffled(rng).take(codec.maxCorrectableErrors)
        for (pos in positions) {
            val delta = 1 + rng.nextInt(255)
            corrupted[pos] = ((corrupted[pos].toInt() and 0xFF) xor delta).toByte()
        }
        val fixed = codec.decode(corrupted)
        assertArrayEquals(msg, fixed.data)
        assertEquals(codec.maxCorrectableErrors, fixed.correctedErrors)

        // t + 1 個錯誤應拋出無法修正例外
        val overCorrupted = encoded.copyOf()
        val tooMany = (0 until codec.n).shuffled(rng).take(codec.maxCorrectableErrors + 1)
        for (pos in tooMany) {
            val delta = 1 + rng.nextInt(255)
            overCorrupted[pos] = ((overCorrupted[pos].toInt() and 0xFF) xor delta).toByte()
        }
        assertThrows(RsUncorrectableException::class.java) {
            codec.decode(overCorrupted)
        }
    }

    @Test
    fun `protocol encode and decode round trip for 500B 6KB and 20KB bilingual markdown`() {
        val samples = listOf(
            "short_500b.md" to buildSampleMarkdown(500),
            "medium_6kb.md" to buildSampleMarkdown(6_000),
            "long_20kb.md" to buildSampleMarkdown(20_000)
        )
        for ((name, md) in samples) {
            val rawBytes = md.toByteArray(Charsets.UTF_8)
            for (mode in CellMode.entries) {
                val encoded = KotpProtocol.encodeDocument(name, rawBytes, mode)
                val decodedPages = encoded.pages.associate { page ->
                    val decoded = KotpProtocol.decodePage(page.pageBytes)
                    decoded.header.pageIndex to decoded
                }
                val restored = KotpProtocol.reassembleAndDecode(decodedPages)
                assertEquals(name, restored.filename)
                assertArrayEquals(rawBytes, restored.content)
                assertArrayEquals(KotpChecksums.sha256Prefix8(rawBytes), restored.sha256Prefix)
            }
        }
    }

    @Test
    fun `inner stream supports 0x00 raw, 0x01 deflate zlib, 0x02 zstd and legacy zstd`() {
        val rawBytes = buildSampleMarkdown(6_000).toByteArray(Charsets.UTF_8)
        for (comp in CompressionType.entries) {
            val encoded = KotpProtocol.encodeDocument(
                filename = "interop_${comp.name.lowercase()}.md",
                rawContent = rawBytes,
                mode = CellMode.GOLDEN,
                compressionType = comp
            )
            val decodedPages = encoded.pages.associate { page ->
                val gray = KotpRenderer.renderPageToGrayImage(page)
                // 模擬純 Rust kotp-encoder 匯出的 Binary PGM (P5) 流程
                val pgmOut = ByteArrayOutputStream()
                pgmOut.write("P5\n${gray.width} ${gray.height}\n255\n".toByteArray(Charsets.US_ASCII))
                pgmOut.write(gray.pixels)
                val loaded = GrayImage.fromPgmBytes(pgmOut.toByteArray())
                val optical = KotpOpticalDecoder.decodeGrayImage(loaded)
                optical.decodedPage.header.pageIndex to optical.decodedPage
            }
            val restored = KotpProtocol.reassembleAndDecode(decodedPages)
            assertEquals("interop_${comp.name.lowercase()}.md", restored.filename)
            assertArrayEquals("Round-trip mismatch for $comp", rawBytes, restored.content)
        }

        // 驗證向後相容舊版無 1-byte compression_type 前綴之 Zstd Frame，同樣經 reassembleAndDecode 並逐 byte 比對
        val container = KotpProtocol.packFileContainer("legacy.md", rawBytes)
        val legacyZstd = Zstd.compress(container, 6)
        val legacyPage = DecodedPage(
            header = KotpPageHeader(
                version = KotpSpec.PROTOCOL_VERSION,
                cellMode = CellMode.GOLDEN,
                flags = 0,
                transferId = 0x1234_5678_9ABC_DEF0L,
                pageIndex = 0,
                totalPages = 1,
                chunkLen = legacyZstd.size,
                streamCrc32 = KotpChecksums.crc32Ieee(legacyZstd),
                headerCrc32 = 0L
            ),
            chunkBytes = legacyZstd,
            headerCorrectedBytes = 0,
            bodyCorrectedBytes = 0
        )
        val unpacked = KotpProtocol.reassembleAndDecode(mapOf(0 to legacyPage))
        assertEquals("legacy.md", unpacked.filename)
        assertArrayEquals(rawBytes, unpacked.content)
    }

    @Test
    fun `v2 header strictly rejects v1 version, non-zero flags, bad header_crc32, zero chunk_len, and underfilled non-last page`() {
        fun buildEncodedHeaderBytes(
            version: Int = KotpSpec.PROTOCOL_VERSION,
            modeCode: Int = CellMode.GOLDEN.code,
            flags: Int = 0,
            transferId: Long = -0x1122_3344_5566_7788L,
            pageIndex: Int = 0,
            totalPages: Int = 2,
            chunkLen: Int = CellMode.GOLDEN.maxPayloadPerPage,
            streamCrc32: Long = 0x1234_5678L,
            corruptHeaderCrc: Boolean = false
        ): ByteArray {
            val buf = ByteBuffer.allocate(KotpSpec.HEADER_DATA_BYTES).order(ByteOrder.BIG_ENDIAN)
            buf.put(KotpSpec.MAGIC_BYTE_0)
            buf.put(KotpSpec.MAGIC_BYTE_1)
            buf.put((((version and 0x0F) shl 4) or (modeCode and 0x0F)).toByte())
            buf.put(flags.toByte())
            buf.putLong(transferId)
            buf.put(pageIndex.toByte())
            buf.put(totalPages.toByte())
            buf.putShort(chunkLen.toShort())
            buf.putInt(streamCrc32.toInt())
            val arr = buf.array()
            val hCrc = KotpChecksums.crc32Ieee(arr, 0, 20)
            buf.putInt(20, (if (corruptHeaderCrc) hCrc xor 1L else hCrc).toInt())
            return ReedSolomonCodec.HEADER_CODEC.encode(arr)
        }

        // 1. 合法 v2 標頭（含高位元為 1 之 64-bit transferId）可正確還原
        val validBytes = buildEncodedHeaderBytes()
        val (validHeader, errors) = KotpProtocol.decodeHeader(validBytes)
        assertEquals(0, errors)
        assertEquals(2, validHeader.version)
        assertEquals(-0x1122_3344_5566_7788L, validHeader.transferId)

        // 2. 嚴格拒絕 v1.0 標頭（不保留 v1 相容）
        assertThrows(KotpProtocolException::class.java) {
            KotpProtocol.decodeHeader(buildEncodedHeaderBytes(version = 1))
        }

        // 3. 嚴格拒絕非零 flags
        assertThrows(KotpProtocolException::class.java) {
            KotpProtocol.decodeHeader(buildEncodedHeaderBytes(flags = 0x01))
        }

        // 4. 嚴格拒絕錯誤的 header_crc32
        assertThrows(KotpProtocolException::class.java) {
            KotpProtocol.decodeHeader(buildEncodedHeaderBytes(corruptHeaderCrc = true))
        }

        // 5. 嚴格拒絕 chunk_len == 0
        assertThrows(KotpProtocolException::class.java) {
            KotpProtocol.decodeHeader(buildEncodedHeaderBytes(pageIndex = 1, totalPages = 2, chunkLen = 0))
        }

        // 6. 嚴格拒絕非末頁未滿載（chunk_len < maxPayloadPerPage）
        assertThrows(KotpProtocolException::class.java) {
            KotpProtocol.decodeHeader(
                buildEncodedHeaderBytes(
                    pageIndex = 0,
                    totalPages = 2,
                    chunkLen = CellMode.GOLDEN.maxPayloadPerPage - 1
                )
            )
        }
    }

    @Test
    fun `reassembleAndDecode enforces composite TransferSessionKey even when transferId matches`() {
        val rawA = buildSampleMarkdown(16_000).toByteArray(Charsets.UTF_8)
        val rawB = buildSampleMarkdown(17_500).toByteArray(Charsets.UTF_8)
        val sharedTransferId = 0xCAFE_BABE_1122_3344uL.toLong()

        val docA = KotpProtocol.encodeDocument(
            filename = "doc_a.md",
            rawContent = rawA,
            mode = CellMode.ROBUST,
            transferId = sharedTransferId,
            compressionType = CompressionType.RAW
        )
        val docB = KotpProtocol.encodeDocument(
            filename = "doc_b.md",
            rawContent = rawB,
            mode = CellMode.ROBUST,
            transferId = sharedTransferId,
            compressionType = CompressionType.RAW
        )
        assertTrue("Expected multi-page docA", docA.pages.size >= 2)
        assertTrue("Expected multi-page docB", docB.pages.size >= 2)

        val pagesA = docA.pages.map { KotpProtocol.decodePage(it.pageBytes) }
        val pagesB = docB.pages.map { KotpProtocol.decodePage(it.pageBytes) }

        // 混入相同 transferId 但不同 streamCrc32 / totalPages 之頁面 -> 必須於複合指紋層拒絕
        val mixedByCrc = pagesA.associateBy { it.header.pageIndex }.toMutableMap()
        mixedByCrc[1] = pagesB[1]
        assertThrows(KotpProtocolException::class.java) {
            KotpProtocol.reassembleAndDecode(mixedByCrc)
        }

        // 竄改第 1 頁 cellMode（transferId 與其他欄位不變）-> 拒絕
        val tamperedMode = pagesA.associateBy { it.header.pageIndex }.toMutableMap()
        tamperedMode[1] = pagesA[1].copy(header = pagesA[1].header.copy(cellMode = CellMode.GOLDEN))
        assertThrows(KotpProtocolException::class.java) {
            KotpProtocol.reassembleAndDecode(tamperedMode)
        }

        // 多出額外鍵（pagesByIndex.size != totalPages）-> 拒絕
        val withExtraKey = pagesA.associateBy { it.header.pageIndex }.toMutableMap()
        withExtraKey[99] = pagesA[0]
        assertThrows(KotpProtocolException::class.java) {
            KotpProtocol.reassembleAndDecode(withExtraKey)
        }
    }

    @Test
    fun `evaluateIncomingSessionPage enforces composite key matching and duplicate content verification`() {
        val rawA = buildSampleMarkdown(14_000).toByteArray(Charsets.UTF_8)
        val rawB = buildSampleMarkdown(14_500).toByteArray(Charsets.UTF_8)
        val sharedTransferId = 0x9988_7766_5544_3322uL.toLong()

        val docA = KotpProtocol.encodeDocument(
            filename = "session_a.md",
            rawContent = rawA,
            mode = CellMode.ROBUST,
            transferId = sharedTransferId,
            compressionType = CompressionType.RAW
        )
        val docB = KotpProtocol.encodeDocument(
            filename = "session_b.md",
            rawContent = rawB,
            mode = CellMode.ROBUST,
            transferId = sharedTransferId,
            compressionType = CompressionType.RAW
        )
        val pagesA = docA.pages.map { KotpProtocol.decodePage(it.pageBytes) }
        val pagesB = docB.pages.map { KotpProtocol.decodePage(it.pageBytes) }
        assertTrue(pagesA.size >= 2)

        // 1. 首頁建立不可變 sessionKey
        val eval0 = evaluateIncomingSessionPage(null, pagesA[0])
        assertTrue(eval0 is SessionPageEvaluation.Accepted)
        val sessionAfterP0 = (eval0 as SessionPageEvaluation.Accepted).updatedSession
        assertEquals(pagesA[0].header.sessionKey, sessionAfterP0.sessionKey)

        // 2. 相同 transferId 但 streamCrc32 不同 -> 必須回報 SessionMismatch（不可靜默混頁或覆寫 metadata）
        val mismatchEval = evaluateIncomingSessionPage(sessionAfterP0, pagesB[1])
        assertTrue("Expected SessionMismatch for same transferId with different streamCrc32", mismatchEval is SessionPageEvaluation.SessionMismatch)

        // 3. 相同 Session 重複掃描第 0 頁且內容完全一致 -> DuplicateIdentical，保留原 Session
        val dupSamePage = pagesA[0].copy(chunkBytes = pagesA[0].chunkBytes.copyOf())
        val dupIdenticalEval = evaluateIncomingSessionPage(sessionAfterP0, dupSamePage)
        assertTrue(dupIdenticalEval is SessionPageEvaluation.DuplicateIdentical)
        assertEquals(1, (dupIdenticalEval as SessionPageEvaluation.DuplicateIdentical).session.receivedCount)

        // 4. 相同 Session 重複掃描第 0 頁但內容被竄改 -> DuplicateContentConflict，拒絕覆寫並保留原頁
        val alteredBytes = pagesA[0].chunkBytes.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        val dupAlteredPage = pagesA[0].copy(chunkBytes = alteredBytes)
        val dupConflictEval = evaluateIncomingSessionPage(sessionAfterP0, dupAlteredPage)
        assertTrue(dupConflictEval is SessionPageEvaluation.DuplicateContentConflict)
        val preserved = (dupConflictEval as SessionPageEvaluation.DuplicateContentConflict).session.pages[0]!!
        assertArrayEquals(pagesA[0].chunkBytes, preserved.chunkBytes)

        // 5. 補齊其餘頁面 -> 正常完成且重組無損還原
        var current = sessionAfterP0
        for (i in 1 until pagesA.size) {
            val res = evaluateIncomingSessionPage(current, pagesA[i])
            assertTrue(res is SessionPageEvaluation.Accepted)
            current = (res as SessionPageEvaluation.Accepted).updatedSession
        }
        assertTrue(current.isComplete)
        val restored = KotpProtocol.reassembleAndDecode(current.pages)
        assertEquals("session_a.md", restored.filename)
        assertArrayEquals(rawA, restored.content)
    }

    companion object {
        fun buildSampleMarkdown(targetBytes: Int): String {
            val paragraphs = listOf(
                "# Kobo Clara BW 離線閱讀筆記\n\n這是一份測試 KOTP v1.0 協議的雙語 Markdown 文件，包含繁體中文、English technical notes、與 `inline code`。\n\n",
                "## 光學傳輸設計重點\n\n- 採用 **Zstandard** 無損壓縮與 Reed-Solomon 區塊交錯糾錯。\n- 四角使用 OpenCV `DICT_4X4_50` 定位標記搭配內部回字校準錨點。\n- 每頁 1072×1448 解析度，支援穩健、黃金主力與極限三檔密度。\n\n",
                "> 「紙墨之間的優雅，在於安靜而可靠地傳遞每一個位元。」\n\n",
                "```kotlin\nfun xorshift32(seed: UInt): UInt {\n    var x = seed\n    x = x xor (x shl 13)\n    x = x xor (x shr 17)\n    x = x xor (x shl 5)\n    return x\n}\n```\n\n"
            )
            val sb = StringBuilder()
            var idx = 0
            while (sb.toString().toByteArray(Charsets.UTF_8).size < targetBytes) {
                sb.append("### Section ${idx + 1}\n\n")
                sb.append(paragraphs[idx % paragraphs.size])
                idx++
            }
            return sb.toString()
        }
    }
}

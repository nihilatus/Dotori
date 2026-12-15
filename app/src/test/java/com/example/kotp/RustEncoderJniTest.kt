package com.example.kotp

import com.example.kotp.protocol.CellMode
import com.example.kotp.protocol.CompressionType
import com.example.kotp.protocol.EncodedPage
import com.example.kotp.protocol.EncoderBackend
import com.example.kotp.protocol.EncoderCompressionMode
import com.example.kotp.protocol.KotpEncoderEngine
import com.example.kotp.protocol.KotpProtocol
import com.example.kotp.protocol.KotpProtocolException
import com.example.kotp.protocol.KotpSpec
import com.example.kotp.vision.KotpOpticalDecoder
import com.example.kotp.vision.KotpRenderer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * 驗證統一編碼引擎 [KotpEncoderEngine]（優先 Rust JNI `libkotp_encoder_jni.so`，無 `.so` 時安全退回備援）。
 *
 * 於 GitHub Actions CI 中會設定 `-Dkotp.requireRustEncoder=true`（或 `KOTP_REQUIRE_RUST_ENCODER=1`），
 * 確保單元測試必跑真實 Rust 原生引擎並驗證與解碼管線 100% 位元組與像素一致。
 */
class RustEncoderJniTest {

    @Test
    fun `strict mode requires native Rust JNI backend to be loaded and active`() {
        val backend = KotpEncoderEngine.activeBackend
        println(
            "KOTP_ENCODER_BACKEND=${backend.name} " +
                "strict=${KotpEncoderEngine.isStrictRustRequired()} " +
                "rustVersion=${KotpEncoderEngine.rustNativeVersion}"
        )
        if (KotpEncoderEngine.isStrictRustRequired()) {
            assertEquals(
                "Strict mode enabled: Rust JNI library must be loaded",
                EncoderBackend.RUST_NATIVE,
                backend
            )
            assertEquals("2.0.0", KotpEncoderEngine.rustNativeVersion)
        }
    }

    @Test
    fun `unified engine encodes and renders all modes with Auto compression and round-trips losslessly`() {
        val markdown = KotpProtocolTest.buildSampleMarkdown(18_000)
        val rawBytes = markdown.toByteArray(Charsets.UTF_8)
        val fixedTid = 0xCAFE_BABE_1234_5678uL.toLong()

        for (mode in CellMode.entries) {
            val estimate = KotpEncoderEngine.estimatePages(
                filename = "unified_rust_test.md",
                rawContent = rawBytes,
                mode = mode,
                compression = EncoderCompressionMode.AUTO
            )
            assertEquals(CompressionType.DEFLATE, estimate.compressionType)
            assertTrue("Expected at least 1 page for mode=${mode.code}", estimate.totalPages >= 1)

            KotpEncoderEngine.openSession(
                filename = "unified_rust_test.md",
                rawContent = rawBytes,
                mode = mode,
                compression = EncoderCompressionMode.AUTO,
                transferId = fixedTid
            ).use { session ->
                val meta = session.meta
                assertEquals("unified_rust_test.md", meta.filename)
                assertEquals(rawBytes.size, meta.rawSizeBytes)
                assertEquals(CompressionType.DEFLATE, meta.compressionType)
                assertEquals(mode, meta.cellMode)
                assertEquals(fixedTid, meta.transferId)
                assertEquals(estimate.totalPages, meta.totalPages)
                assertEquals(estimate.innerStreamSizeBytes, meta.innerStreamSizeBytes)

                val decodedPages = (0 until meta.totalPages).associate { pageIdx ->
                    val rendered = session.renderPageGray(pageIdx)
                    val pageBytes = session.encodePageBytes(pageIdx)

                    // 驗證 renderPageGray 產出之像素與以同一組 pageBytes 繪製之參考圖 100% 逐像素一致
                    val referenceGray = KotpRenderer.renderPageToGrayImage(
                        EncodedPage(
                            header = rendered.header,
                            pageBytes = pageBytes,
                            filename = meta.filename
                        )
                    )
                    assertEquals(KotpSpec.CANVAS_WIDTH, rendered.grayImage.width)
                    assertEquals(KotpSpec.CANVAS_HEIGHT, rendered.grayImage.height)
                    assertArrayEquals(
                        "Pixel-for-pixel mismatch on mode=${mode.code} page=$pageIdx",
                        referenceGray.pixels,
                        rendered.grayImage.pixels
                    )

                    val optical = KotpOpticalDecoder.decodeGrayImage(rendered.grayImage)
                    assertEquals(fixedTid, optical.decodedPage.header.transferId)
                    assertEquals(pageIdx, optical.decodedPage.header.pageIndex)
                    optical.decodedPage.header.pageIndex to optical.decodedPage
                }

                val restored = KotpProtocol.reassembleAndDecode(decodedPages)
                assertEquals("unified_rust_test.md", restored.filename)
                assertArrayEquals(rawBytes, restored.content)
                assertEquals(meta.sha256PrefixHex, restored.sha256PrefixHex)
            }
        }
    }

    @Test
    fun `Auto compression falls back to Raw for tiny and incompressible payloads`() {
        val tinyBytes = "hi".toByteArray(Charsets.UTF_8)
        val tinyEst = KotpEncoderEngine.estimatePages("a.md", tinyBytes, CellMode.GOLDEN)
        assertEquals(CompressionType.RAW, tinyEst.compressionType)

        val rng = Random(20261214)
        val highEntropy = ByteArray(1024) { rng.nextInt(256).toByte() }
        KotpEncoderEngine.openSession("random.bin", highEntropy, CellMode.GOLDEN).use { session ->
            assertEquals(CompressionType.RAW, session.meta.compressionType)
            val rendered = session.renderPageGray(0)
            val decoded = KotpOpticalDecoder.decodeGrayImage(rendered.grayImage).decodedPage
            val restored = KotpProtocol.reassembleAndDecode(mapOf(0 to decoded))
            assertEquals("random.bin", restored.filename)
            assertArrayEquals(highEntropy, restored.content)
        }
    }

    @Test
    fun `invalid filename throws KotpProtocolException and double close is safe`() {
        assertThrows(KotpProtocolException::class.java) {
            KotpEncoderEngine.openSession("", "abc".toByteArray(), CellMode.GOLDEN)
        }
        assertThrows(KotpProtocolException::class.java) {
            KotpEncoderEngine.openSession("a".repeat(256), "abc".toByteArray(), CellMode.GOLDEN)
        }

        val session = KotpEncoderEngine.openSession("close_test.md", "hello".toByteArray(), CellMode.GOLDEN)
        session.close()
        session.close() // 確保重複釋放安全不崩潰
    }
}

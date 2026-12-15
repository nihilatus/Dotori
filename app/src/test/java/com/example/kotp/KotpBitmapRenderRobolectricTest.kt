package com.example.kotp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.kotp.protocol.CellMode
import com.example.kotp.protocol.KotpProtocol
import com.example.kotp.protocol.KotpSpec
import com.example.kotp.ui.EncodeViewModel
import com.example.kotp.vision.GrayImage
import com.example.kotp.vision.KotpOpticalDecoder
import com.example.kotp.vision.KotpRenderer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class KotpBitmapRenderRobolectricTest {

    @Test
    fun `immutable bitmap throws when passed to Canvas while GrayImage toBitmap is mutable`() {
        val immutable = Bitmap.createBitmap(intArrayOf(Color.WHITE, Color.BLACK, Color.WHITE, Color.BLACK), 2, 2, Bitmap.Config.ARGB_8888)
        assertFalse(immutable.isMutable)
        assertThrows(IllegalStateException::class.java) {
            Canvas(immutable)
        }

        val width = 16
        val height = 12
        val gray = GrayImage(width, height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                gray.set(x, y, ((y * width + x) * 7) % 256)
            }
        }

        val bitmap = gray.toBitmap()
        assertTrue("GrayImage.toBitmap() must return a mutable Bitmap", bitmap.isMutable)
        assertEquals(Bitmap.Config.ARGB_8888, bitmap.config)
        assertEquals(width, bitmap.width)
        assertEquals(height, bitmap.height)

        val roundTripped = GrayImage.fromBitmap(bitmap)
        assertArrayEquals("Pixel values should round-trip identically", gray.pixels, roundTripped.pixels)

        // Must not throw IllegalStateException: Immutable bitmap passed to Canvas constructor
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.BLACK)
        assertEquals(Color.BLACK, bitmap.getPixel(0, 0))
    }

    @Test
    fun `renderPageToBitmap renders all CellModes with status bar and round-trips through optical decoder`() {
        val filename = "sample_device_note.md"
        val rawBytes = buildString {
            appendLine("# 手機載入測試文件")
            appendLine()
            repeat(40) { idx ->
                appendLine("- 第 ${idx + 1} 段：KOTP v1.0 點陣圖 Bitmap Canvas 可寫入測試與無損還原驗證。")
            }
        }.toByteArray(Charsets.UTF_8)

        for (mode in CellMode.entries) {
            val encoded = KotpProtocol.encodeDocument(filename, rawBytes, mode)
            assertTrue("Expected at least 1 page for mode=${mode.code}", encoded.pages.isNotEmpty())

            val decodedPages = encoded.pages.associate { page ->
                val bitmap = KotpRenderer.renderPageToBitmap(page)
                assertEquals(KotpSpec.CANVAS_WIDTH, bitmap.width)
                assertEquals(KotpSpec.CANVAS_HEIGHT, bitmap.height)
                assertEquals(Bitmap.Config.ARGB_8888, bitmap.config)
                assertTrue(bitmap.isMutable)
                assertFalse(bitmap.isRecycled)

                // Verify top-left quiet zone is white and status-bar separator near y = 1368 is drawn dark
                assertEquals(Color.WHITE, bitmap.getPixel(4, 4))
                val hasDarkRulePixel = (1367..1369).any { y ->
                    Color.red(bitmap.getPixel(KotpSpec.CANVAS_WIDTH / 2, y)) < 64
                }
                assertTrue("Expected dark status-bar rule line near y=1368", hasDarkRulePixel)

                val gray = GrayImage.fromBitmap(bitmap)
                val outcome = KotpOpticalDecoder.decodeGrayImage(gray)
                outcome.decodedPage.header.pageIndex to outcome.decodedPage
            }

            val restored = KotpProtocol.reassembleAndDecode(decodedPages)
            assertEquals("Filename mismatch for mode=${mode.code}", filename, restored.filename)
            assertArrayEquals("Raw content mismatch for mode=${mode.code}", rawBytes, restored.content)
        }
    }

    @Test
    fun `EncodeViewModel imports markdown file and generates decodable bitmap pages without error`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val markdown = """
            # 實機匯入測試
            
            這是一份模擬在手機上載入的 Markdown 文件。
            
            - 驗證 `importMarkdownUri` 與 `generateMatrixPages`
            - 驗證不會發生 `Immutable bitmap passed to Canvas`
        """.trimIndent()

        val tempFile = File(context.cacheDir, "imported_note.md")
        tempFile.writeText(markdown, Charsets.UTF_8)

        try {
            val viewModel = EncodeViewModel()
            viewModel.importMarkdownUri(context, Uri.fromFile(tempFile))

            withTimeout(5_000) {
                while (viewModel.uiState.value.markdownContent.isEmpty() &&
                    viewModel.uiState.value.errorMessage == null
                ) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    delay(20)
                }
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            val afterImport = viewModel.uiState.value
            assertNull("Unexpected import error: ${afterImport.errorMessage}", afterImport.errorMessage)
            assertEquals(markdown, afterImport.markdownContent)

            viewModel.generateMatrixPages()

            withTimeout(15_000) {
                while (viewModel.uiState.value.isGenerating ||
                    (viewModel.uiState.value.generatedPages.isEmpty() &&
                        viewModel.uiState.value.errorMessage == null)
                ) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    delay(25)
                }
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            val finalState = viewModel.uiState.value
            assertNull("Unexpected generation error: ${finalState.errorMessage}", finalState.errorMessage)
            assertNotNull(finalState.generatedDoc)
            assertTrue("Expected generated pages", finalState.generatedPages.isNotEmpty())
            assertEquals(finalState.generatedDoc!!.pages.size, finalState.generatedPages.size)

            val decodedPages = finalState.generatedPages.associate { pageUi ->
                assertEquals(KotpSpec.CANVAS_WIDTH, pageUi.bitmap.width)
                assertEquals(KotpSpec.CANVAS_HEIGHT, pageUi.bitmap.height)
                val decoded = KotpOpticalDecoder.decodeGrayImage(GrayImage.fromBitmap(pageUi.bitmap))
                decoded.decodedPage.header.pageIndex to decoded.decodedPage
            }

            val restored = KotpProtocol.reassembleAndDecode(decodedPages)
            assertEquals(markdown, restored.contentUtf8)
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun `full app pipeline encodes exports PNGs and decodes kobo-clara-bw spec into Room DB`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var generatedFallbackFile: File? = null
        val sourceFile = listOf(
            File("../public/assets/aistudio/kobo-clara-bw_5074ca56.md"),
            File("public/assets/aistudio/kobo-clara-bw_5074ca56.md"),
            File("../SPEC.md"),
            File("SPEC.md")
        ).firstOrNull { it.isFile } ?: File(context.cacheDir, "kobo_clara_bw_fallback.md").also { fallback ->
            val synthetic = buildString {
                appendLine("# Kobo Clara BW E2E Fallback Spec")
                repeat(120) { idx ->
                    appendLine("## Section ${idx + 1}: 離線傳輸與光學解碼驗證")
                    appendLine("- 測試段落 #$idx：確認完整編碼、PNG 匯出、光學解碼與 Room 資料庫寫入流程。")
                }
            }
            fallback.writeText(synthetic, Charsets.UTF_8)
            generatedFallbackFile = fallback
        }
        val originalBytes = sourceFile.readBytes()
        val originalText = originalBytes.toString(Charsets.UTF_8)

        val db = androidx.room.Room.inMemoryDatabaseBuilder(
            context,
            com.example.kotp.data.KotpDatabase::class.java
        ).allowMainThreadQueries().build()
        val repository = com.example.kotp.data.DocumentRepository(db.decodedDocumentDao())

        try {
            for (mode in CellMode.entries) {
                val encodeVm = EncodeViewModel()
                encodeVm.importMarkdownUri(context, Uri.fromFile(sourceFile))
                withTimeout(5_000) {
                    while (encodeVm.uiState.value.markdownContent.isEmpty() &&
                        encodeVm.uiState.value.errorMessage == null
                    ) {
                        Shadows.shadowOf(Looper.getMainLooper()).idle()
                        delay(20)
                    }
                }
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                assertNull("Import error: ${encodeVm.uiState.value.errorMessage}", encodeVm.uiState.value.errorMessage)
                assertEquals(sourceFile.name, encodeVm.uiState.value.filename)
                assertEquals(originalBytes.size, encodeVm.uiState.value.rawBytesCount)

                encodeVm.onModeSelected(mode)
                encodeVm.generateMatrixPages()
                withTimeout(20_000) {
                    while (encodeVm.uiState.value.isGenerating ||
                        (encodeVm.uiState.value.generatedPages.isEmpty() &&
                            encodeVm.uiState.value.errorMessage == null)
                    ) {
                        Shadows.shadowOf(Looper.getMainLooper()).idle()
                        delay(25)
                    }
                }
                Shadows.shadowOf(Looper.getMainLooper()).idle()

                val encodeState = encodeVm.uiState.value
                assertNull("Encode error (mode=${mode.code}): ${encodeState.errorMessage}", encodeState.errorMessage)
                val encodedDoc = encodeState.generatedDoc!!
                assertTrue(encodeState.generatedPages.isNotEmpty())

                // Export generated Bitmaps to actual PNG files and feed their URIs into DecodeViewModel
                val pngFiles = encodeState.generatedPages.map { pageUi ->
                    File(context.cacheDir, pageUi.exportName).also { png ->
                        png.outputStream().use { out ->
                            assertTrue(pageUi.bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                        }
                    }
                }

                try {
                    val decodeVm = com.example.kotp.ui.DecodeViewModel(repository)
                    decodeVm.decodeGalleryUris(context, pngFiles.map { Uri.fromFile(it) })

                    withTimeout(30_000) {
                        while (decodeVm.uiState.value.isDecoding ||
                            (decodeVm.uiState.value.newlyCompletedDocId == null &&
                                decodeVm.uiState.value.lastErrorMessage == null)
                        ) {
                            Shadows.shadowOf(Looper.getMainLooper()).idle()
                            delay(25)
                        }
                    }
                    Shadows.shadowOf(Looper.getMainLooper()).idle()

                    val decodeState = decodeVm.uiState.value
                    assertNull(
                        "Decode error (mode=${mode.code}): ${decodeState.lastErrorMessage}",
                        decodeState.lastErrorMessage
                    )
                    val docId = decodeState.newlyCompletedDocId
                    assertNotNull("Expected restored document ID in Room DB for mode=${mode.code}", docId)

                    val savedEntity = decodeVm.getDocumentById(docId!!)
                    assertNotNull(savedEntity)
                    assertEquals(sourceFile.name, savedEntity!!.filename)
                    assertEquals(originalBytes.size, savedEntity.rawSizeBytes)
                    assertEquals(encodedDoc.sha256PrefixHex, savedEntity.sha256PrefixHex)
                    assertEquals(encodedDoc.pages.size, savedEntity.totalPages)
                    assertEquals(originalText, savedEntity.markdownContent)
                    assertArrayEquals(originalBytes, savedEntity.markdownContent.toByteArray(Charsets.UTF_8))

                    println(
                        "E2E_VERIFY mode=${mode.code}(${mode.shortLabel}) " +
                            "raw=${originalBytes.size}B zstd=${encodedDoc.compressedSizeBytes}B " +
                            "pages=${encodedDoc.pages.size} pngBytes=${pngFiles.sumOf { it.length() }} " +
                            "sha256=${savedEntity.sha256PrefixHex.take(12)} rsFixed=${savedEntity.rsCorrectedBytes}B"
                    )
                } finally {
                    pngFiles.forEach { it.delete() }
                }
            }
        } finally {
            db.close()
            generatedFallbackFile?.delete()
        }
    }
}

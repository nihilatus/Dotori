package com.example.kotp

import com.example.kotp.protocol.CellMode
import com.example.kotp.protocol.CompressionType
import com.example.kotp.protocol.DecodedPage
import com.example.kotp.protocol.KotpChecksums
import com.example.kotp.protocol.KotpProtocol
import com.example.kotp.protocol.KotpSpec
import com.example.kotp.vision.GrayImage
import com.example.kotp.vision.KotpOpticalDecoder
import com.example.kotp.vision.KotpRenderer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import kotlin.random.Random

/**
 * KOTP v2.0 Rust 編碼端 → Android Kotlin 純 JVM 光學解碼端跨語言端到端驗收測試。
 *
 * 執行前請先以 Rust 產出固定交接目錄（不綁進日常 Gradle build）：
 * ```bash
 * cargo run --manifest-path kotp-encoder/Cargo.toml --example generate_cross_test_artifacts -- cross_test_artifacts
 * ```
 * 再執行本純 JVM 測試（不需模擬器）：
 * ```bash
 * ./gradlew :app:testDebugUnitTest --tests com.example.kotp.RustCrossDecodeTest
 * ```
 *
 * 於 GitHub Actions 跨語言驗證 CI 中可設定 `KOTP_REQUIRE_CROSS_ARTIFACTS=1`
 * （或 `-Dkotp.requireCrossArtifacts=true`），確保缺件時立即紅燈失敗。
 */
class RustCrossDecodeTest {

    @Test
    fun `Rust cross-language manifest covers all 3 modes, Raw and Deflate, Auto fallback, multipage shuffle, and glare whiteout`() {
        val loaded = loadManifestOrHandleMissing() ?: return
        assertManifestCoverage(loaded.manifest)
    }

    @Test
    fun `Rust generated PGMs decode losslessly through full Kotlin optical pipeline with byte-for-byte parity`() {
        val loaded = loadManifestOrHandleMissing() ?: return
        verifyAllManifestCasesLossless(loaded.artifactsDir, loaded.manifest)
    }

    @Test
    fun `Rust generated PGMs survive 5 percent local whiteout glare occlusion via Reed-Solomon`() {
        val loaded = loadManifestOrHandleMissing() ?: return
        verifyAllManifestCasesWithWhiteout(loaded.artifactsDir, loaded.manifest)
    }

    @Test
    fun `cross-test harness self-check validates JSON manifest parser, shuffled multipage reassembly, and 5 percent whiteout`() {
        val tempDir = createTempDirCompat("kotp_cross_harness_self_check")
        try {
            File(tempDir, "inputs").mkdirs()
            File(tempDir, "pgms").mkdirs()

            // 1. 建構 3 頁亂序重組樣本（Mode 0 + Raw）與 1 頁含 5% 塗白樣本（Mode 1 + Deflate）
            val multiRaw = buildString {
                repeat(45) { idx ->
                    append("### 條目 %02d：日文テスト與繁體中文「全形」✨\n".format(idx + 1))
                    append("驗證跨頁亂序重組與逐 byte 還原（index=%04d）。\n\n".format(idx))
                }
            }.toByteArray(Charsets.UTF_8)
            val cjkSingle = "# 筆記_テスト\n- 「全形符號」『二重括弧』✨✅🚀\n".repeat(40).toByteArray(Charsets.UTF_8)

            val docMulti = KotpProtocol.encodeDocument(
                filename = "多頁自檢_テスト.md",
                rawContent = multiRaw,
                mode = CellMode.ROBUST,
                transferId = 0x9101_A0B1_C2D3_5101uL.toLong(),
                compressionType = CompressionType.RAW
            )
            val docGlareM1 = KotpProtocol.encodeDocument(
                filename = "反光自檢_筆記.md",
                rawContent = cjkSingle,
                mode = CellMode.GOLDEN,
                transferId = 0x5102_B1C2_D3E4_5102L,
                compressionType = CompressionType.DEFLATE
            )
            val docGlareM0 = KotpProtocol.encodeDocument(
                filename = "穩健反光自檢_筆記.md",
                rawContent = cjkSingle,
                mode = CellMode.ROBUST,
                transferId = 0xF103_C2D3_E4F5_5103uL.toLong(),
                compressionType = CompressionType.DEFLATE
            )

            fun writeCaseFiles(
                caseId: String,
                category: String,
                raw: ByteArray,
                doc: com.example.kotp.protocol.EncodedDocument,
                reqComp: String,
                actComp: Int,
                shuffle: Boolean,
                glare: Boolean
            ): String {
                val srcRel = "inputs/$caseId.bin"
                File(tempDir, srcRel).writeBytes(raw)
                val pgmRels = doc.pages.map { page ->
                    val rel = "pgms/${caseId}_p%02d_of_%02d.pgm".format(
                        page.header.pageIndex + 1,
                        page.header.totalPages
                    )
                    val gray = KotpRenderer.renderPageToGrayImage(page)
                    File(tempDir, rel).writeBytes(encodePgmP5(gray))
                    rel
                }
                val pgmJson = pgmRels.joinToString(", ") { "\"${jsonEscape(it)}\"" }
                return """
                    {
                      "case_id": "${jsonEscape(caseId)}",
                      "category": "$category",
                      "filename": "${jsonEscape(doc.filename)}",
                      "source_path": "${jsonEscape(srcRel)}",
                      "raw_size": ${raw.size},
                      "inner_stream_size": ${doc.compressedSizeBytes},
                      "sha256": "${sha256Hex(raw)}",
                      "sha256_prefix": "${doc.sha256PrefixHex}",
                      "cell_mode": ${doc.cellMode.code},
                      "requested_compression": "$reqComp",
                      "actual_compression_type": $actComp,
                      "transfer_id_hex": "${KotpSpec.formatTransferId(doc.transferId)}",
                      "stream_crc32": ${doc.pages.first().header.streamCrc32},
                      "expected_pages": ${doc.pages.size},
                      "shuffle_pages": $shuffle,
                      "verify_glare_whiteout": $glare,
                      "pgm_files": [$pgmJson]
                    }
                """.trimIndent()
            }

            val manifestJson = """
                {
                  "schema_version": 2,
                  "generator": "kotp-self-check",
                  "cases": [
                    ${writeCaseFiles("self_multi", "multipage", multiRaw, docMulti, "raw", 0, shuffle = true, glare = false)},
                    ${writeCaseFiles("self_glare_m1", "cjk_md", cjkSingle, docGlareM1, "deflate", 1, shuffle = false, glare = true)},
                    ${writeCaseFiles("self_glare_m0", "cjk_md", cjkSingle, docGlareM0, "deflate", 1, shuffle = false, glare = true)}
                  ]
                }
            """.trimIndent()

            val manifestFile = File(tempDir, "manifest.json").apply { writeText(manifestJson, Charsets.UTF_8) }
            val parsed = parseManifest(manifestFile.readText(Charsets.UTF_8))
            assertEquals(2, parsed.schemaVersion)
            assertEquals(3, parsed.cases.size)

            verifyAllManifestCasesLossless(tempDir, parsed)
            verifyAllManifestCasesWithWhiteout(tempDir, parsed)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // ==================== 核心驗證邏輯 ====================

    private fun assertManifestCoverage(manifest: CrossManifest) {
        assertEquals("Unsupported manifest schema_version", 2, manifest.schemaVersion)
        assertTrue("Manifest contains zero test cases", manifest.cases.isNotEmpty())

        val modes = manifest.cases.map { it.cellMode }.toSet()
        assertTrue("Missing Mode 0 (Robust 5x5) in manifest: $modes", 0 in modes)
        assertTrue("Missing Mode 1 (Standard 4x4) in manifest: $modes", 1 in modes)
        assertTrue("Missing Mode 2 (Dense 3x3) in manifest: $modes", 2 in modes)

        val actualCompressions = manifest.cases.map { it.actualCompressionType }.toSet()
        assertTrue("Missing Raw (0x00) compression case", CompressionType.RAW.code in actualCompressions)
        assertTrue("Missing Deflate (0x01) compression case", CompressionType.DEFLATE.code in actualCompressions)

        // 驗證三種模式各有覆蓋，且 Raw 與 Deflate 均有涵蓋
        for (mode in listOf(0, 1, 2)) {
            val modeComps = manifest.cases.filter { it.cellMode == mode }.map { it.actualCompressionType }.toSet()
            assertTrue(
                "Mode $mode should cover both Raw (0) and Deflate (1), actual=$modeComps",
                CompressionType.RAW.code in modeComps && CompressionType.DEFLATE.code in modeComps
            )
        }

        // 驗證 5 類情境皆有覆蓋
        val categories = manifest.cases.map { it.category }.toSet()
        assertTrue("Missing 'tiny' category", "tiny" in categories)
        assertTrue("Missing 'cjk_md' category", "cjk_md" in categories)
        assertTrue("Missing 'multipage' category", "multipage" in categories)
        assertTrue("Missing 'incompressible' category", "incompressible" in categories)

        // 驗證包含 UTF-8 中/日文檔名
        assertTrue(
            "Manifest must include at least one non-ASCII UTF-8 CJK filename",
            manifest.cases.any { c -> c.filename.any { it.code > 0x7F } }
        )

        // 驗證至少有一個 3 頁以上且啟用亂序餵入的多頁案例
        assertTrue(
            "Manifest must include at least one multipage (>=3 pages) case with shuffle_pages=true",
            manifest.cases.any { it.expectedPages >= 3 && it.shufflePages }
        )

        // 驗證至少有一個 Auto 自動回退 Raw (0x00) 的高熵案例
        assertTrue(
            "Manifest must include an incompressible Auto->Raw fallback case",
            manifest.cases.any {
                it.requestedCompression == "auto" && it.actualCompressionType == CompressionType.RAW.code
            }
        )

        // 驗證至少有一個 5% 塗白抗性測試案例
        assertTrue(
            "Manifest must include at least one case with verify_glare_whiteout=true",
            manifest.cases.any { it.verifyGlareWhiteout }
        )

        // 驗證固定 64-bit transfer_id 唯一且具備合法 16 字元十六進位格式
        val transferIds = manifest.cases.map { it.transferId }
        assertEquals("Duplicate transfer_id detected in manifest", transferIds.size, transferIds.toSet().size)
        for (c in manifest.cases) {
            assertEquals("transfer_id_hex must be 16 hex chars for ${c.caseId}", 16, c.transferIdHex.length)
        }
    }

    private fun verifyAllManifestCasesLossless(artifactsDir: File, manifest: CrossManifest) {
        assertTrue("Manifest contains zero test cases", manifest.cases.isNotEmpty())

        for (spec in manifest.cases) {
            val sourceFile = File(artifactsDir, spec.sourcePath)
            assertTrue("Missing raw source file for ${spec.caseId}: ${sourceFile.path}", sourceFile.isFile)
            val expectedRawBytes = sourceFile.readBytes()

            assertEquals("raw_size mismatch for ${spec.caseId}", spec.rawSize, expectedRawBytes.size)
            assertEquals("manifest sha256 mismatch for ${spec.caseId}", spec.sha256, sha256Hex(expectedRawBytes))
            assertEquals(
                "manifest sha256_prefix mismatch for ${spec.caseId}",
                spec.sha256Prefix,
                KotpChecksums.bytesToHex(KotpChecksums.sha256Prefix8(expectedRawBytes))
            )
            assertEquals(
                "pgm_files count mismatch for ${spec.caseId}",
                spec.expectedPages,
                spec.pgmFiles.size
            )

            // 決定頁碼餵入順序：多頁且標記 shuffle_pages 時刻意打亂頁序，驗證亂序重組能力
            val feedOrder = buildPageFeedOrder(spec.expectedPages, spec.shufflePages, spec.transferId)
            val decodedPagesByIndex = LinkedHashMap<Int, DecodedPage>(spec.expectedPages)

            for (pagePos in feedOrder) {
                val pgmFile = File(artifactsDir, spec.pgmFiles[pagePos])
                assertTrue("Missing PGM file for ${spec.caseId}: ${pgmFile.path}", pgmFile.isFile)

                val gray = GrayImage.fromPgmBytes(pgmFile.readBytes())
                assertEquals("Unexpected PGM width for ${spec.caseId}", KotpSpec.CANVAS_WIDTH, gray.width)
                assertEquals("Unexpected PGM height for ${spec.caseId}", KotpSpec.CANVAS_HEIGHT, gray.height)

                val outcome = KotpOpticalDecoder.decodeGrayImage(gray)
                val header = outcome.decodedPage.header

                assertEquals("protocol version mismatch (${spec.caseId})", KotpSpec.PROTOCOL_VERSION, header.version)
                assertEquals("flags mismatch (${spec.caseId})", 0, header.flags)
                assertEquals("cell_mode mismatch (${spec.caseId})", spec.cellMode, header.cellMode.code)
                assertEquals("transfer_id mismatch (${spec.caseId})", spec.transferId, header.transferId)
                assertEquals("total_pages mismatch (${spec.caseId})", spec.expectedPages, header.totalPages)
                assertEquals("page_index mismatch (${spec.caseId})", pagePos, header.pageIndex)
                assertEquals("stream_crc32 mismatch (${spec.caseId})", spec.streamCrc32, header.streamCrc32)

                decodedPagesByIndex[header.pageIndex] = outcome.decodedPage
            }

            // 驗證內層串流第 0 byte 的壓縮型別與 manifest 一致
            val page0 = decodedPagesByIndex[0] ?: error("Missing page 0 for ${spec.caseId}")
            assertTrue("Empty chunk on page 0 for ${spec.caseId}", page0.chunkBytes.isNotEmpty())
            assertEquals(
                "actual_compression_type byte mismatch (${spec.caseId})",
                spec.actualCompressionType,
                page0.chunkBytes[0].toInt() and 0xFF
            )

            val restored = KotpProtocol.reassembleAndDecode(decodedPagesByIndex)
            assertEquals("Restored filename mismatch (${spec.caseId})", spec.filename, restored.filename)
            assertEquals("Restored length mismatch (${spec.caseId})", expectedRawBytes.size, restored.content.size)
            assertEquals("Restored SHA-256 prefix mismatch (${spec.caseId})", spec.sha256Prefix, restored.sha256PrefixHex)
            assertEquals("Restored full SHA-256 mismatch (${spec.caseId})", spec.sha256, sha256Hex(restored.content))
            assertArrayEquals("Byte-for-byte content mismatch (${spec.caseId})", expectedRawBytes, restored.content)

            println(
                "CROSS_DECODE_OK case=${spec.caseId} mode=${spec.cellMode} " +
                    "comp=${spec.requestedCompression}->0x%02X tid=0x%016X pages=${spec.expectedPages} "
                        .format(spec.actualCompressionType, spec.transferId) +
                    "order=$feedOrder bytes=${restored.content.size}"
            )
        }
    }

    private fun verifyAllManifestCasesWithWhiteout(artifactsDir: File, manifest: CrossManifest) {
        val glareCases = manifest.cases.filter { it.verifyGlareWhiteout }
        assertTrue("No case marked with verify_glare_whiteout=true in manifest", glareCases.isNotEmpty())

        for (spec in glareCases) {
            val expectedRawBytes = File(artifactsDir, spec.sourcePath).readBytes()
            val decodedPagesByIndex = LinkedHashMap<Int, DecodedPage>(spec.expectedPages)
            var totalBodyCorrected = 0

            for ((pagePos, pgmRel) in spec.pgmFiles.withIndex()) {
                val pgmFile = File(artifactsDir, pgmRel)
                assertTrue("Missing PGM file for glare test ${spec.caseId}: ${pgmFile.path}", pgmFile.isFile)

                val cleanGray = GrayImage.fromPgmBytes(pgmFile.readBytes())
                // 在有效點陣區 (1000 × 1320 = 1,320,000 px) 中央人為塗白 750 × 88 = 66,000 px（精確佔比 5.00%）
                // 模擬強反光遮擋，同時避開四角 ArUco 定位碼與最頂部 32B Header，驗證 RS 交錯能無損修復
                val whiteout = applyFivePercentMatrixWhiteout(cleanGray)
                val outcome = KotpOpticalDecoder.decodeGrayImage(whiteout)
                val decoded = outcome.decodedPage

                assertEquals("Glare test cell_mode mismatch (${spec.caseId})", spec.cellMode, decoded.header.cellMode.code)
                assertEquals("Glare test transfer_id mismatch (${spec.caseId})", spec.transferId, decoded.header.transferId)
                assertEquals("Glare test page_index mismatch (${spec.caseId})", pagePos, decoded.header.pageIndex)
                assertTrue(
                    "Expected Reed-Solomon body error correction (>0) under 5% whiteout for ${spec.caseId}",
                    decoded.bodyCorrectedBytes > 0
                )

                totalBodyCorrected += decoded.bodyCorrectedBytes
                decodedPagesByIndex[decoded.header.pageIndex] = decoded
            }

            val restored = KotpProtocol.reassembleAndDecode(decodedPagesByIndex)
            assertEquals("Glare restored filename mismatch (${spec.caseId})", spec.filename, restored.filename)
            assertEquals("Glare restored SHA-256 mismatch (${spec.caseId})", spec.sha256, sha256Hex(restored.content))
            assertArrayEquals("Glare byte-for-byte mismatch (${spec.caseId})", expectedRawBytes, restored.content)

            println(
                "CROSS_WHITEOUT_5PCT_OK case=${spec.caseId} mode=${spec.cellMode} " +
                    "tid=0x%016X rsBodyCorrectedBytes=$totalBodyCorrected bytes=${restored.content.size}"
                        .format(spec.transferId)
            )
        }
    }

    /**
     * 在 1072×1448 影像的有效點陣區（36..1035 × 36..1355，面積 1,320,000 px）內，
     * 塗白一塊 750×88 px（精確 66,000 px = 5.00% 面積）的純白（255）反光遮蔽區。
     */
    private fun applyFivePercentMatrixWhiteout(src: GrayImage): GrayImage {
        val copy = GrayImage(src.width, src.height, src.pixels.copyOf())
        val patchW = 750
        val patchH = 88
        val startX = KotpSpec.QUIET_ZONE + (KotpSpec.MATRIX_MAX_WIDTH - patchW) / 2 // 161
        val startY = KotpSpec.QUIET_ZONE + 614 // 650..737（矩陣中央帶，避開頂部 48B 標頭與四角標記）

        for (y in startY until (startY + patchH)) {
            for (x in startX until (startX + patchW)) {
                copy.set(x, y, 255)
            }
        }
        return copy
    }

    /**
     * 產生確定性的亂序頁碼序列（保證多頁時嚴格不等於原始遞增順序 0..N-1）。
     */
    private fun buildPageFeedOrder(totalPages: Int, shuffle: Boolean, transferId: Long): List<Int> {
        val sequential = (0 until totalPages).toList()
        if (!shuffle || totalPages <= 1) return sequential

        val mutable = sequential.toMutableList()
        val rng = Random(transferId xor 0x5EED_C0DE_1234L)
        mutable.shuffle(rng)
        if (mutable == sequential) {
            mutable.reverse()
        }
        return mutable
    }

    // ==================== 交接目錄定位與缺件處理 ====================

    private data class LoadedManifest(
        val artifactsDir: File,
        val manifest: CrossManifest
    )

    private fun loadManifestOrHandleMissing(): LoadedManifest? {
        val strictMode = isStrictModeEnabled()
        val dir = resolveCrossArtifactsDir()
        val manifestFile = dir?.let { File(it, "manifest.json") }

        if (dir == null || manifestFile == null || !manifestFile.isFile) {
            val searchedPaths = candidateArtifactDirs().joinToString(", ") { it.absolutePath }
            val hint = buildString {
                appendLine("找不到 Rust 跨語言測試交接產物 (cross_test_artifacts/manifest.json)。")
                appendLine("已搜尋路徑：$searchedPaths")
                appendLine("請先於專案根目錄執行以下 Rust 指令產生 PGM 與 manifest.json：")
                appendLine("  cargo run --manifest-path kotp-encoder/Cargo.toml --example generate_cross_test_artifacts -- cross_test_artifacts")
                append("接著重新執行：./gradlew :app:testDebugUnitTest --tests com.example.kotp.RustCrossDecodeTest")
            }
            if (strictMode) {
                fail("STRICT MODE (KOTP_REQUIRE_CROSS_ARTIFACTS=1) 啟用但缺少跨語言產物：\n$hint")
                return null
            } else {
                System.err.println("[RustCrossDecodeTest SKIP] $hint")
                assumeTrue(hint, false)
                return null
            }
        }

        val content = manifestFile.readText(Charsets.UTF_8)
        if (content.isBlank()) {
            fail("交接清單 ${manifestFile.absolutePath} 為空，請重新執行 Rust 產圖工具。")
        }

        val manifest = parseManifest(content)
        if (manifest.cases.isEmpty()) {
            fail("交接清單 ${manifestFile.absolutePath} 不含任何測試案例，請重新執行 Rust 產圖工具。")
        }
        return LoadedManifest(dir, manifest)
    }

    private fun isStrictModeEnabled(): Boolean {
        val prop = System.getProperty("kotp.requireCrossArtifacts")?.trim()?.lowercase()
        val env = System.getenv("KOTP_REQUIRE_CROSS_ARTIFACTS")?.trim()?.lowercase()
        return prop == "true" || prop == "1" || env == "true" || env == "1"
    }

    private fun candidateArtifactDirs(): List<File> {
        val explicit = System.getProperty("kotp.crossArtifactsDir")?.takeIf { it.isNotBlank() }
            ?: System.getenv("KOTP_CROSS_ARTIFACTS_DIR")?.takeIf { it.isNotBlank() }
        if (explicit != null) {
            return listOf(File(explicit))
        }
        return listOf(
            File("cross_test_artifacts"),
            File("../cross_test_artifacts")
        )
    }

    private fun resolveCrossArtifactsDir(): File? =
        candidateArtifactDirs().firstOrNull { File(it, "manifest.json").isFile }

    // ==================== Manifest 資料模型與純 Kotlin JSON 解析器 ====================

    private data class CrossManifest(
        val schemaVersion: Int,
        val generator: String,
        val cases: List<CrossCaseSpec>
    )

    private data class CrossCaseSpec(
        val caseId: String,
        val category: String,
        val filename: String,
        val sourcePath: String,
        val rawSize: Int,
        val innerStreamSize: Int,
        val sha256: String,
        val sha256Prefix: String,
        val cellMode: Int,
        val requestedCompression: String,
        val actualCompressionType: Int,
        val transferIdHex: String,
        val transferId: Long,
        val streamCrc32: Long,
        val expectedPages: Int,
        val shufflePages: Boolean,
        val verifyGlareWhiteout: Boolean,
        val pgmFiles: List<String>
    )

    private fun parseManifest(jsonText: String): CrossManifest {
        val root = MiniJsonParser(jsonText).parseObject()
        val schemaVersion = root.requireLong("schema_version").toInt()
        val generator = root.requireString("generator")
        val casesArray = root.requireList("cases")
        val cases = casesArray.map { entry ->
            @Suppress("UNCHECKED_CAST")
            val obj = entry as? Map<String, Any?>
                ?: error("Each item in 'cases' must be a JSON object")
            val pgmList = obj.requireList("pgm_files").map { p ->
                p as? String ?: error("pgm_files entry must be a string")
            }
            val transferIdHex = obj.requireString("transfer_id_hex")
            CrossCaseSpec(
                caseId = obj.requireString("case_id"),
                category = obj.requireString("category"),
                filename = obj.requireString("filename"),
                sourcePath = obj.requireString("source_path"),
                rawSize = obj.requireLong("raw_size").toInt(),
                innerStreamSize = obj.requireLong("inner_stream_size").toInt(),
                sha256 = obj.requireString("sha256"),
                sha256Prefix = obj.requireString("sha256_prefix"),
                cellMode = obj.requireLong("cell_mode").toInt(),
                requestedCompression = obj.requireString("requested_compression"),
                actualCompressionType = obj.requireLong("actual_compression_type").toInt(),
                transferIdHex = transferIdHex,
                transferId = java.lang.Long.parseUnsignedLong(transferIdHex, 16),
                streamCrc32 = obj.requireLong("stream_crc32"),
                expectedPages = obj.requireLong("expected_pages").toInt(),
                shufflePages = obj.requireBoolean("shuffle_pages"),
                verifyGlareWhiteout = obj.requireBoolean("verify_glare_whiteout"),
                pgmFiles = pgmList
            )
        }
        return CrossManifest(schemaVersion, generator, cases)
    }

    private fun Map<String, Any?>.requireString(key: String): String =
        this[key] as? String ?: error("Missing or invalid string field '$key' in manifest.json")

    private fun Map<String, Any?>.requireLong(key: String): Long =
        (this[key] as? Number)?.toLong() ?: error("Missing or invalid integer field '$key' in manifest.json")

    private fun Map<String, Any?>.requireBoolean(key: String): Boolean =
        this[key] as? Boolean ?: error("Missing or invalid boolean field '$key' in manifest.json")

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.requireList(key: String): List<Any?> =
        this[key] as? List<Any?> ?: error("Missing or invalid array field '$key' in manifest.json")

    /**
     * 零依賴 RFC 8259 JSON 解析器（避免 Android 純 JVM 測試觸發 `org.json` stub 例外）。
     */
    private class MiniJsonParser(private val src: String) {
        private var pos: Int = 0

        fun parseObject(): Map<String, Any?> {
            skipWhitespace()
            val value = parseValue()
            skipWhitespace()
            require(pos == src.length) { "Unexpected trailing JSON content at index $pos" }
            @Suppress("UNCHECKED_CAST")
            return value as? Map<String, Any?> ?: error("Root JSON value must be an object")
        }

        private fun parseValue(): Any? {
            skipWhitespace()
            require(pos < src.length) { "Unexpected end of JSON input" }
            return when (val ch = src[pos]) {
                '{' -> parseObj()
                '[' -> parseArr()
                '"' -> parseStr()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> error("Unexpected JSON token '$ch' at index $pos")
            }
        }

        private fun parseObj(): Map<String, Any?> {
            expect('{')
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                val key = parseStr()
                skipWhitespace()
                expect(':')
                val value = parseValue()
                map[key] = value
                skipWhitespace()
                when (val ch = peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> error("Expected ',' or '}' in JSON object at index $pos, got '$ch'")
                }
            }
        }

        private fun parseArr(): List<Any?> {
            expect('[')
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWhitespace()
                when (val ch = peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> error("Expected ',' or ']' in JSON array at index $pos, got '$ch'")
                }
            }
        }

        private fun parseStr(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        require(pos < src.length) { "Unterminated escape sequence in JSON string" }
                        when (val esc = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                require(pos + 4 <= src.length) { "Incomplete \\u escape in JSON string" }
                                val code = src.substring(pos, pos + 4).toInt(16)
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> error("Invalid JSON escape '\\$esc' at index ${pos - 1}")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            error("Unterminated JSON string")
        }

        private fun parseLiteral(literal: String, result: Any?): Any? {
            require(src.startsWith(literal, pos)) { "Invalid JSON literal at index $pos" }
            pos += literal.length
            return result
        }

        private fun parseNumber(): Number {
            val start = pos
            if (src[pos] == '-') pos++
            while (pos < src.length && src[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < src.length && src[pos] == '.') {
                isFloat = true
                pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            val token = src.substring(start, pos)
            return if (isFloat) token.toDouble() else token.toLong()
        }

        private fun skipWhitespace() {
            while (pos < src.length && src[pos] in charArrayOf(' ', '\n', '\r', '\t')) {
                pos++
            }
        }

        private fun peek(): Char {
            require(pos < src.length) { "Unexpected end of JSON input" }
            return src[pos]
        }

        private fun expect(expected: Char) {
            require(pos < src.length && src[pos] == expected) {
                "Expected '$expected' at index $pos"
            }
            pos++
        }
    }

    // ==================== 測試輔助函式 ====================

    private fun sha256Hex(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        return KotpChecksums.bytesToHex(digest)
    }

    private fun encodePgmP5(image: GrayImage): ByteArray {
        val header = "P5\n${image.width} ${image.height}\n255\n".toByteArray(Charsets.US_ASCII)
        val out = ByteArrayOutputStream(header.size + image.pixels.size)
        out.write(header)
        out.write(image.pixels)
        return out.toByteArray()
    }

    private fun jsonEscape(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun createTempDirCompat(prefix: String): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "${prefix}_${System.nanoTime()}")
        assertTrue("Failed to create temp directory ${dir.path}", dir.mkdirs())
        return dir
    }
}

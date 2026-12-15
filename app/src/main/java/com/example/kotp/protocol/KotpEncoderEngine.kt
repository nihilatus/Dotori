package com.example.kotp.protocol

import com.example.kotp.nativebridge.RustKotpJni
import com.example.kotp.vision.GrayImage
import com.example.kotp.vision.KotpRenderer
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.Deflater

/**
 * 目前生效的生圖編碼引擎後端識別。
 */
enum class EncoderBackend(val displayTag: String) {
    RUST_NATIVE("RUST ENGINE"),
    KOTLIN_FALLBACK("FALLBACK ENGINE")
}

/**
 * 統一對齊 Rust `kotp-encoder` 的零依賴壓縮策略。
 */
enum class EncoderCompressionMode(val jniCode: Int) {
    /** 自動擇優：優先 RFC 1950 Zlib/Deflate (0x01)，若體積未縮小則自動退回 Raw (0x00)。 */
    AUTO(RustKotpJni.COMP_AUTO),
    RAW(RustKotpJni.COMP_RAW),
    DEFLATE(RustKotpJni.COMP_DEFLATE)
}

data class PageEstimate(
    val innerStreamSizeBytes: Int,
    val totalPages: Int,
    val compressionType: CompressionType,
    val backend: EncoderBackend
)

data class DocumentEncodeMeta(
    val filename: String,
    val rawSizeBytes: Int,
    val innerStreamSizeBytes: Int,
    val compressionType: CompressionType,
    val cellMode: CellMode,
    val totalPages: Int,
    val streamCrc32: Long,
    val transferId: Long,
    val sha256PrefixHex: String,
    val backend: EncoderBackend
)

data class RenderedGrayPage(
    val header: KotpPageHeader,
    val grayImage: GrayImage
)

/**
 * 延遲單頁渲染工作階段（對應 Rust `LazyEncodedDocument`），使用完畢務必透過 `use {}` 關閉釋放原生記憶體。
 */
interface KotpEncodeSession : Closeable {
    val meta: DocumentEncodeMeta

    fun renderPageGray(pageIndex: Int): RenderedGrayPage

    fun encodePageBytes(pageIndex: Int): ByteArray
}

/**
 * Android KOTP v2.0 統一編碼與生圖入口：
 * - 優先使用原生 Rust `kotp-encoder`（經由 `libkotp_encoder_jni.so`）作為單一真相來源。
 * - 若設定嚴格旗標（`-Dkotp.requireRustEncoder=true` 或 `KOTP_REQUIRE_RUST_ENCODER=1`），
 *   缺少 `.so` 時會立即拋出錯誤，確保 CI 驗收與正式 APK 必跑 Rust 引擎。
 * - 於無 Rust/NDK 的預覽容器（如 AI Studio 雲端預覽尚未含 `.so` 時）提供凍結版相容備援，避免建置或預覽中斷。
 */
object KotpEncoderEngine {
    private val fallbackRandom = SecureRandom()

    fun isStrictRustRequired(): Boolean {
        val prop = System.getProperty("kotp.requireRustEncoder")?.trim()?.lowercase()
        val env = System.getenv("KOTP_REQUIRE_RUST_ENCODER")?.trim()?.lowercase()
        return prop == "true" || prop == "1" || env == "true" || env == "1"
    }

    val isRustNativeAvailable: Boolean
        get() = RustKotpJni.isLoaded

    val activeBackend: EncoderBackend
        get() = if (RustKotpJni.isLoaded) {
            EncoderBackend.RUST_NATIVE
        } else {
            EncoderBackend.KOTLIN_FALLBACK
        }

    val rustNativeVersion: String?
        get() = RustKotpJni.nativeVersionOrNull

    private fun resolveBackend(): EncoderBackend {
        if (RustKotpJni.isLoaded) {
            return EncoderBackend.RUST_NATIVE
        }
        if (isStrictRustRequired()) {
            throw KotpProtocolException(
                "嚴格模式（kotp.requireRustEncoder=true）已啟用，但無法載入 Rust 原生引擎：${RustKotpJni.loadErrorMessage}"
            )
        }
        return EncoderBackend.KOTLIN_FALLBACK
    }

    fun estimatePages(
        filename: String,
        rawContent: ByteArray,
        mode: CellMode,
        compression: EncoderCompressionMode = EncoderCompressionMode.AUTO
    ): PageEstimate {
        val safeName = filename.trim().ifEmpty { "notes.md" }.take(80)
        return when (resolveBackend()) {
            EncoderBackend.RUST_NATIVE -> {
                val res = RustKotpJni.nativeEstimate(
                    filenameUtf8 = safeName.toByteArray(Charsets.UTF_8),
                    rawContent = rawContent,
                    modeCode = mode.code,
                    compressionCode = compression.jniCode
                )
                require(res.size >= 3) { "Rust JNI nativeEstimate 回傳長度異常：${res.size}" }
                val compType = CompressionType.fromCode(res[2].toInt())
                    ?: throw KotpProtocolException("Rust 回傳未知壓縮型別：${res[2]}")
                PageEstimate(
                    innerStreamSizeBytes = res[0].toInt(),
                    totalPages = res[1].toInt(),
                    compressionType = compType,
                    backend = EncoderBackend.RUST_NATIVE
                )
            }

            EncoderBackend.KOTLIN_FALLBACK -> {
                val (compType, innerSize) = estimateFallbackInnerStream(safeName, rawContent, compression)
                val pages = maxOf(1, (innerSize + mode.maxPayloadPerPage - 1) / mode.maxPayloadPerPage)
                PageEstimate(
                    innerStreamSizeBytes = innerSize,
                    totalPages = pages,
                    compressionType = compType,
                    backend = EncoderBackend.KOTLIN_FALLBACK
                )
            }
        }
    }

    fun openSession(
        filename: String,
        rawContent: ByteArray,
        mode: CellMode = CellMode.GOLDEN,
        compression: EncoderCompressionMode = EncoderCompressionMode.AUTO,
        transferId: Long? = null
    ): KotpEncodeSession {
        return when (resolveBackend()) {
            EncoderBackend.RUST_NATIVE -> RustNativeEncodeSession.open(
                filename = filename,
                rawContent = rawContent,
                mode = mode,
                compression = compression,
                transferId = transferId
            )

            EncoderBackend.KOTLIN_FALLBACK -> KotlinFallbackEncodeSession.open(
                filename = filename,
                rawContent = rawContent,
                mode = mode,
                compression = compression,
                transferId = transferId ?: fallbackRandom.nextLong()
            )
        }
    }

    fun encodeToDocument(
        filename: String,
        rawContent: ByteArray,
        mode: CellMode = CellMode.GOLDEN,
        compression: EncoderCompressionMode = EncoderCompressionMode.AUTO,
        transferId: Long? = null
    ): EncodedDocument {
        return openSession(filename, rawContent, mode, compression, transferId).use { session ->
            val m = session.meta
            val pages = (0 until m.totalPages).map { idx ->
                val pageBytes = session.encodePageBytes(idx)
                val (header, _) = KotpProtocol.decodeHeader(pageBytes)
                EncodedPage(header = header, pageBytes = pageBytes, filename = m.filename)
            }
            EncodedDocument(
                filename = m.filename,
                rawSizeBytes = m.rawSizeBytes,
                compressedSizeBytes = m.innerStreamSizeBytes,
                sha256PrefixHex = m.sha256PrefixHex,
                transferId = m.transferId,
                cellMode = m.cellMode,
                pages = pages
            )
        }
    }

    private fun estimateFallbackInnerStream(
        filename: String,
        rawContent: ByteArray,
        compression: EncoderCompressionMode
    ): Pair<CompressionType, Int> {
        val container = KotpProtocol.packFileContainer(filename, rawContent)
        return when (compression) {
            EncoderCompressionMode.RAW -> CompressionType.RAW to (1 + container.size)
            EncoderCompressionMode.DEFLATE -> CompressionType.DEFLATE to (1 + deflateZlibCompat(container).size)
            EncoderCompressionMode.AUTO -> {
                val deflated = deflateZlibCompat(container)
                if (deflated.size < container.size) {
                    CompressionType.DEFLATE to (1 + deflated.size)
                } else {
                    CompressionType.RAW to (1 + container.size)
                }
            }
        }
    }

    internal fun chooseFallbackCompression(
        filename: String,
        rawContent: ByteArray,
        compression: EncoderCompressionMode
    ): CompressionType {
        return when (compression) {
            EncoderCompressionMode.RAW -> CompressionType.RAW
            EncoderCompressionMode.DEFLATE -> CompressionType.DEFLATE
            EncoderCompressionMode.AUTO -> {
                val container = KotpProtocol.packFileContainer(filename, rawContent)
                val deflated = deflateZlibCompat(container)
                if (deflated.size < container.size) CompressionType.DEFLATE else CompressionType.RAW
            }
        }
    }

    private fun deflateZlibCompat(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
        try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream(input.size)
            val buf = ByteArray(4096)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) out.write(buf, 0, n)
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }
}

private class RustNativeEncodeSession private constructor(
    handle: Long,
    override val meta: DocumentEncodeMeta
) : KotpEncodeSession {
    private val handleRef = AtomicLong(handle)

    private fun requireHandle(): Long {
        val h = handleRef.get()
        if (h == 0L) {
            throw KotpProtocolException("Rust 編碼工作階段已釋放")
        }
        return h
    }

    override fun renderPageGray(pageIndex: Int): RenderedGrayPage {
        val h = requireHandle()
        val pixels = ByteArray(KotpSpec.CANVAS_WIDTH * KotpSpec.CANVAS_HEIGHT)
        val pageInfo = RustKotpJni.nativeRenderPageGray(h, pageIndex, pixels)
        require(pageInfo.size >= 2) { "Rust JNI nativeRenderPageGray 回傳長度異常：${pageInfo.size}" }

        val header = KotpPageHeader(
            version = KotpSpec.PROTOCOL_VERSION,
            cellMode = meta.cellMode,
            flags = KotpSpec.DEFAULT_FLAGS.toInt() and 0xFF,
            transferId = meta.transferId,
            pageIndex = pageIndex,
            totalPages = meta.totalPages,
            chunkLen = pageInfo[0].toInt(),
            streamCrc32 = meta.streamCrc32,
            headerCrc32 = pageInfo[1] and 0xFFFF_FFFFL
        )
        return RenderedGrayPage(
            header = header,
            grayImage = GrayImage(KotpSpec.CANVAS_WIDTH, KotpSpec.CANVAS_HEIGHT, pixels)
        )
    }

    override fun encodePageBytes(pageIndex: Int): ByteArray {
        val h = requireHandle()
        return RustKotpJni.nativeEncodePageBytes(h, pageIndex)
    }

    override fun close() {
        val h = handleRef.getAndSet(0L)
        if (h != 0L) {
            RustKotpJni.nativeFree(h)
        }
    }

    companion object {
        private const val DOC_META_BYTES = 32

        fun open(
            filename: String,
            rawContent: ByteArray,
            mode: CellMode,
            compression: EncoderCompressionMode,
            transferId: Long?
        ): RustNativeEncodeSession {
            val handle = RustKotpJni.nativePrepare(
                filenameUtf8 = filename.toByteArray(Charsets.UTF_8),
                rawContent = rawContent,
                modeCode = mode.code,
                compressionCode = compression.jniCode,
                hasTransferId = transferId != null,
                transferId = transferId ?: 0L
            )
            if (handle == 0L) {
                throw KotpProtocolException("建立 Rust 編碼工作階段失敗")
            }
            try {
                val metaBytes = RustKotpJni.nativeGetDocumentMeta(handle)
                if (metaBytes.size != DOC_META_BYTES) {
                    throw KotpProtocolException("Rust 文件摘要長度異常：${metaBytes.size}")
                }
                val buf = ByteBuffer.wrap(metaBytes).order(ByteOrder.BIG_ENDIAN)
                val rawSize = buf.int
                val innerStreamSize = buf.int
                val compCode = buf.get().toInt() and 0xFF
                val modeCode = buf.get().toInt() and 0xFF
                val totalPages = buf.get().toInt() and 0xFF
                buf.get() // reserved flags byte
                val streamCrc32 = buf.int.toLong() and 0xFFFF_FFFFL
                val actualTransferId = buf.long
                val shaPrefix = ByteArray(8)
                buf.get(shaPrefix)

                val actualMode = CellMode.fromCode(modeCode)
                    ?: throw KotpProtocolException("Rust 回傳未知密度模式：$modeCode")
                val actualComp = CompressionType.fromCode(compCode)
                    ?: throw KotpProtocolException("Rust 回傳未知壓縮型別：$compCode")

                val docMeta = DocumentEncodeMeta(
                    filename = filename,
                    rawSizeBytes = rawSize,
                    innerStreamSizeBytes = innerStreamSize,
                    compressionType = actualComp,
                    cellMode = actualMode,
                    totalPages = totalPages,
                    streamCrc32 = streamCrc32,
                    transferId = actualTransferId,
                    sha256PrefixHex = KotpChecksums.bytesToHex(shaPrefix),
                    backend = EncoderBackend.RUST_NATIVE
                )
                return RustNativeEncodeSession(handle, docMeta)
            } catch (t: Throwable) {
                RustKotpJni.nativeFree(handle)
                throw t
            }
        }
    }
}

private class KotlinFallbackEncodeSession private constructor(
    private val doc: EncodedDocument,
    override val meta: DocumentEncodeMeta
) : KotpEncodeSession {

    override fun renderPageGray(pageIndex: Int): RenderedGrayPage {
        val page = doc.pages.getOrNull(pageIndex)
            ?: throw KotpProtocolException("頁碼 $pageIndex 超出有效範圍（總頁數 ${doc.pages.size}）")
        return RenderedGrayPage(
            header = page.header,
            grayImage = KotpRenderer.renderPageToGrayImage(page)
        )
    }

    override fun encodePageBytes(pageIndex: Int): ByteArray {
        val page = doc.pages.getOrNull(pageIndex)
            ?: throw KotpProtocolException("頁碼 $pageIndex 超出有效範圍（總頁數 ${doc.pages.size}）")
        return page.pageBytes.copyOf()
    }

    override fun close() = Unit

    companion object {
        fun open(
            filename: String,
            rawContent: ByteArray,
            mode: CellMode,
            compression: EncoderCompressionMode,
            transferId: Long
        ): KotlinFallbackEncodeSession {
            val compType = KotpEncoderEngine.chooseFallbackCompression(filename, rawContent, compression)
            val doc = KotpProtocol.encodeDocument(
                filename = filename,
                rawContent = rawContent,
                mode = mode,
                transferId = transferId,
                compressionType = compType
            )
            val firstHeader = doc.pages.first().header
            val meta = DocumentEncodeMeta(
                filename = doc.filename,
                rawSizeBytes = doc.rawSizeBytes,
                innerStreamSizeBytes = doc.compressedSizeBytes,
                compressionType = compType,
                cellMode = doc.cellMode,
                totalPages = doc.pages.size,
                streamCrc32 = firstHeader.streamCrc32,
                transferId = doc.transferId,
                sha256PrefixHex = doc.sha256PrefixHex,
                backend = EncoderBackend.KOTLIN_FALLBACK
            )
            return KotlinFallbackEncodeSession(doc, meta)
        }
    }
}

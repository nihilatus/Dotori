package com.example.kotp.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.kotp.protocol.CellMode
import com.example.kotp.protocol.EncodedDocument
import com.example.kotp.protocol.KotpProtocol
import com.example.kotp.protocol.KotpSpec
import com.example.kotp.storage.KotpStorageHelper
import com.example.kotp.vision.KotpRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class GeneratedPageUi(
    val pageIndex: Int,
    val totalPages: Int,
    val exportName: String,
    val bitmap: Bitmap
)

data class EncodeUiState(
    val filename: String = "notes.md",
    val markdownContent: String = "",
    val selectedMode: CellMode = CellMode.GOLDEN,
    val rawBytesCount: Int = 0,
    val estimatedCompressedBytes: Int = 0,
    val estimatedPages: Int = 0,
    val isGenerating: Boolean = false,
    val isExporting: Boolean = false,
    val generatedDoc: EncodedDocument? = null,
    val generatedPages: List<GeneratedPageUi> = emptyList(),
    val statusMessage: String? = null,
    val errorMessage: String? = null
)

class EncodeViewModel : ViewModel() {
    private val _uiState = MutableStateFlow(EncodeUiState())
    val uiState: StateFlow<EncodeUiState> = _uiState.asStateFlow()

    private var estimateJob: Job? = null

    fun onFilenameChange(name: String) {
        _uiState.update { it.copy(filename = name, errorMessage = null) }
        scheduleEstimate()
    }

    fun onMarkdownContentChange(content: String) {
        val bytes = content.toByteArray(Charsets.UTF_8).size
        _uiState.update {
            it.copy(
                markdownContent = content,
                rawBytesCount = bytes,
                errorMessage = null
            )
        }
        scheduleEstimate()
    }

    fun onModeSelected(mode: CellMode) {
        _uiState.update { it.copy(selectedMode = mode, errorMessage = null) }
        scheduleEstimate()
    }

    fun clearInput() {
        estimateJob?.cancel()
        _uiState.update {
            it.copy(
                filename = "notes.md",
                markdownContent = "",
                rawBytesCount = 0,
                estimatedCompressedBytes = 0,
                estimatedPages = 0,
                generatedDoc = null,
                generatedPages = emptyList(),
                errorMessage = null,
                statusMessage = null
            )
        }
    }

    fun importMarkdownUri(context: Context, uri: Uri) {
        viewModelScope.launch {
            try {
                val imported = KotpStorageHelper.readMarkdownFromUri(context, uri)
                val bytes = imported.content.toByteArray(Charsets.UTF_8).size
                _uiState.update {
                    it.copy(
                        filename = imported.filename,
                        markdownContent = imported.content,
                        rawBytesCount = bytes,
                        generatedDoc = null,
                        generatedPages = emptyList(),
                        statusMessage = "已載入 ${imported.filename}（${formatByteSize(bytes)}）",
                        errorMessage = null
                    )
                }
                scheduleEstimate()
            } catch (e: Exception) {
                _uiState.update { it.copy(errorMessage = "讀取檔案失敗：${e.message}") }
            }
        }
    }

    fun generateMatrixPages() {
        val state = _uiState.value
        if (state.markdownContent.isEmpty()) {
            _uiState.update { it.copy(errorMessage = "請先輸入 Markdown 內容或選取 .md 檔案") }
            return
        }
        val normalizedName = normalizeMarkdownFilename(state.filename)
        if (normalizedName.toByteArray(Charsets.UTF_8).size > 255) {
            _uiState.update { it.copy(errorMessage = "檔名超過 KOTP v2.0 上限 255 bytes，請縮短檔名") }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isGenerating = true, errorMessage = null, statusMessage = null) }
            try {
                val rawBytes = state.markdownContent.toByteArray(Charsets.UTF_8)
                val (doc, pagesUi) = withContext(Dispatchers.Default) {
                    val encoded = KotpProtocol.encodeDocument(
                        filename = normalizedName,
                        rawContent = rawBytes,
                        mode = state.selectedMode
                    )
                    val baseName = normalizedName.removeSuffix(".md").removeSuffix(".MD")
                    val rendered = encoded.pages.map { page ->
                        val bmp = KotpRenderer.renderPageToBitmap(page)
                        val pNum = page.header.pageIndex + 1
                        val total = page.header.totalPages
                        GeneratedPageUi(
                            pageIndex = page.header.pageIndex,
                            totalPages = total,
                            exportName = "${baseName}_KOTP_P${pNum}of${total}_M${state.selectedMode.code}.png",
                            bitmap = bmp
                        )
                    }
                    encoded to rendered
                }
                _uiState.update {
                    it.copy(
                        filename = normalizedName,
                        isGenerating = false,
                        generatedDoc = doc,
                        generatedPages = pagesUi,
                        estimatedCompressedBytes = doc.compressedSizeBytes,
                        estimatedPages = doc.pages.size,
                        statusMessage = "已生成 ${pagesUi.size} 頁（#${KotpSpec.formatTransferId(doc.transferId)} · SHA-256 ${doc.sha256PrefixHex.take(8)}）"
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isGenerating = false,
                        errorMessage = "生成點陣圖失敗：${e.message}"
                    )
                }
            }
        }
    }

    fun savePagesToGallery(context: Context, singlePageIndex: Int? = null) {
        val pages = _uiState.value.generatedPages
        val targets = if (singlePageIndex != null) {
            pages.filter { it.pageIndex == singlePageIndex }
        } else {
            pages
        }
        if (targets.isEmpty()) return

        viewModelScope.launch {
            _uiState.update { it.copy(isExporting = true, errorMessage = null) }
            try {
                val saved = KotpStorageHelper.saveBitmapsToGallery(
                    context = context,
                    pages = targets.map { it.exportName to it.bitmap }
                )
                _uiState.update {
                    it.copy(
                        isExporting = false,
                        statusMessage = "已將 $saved 張點陣圖存至相簿（Pictures/KOTP）"
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isExporting = false,
                        errorMessage = "儲存相簿失敗：${e.message}"
                    )
                }
            }
        }
    }

    fun sharePages(context: Context, singlePageIndex: Int? = null, onLaunchShare: (Intent) -> Unit) {
        val pages = _uiState.value.generatedPages
        val targets = if (singlePageIndex != null) {
            pages.filter { it.pageIndex == singlePageIndex }
        } else {
            pages
        }
        if (targets.isEmpty()) return

        viewModelScope.launch {
            _uiState.update { it.copy(isExporting = true, errorMessage = null) }
            try {
                val intent = KotpStorageHelper.buildShareImagesIntent(
                    context = context,
                    pages = targets.map { it.exportName to it.bitmap }
                )
                _uiState.update { it.copy(isExporting = false) }
                onLaunchShare(Intent.createChooser(intent, "分享 KOTP 點陣圖"))
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isExporting = false,
                        errorMessage = "準備分享失敗：${e.message}"
                    )
                }
            }
        }
    }

    fun consumeMessages() {
        _uiState.update { it.copy(statusMessage = null, errorMessage = null) }
    }

    private fun scheduleEstimate() {
        estimateJob?.cancel()
        val state = _uiState.value
        if (state.markdownContent.isEmpty()) {
            _uiState.update { it.copy(estimatedCompressedBytes = 0, estimatedPages = 0) }
            return
        }
        estimateJob = viewModelScope.launch {
            delay(180)
            val result = runCatching {
                withContext(Dispatchers.Default) {
                    val bytes = state.markdownContent.toByteArray(Charsets.UTF_8)
                    KotpProtocol.estimatePages(
                        filename = normalizeMarkdownFilename(state.filename),
                        rawContent = bytes,
                        mode = state.selectedMode
                    )
                }
            }.getOrNull()
            if (result != null) {
                _uiState.update {
                    it.copy(
                        estimatedCompressedBytes = result.first,
                        estimatedPages = result.second
                    )
                }
            }
        }
    }

    private fun normalizeMarkdownFilename(input: String): String {
        val trimmed = input.trim().ifEmpty { "notes.md" }
        return if (trimmed.endsWith(".md", ignoreCase = true)) trimmed else "$trimmed.md"
    }
}

fun formatByteSize(bytes: Int): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
    else -> "%.2f MB".format(bytes / (1024.0 * 1024.0))
}

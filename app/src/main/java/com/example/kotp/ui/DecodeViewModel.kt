package com.example.kotp.ui

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.kotp.data.DecodedDocumentEntity
import com.example.kotp.data.DocumentRepository
import com.example.kotp.protocol.CellMode
import com.example.kotp.protocol.DecodedPage
import com.example.kotp.protocol.KotpProtocol
import com.example.kotp.storage.KotpStorageHelper
import com.example.kotp.vision.GrayImage
import com.example.kotp.vision.KotpOpticalDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class TransferSessionState(
    val transferId: Int,
    val totalPages: Int,
    val cellMode: CellMode,
    val streamCrc32: Long,
    val pages: Map<Int, DecodedPage>
) {
    val receivedCount: Int get() = pages.size
    val totalCorrectedBytes: Int get() = pages.values.sumOf { it.totalCorrectedBytes }
    val isComplete: Boolean get() = pages.size == totalPages
}

data class TransferConflictState(
    val currentSession: TransferSessionState,
    val incomingPage: DecodedPage
)

data class DecodeUiState(
    val isDecoding: Boolean = false,
    val decodingProgressLabel: String? = null,
    val session: TransferSessionState? = null,
    val conflict: TransferConflictState? = null,
    val lastBannerMessage: String? = null,
    val lastErrorMessage: String? = null,
    val newlyCompletedDocId: Long? = null
)

class DecodeViewModel(
    private val repository: DocumentRepository
) : ViewModel() {

    val historyDocuments: StateFlow<List<DecodedDocumentEntity>> = repository.allDocuments
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList()
        )

    private val _uiState = MutableStateFlow(DecodeUiState())
    val uiState: StateFlow<DecodeUiState> = _uiState.asStateFlow()

    /**
     * 解碼相機拍攝之靜態高畫質 Bitmap。
     */
    fun decodeCapturedBitmap(bitmap: Bitmap) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isDecoding = true,
                    decodingProgressLabel = "正在定位四角標記與解碼點陣…",
                    lastErrorMessage = null
                )
            }
            try {
                val outcome = withContext(Dispatchers.Default) {
                    val gray = GrayImage.fromBitmap(bitmap)
                    KotpOpticalDecoder.decodeGrayImage(gray)
                }
                ingestDecodedPage(outcome.decodedPage, outcome.elapsedMs)
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isDecoding = false,
                        decodingProgressLabel = null,
                        lastErrorMessage = e.message ?: "影像解碼失敗，請重新對焦拍攝"
                    )
                }
            }
        }
    }

    /**
     * 解碼從相簿選取之單張或多張圖片（支援一次匯入全部頁數自動組裝）。
     */
    fun decodeGalleryUris(context: Context, uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isDecoding = true,
                    decodingProgressLabel = "正在解碼第 1 / ${uris.size} 張圖片…",
                    lastErrorMessage = null,
                    lastBannerMessage = null
                )
            }
            var successCount = 0
            var lastFailure: String? = null

            for ((idx, uri) in uris.withIndex()) {
                _uiState.update {
                    it.copy(decodingProgressLabel = "正在解碼第 ${idx + 1} / ${uris.size} 張圖片…")
                }
                try {
                    val outcome = withContext(Dispatchers.Default) {
                        val bmp = KotpStorageHelper.decodeBitmapFromUri(context, uri)
                        val gray = GrayImage.fromBitmap(bmp)
                        KotpOpticalDecoder.decodeGrayImage(gray)
                    }
                    successCount++
                    val shouldStop = ingestDecodedPage(outcome.decodedPage, outcome.elapsedMs, fromBatch = uris.size > 1)
                    if (shouldStop) break
                } catch (e: Exception) {
                    lastFailure = "第 ${idx + 1} 張失敗：${e.message}"
                }
            }

            _uiState.update { state ->
                state.copy(
                    isDecoding = false,
                    decodingProgressLabel = null,
                    lastErrorMessage = if (successCount == 0) {
                        lastFailure ?: "未能在選取的圖片中辨識出 KOTP 點陣"
                    } else if (lastFailure != null && state.newlyCompletedDocId == null) {
                        "成功解碼 $successCount/${uris.size} 張（$lastFailure）"
                    } else {
                        state.lastErrorMessage
                    }
                )
            }
        }
    }

    /**
     * 將已解出之單頁納入 TransferSession，若收齊所有頁數則自動拼接、驗證並寫入 Room。
     * 回傳 true 表示因衝突或已完成而暫停後續批次處理。
     */
    private suspend fun ingestDecodedPage(
        page: DecodedPage,
        elapsedMs: Long,
        fromBatch: Boolean = false
    ): Boolean {
        val current = _uiState.value.session
        val header = page.header

        if (current != null && current.transferId != header.transferId) {
            _uiState.update {
                it.copy(
                    isDecoding = false,
                    decodingProgressLabel = null,
                    conflict = TransferConflictState(currentSession = current, incomingPage = page)
                )
            }
            return true
        }

        val updatedPages = (current?.pages ?: emptyMap()) + (header.pageIndex to page)
        val updatedSession = TransferSessionState(
            transferId = header.transferId,
            totalPages = header.totalPages,
            cellMode = header.cellMode,
            streamCrc32 = header.streamCrc32,
            pages = updatedPages
        )

        if (updatedSession.isComplete) {
            return finalizeSession(updatedSession, elapsedMs)
        } else {
            val rsNote = if (page.totalCorrectedBytes > 0) "（RS 修正 ${page.totalCorrectedBytes} B）" else ""
            _uiState.update {
                it.copy(
                    isDecoding = fromBatch,
                    decodingProgressLabel = if (fromBatch) it.decodingProgressLabel else null,
                    session = updatedSession,
                    lastBannerMessage = "已接收第 ${header.pageIndex + 1}/${header.totalPages} 頁$rsNote · ${elapsedMs} ms",
                    lastErrorMessage = null
                )
            }
            return false
        }
    }

    private suspend fun finalizeSession(session: TransferSessionState, elapsedMs: Long): Boolean {
        return try {
            val payload = withContext(Dispatchers.Default) {
                KotpProtocol.reassembleAndDecode(session.pages)
            }
            val entity = DecodedDocumentEntity(
                filename = payload.filename,
                markdownContent = payload.contentUtf8,
                rawSizeBytes = payload.content.size,
                sha256PrefixHex = payload.sha256PrefixHex,
                cellModeCode = session.cellMode.code,
                totalPages = session.totalPages,
                rsCorrectedBytes = session.totalCorrectedBytes
            )
            val savedId = repository.save(entity)
            _uiState.update {
                it.copy(
                    isDecoding = false,
                    decodingProgressLabel = null,
                    session = null,
                    conflict = null,
                    newlyCompletedDocId = savedId,
                    lastBannerMessage = "已無損還原 ${payload.filename}（SHA-256 驗證通過 · ${elapsedMs} ms）",
                    lastErrorMessage = null
                )
            }
            true
        } catch (e: Exception) {
            _uiState.update {
                it.copy(
                    isDecoding = false,
                    decodingProgressLabel = null,
                    session = session,
                    lastErrorMessage = "檔案重組驗證失敗：${e.message}"
                )
            }
            true
        }
    }

    fun resolveConflictSwitchToNew() {
        val conflict = _uiState.value.conflict ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(session = null, conflict = null) }
            ingestDecodedPage(conflict.incomingPage, elapsedMs = 0L)
        }
    }

    fun resolveConflictIgnoreIncoming() {
        _uiState.update { it.copy(conflict = null) }
    }

    fun clearSession() {
        _uiState.update {
            it.copy(
                session = null,
                conflict = null,
                lastBannerMessage = null,
                lastErrorMessage = null
            )
        }
    }

    fun consumeNewlyCompletedDoc() {
        _uiState.update { it.copy(newlyCompletedDocId = null) }
    }

    fun consumeBannerMessages() {
        _uiState.update { it.copy(lastBannerMessage = null, lastErrorMessage = null) }
    }

    fun deleteDocument(id: Long) {
        viewModelScope.launch {
            repository.deleteById(id)
        }
    }

    suspend fun getDocumentById(id: Long): DecodedDocumentEntity? = repository.getById(id)

    class Factory(private val repository: DocumentRepository) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return DecodeViewModel(repository) as T
        }
    }
}

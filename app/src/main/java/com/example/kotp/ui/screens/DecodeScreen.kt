package com.example.kotp.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.kotp.data.DecodedDocumentEntity
import com.example.kotp.protocol.KotpSpec
import com.example.kotp.ui.DecodeUiState
import com.example.kotp.ui.components.MonoBadge
import com.example.kotp.ui.components.PageProgressPills
import com.example.kotp.ui.components.PaperCard
import com.example.kotp.ui.formatByteSize
import com.example.ui.theme.LocalKotpColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DecodeScreen(
    uiState: DecodeUiState,
    history: List<DecodedDocumentEntity>,
    onOpenCamera: () -> Unit,
    onImportGalleryUris: (List<android.net.Uri>) -> Unit,
    onOpenDocument: (Long) -> Unit,
    onDeleteDocument: (Long) -> Unit,
    onClearSession: () -> Unit,
    onResolveConflictSwitch: () -> Unit,
    onResolveConflictIgnore: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val semantic = LocalKotpColors.current

    // 零權限 Android Photo Picker（支援單張或一次選取多頁批次解碼）
    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 30),
        onResult = { uris ->
            if (uris.isNotEmpty()) {
                onImportGalleryUris(uris)
            }
        }
    )

    // 不同 transfer_id 防混頁確認對話框
    uiState.conflict?.let { conflict ->
        AlertDialog(
            onDismissRequest = onResolveConflictIgnore,
            title = { Text(stringResource(R.string.session_conflict_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.session_conflict_message,
                        conflict.currentSession.formattedTransferId,
                        conflict.currentSession.receivedCount,
                        conflict.currentSession.totalPages,
                        KotpSpec.formatTransferId(conflict.incomingPage.header.transferId),
                        conflict.incomingPage.header.pageIndex + 1,
                        conflict.incomingPage.header.totalPages
                    )
                )
            },
            confirmButton = {
                Button(
                    onClick = onResolveConflictSwitch,
                    modifier = Modifier.testTag("conflict_switch_button")
                ) {
                    Text(stringResource(R.string.session_conflict_switch))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = onResolveConflictIgnore,
                    modifier = Modifier.testTag("conflict_ignore_button")
                ) {
                    Text(stringResource(R.string.session_conflict_ignore))
                }
            }
        )
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 640.dp),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // 1. 電子紙印刷標頭
            item(key = "header") {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.app_subtitle),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.decode_header_title),
                        style = MaterialTheme.typography.displaySmall,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.decode_header_caption),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(14.dp))
                    HorizontalDivider(thickness = 1.5.dp, color = MaterialTheme.colorScheme.primary)
                }
            }

            // 2. 兩大主要入口：拍照解碼 + 從相簿匯入
            item(key = "actions") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Button(
                        onClick = onOpenCamera,
                        enabled = !uiState.isDecoding,
                        shape = MaterialTheme.shapes.medium,
                        contentPadding = PaddingValues(vertical = 15.dp, horizontal = 16.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .minimumInteractiveComponentSize()
                            .testTag("open_camera_decode_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.CameraAlt,
                            contentDescription = null,
                            modifier = Modifier.size(19.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.action_capture_camera),
                            style = MaterialTheme.typography.labelLarge
                        )
                    }

                    OutlinedButton(
                        onClick = {
                            photoPickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        },
                        enabled = !uiState.isDecoding,
                        shape = MaterialTheme.shapes.medium,
                        contentPadding = PaddingValues(vertical = 15.dp, horizontal = 16.dp),
                        modifier = Modifier
                            .weight(1f)
                            .minimumInteractiveComponentSize()
                            .testTag("import_gallery_decode_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.PhotoLibrary,
                            contentDescription = null,
                            modifier = Modifier.size(19.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.action_import_gallery),
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }

            // 3. 解碼進度條與回饋狀態列
            item(key = "progress_banner") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AnimatedVisibility(visible = uiState.isDecoding) {
                        PaperCard(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(14.dp)) {
                                Text(
                                    text = uiState.decodingProgressLabel
                                        ?: stringResource(R.string.decoding_in_progress),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Spacer(Modifier.height(10.dp))
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth(),
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }

                    uiState.lastErrorMessage?.let { err ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.small)
                                .background(MaterialTheme.colorScheme.errorContainer)
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                        ) {
                            Text(
                                text = err,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }

                    uiState.lastBannerMessage?.let { msg ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.small)
                                .background(semantic.verifiedContainer)
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                        ) {
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = semantic.verified
                            )
                        }
                    }
                }
            }

            // 4. 進行中的多頁傳輸工作階段卡片
            uiState.session?.let { session ->
                item(key = "active_session") {
                    PaperCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("active_transfer_session_card"),
                        emphasized = true
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column {
                                    Text(
                                        text = stringResource(R.string.session_title),
                                        style = MaterialTheme.typography.titleMedium
                                    )
                                    Text(
                                        text = "ID #${session.formattedTransferId} · ${session.cellMode.shortLabel} · 已收 ${session.receivedCount}/${session.totalPages} 頁",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                TextButton(
                                    onClick = onClearSession,
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("clear_session_button")
                                ) {
                                    Text(
                                        text = stringResource(R.string.session_clear),
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                            Spacer(Modifier.height(12.dp))
                            PageProgressPills(
                                totalPages = session.totalPages,
                                receivedPageIndices = session.pages.keys
                            )
                        }
                    }
                }
            }

            // 5. 本機還原紀錄標題
            item(key = "history_heading") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.history_section_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    MonoBadge(text = "${history.size} 份")
                }
            }

            // 6. 空狀態或歷史列表
            if (history.isEmpty()) {
                item(key = "empty_history") {
                    PaperCard(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 24.dp, vertical = 36.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(
                                imageVector = Icons.Default.QrCodeScanner,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(40.dp)
                            )
                            Spacer(Modifier.height(14.dp))
                            Text(
                                text = stringResource(R.string.history_empty_title),
                                style = MaterialTheme.typography.titleMedium
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = stringResource(R.string.history_empty_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                items(history, key = { it.id }) { doc ->
                    HistoryDocumentCard(
                        doc = doc,
                        onOpen = { onOpenDocument(doc.id) },
                        onDelete = { onDeleteDocument(doc.id) }
                    )
                }
            }

            item(key = "bottom_spacer") {
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}

@Composable
private fun HistoryDocumentCard(
    doc: DecodedDocumentEntity,
    onOpen: () -> Unit,
    onDelete: () -> Unit
) {
    val semantic = LocalKotpColors.current
    val dateLabel = remember(doc.createdAtMillis) {
        SimpleDateFormat("MM/dd HH:mm", Locale.getDefault()).format(Date(doc.createdAtMillis))
    }

    PaperCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .testTag("history_doc_card_${doc.id}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.Description,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = doc.filename,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(5.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Verified,
                        contentDescription = null,
                        tint = semantic.verified,
                        modifier = Modifier.size(13.dp)
                    )
                    Text(
                        text = "${formatByteSize(doc.rawSizeBytes)} · ${doc.totalPages} 頁 · ${doc.sha256PrefixHex.take(6)} · $dateLabel",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            IconButton(
                onClick = onDelete,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("delete_doc_button_${doc.id}")
            ) {
                Icon(
                    imageVector = Icons.Default.DeleteOutline,
                    contentDescription = stringResource(R.string.delete_document),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

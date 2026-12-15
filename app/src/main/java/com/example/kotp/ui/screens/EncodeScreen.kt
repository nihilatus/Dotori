package com.example.kotp.ui.screens

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.R
import com.example.kotp.protocol.CellMode
import com.example.kotp.protocol.EncoderBackend
import com.example.kotp.ui.EncodeUiState
import com.example.kotp.ui.GeneratedPageUi
import com.example.kotp.ui.components.MonoBadge
import com.example.kotp.ui.components.PaperCard
import com.example.kotp.ui.compressionDisplayLabel
import com.example.kotp.ui.formatByteSize
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LocalKotpColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EncodeScreen(
    uiState: EncodeUiState,
    onFilenameChange: (String) -> Unit,
    onContentChange: (String) -> Unit,
    onModeSelected: (CellMode) -> Unit,
    onImportFileUri: (android.net.Uri) -> Unit,
    onClearInput: () -> Unit,
    onGenerate: () -> Unit,
    onSaveToGallery: (Int?) -> Unit,
    onSharePages: (Int?, (Intent) -> Unit) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val semantic = LocalKotpColors.current
    var zoomedPage by remember { mutableStateOf<GeneratedPageUi?>(null) }

    val openMdLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
        onResult = { uri ->
            if (uri != null) onImportFileUri(uri)
        }
    )

    zoomedPage?.let { page ->
        ZoomableMatrixDialog(
            page = page,
            onDismiss = { zoomedPage = null }
        )
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 640.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // 1. 印刷風格標頭
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "KOBO CLARA BW · 1072×1448",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    MonoBadge(
                        text = uiState.activeBackend.displayTag,
                        containerColor = if (uiState.activeBackend == EncoderBackend.RUST_NATIVE) {
                            semantic.verifiedContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                        contentColor = if (uiState.activeBackend == EncoderBackend.RUST_NATIVE) {
                            semantic.verified
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.testTag("encode_engine_badge")
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.encode_header_title),
                    style = MaterialTheme.typography.displaySmall,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.encode_header_caption),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(14.dp))
                HorizontalDivider(thickness = 1.5.dp, color = MaterialTheme.colorScheme.primary)
            }

            // 2. 來源操作列：選取 .md 檔 / 清空
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = {
                        openMdLauncher.launch(arrayOf("text/markdown", "text/plain", "*/*"))
                    },
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("pick_md_file_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.FolderOpen,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.encode_pick_file))
                }

                if (uiState.markdownContent.isNotEmpty()) {
                    TextButton(
                        onClick = onClearInput,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("encode_clear_button")
                    ) {
                        Text(stringResource(R.string.encode_clear_input))
                    }
                }
            }

            // 3. 檔名與 Markdown 內容編輯區
            PaperCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedTextField(
                        value = uiState.filename,
                        onValueChange = onFilenameChange,
                        label = { Text(stringResource(R.string.encode_filename_label)) },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = JetBrainsMonoFontFamily),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("encode_filename_input")
                    )

                    OutlinedTextField(
                        value = uiState.markdownContent,
                        onValueChange = onContentChange,
                        label = { Text(stringResource(R.string.encode_content_label)) },
                        placeholder = { Text(stringResource(R.string.encode_content_placeholder)) },
                        minLines = 5,
                        maxLines = 10,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = JetBrainsMonoFontFamily),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("encode_content_input")
                    )

                    // 即時位元組與壓縮分頁試算列
                    if (uiState.rawBytesCount > 0) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            MonoBadge(text = "原始 ${formatByteSize(uiState.rawBytesCount)}")
                            if (uiState.estimatedCompressedBytes > 0) {
                                val compLabel = compressionDisplayLabel(uiState.estimatedCompressionType)
                                MonoBadge(text = "$compLabel ~${formatByteSize(uiState.estimatedCompressedBytes)}")
                                MonoBadge(
                                    text = "預估 ${uiState.estimatedPages} 頁",
                                    containerColor = semantic.verifiedContainer,
                                    contentColor = semantic.verified
                                )
                            }
                        }
                    }
                }
            }

            // 4. 三檔密度選擇器
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.encode_density_label),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onBackground
                )
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    CellMode.entries.forEachIndexed { idx, mode ->
                        SegmentedButton(
                            selected = uiState.selectedMode == mode,
                            onClick = { onModeSelected(mode) },
                            shape = SegmentedButtonDefaults.itemShape(index = idx, count = CellMode.entries.size),
                            modifier = Modifier.testTag("density_mode_${mode.code}")
                        ) {
                            Text(
                                text = "${mode.displayName}\n${mode.cellSizePx}×${mode.cellSizePx}",
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 2
                            )
                        }
                    }
                }
                Text(
                    text = "單頁淨載荷上限 ${formatByteSize(uiState.selectedMode.maxPayloadPerPage)}（${uiState.selectedMode.cols}×${uiState.selectedMode.rows} 格 · RS 區塊 ${uiState.selectedMode.rsBlocks} 個）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // 5. 生成按鈕
            Button(
                onClick = onGenerate,
                enabled = uiState.markdownContent.isNotEmpty() && !uiState.isGenerating,
                shape = MaterialTheme.shapes.medium,
                contentPadding = PaddingValues(vertical = 15.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("generate_kotp_button")
            ) {
                if (uiState.isGenerating) {
                    CircularProgressIndicator(
                        color = MaterialTheme.colorScheme.onPrimary,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(R.string.encode_generating))
                } else {
                    Icon(
                        imageVector = Icons.Default.GridOn,
                        contentDescription = null,
                        modifier = Modifier.size(19.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.encode_generate_button),
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }

            // 錯誤與成功回饋
            uiState.errorMessage?.let { err ->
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

            uiState.statusMessage?.let { msg ->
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

            // 6. 生成結果分頁預覽與匯出區
            AnimatedVisibility(visible = uiState.generatedPages.isNotEmpty()) {
                val pages = uiState.generatedPages
                val pagerState = rememberPagerState(pageCount = { pages.size })

                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    HorizontalDivider(thickness = 1.dp, color = semantic.hairline)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "點陣預覽（第 ${pagerState.currentPage + 1} / ${pages.size} 頁）",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = stringResource(R.string.encode_zoom_hint),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    HorizontalPager(
                        state = pagerState,
                        pageSpacing = 12.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) { pageIdx ->
                        val page = pages[pageIdx]
                        PaperCard(
                            modifier = Modifier.fillMaxWidth(),
                            containerColor = Color.White,
                            emphasized = true
                        ) {
                            Image(
                                bitmap = page.bitmap.asImageBitmap(),
                                contentDescription = "KOTP 第 ${page.pageIndex + 1} 頁點陣圖",
                                filterQuality = FilterQuality.None,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(1072f / 1448f)
                                    .clickable { zoomedPage = page }
                                    .testTag("generated_matrix_preview_$pageIdx")
                            )
                        }
                    }

                    // 批次匯出操作列
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Button(
                            onClick = { onSaveToGallery(null) },
                            enabled = !uiState.isExporting,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                                .testTag("save_all_gallery_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.SaveAlt,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (pages.size > 1) {
                                    stringResource(R.string.encode_save_all_gallery)
                                } else {
                                    stringResource(R.string.encode_save_page)
                                }
                            )
                        }

                        OutlinedButton(
                            onClick = {
                                onSharePages(null) { chooser -> context.startActivity(chooser) }
                            },
                            enabled = !uiState.isExporting,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                                .testTag("share_all_pages_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Share,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (pages.size > 1) {
                                    stringResource(R.string.encode_share_all)
                                } else {
                                    stringResource(R.string.encode_share_page)
                                }
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun ZoomableMatrixDialog(
    page: GeneratedPageUi,
    onDismiss: () -> Unit
) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.94f))
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        val nextScale = (scale * zoom).coerceIn(1f, 6f)
                        scale = nextScale
                        offset = if (nextScale > 1f) {
                            Offset(offset.x + pan.x, offset.y + pan.y)
                        } else {
                            Offset.Zero
                        }
                    }
                }
        ) {
            Image(
                bitmap = page.bitmap.asImageBitmap(),
                contentDescription = page.exportName,
                filterQuality = FilterQuality.None,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .align(Alignment.Center)
                    .fillMaxWidth()
                    .padding(12.dp)
                    .graphicsLayer(
                        scaleX = scale,
                        scaleY = scale,
                        translationX = offset.x,
                        translationY = offset.y
                    )
            )

            Row(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "P ${page.pageIndex + 1}/${page.totalPages} · ${"%.1f".format(scale)}×",
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.Black.copy(alpha = 0.6f))
                        .border(1.dp, Color.White.copy(alpha = 0.3f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                )
                Spacer(Modifier.width(8.dp))
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("close_zoom_dialog_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringResource(R.string.cd_close),
                        tint = Color.White
                    )
                }
            }
        }
    }
}

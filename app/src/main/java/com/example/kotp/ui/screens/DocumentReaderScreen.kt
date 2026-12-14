package com.example.kotp.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.kotp.data.DecodedDocumentEntity
import com.example.kotp.storage.KotpStorageHelper
import com.example.kotp.ui.components.MarkdownPreviewView
import com.example.kotp.ui.components.MonoBadge
import com.example.kotp.ui.formatByteSize
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LocalKotpColors
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DocumentReaderScreen(
    docId: Long,
    loadDocument: suspend (Long) -> DecodedDocumentEntity?,
    onNavigateBack: () -> Unit
) {
    BackHandler(onBack = onNavigateBack)

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    var doc by remember { mutableStateOf<DecodedDocumentEntity?>(null) }
    var showRawSource by remember { mutableStateOf(false) }

    LaunchedEffect(docId) {
        doc = loadDocument(docId)
    }

    val createDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/markdown"),
        onResult = { uri ->
            val currentDoc = doc ?: return@rememberLauncherForActivityResult
            if (uri != null) {
                scope.launch {
                    try {
                        KotpStorageHelper.writeMarkdownToUri(context, uri, currentDoc.markdownContent)
                        snackbarHostState.showSnackbar("已匯出 ${currentDoc.filename}")
                    } catch (e: Exception) {
                        snackbarHostState.showSnackbar("儲存失敗：${e.message}")
                    }
                }
            }
        }
    )

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                navigationIcon = {
                    IconButton(
                        onClick = onNavigateBack,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("reader_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back)
                        )
                    }
                },
                title = {
                    Text(
                        text = doc?.filename ?: "載入中…",
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                actions = {
                    doc?.let { currentDoc ->
                        IconButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText(currentDoc.filename, currentDoc.markdownContent))
                                scope.launch { snackbarHostState.showSnackbar(context.getString(R.string.reader_copied)) }
                            },
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("reader_copy_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.ContentCopy,
                                contentDescription = stringResource(R.string.reader_copy)
                            )
                        }
                        IconButton(
                            onClick = {
                                scope.launch {
                                    try {
                                        val shareIntent = KotpStorageHelper.buildShareMarkdownIntent(
                                            context = context,
                                            filename = currentDoc.filename,
                                            content = currentDoc.markdownContent
                                        )
                                        context.startActivity(Intent.createChooser(shareIntent, "分享 Markdown"))
                                    } catch (e: Exception) {
                                        snackbarHostState.showSnackbar("分享失敗：${e.message}")
                                    }
                                }
                            },
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("reader_share_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Share,
                                contentDescription = stringResource(R.string.reader_share)
                            )
                        }
                    }
                }
            )
        }
    ) { innerPadding ->
        val currentDoc = doc
        if (currentDoc == null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentAlignment = Alignment.Center
            ) {
                Text("找不到此份文件", style = MaterialTheme.typography.bodyMedium)
            }
            return@Scaffold
        }

        val semantic = LocalKotpColors.current
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 680.dp)
                    .padding(horizontal = 20.dp, vertical = 8.dp)
            ) {
                // SHA-256 驗證與檔案技術資訊條
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(semantic.verifiedContainer)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Verified,
                            contentDescription = null,
                            tint = semantic.verified,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = "SHA-256 ${currentDoc.sha256PrefixHex.take(8)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = semantic.verified
                        )
                    }
                    MonoBadge(text = formatByteSize(currentDoc.rawSizeBytes))
                    MonoBadge(text = "${currentDoc.totalPages} 頁 · ${currentDoc.cellMode.shortLabel}")
                    if (currentDoc.rsCorrectedBytes > 0) {
                        MonoBadge(text = "RS修 ${currentDoc.rsCorrectedBytes}B")
                    }
                }

                Spacer(Modifier.height(14.dp))

                // 檢視模式切換 + 匯出 .md 按鈕
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.weight(1f)) {
                        SegmentedButton(
                            selected = !showRawSource,
                            onClick = { showRawSource = false },
                            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                            modifier = Modifier.testTag("reader_tab_preview")
                        ) {
                            Text(stringResource(R.string.reader_tab_preview), style = MaterialTheme.typography.labelLarge)
                        }
                        SegmentedButton(
                            selected = showRawSource,
                            onClick = { showRawSource = true },
                            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                            modifier = Modifier.testTag("reader_tab_raw")
                        ) {
                            Text(stringResource(R.string.reader_tab_raw), style = MaterialTheme.typography.labelLarge)
                        }
                    }

                    Spacer(Modifier.width(10.dp))

                    OutlinedButton(
                        onClick = { createDocumentLauncher.launch(currentDoc.filename) },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("reader_save_md_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Download,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.reader_save_md))
                    }
                }

                Spacer(Modifier.height(16.dp))
                HorizontalDivider(thickness = 1.dp, color = semantic.hairline)
                Spacer(Modifier.height(18.dp))

                // 內文閱讀區
                if (showRawSource) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.surface)
                            .border(1.dp, semantic.hairline, RoundedCornerShape(8.dp))
                            .padding(16.dp)
                    ) {
                        Text(
                            text = currentDoc.markdownContent,
                            fontFamily = JetBrainsMonoFontFamily,
                            fontSize = 13.sp,
                            lineHeight = 20.sp,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                } else {
                    MarkdownPreviewView(markdown = currentDoc.markdownContent)
                }

                Spacer(Modifier.height(36.dp))
            }
        }
    }
}

package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.outlined.GridOn
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.kotp.data.DocumentRepository
import com.example.kotp.data.KotpDatabase
import com.example.kotp.ui.DecodeViewModel
import com.example.kotp.ui.EncodeViewModel
import com.example.kotp.ui.screens.CameraCaptureScreen
import com.example.kotp.ui.screens.DecodeScreen
import com.example.kotp.ui.screens.DocumentReaderScreen
import com.example.kotp.ui.screens.EncodeScreen
import com.example.ui.theme.KotpTheme
import com.example.ui.theme.LocalKotpColors

const val ROUTE_DECODE = "decode"
const val ROUTE_ENCODE = "encode"
const val ROUTE_CAMERA = "camera"
const val ROUTE_READER = "reader/{docId}"

private data class MainTab(
    val route: String,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            KotpTheme {
                KotpAppRoot()
            }
        }
    }
}

@Composable
fun KotpAppRoot() {
    val context = LocalContext.current
    val repository = remember {
        DocumentRepository(KotpDatabase.getInstance(context).decodedDocumentDao())
    }
    val decodeViewModel: DecodeViewModel = viewModel(factory = DecodeViewModel.Factory(repository))
    val encodeViewModel: EncodeViewModel = viewModel()

    val decodeUiState by decodeViewModel.uiState.collectAsStateWithLifecycle()
    val historyDocs by decodeViewModel.historyDocuments.collectAsStateWithLifecycle()
    val encodeUiState by encodeViewModel.uiState.collectAsStateWithLifecycle()

    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route

    // 任一文件完成全頁還原後，自動導覽至 Markdown 閱讀頁
    LaunchedEffect(decodeUiState.newlyCompletedDocId) {
        val docId = decodeUiState.newlyCompletedDocId ?: return@LaunchedEffect
        decodeViewModel.consumeNewlyCompletedDoc()
        navController.navigate("reader/$docId") {
            popUpTo(ROUTE_DECODE) { inclusive = false }
        }
    }

    val tabs = remember {
        listOf(
            MainTab(
                route = ROUTE_DECODE,
                labelRes = R.string.nav_decode,
                selectedIcon = Icons.Filled.QrCodeScanner,
                unselectedIcon = Icons.Outlined.QrCodeScanner,
                testTag = "nav_tab_decode"
            ),
            MainTab(
                route = ROUTE_ENCODE,
                labelRes = R.string.nav_encode,
                selectedIcon = Icons.Filled.GridOn,
                unselectedIcon = Icons.Outlined.GridOn,
                testTag = "nav_tab_encode"
            )
        )
    }

    val isTopLevelRoute = currentRoute == ROUTE_DECODE || currentRoute == ROUTE_ENCODE
    val hairline = LocalKotpColors.current.hairline

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        val navigateTab: (String) -> Unit = { route ->
            navController.navigate(route) {
                popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        }

        Scaffold(
            contentWindowInsets = if (isTopLevelRoute) WindowInsets.safeDrawing else WindowInsets(0, 0, 0, 0),
            containerColor = MaterialTheme.colorScheme.background,
            bottomBar = {
                if (isTopLevelRoute && !useRail) {
                    androidx.compose.foundation.layout.Column {
                        HorizontalDivider(thickness = 1.dp, color = hairline)
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surface,
                            tonalElevation = 0.dp
                        ) {
                            tabs.forEach { tab ->
                                val selected = currentRoute == tab.route
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = { navigateTab(tab.route) },
                                    icon = {
                                        Icon(
                                            imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                            contentDescription = stringResource(tab.labelRes)
                                        )
                                    },
                                    label = {
                                        Text(
                                            text = stringResource(tab.labelRes),
                                            style = MaterialTheme.typography.labelLarge
                                        )
                                    },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = MaterialTheme.colorScheme.onPrimary,
                                        selectedTextColor = MaterialTheme.colorScheme.primary,
                                        indicatorColor = MaterialTheme.colorScheme.primary,
                                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                    ),
                                    modifier = Modifier.testTag(tab.testTag)
                                )
                            }
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (isTopLevelRoute && useRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surface
                    ) {
                        tabs.forEach { tab ->
                            val selected = currentRoute == tab.route
                            NavigationRailItem(
                                selected = selected,
                                onClick = { navigateTab(tab.route) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = stringResource(tab.labelRes)
                                    )
                                },
                                label = { Text(stringResource(tab.labelRes)) },
                                modifier = Modifier.testTag(tab.testTag)
                            )
                        }
                    }
                    VerticalDivider(thickness = 1.dp, color = hairline)
                }

                NavHost(
                    navController = navController,
                    startDestination = ROUTE_DECODE,
                    modifier = Modifier.weight(1f)
                ) {
                    composable(ROUTE_DECODE) {
                        DecodeScreen(
                            uiState = decodeUiState,
                            history = historyDocs,
                            onOpenCamera = { navController.navigate(ROUTE_CAMERA) },
                            onImportGalleryUris = { uris ->
                                decodeViewModel.decodeGalleryUris(context, uris)
                            },
                            onOpenDocument = { docId ->
                                navController.navigate("reader/$docId")
                            },
                            onDeleteDocument = { docId ->
                                decodeViewModel.deleteDocument(docId)
                            },
                            onClearSession = { decodeViewModel.clearSession() },
                            onResolveConflictSwitch = { decodeViewModel.resolveConflictSwitchToNew() },
                            onResolveConflictIgnore = { decodeViewModel.resolveConflictIgnoreIncoming() }
                        )
                    }

                    composable(ROUTE_ENCODE) {
                        EncodeScreen(
                            uiState = encodeUiState,
                            onFilenameChange = encodeViewModel::onFilenameChange,
                            onContentChange = encodeViewModel::onMarkdownContentChange,
                            onModeSelected = encodeViewModel::onModeSelected,
                            onImportFileUri = { uri -> encodeViewModel.importMarkdownUri(context, uri) },
                            onClearInput = encodeViewModel::clearInput,
                            onGenerate = encodeViewModel::generateMatrixPages,
                            onSaveToGallery = { pageIdx ->
                                encodeViewModel.savePagesToGallery(context, pageIdx)
                            },
                            onSharePages = { pageIdx, launch ->
                                encodeViewModel.sharePages(context, pageIdx, launch)
                            }
                        )
                    }

                    composable(ROUTE_CAMERA) {
                        CameraCaptureScreen(
                            uiState = decodeUiState,
                            onBitmapCaptured = { bitmap ->
                                decodeViewModel.decodeCapturedBitmap(bitmap)
                            },
                            onNavigateBack = { navController.popBackStack() }
                        )
                    }

                    composable(
                        route = ROUTE_READER,
                        arguments = listOf(navArgument("docId") { type = NavType.LongType })
                    ) { entry ->
                        val docId = entry.arguments?.getLong("docId") ?: return@composable
                        DocumentReaderScreen(
                            docId = docId,
                            loadDocument = { id -> decodeViewModel.getDocumentById(id) },
                            onNavigateBack = { navController.popBackStack() }
                        )
                    }
                }
            }
        }
    }
}

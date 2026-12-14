package com.example.kotp.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.view.MotionEvent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.kotp.ui.DecodeUiState
import com.example.kotp.ui.components.PageProgressPills
import com.example.ui.theme.LocalKotpColors
import java.util.concurrent.Executors

@Composable
fun CameraCaptureScreen(
    uiState: DecodeUiState,
    onBitmapCaptured: (Bitmap) -> Unit,
    onNavigateBack: () -> Unit
) {
    BackHandler(onBack = onNavigateBack)

    val context = LocalContext.current
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = { granted -> hasCameraPermission = granted }
    )

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    if (!hasCameraPermission) {
        CameraPermissionGate(
            onRequestPermission = { permissionLauncher.launch(Manifest.permission.CAMERA) },
            onNavigateBack = onNavigateBack
        )
        return
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    val cameraExecutor = remember { Executors.newSingleThreadExecutor() }
    var imageCapture by remember { mutableStateOf<ImageCapture?>(null) }
    var boundCamera by remember { mutableStateOf<Camera?>(null) }
    var torchEnabled by remember { mutableStateOf(false) }
    var captureError by remember { mutableStateOf<String?>(null) }

    DisposableEffect(Unit) {
        onDispose { cameraExecutor.shutdown() }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        // 1. CameraX PreviewView（點擊畫面自動對焦）
        AndroidView(
            factory = { ctx ->
                val previewView = PreviewView(ctx).apply {
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                }
                val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                cameraProviderFuture.addListener({
                    try {
                        val cameraProvider = cameraProviderFuture.get()
                        val preview = Preview.Builder().build().also {
                            it.surfaceProvider = previewView.surfaceProvider
                        }
                        val capture = ImageCapture.Builder()
                            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                            .build()
                        imageCapture = capture
                        cameraProvider.unbindAll()
                        boundCamera = cameraProvider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            capture
                        )
                    } catch (e: Exception) {
                        captureError = "無法啟動相機：${e.message}"
                    }
                }, ContextCompat.getMainExecutor(ctx))

                previewView.setOnTouchListener { v, event ->
                    if (event.action == MotionEvent.ACTION_UP) {
                        val point = previewView.meteringPointFactory.createPoint(event.x, event.y)
                        val action = FocusMeteringAction.Builder(point).build()
                        boundCamera?.cameraControl?.startFocusAndMetering(action)
                        v.performClick()
                    }
                    true
                }
                previewView
            },
            modifier = Modifier.fillMaxSize()
        )

        // 2. Kobo Clara BW (1072×1448) 比例取景輔助框線與四角定位括號
        Canvas(modifier = Modifier.fillMaxSize()) {
            val targetAspect = 1072f / 1448f
            val maxW = size.width * 0.86f
            val maxH = size.height * 0.62f
            val frameW: Float
            val frameH: Float
            if (maxW / maxH > targetAspect) {
                frameH = maxH
                frameW = maxH * targetAspect
            } else {
                frameW = maxW
                frameH = maxW / targetAspect
            }
            val left = (size.width - frameW) / 2f
            val top = (size.height - frameH) / 2f - 24f
            val right = left + frameW
            val bottom = top + frameH

            val bracketLen = frameW * 0.085f
            val stroke = 3.dp.toPx()
            val frameColor = Color(0xFFFCFBF8)

            // 細外框
            drawRect(
                color = frameColor.copy(alpha = 0.35f),
                topLeft = Offset(left, top),
                size = androidx.compose.ui.geometry.Size(frameW, frameH),
                style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.dp.toPx())
            )
            // 四角對準 L 形括號
            // TL
            drawLine(frameColor, Offset(left, top), Offset(left + bracketLen, top), stroke)
            drawLine(frameColor, Offset(left, top), Offset(left, top + bracketLen), stroke)
            // TR
            drawLine(frameColor, Offset(right, top), Offset(right - bracketLen, top), stroke)
            drawLine(frameColor, Offset(right, top), Offset(right, top + bracketLen), stroke)
            // BR
            drawLine(frameColor, Offset(right, bottom), Offset(right - bracketLen, bottom), stroke)
            drawLine(frameColor, Offset(right, bottom), Offset(right, bottom - bracketLen), stroke)
            // BL
            drawLine(frameColor, Offset(left, bottom), Offset(left + bracketLen, bottom), stroke)
            drawLine(frameColor, Offset(left, bottom), Offset(left, bottom - bracketLen), stroke)
        }

        // 3. 頂部工具列（返回、提示與補光燈）
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.55f))
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = onNavigateBack,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("camera_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.camera_back_cd),
                        tint = Color.White
                    )
                }

                Text(
                    text = "KOTP · 1072×1448",
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White
                )

                IconButton(
                    onClick = {
                        torchEnabled = !torchEnabled
                        boundCamera?.cameraControl?.enableTorch(torchEnabled)
                    },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("camera_torch_button")
                ) {
                    Icon(
                        imageVector = if (torchEnabled) Icons.Default.FlashOn else Icons.Default.FlashOff,
                        contentDescription = stringResource(R.string.camera_torch_cd),
                        tint = if (torchEnabled) Color(0xFFFFD54F) else Color.White
                    )
                }
            }

            // 進行中之多頁進度膠囊
            uiState.session?.let { session ->
                Spacer(Modifier.height(6.dp))
                Surface(
                    color = Color.Black.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Text(
                            text = "接收中 #${"%04X".format(session.transferId)} · ${session.receivedCount}/${session.totalPages} 頁",
                            style = MaterialTheme.typography.labelMedium,
                            color = Color.White
                        )
                        Spacer(Modifier.height(6.dp))
                        PageProgressPills(
                            totalPages = session.totalPages,
                            receivedPageIndices = session.pages.keys
                        )
                    }
                }
            }
        }

        // 4. 底部狀態訊息與快門按鈕
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.68f))
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            val feedbackError = captureError ?: uiState.lastErrorMessage
            AnimatedVisibility(visible = feedbackError != null || uiState.lastBannerMessage != null) {
                val isError = feedbackError != null
                val msg = feedbackError ?: uiState.lastBannerMessage.orEmpty()
                val bg = if (isError) MaterialTheme.colorScheme.error else LocalKotpColors.current.verified
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .background(bg.copy(alpha = 0.92f))
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }

            Spacer(Modifier.height(8.dp))
            Text(
                text = if (uiState.isDecoding) {
                    uiState.decodingProgressLabel ?: stringResource(R.string.decoding_in_progress)
                } else {
                    stringResource(R.string.camera_guide_hint)
                },
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = 0.85f),
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(14.dp))

            // 高對比電子紙風格快門按鈕
            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(CircleShape)
                    .border(3.dp, Color.White, CircleShape)
                    .padding(5.dp)
                    .clip(CircleShape)
                    .background(if (uiState.isDecoding) Color.Gray else Color.White)
                    .clickable(enabled = !uiState.isDecoding) {
                        val cap = imageCapture ?: return@clickable
                        captureError = null
                        cap.takePicture(
                            cameraExecutor,
                            object : ImageCapture.OnImageCapturedCallback() {
                                override fun onCaptureSuccess(image: ImageProxy) {
                                    try {
                                        val bmp = imageProxyToUprightBitmap(image)
                                        onBitmapCaptured(bmp)
                                    } catch (e: Exception) {
                                        captureError = "擷取影格轉換失敗：${e.message}"
                                    } finally {
                                        image.close()
                                    }
                                }

                                override fun onError(exception: ImageCaptureException) {
                                    captureError = "拍照失敗：${exception.message}"
                                }
                            }
                        )
                    }
                    .testTag("camera_shutter_button"),
                contentAlignment = Alignment.Center
            ) {
                if (uiState.isDecoding) {
                    CircularProgressIndicator(
                        color = Color.Black,
                        strokeWidth = 2.5.dp,
                        modifier = Modifier.size(28.dp)
                    )
                } else {
                    Icon(
                        imageVector = Icons.Default.CameraAlt,
                        contentDescription = stringResource(R.string.camera_shutter_cd),
                        tint = Color.Black,
                        modifier = Modifier.size(28.dp)
                    )
                }
            }
        }
    }
}

private fun imageProxyToUprightBitmap(image: ImageProxy): Bitmap {
    val raw = image.toBitmap()
    val rotation = image.imageInfo.rotationDegrees
    if (rotation == 0) return raw
    val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
    return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
}

@Composable
private fun CameraPermissionGate(
    onRequestPermission: () -> Unit,
    onNavigateBack: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = Icons.Default.CameraAlt,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(48.dp)
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = stringResource(R.string.camera_permission_title),
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.camera_permission_desc),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(24.dp))
        Button(
            onClick = onRequestPermission,
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .testTag("grant_camera_permission_button")
        ) {
            Text(stringResource(R.string.camera_permission_grant))
        }
        Spacer(Modifier.height(12.dp))
        androidx.compose.material3.TextButton(
            onClick = onNavigateBack,
            modifier = Modifier.minimumInteractiveComponentSize()
        ) {
            Text(stringResource(R.string.cd_back))
        }
    }
}

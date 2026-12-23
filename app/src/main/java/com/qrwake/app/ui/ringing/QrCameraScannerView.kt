package com.qrwake.app.ui.ringing

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.qrwake.app.ui.theme.CoralOrange
import com.qrwake.app.ui.theme.ElectricCyan
import com.qrwake.app.ui.theme.MidnightNavy
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val TAG = "QrCameraScannerView"
private const val SCAN_DEBOUNCE_MS = 900L

private class ScanThrottle {
    var lastRaw: String? = null
    var lastEmitAt: Long = 0L
}

/**
 * CameraX + ML Kit QR scanner with a cyan reticle overlay and torch toggle.
 * Requests CAMERA permission inline when missing and emits throttled QR payloads.
 */
@SuppressLint("UnsafeOptInUsageError")
@Composable
fun QrCameraScannerView(
    modifier: Modifier = Modifier,
    onQrScanned: (String) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasPermission = granted
    }

    var previewView by remember { mutableStateOf<PreviewView?>(null) }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var torchEnabled by remember { mutableStateOf(false) }
    var cameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var imageAnalysis by remember { mutableStateOf<ImageAnalysis?>(null) }

    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val throttle = remember { ScanThrottle() }
    val isDisposed = remember { AtomicBoolean(false) }
    val scanner = remember {
        BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .build()
        )
    }
    val currentOnQrScanned by rememberUpdatedState(onQrScanned)

    // Bind camera when permission is granted.
    LaunchedEffect(hasPermission, previewView, lifecycleOwner) {
        val view = previewView ?: return@LaunchedEffect
        if (!hasPermission) return@LaunchedEffect

        try {
            val provider = awaitCameraProvider(context)
            if (isDisposed.get()) return@LaunchedEffect
            cameraProvider = provider

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(view.surfaceProvider)
            }

            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            imageAnalysis = analysis
            analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                if (isDisposed.get()) {
                    try {
                        imageProxy.close()
                    } catch (_: Throwable) {
                        // Ignore.
                    }
                    return@setAnalyzer
                }
                analyzeImage(
                    imageProxy = imageProxy,
                    scanner = scanner,
                    throttle = throttle,
                    mainHandler = mainHandler,
                    isDisposed = isDisposed,
                    onQrScanned = { raw -> currentOnQrScanned(raw) }
                )
            }

            provider.unbindAll()
            val boundCamera = provider.bindToLifecycle(
                lifecycleOwner,
                CameraSelector.DEFAULT_BACK_CAMERA,
                preview,
                analysis
            )
            camera = boundCamera
            try {
                boundCamera.cameraControl.enableTorch(torchEnabled)
            } catch (_: Throwable) {
                // Device may lack flash; non-fatal.
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Unable to bind camera for QR scanning", t)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            isDisposed.set(true)
            try {
                imageAnalysis?.clearAnalyzer()
            } catch (_: Throwable) {
                // Ignore.
            }
            try {
                cameraProvider?.unbindAll()
            } catch (_: Throwable) {
                // Ignore.
            }
            try {
                analysisExecutor.shutdown()
            } catch (_: Throwable) {
                // Ignore.
            }
            try {
                scanner.close()
            } catch (_: Throwable) {
                // Ignore.
            }
        }
    }

    Box(
        modifier = modifier
            .background(MidnightNavy),
        contentAlignment = Alignment.Center
    ) {
        AndroidView(
            factory = { ctx ->
                PreviewView(ctx).apply {
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                    previewView = this
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        if (!hasPermission) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MidnightNavy.copy(alpha = 0.92f))
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.CameraAlt,
                    contentDescription = null,
                    tint = ElectricCyan,
                    modifier = Modifier.size(48.dp)
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "Camera access is required to scan your printed QR key",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = CoralOrange)
                ) {
                    Text("Grant Camera Permission", fontWeight = FontWeight.Bold)
                }
            }
        } else {
            QrReticleOverlay(modifier = Modifier.fillMaxSize())

            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 18.dp),
                shape = CircleShape,
                color = MidnightNavy.copy(alpha = 0.72f)
            ) {
                IconButton(
                    onClick = {
                        val next = !torchEnabled
                        torchEnabled = next
                        try {
                            camera?.cameraControl?.enableTorch(next)
                        } catch (_: Throwable) {
                            // Ignore torch failures on devices without flash.
                        }
                    }
                ) {
                    Icon(
                        imageVector = if (torchEnabled) Icons.Filled.FlashOff else Icons.Filled.FlashOn,
                        contentDescription = if (torchEnabled) "Turn torch off" else "Turn torch on",
                        tint = if (torchEnabled) ElectricCyan else Color.White
                    )
                }
            }
        }
    }
}

@SuppressLint("UnsafeOptInUsageError")
private fun analyzeImage(
    imageProxy: ImageProxy,
    scanner: com.google.mlkit.vision.barcode.BarcodeScanner,
    throttle: ScanThrottle,
    mainHandler: Handler,
    isDisposed: AtomicBoolean,
    onQrScanned: (String) -> Unit
) {
    val mediaImage = imageProxy.image
    if (mediaImage == null || isDisposed.get()) {
        try {
            imageProxy.close()
        } catch (_: Throwable) {
            // Ignore.
        }
        return
    }
    try {
        val inputImage = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
        scanner.process(inputImage)
            .addOnSuccessListener { barcodes ->
                if (isDisposed.get()) return@addOnSuccessListener
                val raw = barcodes.firstOrNull { barcode ->
                    barcode.format == Barcode.FORMAT_QR_CODE && !barcode.rawValue.isNullOrBlank()
                }?.rawValue
                if (raw != null) {
                    val now = SystemClock.elapsedRealtime()
                    val shouldEmit: Boolean
                    synchronized(throttle) {
                        val withinWindow = now - throttle.lastEmitAt < SCAN_DEBOUNCE_MS
                        val duplicate = raw == throttle.lastRaw
                        shouldEmit = !(withinWindow && duplicate) && !(withinWindow && throttle.lastRaw != null && now - throttle.lastEmitAt < SCAN_DEBOUNCE_MS / 3)
                        if (shouldEmit) {
                            throttle.lastRaw = raw
                            throttle.lastEmitAt = now
                        }
                    }
                    if (shouldEmit && !isDisposed.get()) {
                        mainHandler.post {
                            if (isDisposed.get()) return@post
                            try {
                                onQrScanned(raw)
                            } catch (t: Throwable) {
                                Log.e(TAG, "onQrScanned callback failed", t)
                            }
                        }
                    }
                }
            }
            .addOnCompleteListener {
                try {
                    imageProxy.close()
                } catch (_: Throwable) {
                    // Ignore.
                }
            }
    } catch (t: Throwable) {
        Log.w(TAG, "Failed to process camera frame", t)
        try {
            imageProxy.close()
        } catch (_: Throwable) {
            // Ignore.
        }
    }
}

@Composable
private fun QrReticleOverlay(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "qr_scan_line")
    val progress by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1700, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "scan_line_progress"
    )

    Canvas(modifier = modifier) {
        val frameWidth = size.width * 0.72f
        val frameHeight = frameWidth
        val left = (size.width - frameWidth) / 2f
        val top = (size.height - frameHeight) / 2f
        val right = left + frameWidth
        val bottom = top + frameHeight
        val corner = frameWidth * 0.17f
        val stroke = 4.dp.toPx()
        val cyan = ElectricCyan

        // Subtle dark frame interior tint to make the QR pop.
        drawRect(
            color = Color.Black.copy(alpha = 0.10f),
            topLeft = Offset(left, top),
            size = androidx.compose.ui.geometry.Size(frameWidth, frameHeight)
        )

        // Corner brackets
        drawLine(cyan, Offset(left, top), Offset(left + corner, top), stroke, cap = StrokeCap.Round)
        drawLine(cyan, Offset(left, top), Offset(left, top + corner), stroke, cap = StrokeCap.Round)
        drawLine(cyan, Offset(right, top), Offset(right - corner, top), stroke, cap = StrokeCap.Round)
        drawLine(cyan, Offset(right, top), Offset(right, top + corner), stroke, cap = StrokeCap.Round)
        drawLine(cyan, Offset(left, bottom), Offset(left + corner, bottom), stroke, cap = StrokeCap.Round)
        drawLine(cyan, Offset(left, bottom), Offset(left, bottom - corner), stroke, cap = StrokeCap.Round)
        drawLine(cyan, Offset(right, bottom), Offset(right - corner, bottom), stroke, cap = StrokeCap.Round)
        drawLine(cyan, Offset(right, bottom), Offset(right, bottom - corner), stroke, cap = StrokeCap.Round)

        // Animated scan line
        val lineY = top + frameHeight * progress
        drawLine(
            color = cyan.copy(alpha = 0.85f),
            start = Offset(left + corner * 0.35f, lineY),
            end = Offset(right - corner * 0.35f, lineY),
            strokeWidth = 2.5.dp.toPx(),
            cap = StrokeCap.Round
        )
    }
}

private suspend fun awaitCameraProvider(context: android.content.Context): ProcessCameraProvider =
    suspendCancellableCoroutine { continuation ->
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener(
            {
                try {
                    continuation.resume(future.get())
                } catch (t: Throwable) {
                    continuation.resumeWithException(t)
                }
            },
            ContextCompat.getMainExecutor(context)
        )
    }

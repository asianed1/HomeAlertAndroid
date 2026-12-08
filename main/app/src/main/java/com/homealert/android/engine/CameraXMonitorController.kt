package com.homealert.android.engine

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.media.MediaActionSound
import android.os.Handler
import android.os.Looper
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.homealert.android.data.model.AppSettings
import com.homealert.android.data.model.MotionTelemetry
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class CameraXMonitorController(
    private val context: Context,
    private val onTelemetry: (MotionTelemetry) -> Unit,
    private val onMotionTriggered: (jpegBytes: ByteArray, motionPercent: Float) -> Unit,
    private val onError: (String) -> Unit
) {
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val captureExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private val motionDetector = MotionDetector()
    private val captureInFlight = AtomicBoolean(false)
    private val shutterSound = MediaActionSound().apply {
        load(MediaActionSound.SHUTTER_CLICK)
    }

    @Volatile
    private var isArmed: Boolean = false

    @Volatile
    private var currentSettings: AppSettings = AppSettings()

    private val hasFlashUnit: Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)
    private var cameraProvider: ProcessCameraProvider? = null
    private var imageCapture: ImageCapture? = null
    private var lastFrameTickMs: Long = 0L

    fun updateSettings(settings: AppSettings) {
        currentSettings = settings
    }

    fun setArmed(armed: Boolean) {
        isArmed = armed
        motionDetector.reset()
        if (!armed) {
            onTelemetry(MotionTelemetry())
        }
    }

    fun bindCamera(
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView?,
        stealthMode: Boolean
    ) {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                cameraProvider = provider
                provider.unbindAll()

                val analysisResolution = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(640, 480),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .build()

                val imageAnalysis = ImageAnalysis.Builder()
                    .setResolutionSelector(analysisResolution)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                    .build()
                    .also { analysis ->
                        analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                            processFrame(imageProxy)
                        }
                    }

                // Prefer 1280x960 ImageCapture for broad Camera2 compatibility
                val captureResolution = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(1280, 960),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                        )
                    )
                    .build()

                val capture = ImageCapture.Builder()
                    .setResolutionSelector(captureResolution)
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setFlashMode(
                        if (currentSettings.deterrentFlashEnabled && hasFlashUnit) {
                            ImageCapture.FLASH_MODE_ON
                        } else {
                            ImageCapture.FLASH_MODE_OFF
                        }
                    )
                    .setJpegQuality(92)
                    .build()

                val selector = CameraSelector.DEFAULT_BACK_CAMERA
                if (previewView != null && !stealthMode) {
                    val preview = Preview.Builder().build().also {
                        it.surfaceProvider = previewView.surfaceProvider
                    }
                    try {
                        provider.bindToLifecycle(lifecycleOwner, selector, preview, imageAnalysis, capture)
                        imageCapture = capture
                    } catch (_: Exception) {
                        // LEGACY / strict LIMITED Camera2 devices only allow 2 simultaneous streams;
                        // fall back to Preview + ImageAnalysis and capture snapshots via YUV fallback.
                        provider.unbindAll()
                        imageCapture = null
                        try {
                            provider.bindToLifecycle(lifecycleOwner, selector, preview, imageAnalysis)
                        } catch (_: Exception) {
                            provider.unbindAll()
                            val defaultAnalysis = ImageAnalysis.Builder()
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                                .build()
                                .also { analysis ->
                                    analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                                        processFrame(imageProxy)
                                    }
                                }
                            provider.bindToLifecycle(lifecycleOwner, selector, preview, defaultAnalysis)
                        }
                    }
                } else {
                    try {
                        provider.bindToLifecycle(lifecycleOwner, selector, imageAnalysis, capture)
                        imageCapture = capture
                    } catch (_: Exception) {
                        provider.unbindAll()
                        imageCapture = null
                        try {
                            provider.bindToLifecycle(lifecycleOwner, selector, imageAnalysis)
                        } catch (_: Exception) {
                            provider.unbindAll()
                            val defaultAnalysis = ImageAnalysis.Builder()
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                                .build()
                                .also { analysis ->
                                    analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                                        processFrame(imageProxy)
                                    }
                                }
                            provider.bindToLifecycle(lifecycleOwner, selector, defaultAnalysis)
                        }
                    }
                }
            } catch (exc: Exception) {
                onError("CameraX bind error: ${exc.message ?: exc.javaClass.simpleName}")
            }
        }, mainExecutor)
    }

    private fun processFrame(imageProxy: ImageProxy) {
        try {
            val now = System.currentTimeMillis()
            val settings = currentSettings
            val lumaFrame = MotionDetector.extractSubsampledLuma(imageProxy, sampleStep = 3)
            val result = motionDetector.analyzeFrame(
                lumaSamples = lumaFrame.bytes,
                timestampMs = now,
                config = MotionDetector.Config(
                    sensitivityAreaPercent = settings.sensitivityPercent,
                    pixelLumaDeltaThreshold = settings.lumaDeltaThreshold,
                    cooldownSeconds = settings.cooldownSeconds,
                    requireRegionCrossing = settings.requireRegionCrossing,
                    zoneLayout = settings.zoneLayout
                ),
                width = lumaFrame.width,
                height = lumaFrame.height,
                previewOnly = !isArmed
            )

            when (result) {
                is MotionDetector.AnalysisResult.Throttled -> Unit
                is MotionDetector.AnalysisResult.BaselineCaptured -> {
                    lastFrameTickMs = now
                }
                is MotionDetector.AnalysisResult.GlobalExposureSuppressed -> {
                    val fps = computeFps(now)
                    onTelemetry(
                        MotionTelemetry(
                            changedAreaPercent = 0f,
                            meanLumaShift = result.meanSignedDelta,
                            globalExposureSuppressed = true,
                            consecutiveMotionFrames = 0,
                            cooldownRemainingSeconds = 0,
                            lastAnalysisFps = fps,
                            boundingBox = null
                        )
                    )
                }
                is MotionDetector.AnalysisResult.Idle -> {
                    val fps = computeFps(now)
                    onTelemetry(
                        MotionTelemetry(
                            changedAreaPercent = result.changedAreaPercent,
                            meanLumaShift = 0f,
                            globalExposureSuppressed = false,
                            consecutiveMotionFrames = result.consecutiveFrames,
                            cooldownRemainingSeconds = result.cooldownRemainingSeconds,
                            lastAnalysisFps = fps,
                            boundingBox = result.boundingBox
                        )
                    )
                }
                is MotionDetector.AnalysisResult.Triggered -> {
                    val fps = computeFps(now)
                    onTelemetry(
                        MotionTelemetry(
                            changedAreaPercent = result.changedAreaPercent,
                            meanLumaShift = 0f,
                            globalExposureSuppressed = false,
                            consecutiveMotionFrames = 2,
                            cooldownRemainingSeconds = settings.cooldownSeconds,
                            lastAnalysisFps = fps,
                            boundingBox = result.boundingBox
                        )
                    )
                    val fallbackJpeg = extractFallbackJpeg(imageProxy)
                    captureFullResolutionSnapshot(result.changedAreaPercent, fallbackJpeg)
                }
            }
        } catch (exc: Exception) {
            onError("Motion analysis error: ${exc.message ?: exc.javaClass.simpleName}")
        } finally {
            imageProxy.close()
        }
    }

    private fun extractFallbackJpeg(imageProxy: ImageProxy): ByteArray? = runCatching {
        val raw = runCatching { imageProxy.toBitmap() }.getOrElse {
            yPlaneToGrayscaleBitmap(imageProxy)
        }
        val deg = imageProxy.imageInfo.rotationDegrees.toFloat()
        val rotated = if (deg != 0f) {
            val matrix = Matrix().apply { postRotate(deg) }
            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true).also {
                if (it !== raw) raw.recycle()
            }
        } else {
            raw
        }
        val baos = ByteArrayOutputStream()
        rotated.compress(Bitmap.CompressFormat.JPEG, 90, baos)
        rotated.recycle()
        baos.toByteArray()
    }.getOrNull()

    private fun yPlaneToGrayscaleBitmap(image: ImageProxy): Bitmap {
        val yPlane = image.planes[0]
        val buffer = yPlane.buffer
        val rowStride = yPlane.rowStride
        val pixelStride = yPlane.pixelStride
        val width = image.width
        val height = image.height
        val pixels = IntArray(width * height)
        buffer.rewind()
        for (y in 0 until height) {
            val rowBase = y * rowStride
            val dstBase = y * width
            for (x in 0 until width) {
                val idx = rowBase + x * pixelStride
                val yVal = if (idx < buffer.limit()) (buffer.get(idx).toInt() and 0xFF) else 0
                pixels[dstBase + x] = Color.rgb(yVal, yVal, yVal)
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun computeFps(nowMs: Long): Float {
        val prev = lastFrameTickMs
        lastFrameTickMs = nowMs
        if (prev == 0L || nowMs <= prev) return 5.0f
        return (1000f / (nowMs - prev).toFloat()).coerceIn(0.5f, 10f)
    }

    private fun captureFullResolutionSnapshot(motionPercent: Float, fallbackJpeg: ByteArray?) {
        if (!captureInFlight.compareAndSet(false, true)) return

        val capture = imageCapture
        if (capture == null) {
            if (fallbackJpeg != null && fallbackJpeg.isNotEmpty()) {
                onMotionTriggered(fallbackJpeg, motionPercent)
            } else {
                onError("Camera capture not initialized yet.")
            }
            motionDetector.reset()
            captureInFlight.set(false)
            return
        }

        val settings = currentSettings
        if (settings.deterrentShutterSoundEnabled) {
            runCatching { shutterSound.play(MediaActionSound.SHUTTER_CLICK) }
        }

        val tempFile = runCatching {
            File.createTempFile("homealert_cap_", ".jpg", context.cacheDir)
        }.getOrElse { exc ->
            if (fallbackJpeg != null && fallbackJpeg.isNotEmpty()) {
                onMotionTriggered(fallbackJpeg, motionPercent)
            } else {
                onError("Temp capture file failed: ${exc.message}")
            }
            motionDetector.reset()
            captureInFlight.set(false)
            return
        }

        val completed = AtomicBoolean(false)
        val watchdogRunnable = Runnable {
            if (completed.compareAndSet(false, true)) {
                runCatching { tempFile.delete() }
                if (fallbackJpeg != null && fallbackJpeg.isNotEmpty()) {
                    onMotionTriggered(fallbackJpeg, motionPercent)
                } else {
                    onError("Camera capture timed out.")
                }
                motionDetector.reset()
                captureInFlight.set(false)
            }
        }
        mainHandler.postDelayed(watchdogRunnable, 2_500L)

        mainExecutor.execute {
            runCatching {
                capture.flashMode = if (settings.deterrentFlashEnabled && hasFlashUnit) {
                    ImageCapture.FLASH_MODE_ON
                } else {
                    ImageCapture.FLASH_MODE_OFF
                }
                val outputOptions = ImageCapture.OutputFileOptions.Builder(tempFile).build()
                capture.takePicture(
                    outputOptions,
                    captureExecutor,
                    object : ImageCapture.OnImageSavedCallback {
                        override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                            mainHandler.removeCallbacks(watchdogRunnable)
                            if (!completed.compareAndSet(false, true)) {
                                runCatching { tempFile.delete() }
                                return
                            }
                            try {
                                val bytes = if (tempFile.exists()) tempFile.readBytes() else ByteArray(0)
                                val finalBytes = if (bytes.isNotEmpty()) bytes else fallbackJpeg
                                if (finalBytes != null && finalBytes.isNotEmpty()) {
                                    onMotionTriggered(finalBytes, motionPercent)
                                } else {
                                    onError("Captured snapshot was empty.")
                                }
                            } catch (exc: Exception) {
                                if (fallbackJpeg != null && fallbackJpeg.isNotEmpty()) {
                                    onMotionTriggered(fallbackJpeg, motionPercent)
                                } else {
                                    onError("Capture read error: ${exc.message}")
                                }
                            } finally {
                                runCatching { tempFile.delete() }
                                motionDetector.reset()
                                captureInFlight.set(false)
                            }
                        }

                        override fun onError(exception: ImageCaptureException) {
                            mainHandler.removeCallbacks(watchdogRunnable)
                            if (!completed.compareAndSet(false, true)) {
                                runCatching { tempFile.delete() }
                                return
                            }
                            runCatching { tempFile.delete() }
                            if (fallbackJpeg != null && fallbackJpeg.isNotEmpty()) {
                                onMotionTriggered(fallbackJpeg, motionPercent)
                            } else {
                                onError("Snapshot capture failed: ${exception.message}")
                            }
                            motionDetector.reset()
                            captureInFlight.set(false)
                        }
                    }
                )
            }.onFailure { exc ->
                mainHandler.removeCallbacks(watchdogRunnable)
                if (completed.compareAndSet(false, true)) {
                    runCatching { tempFile.delete() }
                    if (fallbackJpeg != null && fallbackJpeg.isNotEmpty()) {
                        onMotionTriggered(fallbackJpeg, motionPercent)
                    } else {
                        onError("Snapshot invoke failed: ${exc.message}")
                    }
                    motionDetector.reset()
                    captureInFlight.set(false)
                }
            }
        }
    }

    fun shutdown() {
        isArmed = false
        mainHandler.removeCallbacksAndMessages(null)
        cameraProvider?.unbindAll()
        runCatching { shutterSound.release() }
        analysisExecutor.shutdownNow()
        captureExecutor.shutdownNow()
    }
}

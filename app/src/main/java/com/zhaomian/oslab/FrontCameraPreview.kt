package com.zhaomian.oslab

import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.os.Build
import android.os.SystemClock
import android.os.Trace
import android.util.Log
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.Surface
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.FileNotFoundException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal sealed interface DetectionState {
    data object Waiting : DetectionState
    data object CameraUnavailable : DetectionState
    data object ModelMissing : DetectionState
    data object Failed : DetectionState
    data class Frame(val detection: CameraDetection, val inferenceDetail: String? = null) : DetectionState
}

internal enum class CameraFacing(val label: String) {
    FRONT("前置摄像头"), BACK("后置摄像头");
    val selector: CameraSelector get() = if (this == FRONT) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
    fun reversed() = if (this == FRONT) BACK else FRONT
}

private data class CameraOverlay(val faces: List<DetectedFace> = emptyList(), val frameKey: String? = null)

@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
@Composable
internal fun FrontCameraPreview(
    modifier: Modifier = Modifier,
    experimentalPolicy: FaceInferencePolicy? = null,
    onFeature: ((FloatArray) -> String)? = null,
    facing: CameraFacing = CameraFacing.FRONT,
    onFlip: (() -> Unit)? = null,
    onDetection: (DetectionState) -> Unit,
) {
    val context = LocalContext.current
    val runtime by InferenceRuntime.state.collectAsState()
    val mode = runtime.mode
    val config = runtime.config
    val owner = LocalLifecycleOwner.current
    val report by rememberUpdatedState(onDetection)
    val handleFeature by rememberUpdatedState(onFeature)
    val preview = remember(context) {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    var cameraMessage by remember(facing) { mutableStateOf<String?>("正在启动${facing.label}…") }
    var overlay by remember { mutableStateOf(CameraOverlay()) }

    DisposableEffect(preview, owner, experimentalPolicy, mode, config, facing) {
        val session = java.util.UUID.randomUUID().toString()
        InferenceRuntime.beginSession(session)
        val main = ContextCompat.getMainExecutor(context)
        val worker = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "zhaomian-frame-analysis") }
        val active = AtomicBoolean(true)
        val sensorToView = AtomicReference<Matrix?>()
        val cameraClockRealtime = AtomicBoolean(false)
        // Both inference and resource cleanup run on the same worker.
        var detector: ScrfdDetector? = null
        var pipeline: FaceBackend? = null
        var previousRotation: Int? = null
        var previousDimensions: Pair<Int, Int>? = null
        var analysisFailed = false
        var reportedMissingTransform = false
        var callbackCount = 0L
        var inferenceCount = 0L
        var discardedCount = 0L
        var terminalState: DetectionState? = null
        val sessionStartedNs = SystemClock.elapsedRealtimeNanos()

        fun stage(message: String) {
            Log.i("FaceAnalysis", "$message after ${(SystemClock.elapsedRealtimeNanos() - sessionStartedNs) / 1_000_000} ms")
        }
        stage("Camera analysis session starting")

        fun publish(state: DetectionState, frameKey: String? = null) {
            if (!active.get() || terminalState != null) return
            if (state == DetectionState.ModelMissing || state == DetectionState.Failed ||
                state == DetectionState.CameraUnavailable) terminalState = state
            overlay = if (state is DetectionState.Frame) CameraOverlay(state.detection.faces, frameKey) else CameraOverlay()
            report(state)
        }

        fun reportFailure(exception: Exception) {
            Log.w("FaceAnalysis", "Face inference unavailable", exception)
            main.execute { publish(DetectionState.Failed) }
        }

        publish(DetectionState.Waiting)
        val controller = LifecycleCameraController(context).apply {
            cameraSelector = facing.selector
            setEnabledUseCases(CameraController.IMAGE_ANALYSIS)
            setImageAnalysisBackpressureStrategy(if (config.backpressure == CameraBackpressure.KEEP_ONLY_LATEST)
                ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST else ImageAnalysis.STRATEGY_BLOCK_PRODUCER)
            setImageAnalysisImageQueueDepth(2)
        }

        var wasStreaming = false
        val streamObserver = Observer<PreviewView.StreamState> { stream ->
            if (stream == PreviewView.StreamState.STREAMING) {
                if (!wasStreaming) publish(DetectionState.Waiting)
                cameraClockRealtime.set(runCatching {
                    controller.cameraInfo?.let { info ->
                        Camera2CameraInfo.from(info).getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
                    } == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
                }.getOrDefault(false))
                wasStreaming = true
                cameraMessage = null
            } else {
                cameraClockRealtime.set(false)
                worker.execute { pipeline?.reset() }
                if (wasStreaming) publish(DetectionState.Waiting)
                wasStreaming = false
                overlay = CameraOverlay()
                cameraMessage = "正在等待${facing.label}画面…"
            }
        }
        preview.previewStreamState.observe(owner, streamObserver)

        val analyzer = object : ImageAnalysis.Analyzer {
            override fun getTargetCoordinateSystem(): Int = ImageAnalysis.COORDINATE_SYSTEM_VIEW_REFERENCED

            override fun updateTransform(matrix: Matrix?) {
                // CameraX can deliver a new Matrix instance with identical values after layout.
                // Retain the old instance in that case so in-flight results are not discarded.
                val current = sensorToView.get()
                if (!sameTransform(current, matrix)) {
                    sensorToView.set(matrix?.let(::Matrix))
                    stage(if (matrix == null) "Preview transform unavailable" else "Preview transform changed")
                }
            }

            override fun analyze(image: ImageProxy) {
                val timing = FrameTiming(session, callbackCount + 1, mode, experimentalPolicy != null, config)
                var inferenceUnavailable = false
                var uiWait: UiQueueTrace? = null
                android.os.Trace.beginSection("zm.frame.${session.take(8)}.f${timing.id}")
                try {
                    if (!active.get() || analysisFailed) return
                    val readyDetector = detector ?: return
                    val viewMatrix = sensorToView.get() ?: run {
                        if (!reportedMissingTransform) stage("Waiting for preview transform")
                        reportedMissingTransform = true
                        return
                    }
                    reportedMissingTransform = false
                    val rawToSensor = Matrix()
                    if (!image.imageInfo.sensorToBufferTransformMatrix.invert(rawToSensor)) return
                    callbackCount++
                    val frameKey = if (Build.VERSION.SDK_INT >= 29 && Trace.isEnabled()) {
                        val key = "${session.take(8)}.f${timing.id}"
                        val clock = if (cameraClockRealtime.get()) 1 else 0
                        traceStage("zm.capture.$key.c${timing.callbackNs}.t${image.imageInfo.timestamp}.r$clock") {}
                        key
                    } else null
                    if (callbackCount == 1L) {
                        InferenceRuntime.forSession(session) {
                            it.copy(analysisResolution = android.util.Size(image.width, image.height),
                                analysisRotation = image.imageInfo.rotationDegrees)
                        }
                        stage("First analysis callback")
                    }
                    val start = SystemClock.elapsedRealtimeNanos()
                    val frameToView = Matrix().apply { setConcat(viewMatrix, rawToSensor) }
                    var inferenceDetail: String? = null
                    val mapped = traceStage("zm.detect") { readyDetector.analyze(image, timing) }.use { frame ->
                        timing.detectionEndNs = SystemClock.elapsedRealtimeNanos()
                        InferenceRuntime.forSession(session) {
                            it.copy(frameCount = it.frameCount + 1, detectionMs = (SystemClock.elapsedRealtimeNanos() - start) / 1e6, thread = Thread.currentThread().name)
                        }
                        pipeline?.let { inference ->
                            val rotation = image.imageInfo.rotationDegrees
                            val dimensions = frame.bitmap.width to frame.bitmap.height
                            if (previousRotation != rotation || previousDimensions != dimensions) inference.reset()
                            previousRotation = rotation
                            previousDimensions = dimensions
                            withInferenceOrientation(frame.bitmap, frame.faces, rotation) { upright, uprightFaces ->
                                val result = inference.analyze(
                                    upright, uprightFaces,
                                    SystemClock.elapsedRealtime(),
                                    timing,
                                )
                                inferenceUnavailable = result is FaceInferenceResult.Unavailable
                                inferenceDetail = when (result) {
                                    FaceInferenceResult.NoFace -> "实验推理：等待人脸"
                                    FaceInferenceResult.MultipleFaces -> "实验推理：多人，已重置"
                                    FaceInferenceResult.FaceOutOfFrame -> "实验推理：请将整张脸移入画面"
                                    is FaceInferenceResult.Unavailable -> result.reason
                                    is FaceInferenceResult.LivenessPending -> "实验活体：连续 ${result.consecutiveFrames}/${experimentalPolicy?.requiredConsecutiveFrames} 帧 · 分数 ${"%.3f".format(result.scores.live)}"
                                    is FaceInferenceResult.LivenessRejected -> "实验活体：未达到阈值 · 分数 ${"%.3f".format(result.scores.live)}"
                                    is FaceInferenceResult.PhotoFeatureReady -> {
                                        result.embedding.fill(0f)
                                        "图片结果不用于实时活体或注册"
                                    }
                                    is FaceInferenceResult.FeatureReady -> {
                                        try {
                                            if (active.get()) traceStage("zm.match") { handleFeature?.invoke(result.embedding) }
                                                ?: "实验推理：已提取 ${result.embedding.size} 维特征，未保存"
                                            else "本次推理已结束"
                                        } finally {
                                            result.embedding.fill(0f)
                                        }
                                    }
                                }
                            }
                        }
                        frame.faces.map { it.mapBy(frameToView) }
                    }
                    val elapsedMs = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0
                    val analysisEndNs = SystemClock.elapsedRealtimeNanos()
                    inferenceCount++
                    if (inferenceCount == 1L || inferenceCount % 30L == 0L) stage("Inference completed #$inferenceCount in $elapsedMs ms")
                    val sample = timing.snapshot(analysisEndNs, SystemClock.elapsedRealtimeNanos(), if (inferenceUnavailable) "error" else "displayed")
                    val queuedTrace = UiQueueTrace(timing)
                    uiWait = queuedTrace
                    main.execute {
                        queuedTrace.close()
                        traceStage("zm.ui.${session.take(8)}.f${timing.id}") {
                        if (sensorToView.get() === viewMatrix && cameraMessage == null) {
                            if (active.get()) {
                                publish(DetectionState.Frame(CameraDetection(mapped, elapsedMs), inferenceDetail),
                                    frameKey.takeUnless { inferenceUnavailable })
                                FrameMeasurements.store.add(sample.copy(uiPublishedNs = SystemClock.elapsedRealtimeNanos()))
                            } else FrameMeasurements.store.add(sample.copy(outcome = "discarded"))
                        } else if (active.get()) {
                            FrameMeasurements.store.add(sample.copy(outcome = "discarded"))
                            discardedCount++
                            if (discardedCount == 1L || discardedCount % 30L == 0L) stage("Discarded result after transform/stream change #$discardedCount")
                        } else FrameMeasurements.store.add(sample.copy(outcome = "discarded"))
                        }
                    }
                } catch (exception: Exception) {
                    uiWait?.close()
                    FrameMeasurements.store.add(timing.snapshot(SystemClock.elapsedRealtimeNanos(), outcome = "error"))
                    analysisFailed = true
                    reportFailure(exception)
                } finally {
                    try { image.close() } finally { android.os.Trace.endSection() }
                }
            }
        }

        controller.initializationFuture.addListener({
            if (active.get()) {
                try {
                    controller.initializationFuture.get()
                    if (!controller.hasCamera(facing.selector)) {
                        cameraMessage = "这台设备没有可用的${facing.label}"
                        publish(DetectionState.CameraUnavailable)
                    } else {
                        // Register before PreviewView attaches: CameraController does not replay
                        // an earlier preview transform to an analyzer installed afterwards.
                        controller.setImageAnalysisAnalyzer(worker, analyzer)
                        stage("Analyzer attached before preview")
                        preview.controller = controller
                        controller.bindToLifecycle(owner)
                        worker.execute {
                            try {
                                stage("Loading SCRFD")
                                detector = ScrfdDetector.open(context.applicationContext, config.intraThreads)
                                stage("SCRFD loaded")
                                if (experimentalPolicy != null) stage("Loading liveness and embedding models")
                                pipeline = experimentalPolicy?.let { InferenceRuntime.open(context.applicationContext, it, session, mode, config) }
                                stage("Models ready")
                            } catch (_: FileNotFoundException) {
                                analysisFailed = true
                                main.execute { publish(DetectionState.ModelMissing) }
                            } catch (exception: Exception) {
                                analysisFailed = true
                                reportFailure(exception)
                            }
                        }
                    }
                } catch (exception: Exception) {
                    Log.w("FrontCameraPreview", "Unable to bind the front camera", exception)
                    cameraMessage = "摄像头启动失败，请暂停后重试"
                    publish(DetectionState.CameraUnavailable)
                }
            }
        }, main)

        onDispose {
            active.set(false)
            stage("Camera analysis session disposed")
            preview.previewStreamState.removeObserver(streamObserver)
            controller.clearImageAnalysisAnalyzer()
            controller.unbind()
            preview.controller = null
            worker.execute {
                try { pipeline?.close() } finally { detector?.close() }
            }
            worker.shutdown()
        }
    }

    Box(modifier, contentAlignment = Alignment.Center) {
        Box(
            Modifier.fillMaxSize().background(
                Brush.radialGradient(
                    colors = listOf(Color(0xFF344B6B), Color(0xFF1C2A48), Color(0xFF141D33)),
                ),
            ),
        )
        AndroidView(factory = { preview }, modifier = Modifier.fillMaxSize())
        Canvas(Modifier.fillMaxSize()) {
            val frame = overlay
            val label = frame.frameKey?.let { "zm.draw.$it" }
            if (label != null) Trace.beginSection(label)
            try {
                val accent = Color(0xFF86F3CC)
                val grid = Color(0xFF9CB2D4).copy(alpha = 0.14f)
                for (x in 16..size.width.toInt() step 25) {
                    drawLine(grid, Offset(x.toFloat(), 0f), Offset(x.toFloat(), size.height), strokeWidth = 1.dp.toPx())
                }
                for (y in 17..size.height.toInt() step 25) {
                    drawLine(grid, Offset(0f, y.toFloat()), Offset(size.width, y.toFloat()), strokeWidth = 1.dp.toPx())
                }
                for (face in frame.faces) {
                    val box = face.box
                    drawRect(accent, Offset(box.left, box.top), Size(box.right - box.left, box.bottom - box.top), style = Stroke(2.dp.toPx()))
                    for (point in face.points) drawCircle(accent, radius = 2.5.dp.toPx(), center = Offset(point.x, point.y))
                }
            } finally {
                if (label != null) Trace.endSection()
            }
        }
        Row(
            modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.clickable(enabled = onFlip != null, role = androidx.compose.ui.semantics.Role.Button) { onFlip?.invoke() }
                .padding(vertical = 8.dp)) {
                CameraBadge(if (onFlip != null) "${facing.label} ⇄" else facing.label, Color.Black.copy(alpha = 0.42f), Color.White)
            }
            val score = overlay.faces.maxOfOrNull(DetectedFace::score)
            CameraBadge(
                score?.let { "检测 ${(it * 100).toInt()}%" } ?: "人脸检测",
                Color(0xFF163A38).copy(alpha = 0.88f),
                Color(0xFF86F3CC),
            )
        }
        Text(
            text = when (overlay.faces.size) {
                0 -> "请保持正对镜头"
                1 -> if (experimentalPolicy == null) "人脸检测中 · 可开启联合推理实验" else "联合推理实验中 · 请保持正对镜头"
                else -> "请确保画面中只有一人"
            },
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 11.dp),
            color = Color.White,
            style = MaterialTheme.typography.labelMedium,
        )
        cameraMessage?.let {
            Surface(
                color = Color(0xFF111827).copy(alpha = 0.76f),
                shape = RoundedCornerShape(12.dp),
            ) {
                Text(it, modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp), color = Color.White)
            }
        }
    }
}

/** Null denotes an unavailable preview transform; exact equality preserves real rotation changes. */
internal fun sameTransform(first: Matrix?, second: Matrix?): Boolean {
    if (first === second) return true
    if (first == null || second == null) return false
    val firstValues = FloatArray(9)
    val secondValues = FloatArray(9)
    first.getValues(firstValues)
    second.getValues(secondValues)
    return firstValues.contentEquals(secondValues)
}

@Composable
private fun CameraBadge(label: String, background: Color, foreground: Color) {
    Surface(color = background, shape = RoundedCornerShape(50)) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
            color = foreground,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

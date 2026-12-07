package com.zhaomian.oslab

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.Locale
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.roundToInt

internal enum class ImageTool(val title: String) { RECOGNITION("图片识别"), BENCHMARK("一键性能对比") }

/** Decode to software pixels, apply EXIF orientation, and bound IPC/preprocessing memory. */
internal fun loadPhoto(context: Context, uri: Uri): Bitmap {
    val resolver = context.contentResolver
    val decoded = if (Build.VERSION.SDK_INT >= 28) {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val scale = minOf(1.0, 640.0 / maxOf(info.size.width, info.size.height))
            decoder.setTargetSize((info.size.width * scale).roundToInt().coerceAtLeast(1),
                (info.size.height * scale).roundToInt().coerceAtLeast(1))
        }
    } else {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, bounds) }
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "图片无法读取，请更换图片" }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1280) sample *= 2
        val pixels = resolver.openInputStream(uri).use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply {
                inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888
            })
        } ?: error("图片解码失败")
        val orientation = resolver.openInputStream(uri).use { input ->
            requireNotNull(input)
            ExifInterface(input).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }
        val matrix = Matrix().apply {
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> setRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> setScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> { setRotate(90f); postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_90 -> setRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> { setRotate(-90f); postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_270 -> setRotate(-90f)
            }
        }
        Bitmap.createBitmap(pixels, 0, 0, pixels.width, pixels.height, matrix, true).also {
            if (it !== pixels) pixels.recycle()
        }
    }
    val scale = minOf(1.0, 640.0 / maxOf(decoded.width, decoded.height))
    val resized = if (scale < 1) Bitmap.createScaledBitmap(decoded,
        (decoded.width * scale).roundToInt().coerceAtLeast(1), (decoded.height * scale).roundToInt().coerceAtLeast(1), true)
        .also { if (it !== decoded) decoded.recycle() } else decoded
    return if (resized.config == Bitmap.Config.ARGB_8888) resized else
        requireNotNull(resized.copy(Bitmap.Config.ARGB_8888, false)).also { resized.recycle() }
}

internal data class PhotoResult(val faces: List<DetectedFace>, val detail: String, val elapsedMs: Double)
internal data class PhotoSample(val elapsedMs: Double, val models: ModelTimings, val workerPid: Int,
                                val request: Long, val ipcMs: Double?)
internal data class BenchmarkGroup(val mode: InferenceMode, val threads: Int,
                                  val samples: List<PhotoSample> = emptyList(), val error: String? = null) {
    val label: String get() = "${if (mode == InferenceMode.LOCAL) "单进程" else "双进程"} · $threads 线程"
    val mean: Double? get() = samples.takeIf { it.isNotEmpty() }?.map { it.elapsedMs }?.average()
    val p95: Double? get() = samples.map { it.elapsedMs }.sorted().let {
        it.takeIf { it.isNotEmpty() }?.get(ceil(it.size * .95).toInt() - 1)
    }
}

private class StaticPhotoEngine private constructor(
    private val detector: ScrfdDetector,
    private val backend: FaceBackend,
    private val mode: InferenceMode,
    private val config: ExperimentConfig,
    private val session: String,
) : AutoCloseable {
    private var sequence = 0L
    fun analyze(bitmap: Bitmap, purpose: FramePurpose): Triple<List<DetectedFace>, FaceInferenceResult, PhotoSample> {
        val timing = FrameTiming(session, ++sequence, mode, true, config)
        val start = SystemClock.elapsedRealtimeNanos()
        val faces = detector.detect(bitmap, Rect(0, 0, bitmap.width, bitmap.height), 0, timing)
        val result = backend.analyze(bitmap, faces, SystemClock.elapsedRealtime(), timing, purpose)
        val elapsed = (SystemClock.elapsedRealtimeNanos() - start) / 1e6
        val ipc = if (mode == InferenceMode.REMOTE && timing.inferenceEndNs > timing.inferenceStartNs)
            (timing.inferenceEndNs - timing.inferenceStartNs) / 1e6 else null
        return Triple(faces, result, PhotoSample(elapsed, timing.models, timing.inferenceProcessId, timing.requestId, ipc))
    }
    override fun close() { try { backend.close() } finally { detector.close() } }
    companion object {
        fun open(context: Context, mode: InferenceMode, config: ExperimentConfig): StaticPhotoEngine {
            val detector = ScrfdDetector.open(context, config.intraThreads)
            try {
                val session = UUID.randomUUID().toString()
                return StaticPhotoEngine(detector, InferenceRuntime.open(context, experimentalFacePolicy(), session, mode, config),
                    mode, config, session)
            } catch (error: Exception) { detector.close(); throw error }
        }
    }
}

internal fun analyzePhoto(context: Context, bitmap: Bitmap, mode: InferenceMode, config: ExperimentConfig): PhotoResult =
    StaticPhotoEngine.open(context, mode, config).use { engine ->
        val (faces, result, sample) = engine.analyze(bitmap, FramePurpose.PHOTO)
        val detail = when (result) {
            FaceInferenceResult.NoFace -> "未检测到人脸，请换一张清晰正脸照片"
            FaceInferenceResult.MultipleFaces -> "检测到多张人脸；当前图片匹配需要完整单人正脸"
            FaceInferenceResult.FaceOutOfFrame -> "请使用整张脸均在画面内的照片"
            is FaceInferenceResult.Unavailable -> error(result.reason)
            is FaceInferenceResult.PhotoFeatureReady -> try {
                val templates = FaceTemplateStore(context).list()
                try {
                    when (val match = matchFace(result.embedding, templates, EDGEFACE_TEMPLATE_VERSION, EXPERIMENTAL_MATCH_THRESHOLD)) {
                        FaceMatch.NoTemplates -> "尚无本地模板，请先在注册页录入"
                        FaceMatch.IncompatibleTemplates -> "模板模型版本不兼容，请重新注册"
                        is FaceMatch.Unknown -> "未知身份 · 余弦 ${"%.3f".format(Locale.ROOT, match.bestScore)}"
                        is FaceMatch.Ambiguous -> "模板结果接近，暂不确认身份"
                        is FaceMatch.Matched -> "图片匹配：${match.name} · 余弦 ${"%.3f".format(Locale.ROOT, match.score)}"
                    }
                } finally { templates.forEach { it.embedding.fill(0f) } }
            } finally { result.embedding.fill(0f) }
            else -> error("图片模式返回了不匹配的实时结果")
        }
        PhotoResult(faces, detail, sample.elapsedMs)
    }

/** Same input, sequential work, 2 warmups and 10 measured runs per configuration. */
internal suspend fun benchmarkPhoto(context: Context, bitmap: Bitmap,
    update: suspend (String, List<BenchmarkGroup>) -> Unit): List<BenchmarkGroup> {
    val groups = mutableListOf<BenchmarkGroup>()
    for (mode in InferenceMode.entries) for (threads in listOf(1, 2)) {
        currentCoroutineContext().ensureActive()
        val config = ExperimentConfig(intraThreads = threads)
        val group = BenchmarkGroup(mode, threads)
        val samples = mutableListOf<PhotoSample>()
        val completed = try {
            StaticPhotoEngine.open(context, mode, config).use { engine ->
                repeat(12) { iteration ->
                    currentCoroutineContext().ensureActive()
                    update("${group.label} · ${if (iteration < 2) "预热 ${iteration + 1}/2" else "测试 ${iteration - 1}/10"}", groups.toList())
                    val (faces, result, sample) = engine.analyze(bitmap, FramePurpose.BENCHMARK)
                    try {
                        if (result is FaceInferenceResult.Unavailable) error(result.reason)
                        require(faces.size == 1 && result is FaceInferenceResult.PhotoFeatureReady &&
                            sample.models.scrfdNs > 0 && sample.models.miniFasNs > 0 && sample.models.edgeFaceNs > 0) {
                            "需完整单人正脸，才能比较三模型。请换一张图片。"
                        }
                        if (iteration >= 2) samples.add(sample)
                    } finally { (result as? FaceInferenceResult.PhotoFeatureReady)?.embedding?.fill(0f) }
                }
            }
            group.copy(samples = samples.toList())
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (error: Exception) { group.copy(error = error.message ?: "测试失败") }
        groups.add(completed)
        update("已完成 ${groups.size}/4 组", groups.toList())
    }
    return groups.toList()
}

internal fun benchmarkCsv(groups: List<BenchmarkGroup>): String {
    val header = "mode,threads,sample,latency_ms,scrfd_ms,minifas_ms,edgeface_ms,host_pid,worker_pid,ipc_request_id,ipc_round_trip_ms,detector_input_side"
    fun number(value: Double) = "%.6f".format(Locale.ROOT, value)
    val rows = groups.flatMap { group -> group.samples.mapIndexed { index, sample ->
        listOf(if (group.mode == InferenceMode.LOCAL) "single" else "dual", group.threads, index + 1,
            number(sample.elapsedMs), number(sample.models.scrfdNs / 1e6), number(sample.models.miniFasNs / 1e6),
            number(sample.models.edgeFaceNs / 1e6), Process.myPid(), sample.workerPid, sample.request,
            sample.ipcMs?.let(::number) ?: "", 640).joinToString(",")
    } }
    return (listOf(header) + rows).joinToString("\n", postfix = "\n")
}

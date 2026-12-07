package com.zhaomian.oslab

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.ExifInterface
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

/** Generated inputs only; verifies static/live isolation and actual local/remote model parity. */
internal fun runImageToolsChecks(context: Context): JSONObject {
    val checks = JSONArray()
    fun checkCase(name: String, action: () -> Unit) {
        val row = JSONObject().put("name", name)
        try { action(); row.put("passed", true) }
        catch (error: Throwable) { row.put("passed", false).put("error", "${error.javaClass.simpleName}: ${error.message}") }
        checks.put(row)
    }
    checkCase("Decode applies orientation and bounds software pixels") {
        val original = Bitmap.createBitmap(800, 400, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.RED)
        }
        val file = File(context.cacheDir, "photo-tools-${UUID.randomUUID()}.jpg")
        try {
            file.outputStream().use { original.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            ExifInterface(file.path).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                saveAttributes()
            }
            val loaded = loadPhoto(context, Uri.fromFile(file))
            try {
                check(loaded.width == 320 && loaded.height == 640)
                check(loaded.config == Bitmap.Config.ARGB_8888)
                check(Color.red(loaded.getPixel(0, 0)) > 240)
            } finally { loaded.recycle() }
        } finally { original.recycle(); file.delete() }
    }
    val bitmap = fixtureBitmap(160, 160)
    val face = DetectedFace(FaceBox(20f, 20f, 100f, 120f), listOf(
        FacePoint(38.2946f, 51.6963f), FacePoint(73.5318f, 51.5014f),
        FacePoint(56.0252f, 71.7366f), FacePoint(41.5493f, 92.3655f), FacePoint(70.7299f, 92.2041f)), .99f)
    try {
        for (purpose in FramePurpose.entries) checkCase("Purpose $purpose survives IPC without weakening live mode") {
            val prepared = prepareFaceFrame(bitmap, listOf(face), 1, purpose)
            try {
                val restored = PreparedFaceFrame.fromBundle(prepared.toBundle("photo-check", experimentalFacePolicy()))
                try { check(restored.purpose == purpose) } finally { restored.clear() }
            } finally { prepared.clear() }
        }
        checkCase("Photo feature is a distinct result without live scores") {
            val embedding = FloatArray(512) { if (it == 0) 1f else 0f }
            val bundle = FaceInferenceResult.PhotoFeatureReady(embedding).toBundle()
            check(bundle.getString("kind") == "photoFeature" && !bundle.containsKey("scores"))
            val decoded = decodeInferenceResult(bundle)
            check(decoded is FaceInferenceResult.PhotoFeatureReady)
            decoded.embedding.fill(0f); embedding.fill(0f)
        }
        val client = RemoteInferenceClient(context)
        client.connect()
        try {
            for (purpose in listOf(FramePurpose.PHOTO, FramePurpose.BENCHMARK)) {
                checkCase("$purpose local/remote output parity and model stages") {
                    val frame = prepareFaceFrame(bitmap, listOf(face), 2, purpose)
                    try {
                        FaceInferencePipeline.open(context, experimentalFacePolicy(), 1).use { local ->
                            var stages: ModelTimings? = null
                            val expected = local.analyzePrepared(frame) { stages = it }
                            val session = UUID.randomUUID().toString()
                            val timing = FrameTiming(session, 1, InferenceMode.REMOTE, true, ExperimentConfig(1))
                            val actual = client.infer(frame, experimentalFacePolicy(), session, session,
                                config = ExperimentConfig(1), timing = timing)
                            check(expected is FaceInferenceResult.PhotoFeatureReady && actual is FaceInferenceResult.PhotoFeatureReady)
                            try {
                                check(expected.embedding.indices.all { abs(expected.embedding[it] - actual.embedding[it]) < 1e-4f })
                                check(requireNotNull(stages).edgeFaceNs > 0 && timing.models.edgeFaceNs > 0)
                                check((timing.models.miniFasNs > 0) == (purpose == FramePurpose.BENCHMARK))
                                check(timing.inferenceProcessId != android.os.Process.myPid())
                            } finally { expected.embedding.fill(0f); actual.embedding.fill(0f) }
                        }
                    } finally { frame.clear() }
                }
            }
        } finally { client.disconnect() }
        checkCase("Live mode still enforces its consecutive-frame gate") {
            val frame = prepareFaceFrame(bitmap, listOf(face), 3)
            try {
                FaceInferencePipeline.open(context, experimentalFacePolicy(), 1).use { pipeline ->
                    val result = pipeline.analyzePrepared(frame)
                    check(result !is FaceInferenceResult.PhotoFeatureReady && result !is FaceInferenceResult.FeatureReady)
                }
            } finally { frame.clear() }
        }
        checkCase("Summary percentiles and CSV remain valid in comma-decimal locales") {
            val prior = Locale.getDefault()
            try {
                Locale.setDefault(Locale.GERMANY)
                val samples = (1..10).map { PhotoSample(it.toDouble(), ModelTimings(1, 2, 3), 42, it.toLong(), null) }
                val group = BenchmarkGroup(InferenceMode.LOCAL, 1, samples)
                check(group.mean == 5.5 && group.p95 == 10.0)
                val lines = benchmarkCsv(listOf(group)).trim().lines()
                check(lines.size == 11 && lines.all { it.split(',').size == 12 })
                check(lines[1].contains("1.000000"))
            } finally { Locale.setDefault(prior) }
        }
    } finally { bitmap.recycle() }
    return JSONObject().put("suite", "photo-tools-v1").put("checks", checks)
        .put("failed", (0 until checks.length()).count { !checks.getJSONObject(it).getBoolean("passed") })
}

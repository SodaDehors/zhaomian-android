package com.zhaomian.oslab

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.os.Process
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.max

/** Test-only direct model kernels; not a camera/pipeline or accuracy benchmark. */
internal fun runThreadBenchmark(context: Context, optimization: Boolean = false): JSONObject {
    val runs = JSONArray()
    val assets = JSONArray()
    val report = JSONObject().put("suite", if (optimization) "fixed-input-graph-benchmark-v1" else "fixed-input-thread-benchmark-v1")
        .put("device", android.os.Build.FINGERPRINT).put("sdk", android.os.Build.VERSION.SDK_INT)
        .put("ort_version", OrtEnvironment.getEnvironment().version)
        .put("warmup", 3).put("iterations", 20).put("pairs", 3)
        .put("absolute_tolerance", 1e-4).put("relative_tolerance", 1e-4)
        .put("runs", runs).put("assets", assets)
        .put("limits", "Synthetic tensors, direct CPU Session.run only. No camera, AIDL, UI FPS/jank, accuracy, spoof resistance or physical-device conclusion. Process CPU block includes output checking; session latency excludes it. Sequential model sessions, not resident three-model pipeline.")
    try {
        check(ModelAssetInventory.inspect(context).all { it.state == ModelAssetState.VERIFIED_FILE })
        val environment = OrtEnvironment.getEnvironment()
        val referenceFile = File(context.filesDir, "model-reference-v1.bin")
        if (optimization) referenceFile.outputStream().close()
        for ((asset, side) in listOf(SCRFD_ASSET to 640, MINIFAS_ASSET to 80, EDGEFACE_ASSET to 112)) {
            val bytes = context.assets.open(asset).use { it.readBytes() }
            assets.put(JSONObject().put("asset", asset).put("bytes", bytes.size)
                .put("sha256", MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }))
            val shape = longArrayOf(1, 3, side.toLong(), side.toLong())
            val values = ByteBuffer.allocateDirect(3 * side * side * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            for (i in 0 until values.capacity()) {
                val pixel = (i * 37 + 17) % 256
                values.put(i, if (asset == MINIFAS_ASSET) pixel.toFloat() else (pixel - 127.5f) / 128f)
            }
            val inputBytes = ByteArray(values.capacity() * 4)
            ByteBuffer.wrap(inputBytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().put(values.duplicate())
            val inputHash = MessageDigest.getInstance("SHA-256").digest(inputBytes).joinToString("") { "%02x".format(it.toInt() and 255) }
            var reference: List<Pair<String, FloatArray>>? = null
            OnnxTensor.createTensor(environment, values, shape).use { tensor ->
                for (pair in 0..2) for (arm in if (pair % 2 == 0) listOf(1, 2) else listOf(2, 1)) {
                    val threads = if (optimization) 2 else arm
                    val opt = if (arm == 1) OrtSession.SessionOptions.OptLevel.ALL_OPT else OrtSession.SessionOptions.OptLevel.NO_OPT
                    val options = OrtSession.SessionOptions()
                    try {
                        options.setIntraOpNumThreads(threads)
                        options.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                        options.setInterOpNumThreads(1)
                        if (optimization) options.setOptimizationLevel(opt)
                        environment.createSession(bytes, options).use { session ->
                            val input = session.inputInfo.entries.single()
                            val info = input.value.info as TensorInfo
                            check(info.shape.size == 4 && info.shape.indices.all { info.shape[it] < 0 || info.shape[it] == shape[it] })
                            var maxAbsolute = 0.0
                            var maxToleranceRatio = 0.0
                            fun validate(result: OrtSession.Result) {
                                val outputs = session.outputNames.sorted().map { name ->
                                    val output = result.get(name).get() as OnnxTensor
                                    val buffer = requireNotNull(output.floatBuffer)
                                    name to FloatArray(buffer.remaining()).also(buffer::get)
                                }
                                check(outputs.all { it.second.isNotEmpty() && it.second.all(Float::isFinite) })
                                val expected = reference
                                if (expected == null) {
                                    reference = outputs
                                    if (optimization) {
                                        DataOutputStream(java.io.FileOutputStream(referenceFile, true).buffered()).use { file ->
                                            file.writeUtf8(asset)
                                            file.writeInt(outputs.size)
                                            outputs.forEach { (name, values) ->
                                                file.writeUtf8(name)
                                                val tensorInfo = (result.get(name).get() as OnnxTensor).info
                                                file.writeInt(tensorInfo.shape.size)
                                                tensorInfo.shape.forEach(file::writeLong)
                                                file.writeInt(values.size)
                                                values.forEach(file::writeFloat)
                                            }
                                        }
                                    }
                                }
                                else {
                                    check(outputs.size == expected.size)
                                    outputs.zip(expected).forEach { (actual, baseline) ->
                                    check(actual.first == baseline.first && actual.second.size == baseline.second.size)
                                    actual.second.indices.forEach { i ->
                                        val error = abs(actual.second[i].toDouble() - baseline.second[i])
                                        val tolerance = 1e-4 + 1e-4 * abs(baseline.second[i].toDouble())
                                        maxAbsolute = max(maxAbsolute, error)
                                        maxToleranceRatio = max(maxToleranceRatio, error / tolerance)
                                        check(error <= tolerance) { "Output mismatch: $asset threads=$threads ${actual.first}[$i]" }
                                    }
                                }
                                }
                            }
                            repeat(3) { session.run(mapOf(input.key to tensor)).use(::validate) }
                            val durations = JSONArray()
                            val blockStart = SystemClock.elapsedRealtimeNanos()
                            val cpuStart = Process.getElapsedCpuTime()
                            repeat(20) {
                                val start = SystemClock.elapsedRealtimeNanos()
                                val output = session.run(mapOf(input.key to tensor))
                                val end = SystemClock.elapsedRealtimeNanos()
                                output.use(::validate)
                                durations.put(end - start)
                            }
                            val row = JSONObject().put("asset", asset).put("pair", pair + 1).put("intra_threads", threads)
                                .put("execution", "SEQUENTIAL").put("inter_threads", 1).put("provider", "CPU/default")
                                .put("input_shape", JSONArray(shape.toList())).put("input_sha256_le_f32", inputHash)
                                .put("durations_ns", durations).put("block_cpu_ms", Process.getElapsedCpuTime() - cpuStart)
                                .put("block_wall_ns", SystemClock.elapsedRealtimeNanos() - blockStart)
                                .put("output_sizes", JSONArray(requireNotNull(reference).map { it.second.size }))
                                .put("max_absolute_error", maxAbsolute).put("max_tolerance_ratio", maxToleranceRatio)
                            if (optimization) row.put("graph_optimization", opt.name)
                            runs.put(row)
                        }
                    } finally { options.close() }
                }
            }
            values.clear()
        }
        if (optimization) report.put("reference_sha256", MessageDigest.getInstance("SHA-256")
            .digest(referenceFile.readBytes()).joinToString("") { "%02x".format(it.toInt() and 255) })
        report.put("failed", 0)
    } catch (failure: Throwable) {
        report.put("failed", 1).put("error", "${failure.javaClass.simpleName}: ${failure.message}")
    }
    return report
}

private fun DataOutputStream.writeUtf8(value: String) {
    val bytes = value.toByteArray(Charsets.UTF_8)
    writeInt(bytes.size)
    write(bytes)
}

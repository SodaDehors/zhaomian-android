package com.zhaomian.oslab

import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException

internal fun runDetectorBatch(context: Context): JSONObject {
    val runs = JSONArray()
    val report = JSONObject().put("suite", "detector-batch-v1").put("runs", runs)
    try {
        val original = ModelAssetInventory.readVerified(SCRFD_ASSET) { context.assets.open(it) }
        val missing = runCatching {
            ModelAssetInventory.readVerified(SCRFD_ASSET) { throw FileNotFoundException(it) }
        }.exceptionOrNull()
        check(missing is FileNotFoundException)
        original[original.lastIndex] = (original.last().toInt() xor 1).toByte()
        val corrupt = runCatching {
            ModelAssetInventory.readVerified(SCRFD_ASSET) { ByteArrayInputStream(original) }
        }.exceptionOrNull()
        check(corrupt is IllegalArgumentException && corrupt.message?.contains("integrity") == true)
        report.put("missing_file", "rejected").put("same_length_corruption", "rejected")

        val bitmap = fixtureBitmap(640, 480)
        try {
            val crop = Rect(0, 0, bitmap.width, bitmap.height)
            for (pair in 1..3) {
                val sides = if (pair % 2 == 1) listOf(640, 320) else listOf(320, 640)
                for (side in sides) {
                    ScrfdDetector.open(context, inputSize = side).use { detector ->
                        repeat(3) { check(detector.detect(bitmap, crop, 0).isEmpty()) }
                        val durations = JSONArray()
                        repeat(20) {
                            val start = SystemClock.elapsedRealtimeNanos()
                            val faces = detector.detect(bitmap, crop, 0)
                            durations.put(SystemClock.elapsedRealtimeNanos() - start)
                            check(faces.isEmpty()) { "Unexpected detection in synthetic fixture" }
                        }
                        runs.put(JSONObject().put("pair", pair).put("input_side", side)
                            .put("intra_threads", 2).put("durations_ns", durations).put("detections", 0))
                    }
                }
            }
        } finally {
            bitmap.recycle()
        }
        report.put("failed", 0)
    } catch (failure: Exception) {
        report.put("failed", 1).put("error", "${failure.javaClass.simpleName}: ${failure.message}")
    }
    return report
}

package com.zhaomian.oslab

import ai.onnxruntime.OrtEnvironment
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

internal fun runFixedImageCheck(context: Context): JSONObject {
    val cases = JSONArray()
    val report = JSONObject().put("suite", "fixed-image-v1")
        .put("ort_version", OrtEnvironment.getEnvironment().version)
        .put("device", android.os.Build.FINGERPRINT)
        .put("cases", cases)
    try {
        check(ModelAssetInventory.inspect(context).all { it.state == ModelAssetState.VERIFIED_FILE })
        val wide = fixtureBitmap(640, 480)
        try {
            val crop = Rect(0, 32, 640, 352)
            ScrfdInput(640, 640).use { input ->
                ScrfdDetector.open(context).use { detector ->
                    for (rotation in listOf(0, 90)) {
                        val (tensor, transform) = input.prepare(wide, crop, rotation)
                        val encoded = ByteBuffer.allocate(tensor.remaining() * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                        encoded.asFloatBuffer().put(tensor.duplicate())
                        val points = floatArrayOf(0f, 32f, 640f, 352f, 120f, 72f)
                        transform.mapPoints(points)
                        val faces = detector.detect(wide, crop, rotation).map { face ->
                            listOf(face.score, face.box.left, face.box.top, face.box.right, face.box.bottom) +
                                face.points.flatMap { listOf(it.x, it.y) }
                        }
                        cases.put(JSONObject().put("case", "scrfd-$rotation").put("input_sha256", digest(encoded.array()))
                            .put("points", JSONArray(points.toList())).put("faces", JSONArray(faces)))
                    }
                }
            }
        } finally { wide.recycle() }
        val portrait = fixtureBitmap(160, 144)
        try {
            MiniFasNetClassifier.open(context).use { classifier ->
                for ((cx, cy) in listOf(18f to 15f, 100f to 98f)) {
                    val half = 14.75f
                    val pixels = prepareMiniFasPixels(portrait, FaceBox(cx - half, cy - half, cx + half, cy + half))
                    val scores = classifier.classifyPixels(pixels)
                    cases.put(JSONObject().put("case", "minifas-${cx.toInt()}")
                        .put("input_sha256", pixelDigest(pixels))
                        .put("output", JSONArray(listOf(scores.attackClass0, scores.live, scores.attackClass2))))
                }
            }
            val template = listOf(FacePoint(38.2946f, 51.6963f), FacePoint(73.5318f, 51.5014f),
                FacePoint(56.0252f, 71.7366f), FacePoint(41.5493f, 92.3655f), FacePoint(70.7299f, 92.2041f))
            EdgeFaceRecognizer.open(context).use { recognizer ->
                for ((dx, dy) in listOf(16 to 8, 32 to 24)) {
                    val pixels = prepareEdgeFacePixels(portrait, template.map { FacePoint(it.x + dx, it.y + dy) })
                    cases.put(JSONObject().put("case", "edgeface-$dx").put("input_sha256", pixelDigest(pixels))
                        .put("output", JSONArray(recognizer.embeddingPixels(pixels).toList())))
                }
            }
        } finally { portrait.recycle() }
        report.put("failed", 0)
    } catch (failure: Exception) {
        report.put("failed", 1).put("error", "${failure.javaClass.simpleName}: ${failure.message}")
    }
    return report
}

internal fun fixtureBitmap(width: Int, height: Int): Bitmap {
    val pixels = IntArray(width * height) { i ->
        val x = i % width
        val y = i / width
        Color.rgb((3 * x + 5 * y + 11) and 255, (7 * x + 11 * y + 53) and 255, (13 * x + 17 * y + 101) and 255)
    }
    return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
}

private fun pixelDigest(pixels: IntArray) = digest(ByteArray(pixels.size * 3).also { bytes ->
    pixels.forEachIndexed { index, pixel ->
        bytes[3 * index] = Color.red(pixel).toByte()
        bytes[3 * index + 1] = Color.green(pixel).toByte()
        bytes[3 * index + 2] = Color.blue(pixel).toByte()
    }
})

private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

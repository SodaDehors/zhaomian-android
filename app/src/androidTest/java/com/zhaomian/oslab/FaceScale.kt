package com.zhaomian.oslab

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipFile

internal fun runFaceScale(context: Context, fixtureId: String?): JSONObject {
    val cases = JSONArray()
    val report = JSONObject().put("suite", "face-scale-v1").put("cases", cases)
    if (fixtureId == null || !fixtureId.matches(Regex("[0-9a-f]{32}"))) {
        return report.put("failed", 1).put("error", "Invalid fixture ID")
    }
    val fixture = File(context.cacheDir, "face-scale-$fixtureId.zip")
    try {
        ZipFile(fixture).use { zip ->
            val names = zip.entries().toList().map { it.name }.sorted()
            check(names.size == 16 && names.toSet().size == 16 && names.all { it.matches(Regex("case-[0-9]{2}\\.png")) })
            ScrfdDetector.open(context, inputSize = 640).use { large ->
                ScrfdDetector.open(context, inputSize = 320).use { small ->
                    MiniFasNetClassifier.open(context).use { liveness ->
                        EdgeFaceRecognizer.open(context).use { recognizer ->
                            for (name in names) {
                                val bitmap = requireNotNull(zip.getInputStream(zip.getEntry(name)).use(BitmapFactory::decodeStream))
                                try {
                                    check(bitmap.width == 640 && bitmap.height == 480)
                                    val crop = Rect(0, 0, bitmap.width, bitmap.height)
                                    val baseline = large.detect(bitmap, crop, 0)
                                    val candidate = small.detect(bitmap, crop, 0)
                                    val row = JSONObject().put("name", name)
                                        .put("faces640", encodeFaces(baseline)).put("faces320", encodeFaces(candidate))
                                    compareDownstream(bitmap, baseline, candidate, liveness, recognizer)?.let { row.put("downstream", it) }
                                    cases.put(row)
                                } finally { bitmap.recycle() }
                            }
                        }
                    }
                }
            }
        }
        report.put("failed", 0)
    } catch (failure: Exception) {
        report.put("failed", 1).put("error", "${failure.javaClass.simpleName}: ${failure.message}")
    } finally {
        fixture.delete()
    }
    return report
}

private fun encodeFaces(faces: List<DetectedFace>): JSONArray = JSONArray(faces.map { face ->
    JSONObject().put("score", face.score)
        .put("box", JSONArray(listOf(face.box.left, face.box.top, face.box.right, face.box.bottom)))
        .put("points", JSONArray(face.points.map { listOf(it.x, it.y) }))
})

private fun compareDownstream(
    bitmap: Bitmap, baseline: List<DetectedFace>, candidate: List<DetectedFace>,
    liveness: MiniFasNetClassifier, recognizer: EdgeFaceRecognizer,
): JSONObject? {
    if (baseline.size != 1 || candidate.size != 1) return null
    val large = prepareFaceFrame(bitmap, baseline, 0)
    try {
        val small = prepareFaceFrame(bitmap, candidate, 0)
        try {
            if (large.outOfFrame || small.outOfFrame) return null
            val live640 = liveness.classifyPixels(large.livenessPixels).live
            val live320 = liveness.classifyPixels(small.livenessPixels).live
            val embedding640 = recognizer.embeddingPixels(large.recognitionPixels)
            try {
                val embedding320 = recognizer.embeddingPixels(small.recognitionPixels)
                try {
                    return JSONObject().put("live640", live640).put("live320", live320)
                        .put("embedding_cosine", cosineSimilarity(embedding640, embedding320))
                } finally { embedding320.fill(0f) }
            } finally { embedding640.fill(0f) }
        } finally { small.clear() }
    } finally { large.clear() }
}

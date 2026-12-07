package com.zhaomian.oslab

import android.graphics.Bitmap
import android.os.Bundle

internal enum class FramePurpose { LIVE, PHOTO, BENCHMARK }

internal data class PreparedFaceFrame(
    val faceCount: Int,
    val timestampMs: Long,
    val box: FaceBox? = null,
    val outOfFrame: Boolean = false,
    val livenessPixels: IntArray = IntArray(0),
    val recognitionPixels: IntArray = IntArray(0),
    val purpose: FramePurpose = FramePurpose.LIVE,
) {
    fun clear() { livenessPixels.fill(0); recognitionPixels.fill(0) }
    fun toBundle(session: String, policy: FaceInferencePolicy, config: ExperimentConfig = ExperimentConfig()) = Bundle().apply {
        config.write(this)
        putString("session", session)
        putString("purpose", purpose.name)
        putInt("count", faceCount)
        putLong("timestamp", timestampMs)
        putBoolean("outside", outOfFrame)
        box?.let { putFloatArray("box", floatArrayOf(it.left, it.top, it.right, it.bottom)) }
        putIntArray("livePixels", livenessPixels)
        putIntArray("facePixels", recognitionPixels)
        putFloat("threshold", policy.minimumLiveScore)
        putInt("consecutive", policy.requiredConsecutiveFrames)
        putLong("gap", policy.maximumFrameGapMs)
        putFloat("overlap", policy.minimumFaceOverlap)
    }
    companion object {
        fun fromBundle(bundle: Bundle): PreparedFaceFrame {
            val count = bundle.getInt("count", -1)
            val timestamp = bundle.getLong("timestamp", -1)
            require(count in 0..1_000 && timestamp >= 0)
            val boxArray = bundle.getFloatArray("box")
            val outside = bundle.getBoolean("outside")
            val live = bundle.getIntArray("livePixels") ?: IntArray(0)
            val face = bundle.getIntArray("facePixels") ?: IntArray(0)
            require(live.size <= 80 * 80 && face.size <= 112 * 112)
            if (count == 1) {
                require(boxArray != null && boxArray.size == 4 && boxArray.all(Float::isFinite))
                require(boxArray[2] > boxArray[0] && boxArray[3] > boxArray[1])
                if (!outside) require(live.size == 80 * 80 && face.size == 112 * 112)
            }
            val box = boxArray?.takeIf { it.size == 4 }?.let { FaceBox(it[0], it[1], it[2], it[3]) }
            val purpose = FramePurpose.valueOf(bundle.getString("purpose") ?: FramePurpose.LIVE.name)
            return PreparedFaceFrame(count, timestamp, box, outside, live, face, purpose)
        }
    }
}

internal fun prepareFaceFrame(bitmap: Bitmap, faces: List<DetectedFace>, timestampMs: Long,
                              purpose: FramePurpose = FramePurpose.LIVE): PreparedFaceFrame {
    require(timestampMs >= 0)
    if (faces.size != 1) return PreparedFaceFrame(faces.size, timestampMs, purpose = purpose)
    val face = faces.single()
    val box = face.box
    require(face.points.size == 5 && face.points.all { it.x.isFinite() && it.y.isFinite() })
    require(listOf(box.left, box.top, box.right, box.bottom).all(Float::isFinite))
    require(box.right > box.left && box.bottom > box.top)
    if (box.left < 0 || box.top < 0 || box.right > bitmap.width || box.bottom > bitmap.height) {
        return PreparedFaceFrame(1, timestampMs, box, outOfFrame = true, purpose = purpose)
    }
    val livePixels = prepareMiniFasPixels(bitmap, box)
    return try { PreparedFaceFrame(1, timestampMs, box, livenessPixels = livePixels,
        recognitionPixels = prepareEdgeFacePixels(bitmap, face.points), purpose = purpose) }
    catch (exception: Exception) { livePixels.fill(0); throw exception }
}

internal fun FaceInferenceResult.toBundle(): Bundle = Bundle().apply {
    putString("kind", when (this@toBundle) {
        FaceInferenceResult.NoFace -> "none"
        FaceInferenceResult.MultipleFaces -> "multiple"
        FaceInferenceResult.FaceOutOfFrame -> "outside"
        is FaceInferenceResult.Unavailable -> "error"
        is FaceInferenceResult.LivenessPending -> "pending"
        is FaceInferenceResult.LivenessRejected -> "rejected"
        is FaceInferenceResult.FeatureReady -> "feature"
        is FaceInferenceResult.PhotoFeatureReady -> "photoFeature"
    })
    val scores = when (val value = this@toBundle) {
        is FaceInferenceResult.LivenessPending -> value.scores
        is FaceInferenceResult.LivenessRejected -> value.scores
        is FaceInferenceResult.FeatureReady -> value.scores
        else -> null
    }
    scores?.let { putFloatArray("scores", floatArrayOf(it.live, it.attackClass0, it.attackClass2)) }
    when (val value = this@toBundle) {
        is FaceInferenceResult.LivenessPending -> putInt("consecutive", value.consecutiveFrames)
        is FaceInferenceResult.FeatureReady -> putFloatArray("embedding", value.embedding)
        is FaceInferenceResult.PhotoFeatureReady -> putFloatArray("embedding", value.embedding)
        is FaceInferenceResult.Unavailable -> putString("reason", value.reason)
        else -> Unit
    }
}

internal fun decodeInferenceResult(bundle: Bundle): FaceInferenceResult {
    fun scores(): LivenessResult {
        val values = requireNotNull(bundle.getFloatArray("scores"))
        require(values.size == 3)
        return LivenessResult(values[0], values[1], values[2])
    }
    return when (bundle.getString("kind")) {
        "none" -> FaceInferenceResult.NoFace
        "multiple" -> FaceInferenceResult.MultipleFaces
        "outside" -> FaceInferenceResult.FaceOutOfFrame
        "pending" -> FaceInferenceResult.LivenessPending(scores(), bundle.getInt("consecutive"))
        "rejected" -> FaceInferenceResult.LivenessRejected(scores())
        "feature" -> {
            val embedding = requireNotNull(bundle.getFloatArray("embedding"))
            require(embedding.size == 512 && embedding.all(Float::isFinite))
            FaceInferenceResult.FeatureReady(scores(), embedding)
        }
        "photoFeature" -> {
            val embedding = requireNotNull(bundle.getFloatArray("embedding"))
            require(embedding.size == 512 && embedding.all(Float::isFinite))
            FaceInferenceResult.PhotoFeatureReady(embedding)
        }
        "error" -> FaceInferenceResult.Unavailable(bundle.getString("reason") ?: "远程推理不可用")
        else -> error("Unknown remote result")
    }
}

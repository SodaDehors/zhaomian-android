package com.zhaomian.oslab

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock

/** Experimental policy must be supplied explicitly and calibrated with course data. */
internal data class FaceInferencePolicy(
    val minimumLiveScore: Float,
    val requiredConsecutiveFrames: Int,
    val maximumFrameGapMs: Long,
    val minimumFaceOverlap: Float,
) {
    init {
        require(minimumLiveScore.isFinite() && minimumLiveScore > 0.5f && minimumLiveScore <= 1f)
        require(requiredConsecutiveFrames in 2..30)
        require(maximumFrameGapMs in 1..5_000)
        require(minimumFaceOverlap.isFinite() && minimumFaceOverlap > 0f && minimumFaceOverlap <= 1f)
    }
}

internal sealed interface FaceInferenceResult {
    data object NoFace : FaceInferenceResult
    data object MultipleFaces : FaceInferenceResult
    data object FaceOutOfFrame : FaceInferenceResult
    data class Unavailable(val reason: String) : FaceInferenceResult
    data class LivenessPending(val scores: LivenessResult, val consecutiveFrames: Int) : FaceInferenceResult
    data class LivenessRejected(val scores: LivenessResult) : FaceInferenceResult
    /** Transient feature only. Persisting it requires the separate registration consent flow. */
    data class FeatureReady(val scores: LivenessResult, val embedding: FloatArray) : FaceInferenceResult
    /** Static-image output cannot be used by the live registration path. */
    data class PhotoFeatureReady(val embedding: FloatArray) : FaceInferenceResult
}

/**
 * Single-worker pipeline. Bitmap and detection coordinates must both be upright and unmirrored.
 * The caller owns the bitmap; the pipeline never retains it, saves it or sends it elsewhere.
 * Temporal overlap reduces accidental mixing; it is not an identity tracker.
 */
internal class FaceInferencePipeline private constructor(
    private val liveness: MiniFasNetClassifier,
    private val recognizer: EdgeFaceRecognizer,
    private val policy: FaceInferencePolicy,
) : AutoCloseable {
    private var previousBox: FaceBox? = null
    private var previousTimestampMs: Long? = null
    private var consecutiveFrames = 0
    private var closed = false

    fun analyze(uprightBitmap: Bitmap, faces: List<DetectedFace>, timestampMs: Long): FaceInferenceResult {
        val prepared = prepareFaceFrame(uprightBitmap, faces, timestampMs)
        return try { analyzePrepared(prepared) } finally { prepared.clear() }
    }

    fun analyzePrepared(frame: PreparedFaceFrame, record: ((ModelTimings) -> Unit)? = null): FaceInferenceResult {
        check(!closed) { "Pipeline is closed" }
        val timestampMs = frame.timestampMs
        require(timestampMs >= 0)
        var miniFasNs = 0L
        var edgeFaceNs = 0L
        try {
            if (frame.faceCount != 1) {
                reset()
                return if (frame.faceCount == 0) FaceInferenceResult.NoFace else FaceInferenceResult.MultipleFaces
            }
            if (frame.outOfFrame) {
                reset()
                return FaceInferenceResult.FaceOutOfFrame
            }
            val box = requireNotNull(frame.box)
            if (frame.purpose != FramePurpose.LIVE) {
                reset()
                if (frame.purpose == FramePurpose.BENCHMARK) {
                    val started = SystemClock.elapsedRealtimeNanos()
                    liveness.classifyPixels(frame.livenessPixels)
                    miniFasNs = (SystemClock.elapsedRealtimeNanos() - started).coerceAtLeast(1)
                }
                val started = SystemClock.elapsedRealtimeNanos()
                val embedding = recognizer.embeddingPixels(frame.recognitionPixels)
                edgeFaceNs = (SystemClock.elapsedRealtimeNanos() - started).coerceAtLeast(1)
                return FaceInferenceResult.PhotoFeatureReady(embedding)
            }
            val priorTime = previousTimestampMs
            val priorBox = previousBox
            val continuous = priorTime != null && priorBox != null && timestampMs > priorTime &&
                timestampMs - priorTime <= policy.maximumFrameGapMs && overlap(priorBox, box) >= policy.minimumFaceOverlap
            if (!continuous) consecutiveFrames = 0
            val liveStart = SystemClock.elapsedRealtimeNanos()
            val scores = traceStage("zm.minifas") { liveness.classifyPixels(frame.livenessPixels) }
            miniFasNs = (SystemClock.elapsedRealtimeNanos() - liveStart).coerceAtLeast(1)
            previousTimestampMs = timestampMs
            previousBox = box
            if (scores.live < policy.minimumLiveScore || scores.live <= maxOf(scores.attackClass0, scores.attackClass2)) {
                consecutiveFrames = 0
                return FaceInferenceResult.LivenessRejected(scores)
            }
            consecutiveFrames = (consecutiveFrames + 1).coerceAtMost(policy.requiredConsecutiveFrames)
            if (consecutiveFrames < policy.requiredConsecutiveFrames) {
                return FaceInferenceResult.LivenessPending(scores, consecutiveFrames)
            }
            // No feature extraction before this frame passes the temporal liveness gate.
            val featureStart = SystemClock.elapsedRealtimeNanos()
            val embedding = traceStage("zm.edgeface") { recognizer.embeddingPixels(frame.recognitionPixels) }
            edgeFaceNs = (SystemClock.elapsedRealtimeNanos() - featureStart).coerceAtLeast(1)
            return FaceInferenceResult.FeatureReady(scores, embedding)
        } catch (exception: Exception) {
            reset()
            throw exception
        } finally {
            record?.invoke(ModelTimings(miniFasNs = miniFasNs, edgeFaceNs = edgeFaceNs, purpose = frame.purpose))
        }
    }

    fun reset() {
        previousBox = null
        previousTimestampMs = null
        consecutiveFrames = 0
    }

    override fun close() {
        if (closed) return
        closed = true
        reset()
        try { recognizer.close() } finally { liveness.close() }
    }

    companion object {
        fun open(context: Context, policy: FaceInferencePolicy, intraThreads: Int = 2): FaceInferencePipeline {
            require(intraThreads in 1..2)
            val reports = ModelAssetInventory.inspect(context)
            require(reports.all { it.state == ModelAssetState.VERIFIED_FILE }) { "Model integrity check failed" }
            val liveness = MiniFasNetClassifier.open(context, intraThreads)
            try {
                return FaceInferencePipeline(liveness, EdgeFaceRecognizer.open(context, intraThreads), policy)
            } catch (exception: Exception) {
                liveness.close()
                throw exception
            }
        }

        private fun overlap(a: FaceBox, b: FaceBox): Float {
            val intersection = (minOf(a.right, b.right) - maxOf(a.left, b.left)).coerceAtLeast(0f) *
                (minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)).coerceAtLeast(0f)
            val union = (a.right - a.left) * (a.bottom - a.top) +
                (b.right - b.left) * (b.bottom - b.top) - intersection
            return if (union > 0f) intersection / union else 0f
        }
    }
}

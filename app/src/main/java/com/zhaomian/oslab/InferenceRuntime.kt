package com.zhaomian.oslab

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Size
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class InferenceMode { LOCAL, REMOTE }

internal data class InferenceSnapshot(
    val config: ExperimentConfig = ExperimentConfig(),
    val mode: InferenceMode = InferenceMode.LOCAL,
    val session: String = "",
    val connection: String = "未连接",
    val servicePid: Int? = null,
    val requests: Long = 0,
    val completed: Long = 0,
    val rejected: Long = 0,
    val timeouts: Long = 0,
    val inFlight: Int = 0,
    val permits: Int = 1,
    val detectionMs: Double? = null,
    val inferenceMs: Double? = null,
    val roundTripMs: Double? = null,
    val serverMs: Double? = null,
    val thread: String = "尚未执行",
    val frameCount: Long = 0,
    val lastRequest: Long = 0,
    val analysisResolution: Size? = null,
    val analysisRotation: Int? = null,
)

internal object InferenceRuntime {
    private val mutable = MutableStateFlow(InferenceSnapshot())
    val state = mutable.asStateFlow()
    private var remote: RemoteInferenceClient? = null

    @Synchronized fun update(change: (InferenceSnapshot) -> InferenceSnapshot) { mutable.value = change(mutable.value) }
    @Synchronized fun forSession(session: String, change: (InferenceSnapshot) -> InferenceSnapshot) {
        if (mutable.value.session == session) mutable.value = change(mutable.value)
    }
    @Synchronized fun remote(context: Context): RemoteInferenceClient = remote
        ?: RemoteInferenceClient(context.applicationContext).also { remote = it }

    fun setMode(context: Context, mode: InferenceMode) {
        if (mutable.value.mode == mode) return
        update { it.copy(mode = mode) }
        if (mode == InferenceMode.LOCAL) remote?.disconnect() else remote(context).connect()
    }
    fun beginSession(session: String) {
        FrameMeasurements.store.begin(session)
        update { InferenceSnapshot(config = it.config, mode = it.mode, session = session, connection = it.connection, servicePid = it.servicePid) }
    }
    fun shutdown() { remote?.disconnect() }

    fun open(context: Context, policy: FaceInferencePolicy, session: String, mode: InferenceMode,
             config: ExperimentConfig = ExperimentConfig()): FaceBackend =
        if (mode == InferenceMode.REMOTE) RemoteFaceBackend(remote(context), policy, session, config)
        else LocalFaceBackend(FaceInferencePipeline.open(context, policy, config.intraThreads), session)
}

internal interface FaceBackend : AutoCloseable {
    fun analyze(bitmap: Bitmap, faces: List<DetectedFace>, timestampMs: Long, timing: FrameTiming? = null,
                purpose: FramePurpose = FramePurpose.LIVE): FaceInferenceResult
    fun reset()
}

private class LocalFaceBackend(private val pipeline: FaceInferencePipeline, private val session: String) : FaceBackend {
    private val permit = java.util.concurrent.Semaphore(1)
    override fun analyze(bitmap: Bitmap, faces: List<DetectedFace>, timestampMs: Long, timing: FrameTiming?,
                         purpose: FramePurpose): FaceInferenceResult {
        if (!permit.tryAcquire()) {
            InferenceRuntime.forSession(session) { it.copy(rejected = it.rejected + 1) }
            return FaceInferenceResult.Unavailable("本地推理繁忙，已跳过")
        }
        val start = SystemClock.elapsedRealtimeNanos()
        InferenceRuntime.forSession(session) { it.copy(requests = it.requests + 1, lastRequest = it.requests + 1, inFlight = 1, permits = 0, thread = Thread.currentThread().name) }
        return try {
            val prepared = traceStage("zm.preprocess") { prepareFaceFrame(bitmap, faces, timestampMs, purpose) }
            timing?.preprocessingEndNs = SystemClock.elapsedRealtimeNanos()
            timing?.inferenceStartNs = SystemClock.elapsedRealtimeNanos()
            val result = try {
                traceStage("zm.local.infer") {
                    pipeline.analyzePrepared(prepared) { models -> timing?.recordDownstream(models) }
                }
            } finally { prepared.clear() }
            InferenceRuntime.forSession(session) { snapshot -> snapshot.copy(completed = snapshot.completed + 1) }
            result
        } finally {
            if (timing != null && timing.inferenceStartNs > 0) timing.inferenceEndNs = SystemClock.elapsedRealtimeNanos()
            permit.release()
            InferenceRuntime.forSession(session) { it.copy(inFlight = 0, permits = 1, inferenceMs = (SystemClock.elapsedRealtimeNanos() - start) / 1e6) }
        }
    }
    override fun reset() = pipeline.reset()
    override fun close() = pipeline.close()
}

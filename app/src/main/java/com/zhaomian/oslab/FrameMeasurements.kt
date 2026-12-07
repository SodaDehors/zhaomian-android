package com.zhaomian.oslab

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.TreeMap
import kotlin.math.ceil

/** Only timings and configuration; never pixels, names, embeddings or matching scores. */
internal data class FrameSample(
    val session: String, val frameId: Long, val mode: String, val joint: Boolean,
    val callbackNs: Long, val detectionEndNs: Long = 0,
    val preprocessingEndNs: Long = 0, val inferenceStartNs: Long = 0,
    val inferenceEndNs: Long = 0, val serverNs: Long = 0, val requestId: Long = 0,
    val analysisEndNs: Long = 0, val uiQueuedNs: Long = 0, val uiPublishedNs: Long = 0,
    val outcome: String = "displayed",
    val config: ExperimentConfig? = null,
    val models: ModelTimings? = null,
) {
    val callbackToUiMs: Double? get() = if (outcome == "displayed" && uiPublishedNs > 0 && uiPublishedNs >= callbackNs) (uiPublishedNs - callbackNs) / 1e6 else null
}

/** Positive values mark completed stages. Zero means no completed stage was confirmed. */
internal data class ModelTimings(val scrfdNs: Long = 0, val miniFasNs: Long = 0, val edgeFaceNs: Long = 0,
                                 val purpose: FramePurpose = FramePurpose.LIVE) {
    init {
        require(scrfdNs >= 0 && miniFasNs >= 0 && edgeFaceNs >= 0)
        require(purpose != FramePurpose.LIVE || edgeFaceNs == 0L || miniFasNs > 0L)
    }
}

/** Worker-owned until its immutable snapshot is queued for the main thread. */
internal class FrameTiming(val session: String, val id: Long, val mode: InferenceMode, val joint: Boolean,
                           val config: ExperimentConfig = ExperimentConfig()) {
    val callbackNs = SystemClock.elapsedRealtimeNanos()
    var detectionEndNs = 0L
    var preprocessingEndNs = 0L
    var inferenceStartNs = 0L
    var inferenceEndNs = 0L
    var serverNs = 0L
    var requestId = 0L
    var inferenceProcessId = android.os.Process.myPid()
    var models = ModelTimings()
    fun recordDownstream(downstream: ModelTimings) {
        models = downstream.copy(scrfdNs = models.scrfdNs)
    }
    fun snapshot(analysisEndNs: Long, uiQueuedNs: Long = 0, outcome: String = "displayed") = FrameSample(
        session, id, mode.name, joint, callbackNs, detectionEndNs, preprocessingEndNs,
        inferenceStartNs, inferenceEndNs, serverNs, requestId, analysisEndNs, uiQueuedNs,
        outcome = outcome, config = config, models = models,
    )
}

internal data class MeasurementSummary(
    val samples: List<FrameSample> = emptyList(), val evicted: Long = 0,
    val analysisFps: Double? = null, val meanMs: Double? = null,
    val p50Ms: Double? = null, val p95Ms: Double? = null,
) {
    val displayed: Int get() = samples.count { it.callbackToUiMs != null }
    val discarded: Int get() = samples.count { it.outcome == "discarded" }
    val errors: Int get() = samples.count { it.outcome == "error" }
}

internal fun summarizeFrames(samples: List<FrameSample>, evicted: Long = 0): MeasurementSummary {
    val sorted = samples.mapNotNull { it.callbackToUiMs }.sorted()
    fun percentile(p: Double) = sorted.takeIf { it.isNotEmpty() }?.get((ceil(sorted.size * p).toInt() - 1).coerceAtLeast(0))
    val analyzed = samples.filter { it.detectionEndNs > 0 && it.analysisEndNs >= it.callbackNs }
    val elapsed = if (analyzed.isEmpty()) 0 else analyzed.maxOf { it.analysisEndNs } - analyzed.minOf { it.callbackNs }
    return MeasurementSummary(samples.toList(), evicted,
        if (elapsed > 0) analyzed.size * 1e9 / elapsed else null,
        sorted.takeIf { it.isNotEmpty() }?.average(), percentile(0.5), percentile(0.95))
}

internal class FrameMeasurementStore(private val capacity: Int = 600) {
    init { require(capacity > 0) }
    private var session = ""
    private var evicted = 0L
    private val rows = ArrayDeque<FrameSample>()
    private val experimentRows = TreeMap<Long, FrameSample>()
    private var captureOverflow = false
    private val mutable = MutableStateFlow(MeasurementSummary())
    val state = mutable.asStateFlow()
    @Synchronized fun begin(session: String) {
        this.session = session; rows.clear(); evicted = 0
        experimentRows.clear()
        captureOverflow = false
        mutable.value = MeasurementSummary()
    }
    @Synchronized fun add(sample: FrameSample) {
        if (sample.session != session) return // Late main-thread work from a disposed camera session.
        if (rows.any { it.frameId == sample.frameId }) return
        rows.addLast(sample)
        if (rows.size > capacity) { rows.removeFirst(); evicted++ }
        retainExperimentFrame(sample)
        mutable.value = summarizeFrames(rows.toList(), evicted)
    }

    @Synchronized fun experimentSnapshot(): MeasurementSummary =
        MeasurementSummary(experimentRows.values.toList(), evicted = if (captureOverflow) 1 else 0)

    private fun retainExperimentFrame(sample: FrameSample) {
        if (!sample.joint || captureOverflow) return
        val origin = experimentRows[1L]
        val end = origin?.callbackNs?.plus(EXPERIMENT_WARMUP_NS + EXPERIMENT_DURATION_NS)
        val last = experimentRows.lastEntry()?.value
        if (end != null && last != null && sample.callbackNs >= end && last.callbackNs >= end) {
            if (sample.frameId >= last.frameId) return
            experimentRows.pollLastEntry()
        }
        experimentRows.putIfAbsent(sample.frameId, sample)
        if (sample.frameId == 1L) {
            val cutoff = sample.callbackNs + EXPERIMENT_WARMUP_NS + EXPERIMENT_DURATION_NS
            val boundary = experimentRows.values.firstOrNull { it.callbackNs >= cutoff }
            if (boundary != null) experimentRows.tailMap(boundary.frameId, false).clear()
        }
        if (experimentRows.size > MAX_EXPERIMENT_ROWS) {
            experimentRows.pollLastEntry()
            captureOverflow = true
        }
    }
}

internal object FrameMeasurements { val store = FrameMeasurementStore() }

internal fun frameSamplesCsv(samples: List<FrameSample>): String {
    require(samples.map { it.config }.distinct().size <= 1) { "Mixed experiment configuration" }
    val configured = samples.firstOrNull()?.config != null
    val measured = samples.any { it.models != null }
    require(!measured || configured && samples.all { it.models != null }) { "Mixed model timing schema" }
    fun field(value: Any): String = "\"" + value.toString().replace("\"", "\"\"") + "\""
    val header = "session,frame_id,mode,joint,callback_ns,detection_end_ns,preprocessing_end_ns,inference_start_ns,inference_end_ns,server_duration_ns,request_id,analysis_end_ns,ui_queued_ns,ui_published_ns,outcome,callback_to_ui_ms" +
        (if (configured) ",ort_intra_threads,camera_backpressure" else "") +
        (if (measured) ",scrfd_run_ns,minifas_run_ns,edgeface_run_ns" else "")
    return header + "\r\n" + samples.sortedBy { it.frameId }.joinToString("\r\n", postfix = if (samples.isEmpty()) "" else "\r\n") { s ->
        (listOf(s.session, s.frameId, s.mode, s.joint, s.callbackNs, s.detectionEndNs, s.preprocessingEndNs,
            s.inferenceStartNs, s.inferenceEndNs, s.serverNs, s.requestId, s.analysisEndNs, s.uiQueuedNs,
            s.uiPublishedNs, s.outcome, s.callbackToUiMs ?: "") +
            (s.config?.let { listOf(it.intraThreads, it.backpressure.name) } ?: emptyList()) +
            (s.models?.let { listOf(it.scrfdNs, it.miniFasNs, it.edgeFaceNs) } ?: emptyList()))
            .joinToString(",", transform = ::field)
    }
}

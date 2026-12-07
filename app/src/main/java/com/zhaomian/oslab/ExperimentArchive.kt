package com.zhaomian.oslab

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal const val EXPERIMENT_WARMUP_NS = 15_000_000_000L
internal const val EXPERIMENT_DURATION_NS = 30_000_000_000L
internal const val MAX_EXPERIMENT_ROWS = 8_192
private const val MAX_ARCHIVE_BYTES = 16 * 1024 * 1024

internal data class ExperimentRun(
    val savedAtMs: Long, val installation: Long, val device: String,
    val samples: List<FrameSample>,
) {
    val session get() = samples.first().session
    val mode get() = samples.first().mode
    val joint get() = samples.first().joint
    val config get() = samples.first().config
    val startNs get() = samples.first().callbackNs + EXPERIMENT_WARMUP_NS
    val endNs get() = startNs + EXPERIMENT_DURATION_NS
    val window get() = samples.filter { it.callbackNs >= startNs && it.callbackNs < endNs }
    val summary get() = summarizeFrames(window).copy(analysisFps = window.count {
        it.detectionEndNs > 0 && it.analysisEndNs <= endNs
    } / 30.0)
    val publishedFps get() = window.count { it.callbackToUiMs != null && it.uiPublishedNs <= endNs } / 30.0
}

internal fun experimentReadiness(summary: MeasurementSummary): String? {
    val rows = summary.samples
    if (rows.isEmpty()) return "先在识别页开启联合推理，连续运行至少 50 秒。"
    if (!rows.first().joint) return "请先在识别页开启联合推理，再保存进程对照记录。"
    if (rows.first().callbackNs <= 0 || rows.first().callbackNs > Long.MAX_VALUE - EXPERIMENT_WARMUP_NS - EXPERIMENT_DURATION_NS) return "时间记录异常，请重新采集。"
    if (summary.evicted > 0) return "采集超出容量，请重新采集。"
    if (rows.first().frameId != 1L) return "首帧已缺失，请重新采集。"
    val first = rows.first()
    if (rows.any { it.session != first.session || it.mode != first.mode || it.joint != first.joint ||
            it.config != first.config || (it.models == null) != (first.models == null) }) return "会话配置混合，请重新采集。"
    if (first.models != null && rows.last().frameId != rows.size.toLong()) return "帧记录尚不完整，请等待采集完成。"
    val start = rows.first().callbackNs + EXPERIMENT_WARMUP_NS
    val end = start + EXPERIMENT_DURATION_NS
    if (rows.last().callbackNs < end) return "测量时长不足：需要 15 秒预热及完整 30 秒测量窗口。"
    if (rows.count { it.callbackNs >= start && it.callbackNs < end && it.callbackToUiMs != null } < 30) return "有效样本不足 30 条，请按更长的统一协议在电脑端分析。"
    return null
}

/** Rechecks disk data instead of trusting previously computed summary values. */
internal fun validateExperiment(run: ExperimentRun) {
    require(run.savedAtMs > 0 && run.installation > 0 && run.device.isNotBlank())
    val rows = run.samples
    require(rows.size in 1..MAX_EXPERIMENT_ROWS)
    require(experimentReadiness(MeasurementSummary(rows)) == null)
    require(rows.zipWithNext().all { (a, b) -> a.frameId < b.frameId && a.callbackNs < b.callbackNs })
    val requests = rows.map { it.requestId }.filter { it > 0 }
    require(requests.distinct().size == requests.size)
    rows.forEach { r ->
        require(r.session.isNotBlank() && r.session.length <= 128 && r.frameId > 0)
        require(r.mode in listOf("LOCAL", "REMOTE") && r.outcome in listOf("displayed", "discarded", "error"))
        val events = listOf(r.callbackNs, r.detectionEndNs, r.preprocessingEndNs, r.inferenceStartNs,
            r.inferenceEndNs, r.analysisEndNs, r.uiQueuedNs, r.uiPublishedNs)
        require(events.all { it >= 0 } && r.callbackNs > 0 && r.analysisEndNs >= r.callbackNs)
        require(events.filter { it > 0 }.zipWithNext().all { (a, b) -> a <= b })
        require(r.serverNs >= 0 && r.requestId >= 0)
        if (r.inferenceStartNs > 0 && r.inferenceEndNs > 0) require(r.serverNs <= r.inferenceEndNs - r.inferenceStartNs)
        if (r.mode == "LOCAL") require(r.serverNs == 0L && r.requestId == 0L)
        r.models?.let {
            require(r.config != null)
            require(r.joint || it.miniFasNs == 0L)
            require(it.miniFasNs <= r.inferenceEndNs - r.inferenceStartNs - it.edgeFaceNs)
            if (r.detectionEndNs > 0) require(it.scrfdNs in 1..(r.detectionEndNs - r.callbackNs))
        }
        if (r.outcome == "displayed") {
            require(r.callbackToUiMs != null && r.detectionEndNs > 0 && r.uiQueuedNs > 0)
            require(r.preprocessingEndNs > 0 && r.inferenceStartNs > 0 && r.inferenceEndNs > 0)
            if (r.mode == "REMOTE") require(r.requestId > 0)
        }
    }
}

internal fun experimentComparisonIssue(a: ExperimentRun?, b: ExperimentRun?): String? = when {
    a == null || b == null -> "分别保存单进程和双进程会话后，即可查看对照。"
    a.mode != "LOCAL" || b.mode != "REMOTE" -> "请选择一份单进程和一份双进程记录。"
    a.config != b.config -> "线程或背压配置不同，或旧记录未记录配置，不能直接计算进程差值。"
    a.installation != b.installation || a.device != b.device -> "应用安装版本或设备不同，请重新采集同一版本的记录。"
    a.joint != b.joint -> "联合推理配置不同，不能直接对照。"
    else -> null
}

/** Up to six raw timing sessions, no names, pixels, features or matching scores. */
internal class ExperimentArchiveStore(file: File) {
    private val atomic = AtomicFile(file)
    @Synchronized fun load(): List<ExperimentRun> {
        if (!atomic.baseFile.exists() && !File(atomic.baseFile.path + ".bak").exists()) return emptyList()
        val bytes = atomic.openRead().use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(output.size() + count <= MAX_ARCHIVE_BYTES) { "Archive too large" }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
        val root = JSONObject(bytes.toString(Charsets.UTF_8))
        val schema = root.getInt("schema")
        require(schema in 1..3)
        val runs = root.getJSONArray("runs")
        require(runs.length() <= 6)
        val result = (0 until runs.length()).map { index ->
            val item = runs.getJSONObject(index)
            val data = item.getJSONArray("samples")
            require(data.length() in 1..(if (schema < 3) 600 else MAX_EXPERIMENT_ROWS))
            val rows = (0 until data.length()).map { n ->
                val r = data.getJSONArray(n)
                require(r.length() == 15 || (schema >= 2 && r.length() == 17) || (schema == 3 && r.length() == 20))
                val config = if (r.length() >= 17) ExperimentConfig(r.getInt(15),
                    CameraBackpressure.valueOf(r.getString(16))) else null
                val models = if (r.length() == 20) ModelTimings(r.getLong(17), r.getLong(18), r.getLong(19)) else null
                FrameSample(r.getString(0), r.getLong(1), r.getString(2), r.getBoolean(3),
                    r.getLong(4), r.getLong(5), r.getLong(6), r.getLong(7), r.getLong(8),
                    r.getLong(9), r.getLong(10), r.getLong(11), r.getLong(12), r.getLong(13), r.getString(14), config, models)
            }
            ExperimentRun(item.getLong("saved"), item.getLong("installation"), item.getString("device"), rows)
                .also(::validateExperiment)
        }
        require(result.map { it.session }.distinct().size == result.size)
        return result
    }
    @Synchronized fun save(run: ExperimentRun): List<ExperimentRun> {
        validateExperiment(run)
        val existing = load() // Never overwrite an unreadable archive with an empty list.
        require(existing.none { it.session == run.session }) { "Session already saved" }
        val result = (listOf(run.copy(samples = run.samples.toList())) + existing).take(6)
        val data = JSONArray()
        result.forEach { saved ->
            val rows = JSONArray()
            saved.samples.forEach { r ->
                val fields = listOf(r.session, r.frameId, r.mode, r.joint,
                r.callbackNs, r.detectionEndNs, r.preprocessingEndNs, r.inferenceStartNs, r.inferenceEndNs,
                r.serverNs, r.requestId, r.analysisEndNs, r.uiQueuedNs, r.uiPublishedNs, r.outcome) +
                (r.config?.let { listOf(it.intraThreads, it.backpressure.name) } ?: emptyList()) +
                (r.models?.let { listOf(it.scrfdNs, it.miniFasNs, it.edgeFaceNs) } ?: emptyList())
                rows.put(JSONArray(fields))
            }
            data.put(JSONObject().put("saved", saved.savedAtMs).put("installation", saved.installation)
                .put("device", saved.device).put("samples", rows))
        }
        val payload = JSONObject().put("schema", 3).put("runs", data).toString().toByteArray(Charsets.UTF_8)
        require(payload.size <= MAX_ARCHIVE_BYTES)
        atomic.baseFile.parentFile?.mkdirs()
        val output = atomic.startWrite()
        try { output.write(payload); atomic.finishWrite(output) }
        catch (failure: Exception) { atomic.failWrite(output); throw failure }
        return result
    }
}

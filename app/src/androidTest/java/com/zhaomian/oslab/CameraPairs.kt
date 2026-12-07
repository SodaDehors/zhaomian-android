package com.zhaomian.oslab

import android.Manifest
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

private const val WARMUP_NS = 5_000_000_000L
private const val WINDOW_NS = 10_000_000_000L
private const val MIN_FRAMES = 20

private data class CameraArm(val config: ExperimentConfig, val mode: InferenceMode = InferenceMode.LOCAL)

internal fun runCameraPairs(instrumentation: Instrumentation, processComparison: Boolean = false): JSONObject {
    val context = instrumentation.targetContext
    val directory = File(context.cacheDir, "camera-pairs-${UUID.randomUUID()}")
    val runs = JSONArray()
    val report = JSONObject().put("suite", "camera-pairs-v1").put("directory", directory.name).put("runs", runs)
    val latest = CameraBackpressure.KEEP_ONLY_LATEST
    val block = CameraBackpressure.BLOCK_PRODUCER_2
    val configurations = if (processComparison) {
        mapOf("process" to listOf(CameraArm(ExperimentConfig()), CameraArm(ExperimentConfig(), InferenceMode.REMOTE)))
    } else linkedMapOf(
        "threads" to listOf(CameraArm(ExperimentConfig(1, latest)), CameraArm(ExperimentConfig(2, latest))),
        "backpressure" to listOf(CameraArm(ExperimentConfig(2, latest)), CameraArm(ExperimentConfig(2, block))),
    )
    try {
        check(context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
        check(ModelAssetInventory.inspect(context).all { it.state == ModelAssetState.VERIFIED_FILE })
        check(directory.mkdir())
        val seenSessions = mutableSetOf<String>()
        MainActivity.startWithJointInference = true
        for ((comparison, arms) in configurations) {
            for (pair in 1..3) {
                for ((ordinal, arm) in (if (pair % 2 == 1) arms else arms.asReversed()).withIndex()) {
                    InferenceRuntime.setMode(context, arm.mode)
                    InferenceRuntime.update { it.copy(config = arm.config) }
                    val priorSession = InferenceRuntime.state.value.session
                    val activity = instrumentation.startActivitySync(
                        Intent(context, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
                    )
                    try {
                        val (samples, cpuMs) = waitForCameraWindow(priorSession)
                        val session = samples.first().session
                        check(seenSessions.add(session) && samples.all { it.session == session && it.joint &&
                            it.mode == arm.mode.name && it.config == arm.config })
                        check(samples.withIndex().all { (i, sample) -> sample.frameId == i + 1L })
                        val runtime = InferenceRuntime.state.value
                        check(runtime.session == session)
                        val resolution = requireNotNull(runtime.analysisResolution)
                        val tag = "$comparison-pair$pair-${ordinal + 1}"
                        val filename = "$tag.csv"
                        File(directory, filename).writeText(frameSamplesCsv(samples), Charsets.UTF_8)
                        val entry = JSONObject().put("comparison", comparison).put("pair", pair).put("session", session)
                            .put("csv", filename).put("mode", arm.mode.name).put("ort_intra_threads", arm.config.intraThreads)
                            .put("camera_backpressure", arm.config.backpressure.name)
                            .put("resolution", "${resolution.width}x${resolution.height}")
                            .put("rotation", requireNotNull(runtime.analysisRotation))
                            .put("rows", samples.size).put("cpu_ms_approx", cpuMs)
                        runs.put(entry)
                        if (processComparison) {
                            val activeRemote = if (arm.mode == InferenceMode.REMOTE) requireNotNull(runtime.servicePid) else null
                            val memory = JSONArray().put(captureMemory(instrumentation, directory, tag, "main", Process.myPid()))
                            if (activeRemote != null) {
                                memory.put(captureMemory(instrumentation, directory, tag, "inference", activeRemote))
                                check(InferenceRuntime.state.value.servicePid == activeRemote) { "Service changed during memory sampling" }
                                entry.put("recovery", recoverService(instrumentation, session, activeRemote))
                            }
                            entry.put("memory", memory)
                        }
                        Log.i("PairedCamera", "Completed $filename with ${samples.size} rows")
                    } finally {
                        instrumentation.runOnMainSync { activity.finish() }
                        instrumentation.waitForIdleSync()
                        SystemClock.sleep(800)
                    }
                }
            }
        }
        report.put("failed", 0)
    } catch (failure: Exception) {
        report.put("failed", 1).put("error", "${failure.javaClass.simpleName}: ${failure.message}")
    } finally {
        MainActivity.startWithJointInference = false
    }
    return report
}

private fun captureMemory(instrumentation: Instrumentation, directory: File, tag: String, role: String, pid: Int): JSONObject {
    val filename = "$tag-$role-meminfo.txt"
    val before = SystemClock.elapsedRealtimeNanos()
    val descriptor = instrumentation.uiAutomation.executeShellCommand("dumpsys meminfo $pid")
    val raw = ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
    val after = SystemClock.elapsedRealtimeNanos()
    check(raw.isNotBlank())
    File(directory, filename).writeText(raw, Charsets.UTF_8)
    return JSONObject().put("role", role).put("pid", pid).put("file", filename)
        .put("start_ns", before).put("end_ns", after)
}

private fun recoverService(instrumentation: Instrumentation, session: String, oldPid: Int): JSONObject {
    val client = InferenceRuntime.remote(instrumentation.targetContext)
    val terminated = SystemClock.elapsedRealtimeNanos()
    client.terminateForDebug()
    val deadline = terminated + 8_000_000_000L
    while (InferenceRuntime.state.value.servicePid == oldPid && SystemClock.elapsedRealtimeNanos() < deadline) {
        SystemClock.sleep(10)
    }
    check(InferenceRuntime.state.value.servicePid != oldPid) { "Service death was not observed" }
    val observedDeath = SystemClock.elapsedRealtimeNanos()
    client.disconnect()
    client.connect()
    val reconnectRequested = SystemClock.elapsedRealtimeNanos()

    // Search the rolling buffer because the experiment capture is frozen after its measurement window.
    while (SystemClock.elapsedRealtimeNanos() < deadline) {
        val pid = InferenceRuntime.state.value.servicePid
        if (pid != null && pid != oldPid && pid != Process.myPid()) {
            val recovered = FrameMeasurements.store.state.value.samples.firstOrNull {
                it.session == session && it.callbackNs >= reconnectRequested && it.requestId > 0 &&
                    it.serverNs > 0 && it.callbackToUiMs != null
            }
            if (recovered != null) {
                return JSONObject().put("old_pid", oldPid).put("new_pid", pid)
                    .put("terminated_ns", terminated).put("first_observed_death_ns", observedDeath)
                    .put("reconnect_requested_ns", reconnectRequested).put("first_submission_ns", recovered.uiPublishedNs)
                    .put("frame_id", recovered.frameId).put("request_id", recovered.requestId)
            }
        }
        SystemClock.sleep(20)
    }
    error("No camera result after inference service rebind")
}

private fun waitForCameraWindow(priorSession: String): Pair<List<FrameSample>, Long> {
    val deadline = SystemClock.elapsedRealtime() + 32_000
    var cpuStart: Long? = null
    while (SystemClock.elapsedRealtime() < deadline) {
        val snapshot = FrameMeasurements.store.experimentSnapshot()
        check(snapshot.evicted == 0L) { "Camera experiment overflow" }
        val samples = snapshot.samples
        val first = samples.firstOrNull()
        if (first?.frameId == 1L && first.session != priorSession) {
            val start = first.callbackNs + WARMUP_NS
            val end = start + WINDOW_NS
            if (cpuStart == null && SystemClock.elapsedRealtimeNanos() >= start) cpuStart = Process.getElapsedCpuTime()
            val boundary = samples.indexOfFirst { it.callbackNs >= end }
            if (boundary >= 0) {
                val cpuMs = Process.getElapsedCpuTime() - requireNotNull(cpuStart)
                val window = samples.take(boundary + 1)
                val measured = window.filter { it.callbackNs in start until end }
                check(measured.count { it.callbackToUiMs != null } >= MIN_FRAMES) { "Too few submitted results" }
                check(measured.all { it.models?.let { m -> m.miniFasNs == 0L && m.edgeFaceNs == 0L } == true }) {
                    "Expected the emulator's no-face scene"
                }
                return window to cpuMs
            }
        }
        SystemClock.sleep(250)
    }
    error("Camera measurement window did not complete")
}

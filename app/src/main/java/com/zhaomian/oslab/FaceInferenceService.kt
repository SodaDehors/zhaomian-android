package com.zhaomian.oslab

import android.app.Service
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class FaceInferenceService : Service() {
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "zhaomian-remote-inference") }
    private val busy = AtomicBoolean(false)
    private var pipeline: FaceInferencePipeline? = null
    private var lastPolicy: FaceInferencePolicy? = null
    private var lastSession: String? = null
    private var lastConfig: ExperimentConfig? = null

    private fun respond(callback: IFaceInferenceCallback, id: Long, result: Bundle) {
        result.putInt("pid", Process.myPid())
        try { callback.onResult(id, result) } catch (_: android.os.RemoteException) { /* Client has gone away. */ }
    }

    private val binder = object : IFaceInferenceService.Stub() {
        override fun ping(callback: IFaceInferenceCallback) { respond(callback, -1, Bundle()) }
        override fun terminateForDebug() {
            if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) Process.killProcess(Process.myPid())
        }
        override fun analyze(requestId: Long, request: Bundle, callback: IFaceInferenceCallback) {
            if (!busy.compareAndSet(false, true)) {
                respond(callback, requestId, FaceInferenceResult.Unavailable("推理服务繁忙，已跳过").toBundle())
                request.getIntArray("livePixels")?.fill(0)
                request.getIntArray("facePixels")?.fill(0)
                return
            }
            try {
                worker.execute {
                    android.os.Trace.beginSection("zm.remote.req$requestId")
                    val start = SystemClock.elapsedRealtimeNanos()
                    var frame: PreparedFaceFrame? = null
                    var result: FaceInferenceResult? = null
                    var models = ModelTimings()
                    try {
                        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
                            val delay = request.getLong("debugDelayMs")
                            require(delay in 0..2_000)
                            if (delay > 0) Thread.sleep(delay)
                        }
                        frame = PreparedFaceFrame.fromBundle(request)
                        val config = ExperimentConfig.read(request)
                        val policy = FaceInferencePolicy(request.getFloat("threshold"), request.getInt("consecutive"), request.getLong("gap"), request.getFloat("overlap"))
                        val session = requireNotNull(request.getString("session"))
                        require(session.length <= 128)
                        if (pipeline == null || lastPolicy != policy || lastConfig != config) {
                            pipeline?.close()
                            pipeline = null
                            pipeline = FaceInferencePipeline.open(applicationContext, policy, config.intraThreads)
                            lastConfig = config
                            lastPolicy = policy
                            lastSession = null
                        }
                        if (lastSession != session) { pipeline!!.reset(); lastSession = session }
                        result = traceStage("zm.remote.${session.take(8)}.f${request.getLong("frameId")}.req$requestId") {
                            pipeline!!.analyzePrepared(frame) { models = it }
                        }
                        val reply = result.toBundle().apply {
                            config.write(this)
                            putLong("serverNs", SystemClock.elapsedRealtimeNanos() - start)
                            putString("thread", Thread.currentThread().name)
                            putLong("miniFasNs", models.miniFasNs)
                            putLong("edgeFaceNs", models.edgeFaceNs)
                        }
                        respond(callback, requestId, reply)
                    } catch (_: Exception) {
                        pipeline?.reset()
                        respond(callback, requestId, FaceInferenceResult.Unavailable("推理服务执行失败，请检查模型或重连").toBundle().apply {
                            putLong("miniFasNs", models.miniFasNs)
                            putLong("edgeFaceNs", models.edgeFaceNs)
                        })
                    } finally {
                        (result as? FaceInferenceResult.FeatureReady)?.embedding?.fill(0f)
                        (result as? FaceInferenceResult.PhotoFeatureReady)?.embedding?.fill(0f)
                        frame?.clear()
                        request.getIntArray("livePixels")?.fill(0)
                        request.getIntArray("facePixels")?.fill(0)
                        request.clear()
                        busy.set(false)
                        android.os.Trace.endSection()
                    }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                busy.set(false)
                request.getIntArray("livePixels")?.fill(0)
                request.getIntArray("facePixels")?.fill(0)
                respond(callback, requestId, FaceInferenceResult.Unavailable("推理服务正在关闭").toBundle())
            }
        }
    }
    override fun onBind(intent: Intent): IBinder = binder
    override fun onDestroy() {
        worker.execute { pipeline?.close(); pipeline = null }
        worker.shutdown()
        super.onDestroy()
    }
}

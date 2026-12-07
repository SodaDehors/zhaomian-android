package com.zhaomian.oslab

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal class RemoteInferenceClient(private val context: Context) {
    private class Attempt {
        val token = java.util.UUID.randomUUID().toString()
        val ready = CountDownLatch(1)
        @Volatile var service: IFaceInferenceService? = null
        var bound = false
        lateinit var connection: ServiceConnection
    }
    private class Pending(val id: Long) {
        val done = AtomicBoolean(false)
        val ready = CountDownLatch(1)
        val response = AtomicReference<Bundle?>()
        fun complete(bundle: Bundle) {
            if (done.compareAndSet(false, true)) { response.set(bundle); ready.countDown() }
            else bundle.getFloatArray("embedding")?.fill(0f)
        }
    }
    private val lock = Any()
    private var attempt: Attempt? = null
    private val main = ContextCompat.getMainExecutor(context)
    private val permit = Semaphore(1)
    private val sequence = AtomicLong()
    private val pending = AtomicReference<Pending?>()
    internal val availablePermits: Int get() = permit.availablePermits()

    fun connect() {
        val created = synchronized(lock) {
            if (attempt != null) return
            Attempt().also { attempt = it }
        }
        InferenceRuntime.update { it.copy(connection = "连接中") }
        created.connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                synchronized(lock) {
                    if (attempt !== created) return
                    created.service = IFaceInferenceService.Stub.asInterface(binder)
                    created.ready.countDown()
                    InferenceRuntime.update { it.copy(connection = "已连接") }
                }
                try {
                    created.service?.ping(object : IFaceInferenceCallback.Stub() {
                        override fun onResult(id: Long, result: Bundle) {
                            synchronized(lock) {
                                if (attempt === created && created.service != null) {
                                    InferenceRuntime.update { it.copy(servicePid = result.getInt("pid")) }
                                }
                            }
                        }
                    })
                } catch (_: android.os.RemoteException) { lost(created) }
            }
            override fun onServiceDisconnected(name: ComponentName) = lost(created)
            override fun onBindingDied(name: ComponentName) { lost(created); disconnectAttempt(created) }
            override fun onNullBinding(name: ComponentName) { lost(created); disconnectAttempt(created) }
        }
        main.execute {
            synchronized(lock) {
                if (attempt !== created) return@execute
                try {
                    created.bound = context.bindService(Intent(context, FaceInferenceService::class.java), created.connection, Context.BIND_AUTO_CREATE)
                    if (!created.bound) { attempt = null; created.ready.countDown(); InferenceRuntime.update { it.copy(connection = "绑定失败") } }
                } catch (_: Exception) {
                    attempt = null
                    created.ready.countDown()
                    InferenceRuntime.update { it.copy(connection = "绑定失败") }
                }
            }
        }
    }

    private fun lost(created: Attempt) {
        synchronized(lock) {
            if (attempt !== created) return
            created.service = null
            created.ready.countDown()
            pending.get()?.complete(FaceInferenceResult.Unavailable("推理服务断连，请重连").toBundle())
            InferenceRuntime.update { it.copy(connection = "连接中断", servicePid = null) }
        }
    }

    fun disconnect() = disconnectAttempt(null)

    private fun disconnectAttempt(expected: Attempt?) {
        val old = synchronized(lock) {
            if (expected != null && attempt !== expected) return
            val previous = attempt
            attempt = null
            previous?.ready?.countDown()
            pending.get()?.complete(FaceInferenceResult.Unavailable("推理服务已断开").toBundle())
            InferenceRuntime.update { it.copy(connection = "未连接", servicePid = null) }
            previous
        }
        if (old != null) main.execute { synchronized(lock) { if (old.bound) { context.unbindService(old.connection); old.bound = false } } }
    }

    fun terminateForDebug() {
        try { synchronized(lock) { attempt?.service }?.terminateForDebug() }
        catch (_: android.os.RemoteException) { /* Disconnect notification completes the pending call. */ }
    }

    fun infer(frame: PreparedFaceFrame, policy: FaceInferencePolicy, stream: String, session: String,
              timeoutMs: Long = 15_000, debugDelayMs: Long = 0, timing: FrameTiming? = null,
              config: ExperimentConfig = ExperimentConfig()): FaceInferenceResult {
        require(timeoutMs in 1..30_000 && debugDelayMs in 0..2_000)
        if (!permit.tryAcquire()) {
            InferenceRuntime.forSession(session) { it.copy(rejected = it.rejected + 1) }
            return FaceInferenceResult.Unavailable("已有远程在途请求，已跳过")
        }
        val job = Pending(sequence.incrementAndGet())
        if (!pending.compareAndSet(null, job)) {
            permit.release()
            return FaceInferenceResult.Unavailable("推理请求尚未清理，请重试")
        }
        val started = SystemClock.elapsedRealtimeNanos()
        timing?.requestId = job.id
        timing?.inferenceStartNs = started
        android.os.Trace.beginSection("zm.ipc.${session.take(8)}.f${timing?.id ?: 0}.req${job.id}")
        InferenceRuntime.forSession(session) { it.copy(requests = it.requests + 1, lastRequest = job.id, inFlight = 1, permits = 0, thread = Thread.currentThread().name) }
        try {
            val connection = synchronized(lock) { attempt }
            if (connection == null || !connection.ready.await(10, TimeUnit.SECONDS)) {
                InferenceRuntime.forSession(session) { it.copy(rejected = it.rejected + 1) }
                return FaceInferenceResult.Unavailable("推理服务未连接，请到系统页重连")
            }
            val service = synchronized(lock) { if (attempt === connection) connection.service else null }
                ?: run {
                    InferenceRuntime.forSession(session) { it.copy(rejected = it.rejected + 1) }
                    return FaceInferenceResult.Unavailable("推理服务断连，请重连")
                }
            val request = frame.toBundle("$stream:${connection.token}", policy, config).apply {
                putLong("debugDelayMs", debugDelayMs)
                putLong("frameId", timing?.id ?: 0)
            }
            if (!job.done.get()) service.analyze(job.id, request, object : IFaceInferenceCallback.Stub() {
                override fun onResult(id: Long, result: Bundle) {
                    if (id == job.id && pending.get() === job) job.complete(result)
                    else result.getFloatArray("embedding")?.fill(0f)
                }
            })
            if (!job.ready.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                InferenceRuntime.forSession(session) { it.copy(timeouts = it.timeouts + 1) }
                job.complete(FaceInferenceResult.Unavailable("远程请求超时，已忽略迟到结果").toBundle())
                job.ready.await()
            }
            val response = requireNotNull(job.response.get())
            if (response.getString("kind") != "error") {
                val pid = response.getInt("pid", -1)
                check(pid > 0 && pid != android.os.Process.myPid()) { "Expected an independent inference process" }
                timing?.inferenceProcessId = pid
            }
            timing?.serverNs = response.getLong("serverNs", 0)
            timing?.recordDownstream(ModelTimings(
                miniFasNs = response.getLong("miniFasNs"), edgeFaceNs = response.getLong("edgeFaceNs"), purpose = frame.purpose))
            val elapsed = (SystemClock.elapsedRealtimeNanos() - started) / 1e6
            if (response.getString("kind") != "error") check(ExperimentConfig.read(response) == config)
            val decoded = decodeInferenceResult(response)
            InferenceRuntime.forSession(session) {
                it.copy(
                    completed = it.completed + if (decoded is FaceInferenceResult.Unavailable) 0 else 1,
                    rejected = it.rejected + if (decoded is FaceInferenceResult.Unavailable) 1 else 0,
                    roundTripMs = elapsed,
                    inferenceMs = elapsed,
                    serverMs = response.getLong("serverNs", -1).takeIf { value -> value >= 0 }?.div(1e6),
                    servicePid = response.getInt("pid", -1).takeIf { pid -> pid > 0 } ?: it.servicePid,
                )
            }
            return decoded
        } catch (_: Exception) {
            InferenceRuntime.forSession(session) { it.copy(rejected = it.rejected + 1) }
            return FaceInferenceResult.Unavailable("远程推理失败，请重连后重试")
        } finally {
            android.os.Trace.endSection()
            timing?.inferenceEndNs = SystemClock.elapsedRealtimeNanos()
            pending.compareAndSet(job, null)
            permit.release()
            InferenceRuntime.forSession(session) { it.copy(inFlight = 0, permits = 1) }
        }
    }
}

internal class RemoteFaceBackend(
    private val client: RemoteInferenceClient,
    private val policy: FaceInferencePolicy,
    private val session: String,
    private val config: ExperimentConfig = ExperimentConfig(),
) : FaceBackend {
    private var generation = 0
    init { client.connect() }
    override fun analyze(bitmap: Bitmap, faces: List<DetectedFace>, timestampMs: Long, timing: FrameTiming?,
                         purpose: FramePurpose): FaceInferenceResult {
        val prepared = traceStage("zm.preprocess") { prepareFaceFrame(bitmap, faces, timestampMs, purpose) }
        timing?.preprocessingEndNs = SystemClock.elapsedRealtimeNanos()
        return try {
            client.infer(prepared, policy, "$session:$generation", session, timing = timing, config = config).also {
                // A timed-out job can still finish; reset its temporal state on the next call.
                if (it is FaceInferenceResult.Unavailable) generation++
            }
        } finally { prepared.clear() }
    }
    override fun reset() { generation++ }
    override fun close() { generation++ }
}

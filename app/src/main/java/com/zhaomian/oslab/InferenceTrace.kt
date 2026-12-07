package com.zhaomian.oslab

import android.os.Build
import android.os.Trace
import java.util.concurrent.atomic.AtomicBoolean

/** Labels contain only stage, random session prefix and numeric IDs. */
internal inline fun <T> traceStage(label: String, action: () -> T): T {
    Trace.beginSection(label.take(120))
    return try { action() } finally { Trace.endSection() }
}

/** Observable wait from main-executor enqueue to execution. */
internal class UiQueueTrace(timing: FrameTiming) : AutoCloseable {
    private val label = "zm.uiwait.${timing.session.take(8)}.f${timing.id}"
    private val cookie = timing.id.toInt()
    private val started = Build.VERSION.SDK_INT >= 29 && Trace.isEnabled()
    private val closed = AtomicBoolean(false)
    init { if (started && Build.VERSION.SDK_INT >= 29) Trace.beginAsyncSection(label, cookie) }
    override fun close() {
        if (closed.compareAndSet(false, true) && started && Build.VERSION.SDK_INT >= 29) {
            Trace.endAsyncSection(label, cookie)
        }
    }
}

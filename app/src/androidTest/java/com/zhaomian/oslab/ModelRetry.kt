package com.zhaomian.oslab

import android.app.Instrumentation
import android.app.UiAutomation
import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.InputStream

internal fun runModelRetry(instrumentation: Instrumentation): JSONObject {
    val report = JSONObject().put("suite", "model-retry-v1")
    val cases = JSONArray()
    report.put("cases", cases)
    val context = instrumentation.targetContext
    val sources = listOf<Pair<String, (String) -> InputStream>>(
        "missing" to { name -> throw FileNotFoundException(name) },
        "damaged" to { ByteArrayInputStream(byteArrayOf(0x01, 0x02, 0x03)) },
    )
    try {
        val automation = instrumentation.uiAutomation
        for ((name, input) in sources) {
            ScrfdDetector.testModelSource = input
            val activity = instrumentation.startActivitySync(
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            )
            try {
                val message = if (name == "missing") "前摄预览可用。安装包需要包含 SCRFD 模型。"
                    else "检测模型不可用，请检查日志和模型文件。"
                awaitNode(automation, message)
                SystemClock.sleep(700)
                awaitNode(automation, message)
                val failedSession = InferenceRuntime.state.value.session
                check(failedSession.isNotBlank() && InferenceRuntime.state.value.frameCount == 0L)
                ScrfdDetector.testModelSource = null
                val box = Rect()
                awaitNode(automation, "重试检测").getBoundsInScreen(box)
                check(!box.isEmpty)
                tap(automation, box.centerX().toFloat(), box.centerY().toFloat())
                val deadline = SystemClock.elapsedRealtime() + 12_000
                while (true) {
                    val state = InferenceRuntime.state.value
                    if (state.session != failedSession && state.frameCount > 0L) {
                        cases.put(JSONObject().put("case", name).put("message", message)
                            .put("failed_session", failedSession).put("recovered_session", state.session)
                            .put("frames", state.frameCount))
                        break
                    }
                    check(SystemClock.elapsedRealtime() < deadline) { "Camera did not resume after retry: $name" }
                    SystemClock.sleep(100)
                }
            } finally {
                ScrfdDetector.testModelSource = null
                instrumentation.runOnMainSync { activity.finish() }
                instrumentation.waitForIdleSync()
                SystemClock.sleep(800)
            }
        }
        report.put("failed", 0)
    } catch (failure: Exception) {
        report.put("failed", 1).put("error", "${failure.javaClass.simpleName}: ${failure.message}")
    } finally {
        ScrfdDetector.testModelSource = null
    }
    return report
}

private fun awaitNode(automation: UiAutomation, label: String): AccessibilityNodeInfo {
    val deadline = SystemClock.elapsedRealtime() + 12_000
    val observed = linkedSetOf<String>()
    while (SystemClock.elapsedRealtime() < deadline) {
        val root = automation.rootInActiveWindow
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        if (root != null) pending.add(root)
        while (pending.isNotEmpty()) {
            val node = pending.removeFirst()
            val text = node.text?.toString().orEmpty()
            if (text.isNotBlank()) observed.add(text)
            if (node.isVisibleToUser && text.contains(label)) return node
            repeat(node.childCount) { index -> node.getChild(index)?.let(pending::addLast) }
        }
        SystemClock.sleep(200)
    }
    error("Screen did not show $label. Read: ${observed.take(12).joinToString(" | ")}")
}

private fun tap(automation: UiAutomation, x: Float, y: Float) {
    val start = SystemClock.uptimeMillis()
    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
        val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0)
        try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            check(automation.injectInputEvent(event, true))
        } finally { event.recycle() }
    }
}

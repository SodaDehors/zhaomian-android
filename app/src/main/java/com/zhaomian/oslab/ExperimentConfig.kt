package com.zhaomian.oslab

import android.os.Bundle

internal enum class CameraBackpressure { KEEP_ONLY_LATEST, BLOCK_PRODUCER_2 }

/** Immutable per-camera-session settings. Pipeline work still has one permit. */
internal data class ExperimentConfig(
    val intraThreads: Int = 2,
    val backpressure: CameraBackpressure = CameraBackpressure.KEEP_ONLY_LATEST,
) {
    init { require(intraThreads in 1..2) }
    fun write(bundle: Bundle) {
        bundle.putInt("ortIntraThreads", intraThreads)
        bundle.putString("cameraBackpressure", backpressure.name)
    }
    companion object {
        fun read(bundle: Bundle): ExperimentConfig {
            require(bundle.containsKey("ortIntraThreads") && bundle.containsKey("cameraBackpressure"))
            return ExperimentConfig(bundle.getInt("ortIntraThreads"),
                CameraBackpressure.valueOf(requireNotNull(bundle.getString("cameraBackpressure"))))
        }
    }
}

internal fun ExperimentConfig?.displayLabel(): String = this?.let {
    "${it.intraThreads} 线程 · " + if (it.backpressure == CameraBackpressure.KEEP_ONLY_LATEST) "仅保留最新帧" else "阻塞队列 2"
} ?: "旧记录 · 未记录配置"

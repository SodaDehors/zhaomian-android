package com.zhaomian.oslab

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF

/**
 * Only single-face inference consumes pixels or coordinates. Empty/multiple-face
 * requests still reach the backend to reset its temporal gate, without rotating
 * a bitmap whose contents will be ignored. The source is always caller-owned.
 */
internal fun <T> withInferenceOrientation(
    bitmap: Bitmap,
    faces: List<DetectedFace>,
    rotation: Int,
    action: (Bitmap, List<DetectedFace>) -> T,
): T {
    require(rotation in listOf(0, 90, 180, 270))
    if (faces.size != 1 || rotation == 0) return action(bitmap, faces)
    val transform = Matrix().apply { setRotate(rotation.toFloat()) }
    val bounds = RectF(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
    transform.mapRect(bounds)
    transform.postTranslate(-bounds.left, -bounds.top)
    val upright = traceStage("zm.rotate") {
        Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height,
            Matrix().apply { setRotate(rotation.toFloat()) }, true)
    }
    return try {
        action(upright, faces.map { it.mapBy(transform) })
    } finally {
        if (upright !== bitmap) upright.recycle()
    }
}

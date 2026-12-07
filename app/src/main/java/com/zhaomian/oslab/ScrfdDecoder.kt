package com.zhaomian.oslab

import kotlin.math.max
import kotlin.math.min

internal data class FacePoint(val x: Float, val y: Float)

internal data class FaceBox(val left: Float, val top: Float, val right: Float, val bottom: Float)

internal data class DetectedFace(val box: FaceBox, val points: List<FacePoint>, val score: Float)

internal data class ScrfdLevel(val stride: Int, val scores: FloatArray, val boxes: FloatArray, val points: FloatArray)

/** Decodes the three stride levels of the nine-output SCRFD-500M-KPS export. */
internal fun decodeScrfd(
    width: Int,
    height: Int,
    levels: List<ScrfdLevel>,
    scoreThreshold: Float = 0.5f,
    nmsThreshold: Float = 0.4f,
): List<DetectedFace> {
    require(width > 0 && height > 0 && width % 32 == 0 && height % 32 == 0)
    require(levels.map(ScrfdLevel::stride) == listOf(8, 16, 32))

    val candidates = mutableListOf<DetectedFace>()
    for (level in levels) {
        val stride = level.stride
        val columns = width / stride
        val anchors = columns * (height / stride) * 2
        require(level.scores.size == anchors && level.boxes.size == anchors * 4 && level.points.size == anchors * 10) {
            "Invalid SCRFD outputs for stride $stride and input ${width}x$height"
        }

        for (index in 0 until anchors) {
            val score = level.scores[index]
            if (!score.isFinite() || score < scoreThreshold) continue
            val cell = index / 2
            val x = (cell % columns) * stride.toFloat()
            val y = (cell / columns) * stride.toFloat()
            val boxOffset = index * 4
            val box = FaceBox(
                left = x - level.boxes[boxOffset] * stride,
                top = y - level.boxes[boxOffset + 1] * stride,
                right = x + level.boxes[boxOffset + 2] * stride,
                bottom = y + level.boxes[boxOffset + 3] * stride,
            )
            if (!box.left.isFinite() || !box.top.isFinite() || !box.right.isFinite() || !box.bottom.isFinite()) continue
            if (box.left >= box.right || box.top >= box.bottom) continue
            val pointOffset = index * 10
            val points = List(5) { point ->
                FacePoint(
                    x = x + level.points[pointOffset + point * 2] * stride,
                    y = y + level.points[pointOffset + point * 2 + 1] * stride,
                )
            }
            if (points.all { it.x.isFinite() && it.y.isFinite() }) candidates += DetectedFace(box, points, score)
        }
    }

    val selected = mutableListOf<DetectedFace>()
    for (face in candidates.sortedByDescending(DetectedFace::score)) {
        if (selected.none { overlapRatio(it.box, face.box) > nmsThreshold }) selected += face
    }
    return selected
}

private fun overlapRatio(a: FaceBox, b: FaceBox): Float {
    val overlapWidth = (min(a.right, b.right) - max(a.left, b.left)).coerceAtLeast(0f)
    val overlapHeight = (min(a.bottom, b.bottom) - max(a.top, b.top)).coerceAtLeast(0f)
    val overlap = overlapWidth * overlapHeight
    val union = (a.right - a.left) * (a.bottom - a.top) + (b.right - b.left) * (b.bottom - b.top) - overlap
    return if (union > 0f) overlap / union else 0f
}

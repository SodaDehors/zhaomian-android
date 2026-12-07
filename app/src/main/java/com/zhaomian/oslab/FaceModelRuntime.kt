package com.zhaomian.oslab

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

internal const val EDGEFACE_ASSET = "models/edgeface_xxs.onnx"
internal const val MINIFAS_ASSET = "models/minifasnet_v2.onnx"

internal data class LivenessResult(
    val live: Float,
    val attackClass0: Float,
    val attackClass2: Float,
) {
    init {
        require(listOf(live, attackClass0, attackClass2).all { it.isFinite() && it in 0f..1f })
        require(kotlin.math.abs(live + attackClass0 + attackClass2 - 1f) < 0.05f) {
            "MiniFASNet output is expected to be a three-class probability distribution"
        }
    }
}

internal fun cosineSimilarity(normalizedA: FloatArray, normalizedB: FloatArray): Float {
    require(normalizedA.isNotEmpty() && normalizedA.size == normalizedB.size) {
        "Face embeddings must have the same non-zero dimension"
    }
    require(normalizedA.all(Float::isFinite) && normalizedB.all(Float::isFinite)) {
        "Face embeddings must contain finite values"
    }
    return normalizedA.indices.sumOf { (normalizedA[it] * normalizedB[it]).toDouble() }
        .toFloat().coerceIn(-1f, 1f)
}

/** EdgeFace-XXS embedding inference. Construct and call on the serialized inference worker. */
internal class EdgeFaceRecognizer private constructor(
    private val session: OrtSession,
    private val inputName: String,
    private val inputWidth: Int,
    private val inputHeight: Int,
) : AutoCloseable {
    private val pixels = IntArray(inputWidth * inputHeight)
    private val values = ByteBuffer.allocateDirect(inputWidth * inputHeight * 3 * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()

    fun embedding(face: Bitmap, landmarks: List<FacePoint>): FloatArray {
        return embeddingPixels(prepareEdgeFacePixels(face, landmarks))
    }

    fun embeddingPixels(inputPixels: IntArray): FloatArray {
        require(inputPixels.size == pixels.size)
        inputPixels.copyInto(pixels)
        val plane = inputWidth * inputHeight
        for (i in pixels.indices) {
            val pixel = pixels[i]
            values.put(i, ((Color.red(pixel) / 255f) - 0.5f) / 0.5f)
            values.put(i + plane, ((Color.green(pixel) / 255f) - 0.5f) / 0.5f)
            values.put(i + 2 * plane, ((Color.blue(pixel) / 255f) - 0.5f) / 0.5f)
        }
        val output = run(values, longArrayOf(1, 3, inputHeight.toLong(), inputWidth.toLong()))
        require(output.size == 512 && output.all(Float::isFinite)) { "Expected a finite 512-dimensional EdgeFace embedding" }
        val norm = sqrt(output.sumOf { (it * it).toDouble() }).toFloat()
        require(norm.isFinite() && norm > 1e-12f) { "EdgeFace produced an invalid embedding" }
        return FloatArray(output.size) { output[it] / norm }
    }

    override fun close() {
        session.close()
    }

    private fun run(input: java.nio.FloatBuffer, shape: LongArray): FloatArray =
        OnnxTensor.createTensor(OrtEnvironment.getEnvironment(), input, shape).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { result ->
                val output = result[0] as? OnnxTensor ?: error("EdgeFace output is not a tensor")
                val buffer = requireNotNull(output.floatBuffer) { "EdgeFace output must be float32" }
                FloatArray(buffer.remaining()).also(buffer::get)
            }
        }

    companion object {
        fun open(context: Context, intraThreads: Int = 2): EdgeFaceRecognizer {
            require(intraThreads in 1..2)
            val bytes = context.assets.open(EDGEFACE_ASSET).use { it.readBytes() }
            val environment = OrtEnvironment.getEnvironment()
            val session = OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(intraThreads)
                environment.createSession(bytes, options)
            }
            return try {
                val input = session.inputInfo.entries.single()
                val info = input.value.info as TensorInfo
                require(info.type == OnnxJavaType.FLOAT && info.shape.size == 4)
                require((info.shape[0] == 1L || info.shape[0] < 0L) && info.shape[1] == 3L)
                val height = info.shape[2].takeIf { it > 0 }?.toInt() ?: 112
                val width = info.shape[3].takeIf { it > 0 }?.toInt() ?: 112
                require(width == 112 && height == 112) { "Expected aligned EdgeFace input 112x112" }
                require(session.outputNames.size == 1) { "Expected one EdgeFace output" }
                val output = session.outputInfo.values.single().info as? TensorInfo
                    ?: error("Expected EdgeFace tensor output")
                require(output.type == OnnxJavaType.FLOAT && output.shape.size == 2)
                require((output.shape[0] == 1L || output.shape[0] < 0L) && output.shape[1] == 512L)
                EdgeFaceRecognizer(session, input.key, width, height)
            } catch (exception: Exception) {
                session.close()
                throw exception
            }
        }
    }
}

/** MiniFASNetV2 single-frame classifier. Upstream test.py identifies class index 1 as real. */
internal class MiniFasNetClassifier private constructor(
    private val session: OrtSession,
    private val inputName: String,
    private val inputWidth: Int,
    private val inputHeight: Int,
) : AutoCloseable {
    private val pixels = IntArray(inputWidth * inputHeight)
    private val values = ByteBuffer.allocateDirect(inputWidth * inputHeight * 3 * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()

    fun classify(face: Bitmap, box: FaceBox): LivenessResult {
        return classifyPixels(prepareMiniFasPixels(face, box))
    }

    fun classifyPixels(inputPixels: IntArray): LivenessResult {
        require(inputPixels.size == pixels.size)
        inputPixels.copyInto(pixels)
        val plane = inputWidth * inputHeight
        for (i in pixels.indices) {
            val pixel = pixels[i]
            values.put(i, Color.blue(pixel).toFloat()) // Upstream ToTensor keeps BGR pixels in [0, 255].
            values.put(i + plane, Color.green(pixel).toFloat())
            values.put(i + 2 * plane, Color.red(pixel).toFloat())
        }
        val scores = OnnxTensor.createTensor(
            OrtEnvironment.getEnvironment(), values, longArrayOf(1, 3, inputHeight.toLong(), inputWidth.toLong()),
        ).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { result ->
                val output = result[0] as? OnnxTensor ?: error("MiniFASNet output is not a tensor")
                val buffer = requireNotNull(output.floatBuffer) { "MiniFASNet output must be float32" }
                FloatArray(buffer.remaining()).also(buffer::get)
            }
        }
        require(scores.size == 3 && scores.all(Float::isFinite)) {
            "Expected three finite MiniFASNet logits"
        }
        // This pinned ONNX graph ends in MatMul, so its outputs are logits, not probabilities.
        val maximum = scores.max()
        val exponentials = DoubleArray(3) { kotlin.math.exp((scores[it] - maximum).toDouble()) }
        val total = exponentials.sum()
        val probabilities = FloatArray(3) { (exponentials[it] / total).toFloat() }
        // Preserve attack indices without asserting unverified print/replay subtype labels.
        return LivenessResult(live = probabilities[1], attackClass0 = probabilities[0], attackClass2 = probabilities[2])
    }

    override fun close() {
        session.close()
    }

    companion object {
        fun open(context: Context, intraThreads: Int = 2): MiniFasNetClassifier {
            require(intraThreads in 1..2)
            val bytes = context.assets.open(MINIFAS_ASSET).use { it.readBytes() }
            val session = OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(intraThreads)
                OrtEnvironment.getEnvironment().createSession(bytes, options)
            }
            return try {
                val input = session.inputInfo.entries.single()
                val info = input.value.info as TensorInfo
                require(info.type == OnnxJavaType.FLOAT && info.shape.size == 4)
                require((info.shape[0] == 1L || info.shape[0] < 0L) && info.shape[1] == 3L)
                val height = info.shape[2].takeIf { it > 0 }?.toInt() ?: 80
                val width = info.shape[3].takeIf { it > 0 }?.toInt() ?: 80
                require(width == 80 && height == 80) { "Expected MiniFASNet input 80x80" }
                require(session.outputNames.size == 1) { "Expected one MiniFASNet output" }
                val output = session.outputInfo.values.single().info as? TensorInfo
                    ?: error("Expected MiniFASNet tensor output")
                require(output.type == OnnxJavaType.FLOAT && output.shape.size == 2)
                require((output.shape[0] == 1L || output.shape[0] < 0L) && output.shape[1] == 3L)
                MiniFasNetClassifier(session, input.key, width, height)
            } catch (exception: Exception) {
                session.close()
                throw exception
            }
        }
    }
}

/** Five-point least-squares affine alignment to the standard 112x112 ArcFace template. */
private fun alignArcFace(source: Bitmap, points: List<FacePoint>, target: Bitmap, paint: Paint) {
    val destination = arrayOf(
        FacePoint(38.2946f, 51.6963f), FacePoint(73.5318f, 51.5014f),
        FacePoint(56.0252f, 71.7366f), FacePoint(41.5493f, 92.3655f),
        FacePoint(70.7299f, 92.2041f),
    )
    val matrix = affineLeastSquares(points, destination)
    Canvas(target).apply {
        drawColor(Color.BLACK)
        drawBitmap(source, matrix, paint)
    }
}

/** Returns an Android source-to-destination affine transform fitted to five point pairs. */
private fun affineLeastSquares(from: List<FacePoint>, to: Array<FacePoint>): Matrix {
    val normal = Array(3) { DoubleArray(3) }
    val rhsX = DoubleArray(3)
    val rhsY = DoubleArray(3)
    for (i in 0..4) {
        val row = doubleArrayOf(from[i].x.toDouble(), from[i].y.toDouble(), 1.0)
        for (r in 0..2) {
            rhsX[r] += row[r] * to[i].x
            rhsY[r] += row[r] * to[i].y
            for (c in 0..2) normal[r][c] += row[r] * row[c]
        }
    }
    val x = solve3(normal, rhsX)
    val y = solve3(normal, rhsY)
    return Matrix().apply {
        setValues(floatArrayOf(x[0].toFloat(), x[1].toFloat(), x[2].toFloat(), y[0].toFloat(), y[1].toFloat(), y[2].toFloat(), 0f, 0f, 1f))
    }
}

private fun solve3(matrix: Array<DoubleArray>, values: DoubleArray): DoubleArray {
    val augmented = Array(3) { row -> DoubleArray(4) { col -> if (col == 3) values[row] else matrix[row][col] } }
    for (pivot in 0..2) {
        val best = (pivot..2).maxByOrNull { kotlin.math.abs(augmented[it][pivot]) }!!
        require(kotlin.math.abs(augmented[best][pivot]) > 1e-9) { "Degenerate face landmarks" }
        val swap = augmented[pivot]
        augmented[pivot] = augmented[best]
        augmented[best] = swap
        val divisor = augmented[pivot][pivot]
        for (col in pivot..3) augmented[pivot][col] /= divisor
        for (row in 0..2) if (row != pivot) {
            val factor = augmented[row][pivot]
            for (col in pivot..3) augmented[row][col] -= factor * augmented[pivot][col]
        }
    }
    return DoubleArray(3) { augmented[it][3] }
}

/** Canonical preprocessing shared by local and remote inference. */
internal fun prepareEdgeFacePixels(face: Bitmap, landmarks: List<FacePoint>): IntArray {
    require(landmarks.size == 5 && landmarks.all { it.x.isFinite() && it.y.isFinite() })
    val aligned = Bitmap.createBitmap(112, 112, Bitmap.Config.ARGB_8888)
    return try {
        alignArcFace(face, landmarks, aligned, Paint(Paint.FILTER_BITMAP_FLAG))
        IntArray(112 * 112).also { aligned.getPixels(it, 0, 112, 0, 0, 112, 112) }
    } finally { aligned.recycle() }
}

internal fun prepareMiniFasPixels(face: Bitmap, box: FaceBox): IntArray {
    val inputWidth = 80
    val inputHeight = 80
    val input = Bitmap.createBitmap(inputWidth, inputHeight, Bitmap.Config.ARGB_8888)
    return try {
        val pixels = IntArray(inputWidth * inputHeight)
        val canvas = Canvas(input)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val boxWidth = box.right - box.left
        val boxHeight = box.bottom - box.top
        require(listOf(box.left, box.top, box.right, box.bottom).all(Float::isFinite))
        require(boxWidth > 1f && boxHeight > 1f && face.width > 1 && face.height > 1)
        // Mirror upstream CropImage._get_new_box: preserve aspect ratio, cap scale,
        // shift the crop into the source image and include the final pixel.
        val scale = minOf(2.7f, (face.width - 1f) / boxWidth, (face.height - 1f) / boxHeight)
        val centerX = (box.left + box.right) * 0.5f
        val centerY = (box.top + box.bottom) * 0.5f
        var left = centerX - boxWidth * scale / 2f
        var top = centerY - boxHeight * scale / 2f
        var right = centerX + boxWidth * scale / 2f
        var bottom = centerY + boxHeight * scale / 2f
        if (left < 0f) { right -= left; left = 0f }
        if (top < 0f) { bottom -= top; top = 0f }
        if (right > face.width - 1f) { left -= right - face.width + 1f; right = face.width - 1f }
        if (bottom > face.height - 1f) { top -= bottom - face.height + 1f; bottom = face.height - 1f }
        val sourceRect = Rect(
            left.toInt().coerceIn(0, face.width - 1),
            top.toInt().coerceIn(0, face.height - 1),
            (right.toInt() + 1).coerceIn(1, face.width),
            (bottom.toInt() + 1).coerceIn(1, face.height),
        )
        require(!sourceRect.isEmpty) { "Invalid liveness crop" }
        canvas.drawBitmap(face, sourceRect, Rect(0, 0, inputWidth, inputHeight), paint)
        input.getPixels(pixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)
        pixels
    } finally { input.recycle() }
}

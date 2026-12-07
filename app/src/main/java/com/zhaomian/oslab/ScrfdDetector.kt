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
import android.graphics.RectF
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

internal const val SCRFD_ASSET = "models/det_500m.onnx"

internal data class CameraDetection(val faces: List<DetectedFace>, val durationMs: Double)

/** Raw camera-frame coordinates and bitmap stay paired until the inference worker closes the frame. */
internal class ScrfdAnalysisFrame(
    val bitmap: Bitmap,
    val faces: List<DetectedFace>,
) : AutoCloseable {
    override fun close() {
        if (!bitmap.isRecycled) bitmap.recycle()
    }
}

/** Owned by the frame analyzer's single worker thread. */
internal class ScrfdDetector private constructor(
    private val environment: OrtEnvironment,
    private val session: OrtSession,
    private val inputName: String,
    private val width: Int,
    private val height: Int,
) : AutoCloseable {
    private val pixelCount = width * height
    private val pixels = IntArray(pixelCount)
    private val tensorValues = ByteBuffer.allocateDirect(pixelCount * 3 * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val inputFrame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val painter = Paint(Paint.FILTER_BITMAP_FLAG)

    fun detect(image: ImageProxy): List<DetectedFace> = analyze(image).use { it.faces }

    fun analyze(image: ImageProxy): ScrfdAnalysisFrame {
        val bitmap = image.toBitmap()
        try {
            val crop = RectF(image.cropRect)
            require(!crop.isEmpty) { "Empty analysis image crop" }
            val rawToModel = Matrix().apply { setRotate(image.imageInfo.rotationDegrees.toFloat()) }
            rawToModel.mapRect(crop)
            val imageScale = min(width / crop.width(), height / crop.height())
            rawToModel.postTranslate(-crop.left, -crop.top)
            rawToModel.postScale(imageScale, imageScale)

            val target = Canvas(inputFrame)
            target.drawColor(Color.BLACK)
            target.clipRect(0f, 0f, crop.width() * imageScale, crop.height() * imageScale)
            target.drawBitmap(bitmap, rawToModel, painter)

            inputFrame.getPixels(pixels, 0, width, 0, 0, width, height)
            for (index in pixels.indices) {
                val pixel = pixels[index]
                tensorValues.put(index, normalise(pixel shr 16 and 255))
                tensorValues.put(index + pixelCount, normalise(pixel shr 8 and 255))
                tensorValues.put(index + 2 * pixelCount, normalise(pixel and 255))
            }
            val levels = OnnxTensor.createTensor(
                environment, tensorValues, longArrayOf(1, 3, height.toLong(), width.toLong()),
            ).use { tensor ->
                session.run(mapOf(inputName to tensor)).use { result ->
                    listOf(8, 16, 32).mapIndexed { index, stride ->
                        ScrfdLevel(
                            stride,
                            readFloats(result, index),
                            readFloats(result, index + 3),
                            readFloats(result, index + 6),
                        )
                    }
                }
            }
            val modelToRaw = Matrix()
            check(rawToModel.invert(modelToRaw)) { "Invalid analysis image crop" }
            val faces = decodeScrfd(width, height, levels).map { it.mapBy(modelToRaw) }
            return ScrfdAnalysisFrame(bitmap, faces)
        } catch (exception: Exception) {
            bitmap.recycle()
            throw exception
        }
    }

    override fun close() {
        inputFrame.recycle()
        session.close()
    }

    companion object {
        fun open(context: Context, intraThreads: Int = 2): ScrfdDetector {
            require(intraThreads in 1..2)
            val bytes = context.assets.open(SCRFD_ASSET).use { it.readBytes() }
            val environment = OrtEnvironment.getEnvironment()
            val session = OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(intraThreads)
                environment.createSession(bytes, options)
            }

            return try {
                val input = session.inputInfo.entries.single()
                val info = input.value.info as TensorInfo
                require(info.type == OnnxJavaType.FLOAT && info.shape.size == 4)
                require((info.shape[0] == 1L || info.shape[0] < 0) && info.shape[1] == 3L)
                require(session.outputNames.size == 9) { "Expected nine SCRFD-500M-KPS outputs" }
                val height = (if (info.shape[2] > 0) info.shape[2] else 640L).toInt()
                val width = (if (info.shape[3] > 0) info.shape[3] else 640L).toInt()
                require(width in 32..1280 && height in 32..1280 && width % 32 == 0 && height % 32 == 0) {
                    "Invalid SCRFD input size ${width}x$height"
                }
                ScrfdDetector(environment, session, input.key, width, height)
            } catch (exception: Exception) {
                session.close()
                throw exception
            }
        }
    }
}

internal fun DetectedFace.mapBy(matrix: Matrix): DetectedFace {
    val rectangle = RectF(box.left, box.top, box.right, box.bottom)
    matrix.mapRect(rectangle)
    val coordinates = FloatArray(points.size * 2)
    points.forEachIndexed { index, point ->
        coordinates[index * 2] = point.x
        coordinates[index * 2 + 1] = point.y
    }
    matrix.mapPoints(coordinates)
    return DetectedFace(
        FaceBox(rectangle.left, rectangle.top, rectangle.right, rectangle.bottom),
        List(points.size) { index -> FacePoint(coordinates[index * 2], coordinates[index * 2 + 1]) },
        score,
    )
}

private fun normalise(value: Int): Float = (value - 127.5f) / 128f

private fun readFloats(result: OrtSession.Result, index: Int): FloatArray {
    val tensor = result[index] as OnnxTensor
    val buffer = requireNotNull(tensor.floatBuffer) { "SCRFD output $index is not a float tensor" }
    return FloatArray(buffer.remaining()).also { buffer.get(it) }
}

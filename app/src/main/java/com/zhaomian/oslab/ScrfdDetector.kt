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
import android.graphics.RectF
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.io.InputStream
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

/** Reuses storage for the rotated, letterboxed RGB tensor. */
internal class ScrfdInput(private val width: Int, private val height: Int) : AutoCloseable {
    private val pixelCount = width * height
    private val pixels = IntArray(pixelCount)
    private val values = ByteBuffer.allocateDirect(pixelCount * 3 * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val inputFrame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val painter = Paint(Paint.FILTER_BITMAP_FLAG)

    fun prepare(bitmap: Bitmap, sourceCrop: Rect, rotation: Int): Pair<FloatBuffer, Matrix> {
        val crop = RectF(sourceCrop)
        require(!crop.isEmpty) { "Empty analysis image crop" }
        val rawToModel = Matrix().apply { setRotate(rotation.toFloat()) }
        rawToModel.mapRect(crop)
        val imageScale = min(width / crop.width(), height / crop.height())
        rawToModel.postTranslate(-crop.left, -crop.top)
        rawToModel.postScale(imageScale, imageScale)
        Canvas(inputFrame).apply {
            drawColor(Color.BLACK)
            clipRect(0f, 0f, crop.width() * imageScale, crop.height() * imageScale)
            drawBitmap(bitmap, rawToModel, painter)
        }
        inputFrame.getPixels(pixels, 0, width, 0, 0, width, height)
        for (index in pixels.indices) {
            val pixel = pixels[index]
            values.put(index, normalise(pixel shr 16 and 255))
            values.put(index + pixelCount, normalise(pixel shr 8 and 255))
            values.put(index + 2 * pixelCount, normalise(pixel and 255))
        }
        return values to rawToModel
    }

    override fun close() {
        inputFrame.recycle()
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
    private val modelInput = ScrfdInput(width, height)

    fun detect(image: ImageProxy): List<DetectedFace> = analyze(image).use { it.faces }

    fun analyze(image: ImageProxy, timing: FrameTiming? = null): ScrfdAnalysisFrame {
        val bitmap = image.toBitmap()
        return try {
            ScrfdAnalysisFrame(bitmap, detect(bitmap, image.cropRect, image.imageInfo.rotationDegrees, timing))
        } catch (exception: Exception) {
            bitmap.recycle()
            throw exception
        }
    }

    fun detect(bitmap: Bitmap, crop: Rect, rotation: Int, timing: FrameTiming? = null): List<DetectedFace> {
        val (tensorValues, rawToModel) = modelInput.prepare(bitmap, crop, rotation)
        val levels = OnnxTensor.createTensor(
            environment, tensorValues, longArrayOf(1, 3, height.toLong(), width.toLong()),
        ).use { tensor ->
            val started = android.os.SystemClock.elapsedRealtimeNanos()
            session.run(mapOf(inputName to tensor)).use { result ->
                if (timing != null) timing.models = timing.models.copy(
                    scrfdNs = (android.os.SystemClock.elapsedRealtimeNanos() - started).coerceAtLeast(1))
                listOf(8, 16, 32).mapIndexed { index, stride ->
                    ScrfdLevel(stride, readFloats(result, index), readFloats(result, index + 3), readFloats(result, index + 6))
                }
            }
        }
        val modelToRaw = Matrix()
        check(rawToModel.invert(modelToRaw)) { "Invalid analysis image crop" }
        return decodeScrfd(width, height, levels).map { it.mapBy(modelToRaw) }
    }

    override fun close() {
        modelInput.close()
        session.close()
    }

    companion object {
        @Volatile internal var testModelSource: ((String) -> InputStream)? = null

        fun open(context: Context, intraThreads: Int = 2, inputSize: Int? = null): ScrfdDetector {
            require(intraThreads in 1..2)
            require(inputSize == null || inputSize in 32..1280 && inputSize % 32 == 0)
            val open = testModelSource ?: { asset: String -> context.assets.open(asset) }
            val bytes = ModelAssetInventory.readVerified(SCRFD_ASSET, open)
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
                fun dimension(declared: Long): Int {
                    if (declared > 0) {
                        require(inputSize == null || inputSize.toLong() == declared) { "SCRFD input size is fixed by the model" }
                        return declared.toInt()
                    }
                    return inputSize ?: 640
                }
                val height = dimension(info.shape[2])
                val width = dimension(info.shape[3])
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

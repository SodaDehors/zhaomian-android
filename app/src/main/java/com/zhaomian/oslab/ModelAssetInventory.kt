package com.zhaomian.oslab

import android.content.Context
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

internal enum class ModelAssetState {
    MISSING, VERIFIED_FILE, UNVERIFIED_FILE, INVALID_FILE, READ_ERROR,
}

internal data class ModelAssetReport(
    val label: String,
    val state: ModelAssetState,
    val bytes: Long = 0,
    val sha256: String? = null,
)

/** File integrity only: a valid file hash does not establish inference correctness. */
internal object ModelAssetInventory {
    private data class Specification(
        val label: String,
        val asset: String,
        val expectedBytes: Long?,
        val expectedSha256: String?,
    )

    private val specifications = listOf(
        Specification(
            "SCRFD-500M-KPS", "models/det_500m.onnx", 2_524_817,
            "5e4447f50245bbd7966bd6c0fa52938c61474a04ec7def48753668a9d8b4ea3a",
        ),
        Specification(
            "EdgeFace-XXS", EDGEFACE_ASSET, 5_133_128,
            "dc674de4cbc77fa0bf9a82d5149558ab8581d82a2cd3bb60f28fd1a5d3ff8a2f",
        ),
        Specification(
            "MiniFASNetV2", MINIFAS_ASSET, 1_744_116,
            "d7b3cd9ba8a7ceb13baa8c4720902e27ca3112eff52f926c08804af6b6eecc7b",
        ),
    )

    fun readVerified(asset: String, open: (String) -> InputStream): ByteArray {
        val specification = specifications.single { it.asset == asset }
        val bytes = open(asset).use { it.readBytes() }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        require(bytes.size.toLong() == specification.expectedBytes && hash == specification.expectedSha256) {
            "Model file integrity check failed: ${specification.label}"
        }
        return bytes
    }

    /** Reads packaged assets on Dispatchers.IO; does not load sessions or retain model bytes. */
    fun inspect(context: Context): List<ModelAssetReport> = specifications.map { specification ->
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var bytes = 0L
            context.assets.open(specification.asset).use { stream ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                    bytes += count
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            val state = when {
                bytes == 0L -> ModelAssetState.INVALID_FILE
                specification.expectedBytes != null && bytes != specification.expectedBytes -> ModelAssetState.INVALID_FILE
                specification.expectedSha256 == null -> ModelAssetState.UNVERIFIED_FILE
                hash != specification.expectedSha256 -> ModelAssetState.INVALID_FILE
                else -> ModelAssetState.VERIFIED_FILE
            }
            ModelAssetReport(specification.label, state, bytes, hash)
        } catch (_: FileNotFoundException) {
            ModelAssetReport(specification.label, ModelAssetState.MISSING)
        } catch (_: IOException) {
            ModelAssetReport(specification.label, ModelAssetState.READ_ERROR)
        }
    }
}

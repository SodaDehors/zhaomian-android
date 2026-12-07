package com.zhaomian.oslab

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.sqrt

internal data class FaceTemplate(
    val id: String,
    val displayName: String,
    val modelVersion: String,
    val createdAtEpochMs: Long,
    val embedding: FloatArray,
)

/**
 * Encrypted local-only storage for face embeddings. Call from a background dispatcher/thread.
 * Raw camera frames are never accepted or serialized by this class.
 */
internal class FaceTemplateStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    fun list(): List<FaceTemplate> = synchronized(STORE_LOCK) {
        readEncryptedTemplates()
    }

    /** Duplicate checks and write share one lock across store instances in this process. */
    fun register(displayName: String, modelVersion: String, embedding: FloatArray, duplicateThreshold: Float): EnrollmentResult = synchronized(STORE_LOCK) {
        require(validEnrollmentName(displayName))
        require(duplicateThreshold.isFinite() && duplicateThreshold in -1f..1f)
        val current = readEncryptedTemplates()
        try {
            val sameName = current.firstOrNull { it.displayName.equals(displayName.trim(), ignoreCase = true) }
            if (sameName != null) return@synchronized EnrollmentResult.DuplicateName(sameName.displayName)
            val similar = matchFace(embedding, current, modelVersion, duplicateThreshold, minimumMargin = 0f)
            if (similar is FaceMatch.Matched) return@synchronized EnrollmentResult.SimilarTemplate(similar.name)
            val saved = add(displayName, modelVersion, embedding)
            saved.embedding.fill(0f)
            EnrollmentResult.Saved(saved.displayName)
        } finally {
            current.forEach { it.embedding.fill(0f) }
        }
    }

    fun add(displayName: String, modelVersion: String, embedding: FloatArray): FaceTemplate {
        return synchronized(STORE_LOCK) {
            val name = displayName.trim()
            require(name.isNotEmpty() && name.length <= MAX_NAME_LENGTH && name.none { it.code < 0x20 || it.code in 0x7f..0x9f }) {
                "Name must be 1 to $MAX_NAME_LENGTH printable characters"
            }
            require(modelVersion.isNotBlank() && modelVersion.length <= MAX_MODEL_VERSION_LENGTH)
            val normalized = embedding.copyOf()
            require(normalized.size in 1..MAX_EMBEDDING_SIZE && normalized.all(Float::isFinite)) {
                "Embedding must contain finite values and have a valid dimension"
            }
            val norm = sqrt(normalized.sumOf { (it * it).toDouble() }).toFloat()
            require(norm in 0.98f..1.02f) { "Embedding must be L2-normalized before storage" }

            val template = FaceTemplate(
                id = UUID.randomUUID().toString(),
                displayName = name,
                modelVersion = modelVersion,
                createdAtEpochMs = System.currentTimeMillis(),
                embedding = normalized,
            )
            val current = readEncryptedTemplates()
            require(current.size < MAX_TEMPLATES) { "Template limit reached" }
            persist(current + template)
            template.copy(embedding = normalized.copyOf())
        }
    }

    fun delete(id: String): Boolean = synchronized(STORE_LOCK) {
        val current = readEncryptedTemplates()
        val updated = current.filterNot { it.id == id }
        if (updated.size == current.size) {
            false
        } else {
            persist(updated)
            true
        }
    }

    fun clear() {
        synchronized(STORE_LOCK) {
            preferences.edit().remove(DATA_KEY).commitOrThrow()
        }
    }

    private fun readEncryptedTemplates(): List<FaceTemplate> {
        val encoded = preferences.getString(DATA_KEY, null) ?: return emptyList()
        val sealed = try {
            Base64.decode(encoded, Base64.NO_WRAP)
        } catch (exception: IllegalArgumentException) {
            throw IOException("Encrypted face template storage is malformed", exception)
        }
        return decode(decrypt(sealed))
    }

    private fun persist(templates: List<FaceTemplate>) {
        val encrypted = encrypt(encode(templates))
        val encoded = Base64.encodeToString(encrypted, Base64.NO_WRAP)
        preferences.edit().putString(DATA_KEY, encoded).commitOrThrow()
    }

    private fun encrypt(plainText: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv ?: error("AES-GCM did not return an IV")
        require(iv.size in MIN_IV_SIZE..MAX_IV_SIZE)
        val cipherText = cipher.doFinal(plainText)
        return ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeByte(iv.size)
                output.write(iv)
                output.write(cipherText)
            }
            bytes.toByteArray()
        }
    }

    private fun decrypt(sealed: ByteArray): ByteArray {
        try {
            val input = DataInputStream(ByteArrayInputStream(sealed))
            val ivLength = input.readUnsignedByte()
            require(ivLength in MIN_IV_SIZE..MAX_IV_SIZE && sealed.size > 1 + ivLength + GCM_TAG_BYTES) {
                "Invalid encrypted template payload"
            }
            val iv = ByteArray(ivLength).also(input::readFully)
            val cipherText = ByteArray(input.available()).also(input::readFully)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            return cipher.doFinal(cipherText)
        } catch (exception: Exception) {
            throw IOException("Unable to decrypt local face templates; data was left untouched", exception)
        }
    }

    private fun encode(templates: List<FaceTemplate>): ByteArray = ByteArrayOutputStream().use { bytes ->
        DataOutputStream(bytes).use { output ->
            output.writeInt(FORMAT_VERSION)
            output.writeInt(templates.size)
            templates.forEach { template ->
                output.writeUTF(template.id)
                output.writeUTF(template.displayName)
                output.writeUTF(template.modelVersion)
                output.writeLong(template.createdAtEpochMs)
                output.writeInt(template.embedding.size)
                template.embedding.forEach(output::writeFloat)
            }
        }
        bytes.toByteArray()
    }

    private fun decode(plainText: ByteArray): List<FaceTemplate> {
        try {
            val input = DataInputStream(ByteArrayInputStream(plainText))
            require(input.readInt() == FORMAT_VERSION) { "Unsupported face template format" }
            val count = input.readInt()
            require(count in 0..MAX_TEMPLATES) { "Invalid face template count" }
            val templates = List(count) {
                val id = input.readUTF()
                val name = input.readUTF()
                val modelVersion = input.readUTF()
                val createdAt = input.readLong()
                val dimension = input.readInt()
                require(id.isNotBlank() && name.isNotBlank() && modelVersion.isNotBlank())
                require(name.length <= MAX_NAME_LENGTH && modelVersion.length <= MAX_MODEL_VERSION_LENGTH)
                require(dimension in 1..MAX_EMBEDDING_SIZE)
                val embedding = FloatArray(dimension) { input.readFloat() }
                require(embedding.all(Float::isFinite))
                val norm = sqrt(embedding.sumOf { (it * it).toDouble() }).toFloat()
                require(norm in 0.98f..1.02f) { "Stored embedding is not normalized" }
                FaceTemplate(id, name, modelVersion, createdAt, embedding)
            }
            require(input.available() == 0) { "Unexpected trailing data in face template store" }
            return templates
        } catch (exception: Exception) {
            throw IOException("Encrypted face template payload is invalid", exception)
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    private fun android.content.SharedPreferences.Editor.commitOrThrow() {
        if (!commit()) throw IOException("Unable to save encrypted face templates")
    }

    private companion object {
        val STORE_LOCK = Any()
        const val PREFERENCES = "face_template_store"
        const val DATA_KEY = "encrypted_templates_v1"
        const val KEY_ALIAS = "zhaomian.face-templates.aes-gcm.v1"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val FORMAT_VERSION = 1
        const val GCM_TAG_BITS = 128
        const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        const val MIN_IV_SIZE = 12
        const val MAX_IV_SIZE = 16
        const val MAX_NAME_LENGTH = 32
        const val MAX_MODEL_VERSION_LENGTH = 64
        const val MAX_EMBEDDING_SIZE = 2048
        const val MAX_TEMPLATES = 128
    }
}

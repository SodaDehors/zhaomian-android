package com.zhaomian.oslab

internal const val EDGEFACE_TEMPLATE_VERSION = "edgeface-xxs:dc674de4cbc77fa0"
internal const val EXPERIMENTAL_MATCH_THRESHOLD = 0.55f

internal fun validEnrollmentName(name: String): Boolean = name.trim().let {
    it.isNotEmpty() && it.length <= 32 && it.none { char -> char.code < 0x20 || char.code in 0x7f..0x9f }
}

internal fun experimentalFacePolicy() = FaceInferencePolicy(0.9f, 3, 1_500, 0.5f)

internal sealed interface FaceMatch {
    data object NoTemplates : FaceMatch
    data object IncompatibleTemplates : FaceMatch
    data class Unknown(val bestScore: Float) : FaceMatch
    data class Ambiguous(val bestScore: Float) : FaceMatch
    data class Matched(val id: String, val name: String, val score: Float) : FaceMatch
}

/** Explicit experimental cosine threshold, never a calibrated identity probability. */
internal fun matchFace(
    embedding: FloatArray,
    templates: List<FaceTemplate>,
    modelVersion: String,
    threshold: Float,
    minimumMargin: Float = 0.05f,
): FaceMatch {
    require(threshold.isFinite() && threshold in -1f..1f)
    require(minimumMargin.isFinite() && minimumMargin in 0f..2f)
    require(embedding.isNotEmpty() && embedding.all(Float::isFinite))
    val normSquared = embedding.sumOf { it.toDouble() * it }
    require(kotlin.math.abs(normSquared - 1.0) <= 0.04) { "Expected normalized embedding" }
    if (templates.isEmpty()) return FaceMatch.NoTemplates
    val ranked = templates.asSequence()
        .filter { it.modelVersion == modelVersion && it.embedding.size == embedding.size }
        .map { it to cosineSimilarity(embedding, it.embedding) }
        .sortedByDescending { it.second }.toList()
    if (ranked.isEmpty()) return FaceMatch.IncompatibleTemplates
    val best = ranked.first()
    if (best.second < threshold) return FaceMatch.Unknown(best.second)
    if (ranked.size > 1 && best.second - ranked[1].second < minimumMargin) return FaceMatch.Ambiguous(best.second)
    return FaceMatch.Matched(best.first.id, best.first.displayName, best.second)
}

internal sealed interface EnrollmentResult {
    data class Saved(val name: String) : EnrollmentResult
    data class DuplicateName(val name: String) : EnrollmentResult
    data class SimilarTemplate(val name: String) : EnrollmentResult
}

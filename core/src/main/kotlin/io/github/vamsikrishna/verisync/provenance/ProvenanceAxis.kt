package io.github.vamsikrishna.verisync.provenance

import kotlinx.serialization.Serializable

/**
 * Orthogonal provenance dimensions for AI-assisted health, nutrition, and regulated mobile records.
 *
 * Keeping axes independent prevents "confirmation conflation" (e.g., confirming a meal's portion
 * [QUANTITY] must never silently mark an LLM-guessed [REFERENCE_DENSITY] as verified clinical data).
 */
@Serializable
public enum class ProvenanceAxis {
    /** Physical amount or count (e.g., portion grams, dosage count, fluid volume). */
    QUANTITY,

    /** Underlying reference value per unit (e.g., kcal/macros per 100g, verified drug/food DB entry). */
    REFERENCE_DENSITY,

    /** Hidden or preparation-time modifiers not directly visible in an image (e.g., cooking oil, sauces). */
    LATENT_MODIFIER,

    /** Derived or directly measured biometric/clinical metric intended for health store export. */
    CLINICAL_METRIC,
}

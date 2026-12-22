package io.github.vamsikrishna.verisync.provenance

import kotlinx.serialization.Serializable
import kotlin.math.max

/**
 * Closed numeric uncertainty interval `[lower, expected, upper]` for deterministic propagation
 * of AI estimation bounds across sums and products (e.g., `grams × kcalPer100g / 100`).
 */
@Serializable
data class UncertaintyInterval(
    val lower: Double,
    val expected: Double,
    val upper: Double,
) {
    init {
        require(lower.isFinite() && expected.isFinite() && upper.isFinite()) {
            "Interval bounds must be finite: [$lower, $expected, $upper]"
        }
        require(lower <= expected && expected <= upper) {
            "Interval must satisfy lower <= expected <= upper, got [$lower, $expected, $upper]"
        }
    }

    /** Total interval width (`upper - lower`). */
    val width: Double
        get() = upper - lower

    /**
     * Symmetric relative half-width `(upper - lower) / (2 * expected)` when `expected > 0.0`,
     * or `0.0` when `expected == 0.0` and `width == 0.0` (or `Double.POSITIVE_INFINITY` if `expected == 0.0` and `width > 0.0`).
     */
    val relativeHalfWidth: Double
        get() = when {
            width == 0.0 -> 0.0
            expected > 0.0 -> width / (2.0 * expected)
            else -> Double.POSITIVE_INFINITY
        }

    /** Exact interval addition: `[a1 + a2, e1 + e2, b1 + b2]`. */
    operator fun plus(other: UncertaintyInterval): UncertaintyInterval = UncertaintyInterval(
        lower = lower + other.lower,
        expected = expected + other.expected,
        upper = upper + other.upper,
    )

    /** Scales all bounds by a non-negative constant factor. */
    fun scale(factor: Double): UncertaintyInterval {
        require(factor.isFinite() && factor >= 0.0) { "Scale factor must be finite and >= 0.0, got $factor" }
        return UncertaintyInterval(
            lower = lower * factor,
            expected = expected * factor,
            upper = upper * factor,
        )
    }

    /**
     * Exact interval multiplication for non-negative quantities (e.g., portion mass × nutrient density).
     * Both estimation margins compound conservatively rather than collapsing to point estimates.
     */
    fun multiplyNonNegative(other: UncertaintyInterval): UncertaintyInterval {
        require(lower >= 0.0 && other.lower >= 0.0) {
            "multiplyNonNegative requires non-negative intervals: $this and $other"
        }
        return UncertaintyInterval(
            lower = lower * other.lower,
            expected = expected * other.expected,
            upper = upper * other.upper,
        )
    }

    companion object {
        val ZERO: UncertaintyInterval = UncertaintyInterval(0.0, 0.0, 0.0)

        /** Exact point value with zero epistemic uncertainty. */
        fun exact(value: Double): UncertaintyInterval = UncertaintyInterval(value, value, value)

        /**
         * Builds a non-negative interval around [expected] using a symmetric [relativeErrorMargin]
         * (e.g., `expected = 200.0`, `relativeErrorMargin = 0.20` -> `[160.0, 200.0, 240.0]`).
         */
        fun fromNonNegativeMargin(expected: Double, relativeErrorMargin: Double): UncertaintyInterval {
            require(expected.isFinite() && expected >= 0.0) { "expected must be finite and >= 0.0, got $expected" }
            require(relativeErrorMargin.isFinite() && relativeErrorMargin >= 0.0) {
                "relativeErrorMargin must be finite and >= 0.0, got $relativeErrorMargin"
            }
            return UncertaintyInterval(
                lower = max(0.0, expected * (1.0 - relativeErrorMargin)),
                expected = expected,
                upper = expected * (1.0 + relativeErrorMargin),
            )
        }
    }
}

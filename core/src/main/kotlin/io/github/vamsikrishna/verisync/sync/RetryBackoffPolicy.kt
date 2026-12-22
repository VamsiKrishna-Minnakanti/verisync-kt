package io.github.vamsikrishna.verisync.sync

import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

/**
 * Bounded exponential backoff policy with configurable jitter for transient offline sync retries.
 *
 * Prevents thundering-herd retry storms on flaky mobile networks while keeping a deterministic
 * cap (`maxDelayMs`) and optional `maxTransientAttempts` threshold before dead-lettering.
 */
public data class RetryBackoffPolicy(
    public val baseDelayMs: Long = 1_000L,
    public val maxDelayMs: Long = 60_000L,
    public val multiplier: Double = 2.0,
    public val jitterFraction: Double = 0.20,
    public val maxTransientAttempts: Int = Int.MAX_VALUE,
) {
    init {
        require(baseDelayMs >= 0L) { "baseDelayMs must be >= 0" }
        require(maxDelayMs >= baseDelayMs) { "maxDelayMs must be >= baseDelayMs" }
        require(multiplier.isFinite() && multiplier >= 1.0) { "multiplier must be >= 1.0" }
        require(jitterFraction.isFinite() && jitterFraction in 0.0..1.0) {
            "jitterFraction must be within [0.0, 1.0]"
        }
        require(maxTransientAttempts >= 1) { "maxTransientAttempts must be >= 1" }
    }

    /**
     * Computes retry delay in milliseconds for 1-based [attemptNumber] (`1` = first failure).
     */
    public fun computeDelayMs(attemptNumber: Int, random: Random = Random.Default): Long {
        require(attemptNumber >= 1) { "attemptNumber must be >= 1" }
        if (baseDelayMs == 0L) return 0L
        val exponent = min(attemptNumber - 1, 30)
        val raw = baseDelayMs.toDouble() * multiplier.pow(exponent.toDouble())
        val capped = min(raw, maxDelayMs.toDouble())
        if (jitterFraction == 0.0) return capped.toLong()
        val jitterSpan = capped * jitterFraction
        val offset = (random.nextDouble() * 2.0 - 1.0) * jitterSpan
        return (capped + offset).toLong().coerceIn(0L, maxDelayMs)
    }

    public companion object {
        /** Immediate retry with zero delay (ideal for deterministic unit tests and benchmarks). */
        public val IMMEDIATE: RetryBackoffPolicy = RetryBackoffPolicy(
            baseDelayMs = 0L,
            maxDelayMs = 0L,
            multiplier = 1.0,
            jitterFraction = 0.0,
        )

        /** Production mobile default: 1s base, 2x multiplier, ±20% jitter, capped at 60s. */
        public val MOBILE_DEFAULT: RetryBackoffPolicy = RetryBackoffPolicy()
    }
}

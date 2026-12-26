package io.github.vamsikrishna.verisync.agent

import kotlinx.serialization.Serializable

/**
 * Deterministic on-device sensitive data categories scrubbed before outbound LLM or tool calls.
 */
@Serializable
public enum class PiiCategory {
    SSN,
    PAYMENT_CARD,
    DATE_OF_BIRTH,
    RX_NUMBER,
    MEMBER_ID,
    EMAIL,
    PHONE_NUMBER,
}

/**
 * Location and placeholder token for a single redacted match in an outbound string.
 */
@Serializable
public data class RedactionSpan(
    public val category: PiiCategory,
    public val token: String,
    public val startIndex: Int,
    public val endIndex: Int,
)

/**
 * Result of scrubbing an outbound prompt, OCR transcript, or tool payload on device.
 */
@Serializable
public data class RedactionResult(
    public val sanitizedText: String,
    public val spans: List<RedactionSpan>,
) {
    public val hasRedactions: Boolean
        get() = spans.isNotEmpty()
}

/**
 * Ephemeral, in-memory reversible token vault kept strictly on device.
 *
 * Call [clear] as soon as the UI finishes rendering or the request scope ends so
 * raw PII/PHI never lingers in heap memory longer than necessary.
 */
public class RedactionVault {
    private val valueToToken = LinkedHashMap<Pair<PiiCategory, String>, String>()
    private val tokenToValue = LinkedHashMap<String, String>()
    private val counters = LinkedHashMap<PiiCategory, Int>()

    /** Returns an existing placeholder token for [rawValue] or allocates a new deterministic one. */
    public fun tokenFor(category: PiiCategory, rawValue: String): String {
        val key = category to rawValue
        valueToToken[key]?.let { return it }
        val nextIndex = (counters[category] ?: 0) + 1
        counters[category] = nextIndex
        val token = "<PII_${category.name}_$nextIndex>"
        valueToToken[key] = token
        tokenToValue[token] = rawValue
        return token
    }

    /** Rehydrates placeholder tokens in a local UI string without ever transmitting raw PII. */
    public fun rehydrate(text: String): String {
        if (tokenToValue.isEmpty() || !text.contains("<PII_")) return text
        var result = text
        for ((token, original) in tokenToValue) {
            result = result.replace(token, original)
        }
        return result
    }

    /** Number of distinct sensitive values currently held in this vault. */
    public fun size(): Int = tokenToValue.size

    /** Wipes all stored mappings from memory. */
    public fun clear() {
        valueToToken.clear()
        tokenToValue.clear()
        counters.clear()
    }
}

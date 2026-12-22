package io.github.vamsikrishna.verisync.provenance

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest

/**
 * Event classification recorded in [EpistemicAuditChain].
 */
@Serializable
public enum class AuditEventType {
    AI_INGESTED,
    AXIS_TRANSITION,
    EXPORT_EVALUATED,
}

/**
 * Single immutable, SHA-256 hash-chained epistemic provenance audit record.
 *
 * Enables `O(N)` offline tamper verification for regulated healthcare and financial workflows
 * without requiring external cryptographic dependencies.
 */
@Serializable
public data class AuditEntry(
    public val sequence: Long,
    public val timestampEpochMs: Long,
    public val recordId: String,
    public val eventType: AuditEventType,
    public val axis: ProvenanceAxis?,
    public val previousState: VerificationState?,
    public val newState: VerificationState?,
    public val exportDecision: ExportDecision?,
    public val interval: UncertaintyInterval?,
    public val prevHash: String,
    public val entryHash: String,
)

/**
 * Result of verifying an [EpistemicAuditChain] offline.
 */
@Serializable
public sealed interface AuditVerificationResult {
    @Serializable
    public data class Valid(public val verifiedEntries: Int, public val headHash: String) : AuditVerificationResult

    @Serializable
    public data class Tampered(
        public val failedAtSequence: Long,
        public val reason: String,
    ) : AuditVerificationResult
}

/**
 * Append-only SHA-256 causal audit chain tracking every epistemic state transition
 * (`AiEstimated -> UserAdjusted -> ReferenceVerified -> ExportEvaluated`) for a session or record.
 */
public class EpistemicAuditChain(
    initialEntries: List<AuditEntry> = emptyList(),
) {
    private val entriesList: MutableList<AuditEntry> = initialEntries.toMutableList()

    /** Immutable snapshot of all recorded audit entries in causal order. */
    public val entries: List<AuditEntry>
        get() = entriesList.toList()

    /** Current SHA-256 head hash (`GENESIS_HASH` when empty). */
    public val headHash: String
        get() = entriesList.lastOrNull()?.entryHash ?: GENESIS_HASH

    /** Appends an AI ingestion or axis transition event and returns the signed [AuditEntry]. */
    @Synchronized
    public fun appendTransition(
        recordId: String,
        axis: ProvenanceAxis,
        previousState: VerificationState?,
        newState: VerificationState,
        timestampEpochMs: Long,
        interval: UncertaintyInterval? = null,
    ): AuditEntry = appendInternal(
        recordId = recordId,
        eventType = if (previousState == null) AuditEventType.AI_INGESTED else AuditEventType.AXIS_TRANSITION,
        axis = axis,
        previousState = previousState,
        newState = newState,
        exportDecision = null,
        interval = interval,
        timestampEpochMs = timestampEpochMs,
    )

    /** Appends an [ExportSafetyGate] evaluation decision to the hash chain. */
    @Synchronized
    public fun appendExportEvaluation(
        recordId: String,
        decision: ExportDecision,
        interval: UncertaintyInterval,
        timestampEpochMs: Long,
    ): AuditEntry = appendInternal(
        recordId = recordId,
        eventType = AuditEventType.EXPORT_EVALUATED,
        axis = null,
        previousState = null,
        newState = null,
        exportDecision = decision,
        interval = interval,
        timestampEpochMs = timestampEpochMs,
    )

    /**
     * Performs deterministic `O(N)` offline integrity verification across every entry's
     * sequence number, back-pointer (`prevHash`), and recomputed SHA-256 digest.
     */
    @Synchronized
    public fun verifyIntegrity(): AuditVerificationResult = verifyEntries(entriesList)

    private fun appendInternal(
        recordId: String,
        eventType: AuditEventType,
        axis: ProvenanceAxis?,
        previousState: VerificationState?,
        newState: VerificationState?,
        exportDecision: ExportDecision?,
        interval: UncertaintyInterval?,
        timestampEpochMs: Long,
    ): AuditEntry {
        require(recordId.isNotBlank()) { "recordId must not be blank" }
        require(timestampEpochMs >= 0L) { "timestampEpochMs must be >= 0" }
        val seq = entriesList.size.toLong() + 1L
        val prev = headHash
        val hash = computeEntryHash(
            sequence = seq,
            timestampEpochMs = timestampEpochMs,
            recordId = recordId,
            eventType = eventType,
            axis = axis,
            previousState = previousState,
            newState = newState,
            exportDecision = exportDecision,
            interval = interval,
            prevHash = prev,
        )
        val entry = AuditEntry(
            sequence = seq,
            timestampEpochMs = timestampEpochMs,
            recordId = recordId,
            eventType = eventType,
            axis = axis,
            previousState = previousState,
            newState = newState,
            exportDecision = exportDecision,
            interval = interval,
            prevHash = prev,
            entryHash = hash,
        )
        entriesList += entry
        return entry
    }

    public companion object {
        public const val GENESIS_HASH: String =
            "0000000000000000000000000000000000000000000000000000000000000000"

        private val canonicalJson: Json = Json {
            encodeDefaults = true
            explicitNulls = true
        }

        /** Verifies any serialized list of [AuditEntry] records offline in `O(N)` time. */
        public fun verifyEntries(entries: List<AuditEntry>): AuditVerificationResult {
            var expectedPrev = GENESIS_HASH
            for ((idx, entry) in entries.withIndex()) {
                val expectedSeq = idx.toLong() + 1L
                if (entry.sequence != expectedSeq) {
                    return AuditVerificationResult.Tampered(
                        failedAtSequence = entry.sequence,
                        reason = "Sequence mismatch: expected $expectedSeq, found ${entry.sequence}",
                    )
                }
                if (entry.prevHash != expectedPrev) {
                    return AuditVerificationResult.Tampered(
                        failedAtSequence = entry.sequence,
                        reason = "Broken hash chain link at sequence ${entry.sequence}",
                    )
                }
                val recomputed = computeEntryHash(
                    sequence = entry.sequence,
                    timestampEpochMs = entry.timestampEpochMs,
                    recordId = entry.recordId,
                    eventType = entry.eventType,
                    axis = entry.axis,
                    previousState = entry.previousState,
                    newState = entry.newState,
                    exportDecision = entry.exportDecision,
                    interval = entry.interval,
                    prevHash = entry.prevHash,
                )
                if (recomputed != entry.entryHash) {
                    return AuditVerificationResult.Tampered(
                        failedAtSequence = entry.sequence,
                        reason = "SHA-256 digest mismatch at sequence ${entry.sequence}",
                    )
                }
                expectedPrev = entry.entryHash
            }
            return AuditVerificationResult.Valid(verifiedEntries = entries.size, headHash = expectedPrev)
        }

        private fun computeEntryHash(
            sequence: Long,
            timestampEpochMs: Long,
            recordId: String,
            eventType: AuditEventType,
            axis: ProvenanceAxis?,
            previousState: VerificationState?,
            newState: VerificationState?,
            exportDecision: ExportDecision?,
            interval: UncertaintyInterval?,
            prevHash: String,
        ): String {
            val payload = buildString {
                append(sequence).append('|')
                append(timestampEpochMs).append('|')
                append(recordId).append('|')
                append(eventType.name).append('|')
                append(axis?.name ?: "null").append('|')
                append(previousState?.let { canonicalJson.encodeToString(VerificationState.serializer(), it) } ?: "null").append('|')
                append(newState?.let { canonicalJson.encodeToString(VerificationState.serializer(), it) } ?: "null").append('|')
                append(exportDecision?.let { canonicalJson.encodeToString(ExportDecision.serializer(), it) } ?: "null").append('|')
                append(interval?.let { canonicalJson.encodeToString(UncertaintyInterval.serializer(), it) } ?: "null").append('|')
                append(prevHash)
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}

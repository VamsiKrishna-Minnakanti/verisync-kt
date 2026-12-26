package io.github.vamsikrishna.verisync.agent

import io.github.vamsikrishna.verisync.sync.OwnerScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.security.MessageDigest

/**
 * Deterministic SHA-256 state-quote hasher for binding an AI agent action proposal
 * to the exact cart, payment, or clinical snapshot displayed to the user.
 */
public object StateQuoteHasher {
    public fun computeQuoteHash(canonicalFields: Map<String, String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val sortedKeys = canonicalFields.keys.sorted()
        for (key in sortedKeys) {
            val value = canonicalFields.getValue(key)
            val line = "$key=${value.length}:$value\n"
            digest.update(line.toByteArray(Charsets.UTF_8))
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

/**
 * State-mutating action proposed by a mobile AI agent (e.g., applying a coupon,
 * submitting a cart checkout, booking a clinic slot, or initiating a refund).
 */
@Serializable
public data class AgentActionProposal(
    public val actionId: String,
    public val toolName: String,
    public val owner: OwnerScope.Authenticated,
    public val stateQuoteHash: String,
    public val payloadJson: String,
    public val createdAtEpochMs: Long,
    public val expiresAtEpochMs: Long,
) {
    init {
        require(actionId.isNotBlank()) { "actionId must not be blank" }
        require(toolName.isNotBlank()) { "toolName must not be blank" }
        require(stateQuoteHash.isNotBlank()) { "stateQuoteHash must not be blank" }
        require(expiresAtEpochMs >= createdAtEpochMs) { "expiresAtEpochMs must be >= createdAtEpochMs" }
    }
}

/**
 * Explicit human confirmation receipt bound to a specific [actionId], [owner],
 * [approvedQuoteHash], and active [sessionEpoch].
 */
@Serializable
public data class ConfirmedActionReceipt(
    public val actionId: String,
    public val owner: OwnerScope.Authenticated,
    public val approvedQuoteHash: String,
    public val sessionEpoch: Long,
    public val confirmedAtEpochMs: Long,
)

@Serializable
public enum class ActionRejectionReason {
    MISSING_CONFIRMATION,
    OWNER_MISMATCH,
    SESSION_EPOCH_MISMATCH,
    STALE_STATE_QUOTE,
    RECEIPT_EXPIRED,
}

public sealed interface ActionExecutionDecision {
    /** Action passed all checks and is reserved for execution under [idempotencyKey]. */
    public data class Approved(
        public val actionId: String,
        public val idempotencyKey: String,
    ) : ActionExecutionDecision

    /** Action was already executed earlier; return [cachedOutcomeJson] instead of re-executing. */
    public data class AlreadyExecuted(
        public val actionId: String,
        public val cachedOutcomeJson: String,
    ) : ActionExecutionDecision

    /** Action was blocked before touching any mutating endpoint. */
    public data class Rejected(
        public val actionId: String,
        public val reason: ActionRejectionReason,
    ) : ActionExecutionDecision
}

/**
 * Client-side transactional execution fence for state-mutating mobile AI agent tools.
 *
 * Prevents four mobile agent failure modes:
 * 1. Unconfirmed side effects (agent invokes a mutating tool without a human receipt).
 * 2. Stale-quote execution (cart total, promo eligibility, or slot changed after user tapped Confirm).
 * 3. Duplicate execution on network drop / LLM retry (enforces idempotent replay via [executedLedger]).
 * 4. Cross-account tool execution after a shared-device account switch (enforces monotonic [sessionEpoch]).
 */
public class AgentActionFence(
    initialOwner: OwnerScope = OwnerScope.Guest,
    private val clockEpochMs: () -> Long = { System.currentTimeMillis() },
) {
    private val mutex = Mutex()
    private var activeOwner: OwnerScope = initialOwner
    private var sessionEpoch: Long = 0L

    // Keyed by (owner.partitionKey, actionId) -> cached JSON outcome once completed.
    private val executedLedger = LinkedHashMap<Pair<String, String>, String>()
    // Tracks in-flight reserved actionIds per owner to prevent concurrent duplicate launches.
    private val inFlight = HashSet<Pair<String, String>>()

    /** Switches the active account and bumps [sessionEpoch], invalidating pending receipts from prior sessions. */
    public suspend fun switchOwner(owner: OwnerScope): Long = mutex.withLock {
        activeOwner = owner
        sessionEpoch += 1L
        sessionEpoch
    }

    /** Returns the current monotonic session epoch for binding new human confirmation receipts. */
    public suspend fun currentSessionEpoch(): Long = mutex.withLock { sessionEpoch }

    /**
     * Evaluates whether [proposal] may execute against [currentStateQuoteHash] given [receipt].
     */
    public suspend fun evaluateAndReserve(
        proposal: AgentActionProposal,
        receipt: ConfirmedActionReceipt?,
        currentStateQuoteHash: String,
    ): ActionExecutionDecision = mutex.withLock {
        // 1. Active owner isolation MUST happen before reading cached outcomes so a stale
        // caller for User A can never surface User A's cached result while User B is active.
        if (activeOwner != proposal.owner) {
            return@withLock ActionExecutionDecision.Rejected(proposal.actionId, ActionRejectionReason.OWNER_MISMATCH)
        }

        val ledgerKey = proposal.owner.partitionKey to proposal.actionId

        // 2. Check active owner's idempotency ledger — even if the quote changed after execution,
        // a retried tool call for the same active owner replays the cached outcome cleanly.
        executedLedger[ledgerKey]?.let { cached ->
            return@withLock ActionExecutionDecision.AlreadyExecuted(proposal.actionId, cached)
        }

        // 3. Receipt presence, binding, and monotonic session epoch isolation.
        if (receipt == null) {
            return@withLock ActionExecutionDecision.Rejected(
                proposal.actionId,
                ActionRejectionReason.MISSING_CONFIRMATION,
            )
        }
        if (receipt.owner != proposal.owner || receipt.actionId != proposal.actionId) {
            return@withLock ActionExecutionDecision.Rejected(proposal.actionId, ActionRejectionReason.OWNER_MISMATCH)
        }
        if (receipt.sessionEpoch != sessionEpoch) {
            return@withLock ActionExecutionDecision.Rejected(
                proposal.actionId,
                ActionRejectionReason.SESSION_EPOCH_MISMATCH,
            )
        }

        // 3. Expiration check.
        val now = clockEpochMs()
        if (now > proposal.expiresAtEpochMs) {
            return@withLock ActionExecutionDecision.Rejected(proposal.actionId, ActionRejectionReason.RECEIPT_EXPIRED)
        }

        // 4. Cryptographic quote-hash binding: state shown at proposal & confirmation must match live state.
        if (proposal.stateQuoteHash != currentStateQuoteHash || receipt.approvedQuoteHash != currentStateQuoteHash) {
            return@withLock ActionExecutionDecision.Rejected(
                proposal.actionId,
                ActionRejectionReason.STALE_STATE_QUOTE,
            )
        }

        // 5. Prevent concurrent duplicate in-flight launches for the same actionId.
        if (!inFlight.add(ledgerKey)) {
            return@withLock ActionExecutionDecision.AlreadyExecuted(
                proposal.actionId,
                """{"status":"IN_FLIGHT"}""",
            )
        }

        val idempotencyKey = "${proposal.owner.partitionKey}:${proposal.actionId}:${proposal.stateQuoteHash.take(12)}"
        ActionExecutionDecision.Approved(proposal.actionId, idempotencyKey)
    }

    /** Records the durable outcome of an approved action so future LLM or network retries are idempotent. */
    public suspend fun recordCompletedOutcome(
        owner: OwnerScope.Authenticated,
        actionId: String,
        outcomeJson: String,
    ): Unit = mutex.withLock {
        val ledgerKey = owner.partitionKey to actionId
        inFlight.remove(ledgerKey)
        executedLedger[ledgerKey] = outcomeJson
    }

    /** Releases an in-flight reservation when a transient failure occurred before server commit. */
    public suspend fun releaseInFlightOnTransientError(
        owner: OwnerScope.Authenticated,
        actionId: String,
    ): Unit = mutex.withLock {
        inFlight.remove(owner.partitionKey to actionId)
    }
}

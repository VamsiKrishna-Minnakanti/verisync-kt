package io.github.vamsikrishna.verisync.benchmarks

import io.github.vamsikrishna.verisync.sync.OwnerScope

/**
 * Intentionally conventional "naive" mobile client baseline used as the control group
 * in [BenchmarkRunnerKt]:
 * - Dequeues pending mutations by record ID without revision matching (vulnerable to stale ACKs).
 * - Overwrites local state wholesale on background remote refresh (vulnerable to rollbacks & resurrections).
 * - Lacks session-epoch fencing on account switch (vulnerable to cross-account PHI leakage).
 * - Uses a single boolean `verified` flag that clears on portion confirmation (vulnerable to AI laundering).
 */
class NaiveClientBaseline {
    var activeOwner: OwnerScope = OwnerScope.Guest
        private set

    val records: MutableMap<String, String> = LinkedHashMap()
    val pending: MutableMap<String, String?> = LinkedHashMap()

    fun switchOwner(owner: OwnerScope) {
        activeOwner = owner
        records.clear()
        pending.clear()
    }

    fun upsert(id: String, value: String) {
        records[id] = value
        pending[id] = value
    }

    fun delete(id: String) {
        records.remove(id)
        pending[id] = null
    }

    /** Naive ACK handler: removes pending entry by ID regardless of whether a newer edit occurred. */
    fun onPushAcknowledged(id: String) {
        pending.remove(id)
    }

    /** Naive remote refresh: replaces local map with remote snapshot without pending overlay or epoch check. */
    fun onRemoteSnapshotArrived(remote: Map<String, String>) {
        records.clear()
        records.putAll(remote)
    }
}

/**
 * Naive single-boolean verification record where confirming portion grams marks the entire
 * record as verified and allows direct clinical health-store export.
 */
data class NaiveAiMealRecord(
    val id: String,
    val estimatedKcal: Double,
    val verified: Boolean = false,
) {
    fun confirmPortionGrams(): NaiveAiMealRecord = copy(verified = true)
    fun allowClinicalExport(): Boolean = verified
}

package io.github.vamsikrishna.verisync.telemetry

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlin.math.abs

/**
 * Zero-PII, aggregate reliability and AI-safety telemetry snapshot.
 *
 * Captures strictly non-identifying counters so production apps can quantify:
 * - How many unverified AI estimates were quarantined before clinical health-store export.
 * - Mean absolute calorie/metric correction delta caught by explicit user confirmation.
 * - Offline sync fencing reliability (stale ACKs fenced, cross-account responses dropped).
 */
@Serializable
data class TelemetrySnapshot(
    val clinicalExportsAllowed: Long = 0L,
    val clinicalExportsQuarantined: Long = 0L,
    val aiCorrectionEvents: Long = 0L,
    val cumulativeAbsoluteCorrectionDelta: Double = 0.0,
    val offlineMutationsQueued: Long = 0L,
    val offlineMutationsSynced: Long = 0L,
    val staleAcksFenced: Long = 0L,
    val crossAccountResponsesDiscarded: Long = 0L,
    val authExpiredPreservedEvents: Long = 0L,
) {
    /** Average magnitude of error corrected per user confirmation event (0.0 if none). */
    val meanAbsoluteCorrectionDelta: Double
        get() = if (aiCorrectionEvents == 0L) 0.0 else cumulativeAbsoluteCorrectionDelta / aiCorrectionEvents.toDouble()

    /** Percentage of clinical export evaluations quarantined due to unresolved AI uncertainty. */
    val quarantineRatePct: Double
        get() {
            val total = clinicalExportsAllowed + clinicalExportsQuarantined
            return if (total == 0L) 0.0 else (clinicalExportsQuarantined * 100.0) / total.toDouble()
        }
}

/**
 * Thread-safe aggregate telemetry recorder backed by [StateFlow].
 */
class VeriSyncTelemetry {
    private val mutex = Mutex()
    private val _snapshot = MutableStateFlow(TelemetrySnapshot())
    val snapshot: StateFlow<TelemetrySnapshot> = _snapshot.asStateFlow()

    suspend fun recordClinicalExportAllowed() = update {
        it.copy(clinicalExportsAllowed = it.clinicalExportsAllowed + 1L)
    }

    suspend fun recordClinicalExportQuarantined() = update {
        it.copy(clinicalExportsQuarantined = it.clinicalExportsQuarantined + 1L)
    }

    /**
     * Records the magnitude of change (`|confirmedValue - aiEstimatedValue|`) when a user
     * corrects an AI-estimated quantity or modifier (e.g., kcal delta after editing grams/oil).
     */
    suspend fun recordAiCorrection(aiEstimatedValue: Double, confirmedValue: Double) {
        require(aiEstimatedValue.isFinite() && confirmedValue.isFinite()) {
            "Telemetry values must be finite"
        }
        val delta = abs(confirmedValue - aiEstimatedValue)
        update {
            it.copy(
                aiCorrectionEvents = it.aiCorrectionEvents + 1L,
                cumulativeAbsoluteCorrectionDelta = it.cumulativeAbsoluteCorrectionDelta + delta,
            )
        }
    }

    suspend fun recordOfflineMutationQueued() = update {
        it.copy(offlineMutationsQueued = it.offlineMutationsQueued + 1L)
    }

    suspend fun recordOfflineMutationSynced() = update {
        it.copy(offlineMutationsSynced = it.offlineMutationsSynced + 1L)
    }

    suspend fun recordStaleAckFenced() = update {
        it.copy(staleAcksFenced = it.staleAcksFenced + 1L)
    }

    suspend fun recordCrossAccountResponseDiscarded() = update {
        it.copy(crossAccountResponsesDiscarded = it.crossAccountResponsesDiscarded + 1L)
    }

    suspend fun recordAuthExpiredPreserved() = update {
        it.copy(authExpiredPreservedEvents = it.authExpiredPreservedEvents + 1L)
    }

    private suspend inline fun update(transform: (TelemetrySnapshot) -> TelemetrySnapshot) {
        mutex.withLock {
            _snapshot.value = transform(_snapshot.value)
        }
    }
}

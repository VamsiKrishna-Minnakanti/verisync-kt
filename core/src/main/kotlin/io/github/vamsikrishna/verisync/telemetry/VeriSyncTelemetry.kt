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
 */
@Serializable
public data class TelemetrySnapshot(
    public val clinicalExportsAllowed: Long = 0L,
    public val clinicalExportsQuarantined: Long = 0L,
    public val aiCorrectionEvents: Long = 0L,
    public val cumulativeAbsoluteCorrectionDelta: Double = 0.0,
    public val offlineMutationsQueued: Long = 0L,
    public val offlineMutationsSynced: Long = 0L,
    public val staleAcksFenced: Long = 0L,
    public val crossAccountResponsesDiscarded: Long = 0L,
    public val authExpiredPreservedEvents: Long = 0L,
    public val deadLetterMutationsQuarantined: Long = 0L,
    public val auditChainEntriesAppended: Long = 0L,
) {
    /** Average magnitude of error corrected per user confirmation event (0.0 if none). */
    public val meanAbsoluteCorrectionDelta: Double
        get() = if (aiCorrectionEvents == 0L) 0.0 else cumulativeAbsoluteCorrectionDelta / aiCorrectionEvents.toDouble()

    /** Percentage of clinical export evaluations quarantined due to unresolved AI uncertainty. */
    public val quarantineRatePct: Double
        get() {
            val total = clinicalExportsAllowed + clinicalExportsQuarantined
            return if (total == 0L) 0.0 else (clinicalExportsQuarantined * 100.0) / total.toDouble()
        }
}

/**
 * Thread-safe aggregate telemetry recorder backed by [StateFlow].
 */
public class VeriSyncTelemetry {
    private val mutex = Mutex()
    private val _snapshot = MutableStateFlow(TelemetrySnapshot())
    public val snapshot: StateFlow<TelemetrySnapshot> = _snapshot.asStateFlow()

    public suspend fun recordClinicalExportAllowed(): Unit = update {
        it.copy(clinicalExportsAllowed = it.clinicalExportsAllowed + 1L)
    }

    public suspend fun recordClinicalExportQuarantined(): Unit = update {
        it.copy(clinicalExportsQuarantined = it.clinicalExportsQuarantined + 1L)
    }

    public suspend fun recordAiCorrection(aiEstimatedValue: Double, confirmedValue: Double) {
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

    public suspend fun recordOfflineMutationQueued(): Unit = update {
        it.copy(offlineMutationsQueued = it.offlineMutationsQueued + 1L)
    }

    public suspend fun recordOfflineMutationSynced(): Unit = update {
        it.copy(offlineMutationsSynced = it.offlineMutationsSynced + 1L)
    }

    public suspend fun recordStaleAckFenced(): Unit = update {
        it.copy(staleAcksFenced = it.staleAcksFenced + 1L)
    }

    public suspend fun recordCrossAccountResponseDiscarded(): Unit = update {
        it.copy(crossAccountResponsesDiscarded = it.crossAccountResponsesDiscarded + 1L)
    }

    public suspend fun recordAuthExpiredPreserved(): Unit = update {
        it.copy(authExpiredPreservedEvents = it.authExpiredPreservedEvents + 1L)
    }

    public suspend fun recordDeadLetterQuarantined(): Unit = update {
        it.copy(deadLetterMutationsQuarantined = it.deadLetterMutationsQuarantined + 1L)
    }

    public suspend fun recordAuditEntryAppended(): Unit = update {
        it.copy(auditChainEntriesAppended = it.auditChainEntriesAppended + 1L)
    }

    private suspend inline fun update(transform: (TelemetrySnapshot) -> TelemetrySnapshot) {
        mutex.withLock {
            _snapshot.value = transform(_snapshot.value)
        }
    }
}

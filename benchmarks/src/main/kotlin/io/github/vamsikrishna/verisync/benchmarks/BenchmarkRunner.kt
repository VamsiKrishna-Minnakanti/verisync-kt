package io.github.vamsikrishna.verisync.benchmarks

import io.github.vamsikrishna.verisync.provenance.EpistemicRecord
import io.github.vamsikrishna.verisync.provenance.ExportDecision
import io.github.vamsikrishna.verisync.provenance.ExportPolicy
import io.github.vamsikrishna.verisync.provenance.ExportSafetyGate
import io.github.vamsikrishna.verisync.provenance.ProvenanceAxis
import io.github.vamsikrishna.verisync.provenance.UncertaintyInterval
import io.github.vamsikrishna.verisync.provenance.VerificationState
import io.github.vamsikrishna.verisync.sync.AtomicFilePartitionStore
import io.github.vamsikrishna.verisync.sync.FetchResult
import io.github.vamsikrishna.verisync.sync.InMemoryPartitionStore
import io.github.vamsikrishna.verisync.sync.OutboxMutation
import io.github.vamsikrishna.verisync.sync.OwnerScope
import io.github.vamsikrishna.verisync.sync.PushResult
import io.github.vamsikrishna.verisync.sync.SyncTransport
import io.github.vamsikrishna.verisync.sync.VeriSyncEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.random.Random

@Serializable
data class ScenarioResult(
    val name: String,
    val cycles: Int,
    val baselineFailures: Int,
    val verisyncFailures: Int,
    val baselineFailureRatePct: Double,
    val verisyncFailureRatePct: Double,
)

@Serializable
data class LatencyStats(
    val operation: String,
    val samples: Int,
    val p50Micros: Double,
    val p99Micros: Double,
)

@Serializable
data class BenchmarkReport(
    val generatedAtUtc: String,
    val seed: Long,
    val javaVersion: String,
    val osName: String,
    val osArch: String,
    val totalChaosCycles: Int,
    val scenarios: List<ScenarioResult>,
    val latencies: List<LatencyStats>,
)

private fun percentileMicros(sortedNanos: LongArray, p: Double): Double {
    val idx = (ceil(p * sortedNanos.size).toInt() - 1).coerceIn(0, sortedNanos.lastIndex)
    return sortedNanos[idx] / 1_000.0
}

private fun round2(v: Double): Double = kotlin.math.round(v * 100.0) / 100.0

fun main() = runBlocking {
    val seed = 20261221L
    val rng = Random(seed)
    val userA = OwnerScope.Authenticated("user-a")
    val userB = OwnerScope.Authenticated("user-b")

    val scenarios = mutableListOf<ScenarioResult>()

    // -------------------------------------------------------------------------
    // Scenario 1: Stale-ACK Race (2,500 cycles)
    // R1 starts flushing; user edits R2 mid-flight; R1 ACK returns.
    // Failure = R2 silently dropped from pending outbox before reaching server.
    // -------------------------------------------------------------------------
    run {
        val cycles = 2_500
        var baselineDrops = 0
        var verisyncDrops = 0

        for (i in 0 until cycles) {
            val id = "meal-$i"
            // Naive baseline
            val naive = NaiveClientBaseline()
            naive.switchOwner(userA)
            naive.upsert(id, "v1")
            // R1 in flight -> user writes v2 -> R1 ACK returns
            naive.upsert(id, "v2")
            naive.onPushAcknowledged(id)
            if (!naive.pending.containsKey(id)) baselineDrops++

            // VeriSync
            val r1Started = CompletableDeferred<Unit>()
            val allowR1 = CompletableDeferred<Unit>()
            val revCounter = AtomicInteger(0)
            val engine = VeriSyncEngine(
                store = InMemoryPartitionStore<String>(),
                transport = object : SyncTransport<String> {
                    override suspend fun pushMutation(
                        owner: OwnerScope.Authenticated,
                        mutation: OutboxMutation<String>,
                    ): PushResult {
                        if (mutation.revision == "r-1") {
                            r1Started.complete(Unit)
                            allowR1.await()
                        }
                        return PushResult.Acknowledged(mutation.revision)
                    }

                    override suspend fun fetchRemoteSnapshot(owner: OwnerScope.Authenticated): FetchResult<String> =
                        FetchResult.Success(emptyMap())
                },
                clockEpochMs = { 1_700_000_000L + i },
                revisionGenerator = { "r-${revCounter.incrementAndGet()}" },
            )
            engine.switchOwner(userA)
            engine.upsert(id, "v1")
            val flushJob = async { engine.flushOutbox() }
            r1Started.await()
            engine.upsert(id, "v2")
            allowR1.complete(Unit)
            val after = flushJob.await()
            if (after.pendingOutbox[id]?.revision != "r-2" || after.records[id] != "v2") {
                verisyncDrops++
            }
        }

        scenarios += ScenarioResult(
            name = "Stale-ACK Mid-Flight Edit Loss",
            cycles = cycles,
            baselineFailures = baselineDrops,
            verisyncFailures = verisyncDrops,
            baselineFailureRatePct = round2(baselineDrops * 100.0 / cycles),
            verisyncFailureRatePct = round2(verisyncDrops * 100.0 / cycles),
        )
    }

    // -------------------------------------------------------------------------
    // Scenario 2: Stale Background Refresh Rollback & Tombstone Resurrection (2,500 cycles)
    // -------------------------------------------------------------------------
    run {
        val cycles = 2_500
        var baselineCorruptions = 0
        var verisyncCorruptions = 0

        for (i in 0 until cycles) {
            val isDelete = (i % 2 == 0)
            val id = "rec-$i"
            val staleServer = mapOf(id to "stale-server-v0")

            // Naive baseline
            val naive = NaiveClientBaseline()
            naive.switchOwner(userA)
            if (isDelete) naive.delete(id) else naive.upsert(id, "local-v1")
            naive.onRemoteSnapshotArrived(staleServer)
            val naiveBroken = if (isDelete) naive.records.containsKey(id) else naive.records[id] != "local-v1"
            if (naiveBroken) baselineCorruptions++

            // VeriSync
            val revCounter = AtomicInteger(0)
            val engine = VeriSyncEngine(
                store = InMemoryPartitionStore<String>(),
                transport = object : SyncTransport<String> {
                    override suspend fun pushMutation(
                        owner: OwnerScope.Authenticated,
                        mutation: OutboxMutation<String>,
                    ): PushResult = PushResult.TransientFailure("offline")

                    override suspend fun fetchRemoteSnapshot(owner: OwnerScope.Authenticated): FetchResult<String> =
                        FetchResult.Success(staleServer)
                },
                clockEpochMs = { 1_700_000_000L + i },
                revisionGenerator = { "r-${revCounter.incrementAndGet()}" },
            )
            engine.switchOwner(userA)
            if (isDelete) engine.delete(id) else engine.upsert(id, "local-v1")
            val merged = engine.refreshFromRemote()
            val verisyncBroken = if (isDelete) merged.records.containsKey(id) else merged.records[id] != "local-v1"
            if (verisyncBroken) verisyncCorruptions++
        }

        scenarios += ScenarioResult(
            name = "Background Refresh Rollback / Tombstone Resurrection",
            cycles = cycles,
            baselineFailures = baselineCorruptions,
            verisyncFailures = verisyncCorruptions,
            baselineFailureRatePct = round2(baselineCorruptions * 100.0 / cycles),
            verisyncFailureRatePct = round2(verisyncCorruptions * 100.0 / cycles),
        )
    }

    // -------------------------------------------------------------------------
    // Scenario 3: Mid-Flight Account Switch Cross-Account PHI Leak (2,000 cycles)
    // -------------------------------------------------------------------------
    run {
        val cycles = 2_000
        var baselineLeaks = 0
        var verisyncLeaks = 0

        for (i in 0 until cycles) {
            val secretId = "phi-userA-$i"
            val userARemote = mapOf(secretId to "Private Health Record A")

            // Naive baseline
            val naive = NaiveClientBaseline()
            naive.switchOwner(userA)
            naive.switchOwner(userB)
            naive.onRemoteSnapshotArrived(userARemote)
            if (naive.records.containsKey(secretId)) baselineLeaks++

            // VeriSync
            val fetchStarted = CompletableDeferred<Unit>()
            val allowFetch = CompletableDeferred<Unit>()
            val engine = VeriSyncEngine(
                store = InMemoryPartitionStore<String>(),
                transport = object : SyncTransport<String> {
                    override suspend fun pushMutation(
                        owner: OwnerScope.Authenticated,
                        mutation: OutboxMutation<String>,
                    ): PushResult = PushResult.Acknowledged(mutation.revision)

                    override suspend fun fetchRemoteSnapshot(owner: OwnerScope.Authenticated): FetchResult<String> {
                        if (owner == userA) {
                            fetchStarted.complete(Unit)
                            allowFetch.await()
                            return FetchResult.Success(userARemote)
                        }
                        return FetchResult.Success(emptyMap())
                    }
                },
                clockEpochMs = { 1_700_000_000L + i },
            )
            engine.switchOwner(userA)
            val staleJob = async { engine.refreshFromRemote() }
            fetchStarted.await()
            engine.switchOwner(userB)
            allowFetch.complete(Unit)
            staleJob.await()
            if (engine.state.value.records.containsKey(secretId)) verisyncLeaks++
        }

        scenarios += ScenarioResult(
            name = "Mid-Flight Account Switch Cross-Account Leak",
            cycles = cycles,
            baselineFailures = baselineLeaks,
            verisyncFailures = verisyncLeaks,
            baselineFailureRatePct = round2(baselineLeaks * 100.0 / cycles),
            verisyncFailureRatePct = round2(verisyncLeaks * 100.0 / cycles),
        )
    }

    // -------------------------------------------------------------------------
    // Scenario 4: AI Confirmation Conflation / Clinical Export Laundering (3,000 cycles)
    // -------------------------------------------------------------------------
    run {
        val cycles = 3_000
        var baselineLaundered = 0
        var verisyncLaundered = 0

        for (i in 0 until cycles) {
            val grams = 100.0 + rng.nextDouble(0.0, 250.0)
            val kcalPer100 = 120.0 + rng.nextDouble(0.0, 300.0)
            val densityMargin = 0.15 + rng.nextDouble(0.0, 0.20)

            // Naive baseline: confirming portion grams sets verified = true -> exports unverified LLM kcal!
            val naiveRecord = NaiveAiMealRecord("meal-$i", grams * kcalPer100 / 100.0).confirmPortionGrams()
            if (naiveRecord.allowClinicalExport()) baselineLaundered++

            // VeriSync: confirming QUANTITY preserves REFERENCE_DENSITY as AiEstimated -> quarantined!
            val epistemic = EpistemicRecord(
                id = "meal-$i",
                payload = grams * kcalPer100 / 100.0,
                axes = mapOf(
                    ProvenanceAxis.QUANTITY to VerificationState.AiEstimated("vision-v1", 0.80, 0.20),
                    ProvenanceAxis.REFERENCE_DENSITY to VerificationState.AiEstimated("llm-v1", 0.70, densityMargin),
                ),
            ).confirmAxisByUser(ProvenanceAxis.QUANTITY, 1_700_000_000L + i)

            val interval = UncertaintyInterval.exact(grams)
                .multiplyNonNegative(UncertaintyInterval.fromNonNegativeMargin(kcalPer100, densityMargin))
                .scale(1.0 / 100.0)

            val decision = ExportSafetyGate.evaluate(epistemic, interval, ExportPolicy.CLINICAL_HEALTH_STORE)
            if (decision !is ExportDecision.Quarantine) verisyncLaundered++
        }

        scenarios += ScenarioResult(
            name = "AI Confirmation Conflation (Unverified Clinical Export)",
            cycles = cycles,
            baselineFailures = baselineLaundered,
            verisyncFailures = verisyncLaundered,
            baselineFailureRatePct = round2(baselineLaundered * 100.0 / cycles),
            verisyncFailureRatePct = round2(verisyncLaundered * 100.0 / cycles),
        )
    }

    // -------------------------------------------------------------------------
    // Hot-Path Latency Micro-Benchmarks
    // -------------------------------------------------------------------------
    val latencies = mutableListOf<LatencyStats>()

    // 1. Epistemic confirmAxis + UncertaintyInterval + ExportSafetyGate (10,000 samples)
    run {
        val samples = 10_000
        val times = LongArray(samples)
        val baseRecord = EpistemicRecord(
            id = "bench-meal",
            payload = 420.0,
            axes = mapOf(
                ProvenanceAxis.QUANTITY to VerificationState.AiEstimated("vision-v1", 0.85, 0.20),
                ProvenanceAxis.REFERENCE_DENSITY to VerificationState.AiEstimated("llm-v1", 0.72, 0.22),
                ProvenanceAxis.LATENT_MODIFIER to VerificationState.AiEstimated("llm-v1", 0.65, 0.30),
            ),
        )
        // Warmup
        repeat(1_000) {
            val r = baseRecord.confirmAxisByUser(ProvenanceAxis.QUANTITY, 1_700_000_000L)
            val iv = UncertaintyInterval.exact(200.0)
                .multiplyNonNegative(UncertaintyInterval.fromNonNegativeMargin(210.0, 0.22))
                .scale(1.0 / 100.0)
            ExportSafetyGate.evaluate(r, iv, ExportPolicy.CLINICAL_HEALTH_STORE)
        }
        for (i in 0 until samples) {
            val start = System.nanoTime()
            val r = baseRecord.confirmAxisByUser(ProvenanceAxis.QUANTITY, 1_700_000_000L + i)
            val iv = UncertaintyInterval.exact(200.0)
                .multiplyNonNegative(UncertaintyInterval.fromNonNegativeMargin(210.0, 0.22))
                .scale(1.0 / 100.0)
            ExportSafetyGate.evaluate(r, iv, ExportPolicy.CLINICAL_HEALTH_STORE)
            times[i] = System.nanoTime() - start
        }
        times.sort()
        latencies += LatencyStats(
            operation = "Epistemic confirmAxis + Interval + ExportSafetyGate",
            samples = samples,
            p50Micros = round2(percentileMicros(times, 0.50)),
            p99Micros = round2(percentileMicros(times, 0.99)),
        )
    }

    // 2. VeriSyncEngine.upsert (InMemoryPartitionStore, 10,000 samples)
    run {
        val samples = 10_000
        val times = LongArray(samples)
        val engine = VeriSyncEngine(
            store = InMemoryPartitionStore<String>(),
            transport = object : SyncTransport<String> {
                override suspend fun pushMutation(owner: OwnerScope.Authenticated, mutation: OutboxMutation<String>) =
                    PushResult.Acknowledged(mutation.revision)
                override suspend fun fetchRemoteSnapshot(owner: OwnerScope.Authenticated) =
                    FetchResult.Success(emptyMap<String, String>())
            },
            clockEpochMs = { 1_700_000_000L },
        )
        engine.switchOwner(userA)
        repeat(500) { engine.upsert("warm-$it", "payload") }
        for (i in 0 until samples) {
            val key = "k-${i % 100}"
            val start = System.nanoTime()
            engine.upsert(key, "payload-$i")
            times[i] = System.nanoTime() - start
        }
        times.sort()
        latencies += LatencyStats(
            operation = "VeriSyncEngine.upsert (InMemoryPartitionStore)",
            samples = samples,
            p50Micros = round2(percentileMicros(times, 0.50)),
            p99Micros = round2(percentileMicros(times, 0.99)),
        )
    }

    // 3. VeriSyncEngine.upsert (AtomicFilePartitionStore disk commit, 500 samples)
    run {
        val samples = 500
        val times = LongArray(samples)
        val tempDir = Files.createTempDirectory("verisync-bench-disk")
        try {
            val engine = VeriSyncEngine(
                store = AtomicFilePartitionStore(tempDir, String.serializer()),
                transport = object : SyncTransport<String> {
                    override suspend fun pushMutation(owner: OwnerScope.Authenticated, mutation: OutboxMutation<String>) =
                        PushResult.Acknowledged(mutation.revision)
                    override suspend fun fetchRemoteSnapshot(owner: OwnerScope.Authenticated) =
                        FetchResult.Success(emptyMap<String, String>())
                },
                clockEpochMs = { 1_700_000_000L },
            )
            engine.switchOwner(userA)
            repeat(50) { engine.upsert("warm-$it", "payload") }
            for (i in 0 until samples) {
                val key = "k-${i % 25}"
                val start = System.nanoTime()
                engine.upsert(key, "payload-$i")
                times[i] = System.nanoTime() - start
            }
            times.sort()
            latencies += LatencyStats(
                operation = "VeriSyncEngine.upsert (AtomicFilePartitionStore durable disk)",
                samples = samples,
                p50Micros = round2(percentileMicros(times, 0.50)),
                p99Micros = round2(percentileMicros(times, 0.99)),
            )
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    val totalCycles = scenarios.sumOf { it.cycles }
    val report = BenchmarkReport(
        generatedAtUtc = Instant.now().toString(),
        seed = seed,
        javaVersion = System.getProperty("java.version") ?: "unknown",
        osName = System.getProperty("os.name") ?: "unknown",
        osArch = System.getProperty("os.arch") ?: "unknown",
        totalChaosCycles = totalCycles,
        scenarios = scenarios,
        latencies = latencies,
    )

    val resultsDir = Path.of("results")
    Files.createDirectories(resultsDir)

    val json = Json { prettyPrint = true }
    val jsonPath = resultsDir.resolve("chaos-benchmark-results.json")
    Files.writeString(jsonPath, json.encodeToString(report))

    val md = buildString {
        appendLine("# VeriSync Deterministic Chaos & Latency Benchmark Report")
        appendLine()
        appendLine("- **Generated (UTC):** `${report.generatedAtUtc}`")
        appendLine("- **Deterministic Seed:** `${report.seed}`")
        appendLine("- **Environment:** Java `${report.javaVersion}` on `${report.osName}` (`${report.osArch}`)")
        appendLine("- **Total Fault-Injection Cycles:** `${report.totalChaosCycles}`")
        appendLine()
        appendLine("## 1. Fault-Injection Safety Comparison (Naive Baseline vs. VeriSync)")
        appendLine()
        appendLine("| Scenario | Cycles | Naive Baseline Failures | VeriSync Failures |")
        appendLine("| :--- | ---: | ---: | ---: |")
        for (s in report.scenarios) {
            appendLine(
                String.format(
                    Locale.US,
                    "| %s | %,d | %,d (%.2f%%) | %,d (%.2f%%) |",
                    s.name,
                    s.cycles,
                    s.baselineFailures,
                    s.baselineFailureRatePct,
                    s.verisyncFailures,
                    s.verisyncFailureRatePct,
                ),
            )
        }
        appendLine()
        appendLine("## 2. Hot-Path Latency")
        appendLine()
        appendLine("| Operation | Samples | p50 (µs) | p99 (µs) |")
        appendLine("| :--- | ---: | ---: | ---: |")
        for (l in report.latencies) {
            appendLine(
                String.format(
                    Locale.US,
                    "| %s | %,d | %.2f µs | %.2f µs |",
                    l.operation,
                    l.samples,
                    l.p50Micros,
                    l.p99Micros,
                ),
            )
        }
    }

    val mdPath = resultsDir.resolve("chaos-benchmark-report.md")
    Files.writeString(mdPath, md)

    println(md)
    println("Wrote ${jsonPath.toAbsolutePath()} and ${mdPath.toAbsolutePath()}")
}

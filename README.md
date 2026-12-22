# VeriSync (`io.github.vamsikrishna.verisync`)

[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Release](https://img.shields.io/badge/Release-v0.1.0-06B6D4.svg)](https://github.com/VamsiKrishna-Minnakanti/verisync-kt/releases/tag/v0.1.0)

**Multi-Axis Epistemic Provenance & Revision-Fenced Offline Sync Engine for AI-Assisted Mobile Health and Regulated Systems**

VeriSync is a pure-Kotlin mobile platform SDK (`v0.1.0`) designed to eliminate two silent failure modes in AI-assisted mobile applications:

1. **Confirmation Conflation (Silent Hallucination Laundering):** When an LLM estimates multiple dimensions of a health or transaction record (e.g., portion mass, nutritional density per 100g, and latent modifiers such as cooking oil), confirming one dimension (portion weight) must **never** silently mark AI-estimated reference values as verified truth or allow unverified estimates into clinical/health stores (Android Health Connect / Apple HealthKit).
2. **Stale-State Rollbacks & Cross-Account Leakage:** Under flaky mobile connectivity, background refreshes, out-of-order network ACKs, mid-flight `401` token expiry, and shared-device account switches routinely clobber unacknowledged offline edits or leak records across user partitions.

---

## Modules

- **`:core` (`io.github.vamsikrishna.verisync:verisync-core:0.1.0`)** — Domain-agnostic Kotlin core (`kotlinx.coroutines`, `kotlinx.serialization`):
  - `provenance`: Orthogonal `ProvenanceAxis`, `VerificationState`, `UncertaintyInterval`, formal `EpistemicLattice`, `EpistemicRecord`, and deterministic `ExportSafetyGate`.
  - `sync`: `OwnerScope`, revision-fenced `OutboxMutation` with deletion tombstones, pluggable `PartitionStore` (`InMemoryPartitionStore` + crash-safe `AtomicFilePartitionStore`), `SyncTransport`, and `VeriSyncEngine`.
  - `telemetry`: Zero-PII `VeriSyncTelemetry` & `TelemetrySnapshot` measuring quarantined clinical exports, mean AI correction delta, and sync-fence events.
- **`:health-adapter` (`io.github.vamsikrishna.verisync:verisync-health-adapter:0.1.0`)** — Reference nutrition & Health Connect / HealthKit export adapter aligned with `/api/mobile/v1` (`MealRecord`, `MealPlateItem`, `MealEpistemicAdapter`).
- **`:benchmarks`** — Reproducible 10,000-cycle deterministic fault-injection chaos harness comparing VeriSync against a conventional naive baseline.

---

## Quickstart

### 1. Gradle Installation (`v0.1.0`)

**Via JitPack:**
```kotlin
repositories {
    mavenCentral()
    maven("https://jitpack.io")
}

dependencies {
    implementation("com.github.VamsiKrishna-Minnakanti.verisync-kt:verisync-core:v0.1.0")
    // Optional: nutrition & Health Connect adapter
    implementation("com.github.VamsiKrishna-Minnakanti.verisync-kt:verisync-health-adapter:v0.1.0")
}
```

**Or via Local Maven (`publishToMavenLocal`):**
```bash
./gradlew :core:publishToMavenLocal :health-adapter:publishToMavenLocal
```

```kotlin
dependencies {
    implementation("io.github.vamsikrishna.verisync:verisync-core:0.1.0")
    implementation("io.github.vamsikrishna.verisync:verisync-health-adapter:0.1.0")
}
```

### 2. Prevent Confirmation Conflation & Gate Clinical Exports

```kotlin
import io.github.vamsikrishna.verisync.provenance.*

val aiMeal = EpistemicRecord(
    id = "meal-42",
    payload = "Paneer Curry",
    axes = mapOf(
        ProvenanceAxis.QUANTITY to VerificationState.AiEstimated("vision-v1", confidence = 0.80, relativeErrorMargin = 0.20),
        ProvenanceAxis.REFERENCE_DENSITY to VerificationState.AiEstimated("llm-v1", confidence = 0.72, relativeErrorMargin = 0.22),
    ),
)

// User confirms portion grams ONLY — REFERENCE_DENSITY remains AiEstimated!
val portionConfirmed = aiMeal.confirmAxisByUser(ProvenanceAxis.QUANTITY, System.currentTimeMillis())

val kcalInterval = UncertaintyInterval.exact(200.0)
    .multiplyNonNegative(UncertaintyInterval.fromNonNegativeMargin(225.0, 0.22))
    .scale(1.0 / 100.0)

// Deterministically returns ExportDecision.Quarantine (blocks Health Connect write)
val decision = ExportSafetyGate.evaluate(
    record = portionConfirmed,
    aggregateInterval = kcalInterval,
    policy = ExportPolicy.CLINICAL_HEALTH_STORE,
)
```

### 3. Revision-Fenced Offline Sync & Owner Isolation

```kotlin
import io.github.vamsikrishna.verisync.sync.*
import kotlinx.serialization.builtins.serializer
import java.nio.file.Path

val engine = VeriSyncEngine(
    store = AtomicFilePartitionStore(Path.of("./verisync-partitions"), String.serializer()),
    transport = myApiTransport, // implements SyncTransport<T>
)

engine.switchOwner(OwnerScope.Authenticated("user-123"))
engine.upsert("meal-42", serializedMealJson) // Durably written + revision-fenced outbox queued
engine.flushOutbox()                         // Stale R1 ACK can never dequeue newer offline edit R2
engine.refreshFromRemote()                   // Pending edits & tombstones overlay stale server state
```

---

## Reproducible Benchmark Results

Run locally with `./gradlew :benchmarks:run` (`seed = 20261221`, Java `17.0.12`, `Mac OS X aarch64`). Full artifacts: [`benchmarks/results/chaos-benchmark-report.md`](benchmarks/results/chaos-benchmark-report.md) and [`benchmarks/results/chaos-benchmark-results.json`](benchmarks/results/chaos-benchmark-results.json).

### Fault-Injection Safety Comparison (10,000 Deterministic Cycles)

| Scenario | Cycles | Naive Baseline Failures | VeriSync Failures |
| :--- | ---: | ---: | ---: |
| Stale-ACK Mid-Flight Edit Loss | 2,500 | 2,500 (100.00%) | **0 (0.00%)** |
| Background Refresh Rollback / Tombstone Resurrection | 2,500 | 2,500 (100.00%) | **0 (0.00%)** |
| Mid-Flight Account Switch Cross-Account Leak | 2,000 | 2,000 (100.00%) | **0 (0.00%)** |
| AI Confirmation Conflation (Unverified Clinical Export) | 3,000 | 3,000 (100.00%) | **0 (0.00%)** |

### Hot-Path Latency

| Operation | Samples | p50 (µs) | p99 (µs) |
| :--- | ---: | ---: | ---: |
| Epistemic `confirmAxis` + `UncertaintyInterval` + `ExportSafetyGate` | 10,000 | 1.21 µs | 3.25 µs |
| `VeriSyncEngine.upsert` (`InMemoryPartitionStore`) | 10,000 | 25.92 µs | 94.04 µs |
| `VeriSyncEngine.upsert` (`AtomicFilePartitionStore` durable disk) | 500 | 272.75 µs | 907.88 µs |

## Quick Verification

```bash
./gradlew :core:test :health-adapter:test
./gradlew :benchmarks:run
```

# VeriSync (`io.github.vamsikrishna.verisync`)

[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Release](https://img.shields.io/badge/Release-v0.2.0-06B6D4.svg)](https://github.com/VamsiKrishna-Minnakanti/verisync-kt/releases/tag/v0.2.0)
[![Kotlin Explicit API](https://img.shields.io/badge/Kotlin-Explicit_API-7F52FF.svg)](docs/ARCHITECTURE.md)

**Multi-Axis Epistemic Provenance, SHA-256 Causal Audit Lineage, and Revision-Fenced SQLite WAL Offline Sync Engine for AI-Assisted Mobile Health and Regulated Systems**

VeriSync is a pure-Kotlin mobile platform SDK (`v0.2.0`, compiler-enforced `explicitApi()`) designed to eliminate two silent failure modes in AI-assisted mobile applications:

1. **Confirmation Conflation (Silent Hallucination Laundering):** When an LLM estimates multiple dimensions of a health or transaction record (portion mass, nutritional density per 100g, and hidden modifiers such as cooking oil), confirming one dimension must **never** silently mark AI-estimated reference values as verified truth or allow unverified estimates into clinical/health stores (Android Health Connect / Apple HealthKit).
2. **Distributed Offline Sync & Isolation Failures:** Under flaky mobile connectivity, out-of-order network ACKs, stale background refreshes, mid-flight `401` token expiry, poison-pill `4xx` rejections, and shared-device account switches routinely clobber unacknowledged edits, block outboxes, or leak records across user partitions.

See [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) for formal semilattice definitions, concurrency lock discipline, state-machine diagrams, and complexity tradeoffs.

---

## Modules

- **`:core` (`verisync-core:0.2.0`)** — Domain-agnostic Kotlin core (`kotlinx.coroutines`, `kotlinx.serialization`, `sqlite-jdbc`):
  - `provenance`: Orthogonal `ProvenanceAxis`, `VerificationState`, `UncertaintyInterval`, formal `EpistemicLattice`, `EpistemicRecord`, `ExportSafetyGate`, and tamper-evident SHA-256 `EpistemicAuditChain`.
  - `sync`: `OwnerScope`, revision-fenced `OutboxMutation` with deletion tombstones, `DeadLetterMutation` poison-pill quarantine, `RetryBackoffPolicy`, `SqliteWalPartitionStore` (`O(1)` ACID WAL), `AtomicFilePartitionStore`, `InMemoryPartitionStore`, and `VeriSyncEngine`.
  - `telemetry`: Zero-PII `VeriSyncTelemetry` & `TelemetrySnapshot`.
- **`:health-adapter` (`verisync-health-adapter:0.2.0`)** — 4-macro (`kcal`, `protein`, `carbs`, `fat`) nutrition uncertainty & gated Android Health Connect `HealthConnectNutritionPayload` adapter aligned with `/api/mobile/v1`.
- **`:benchmarks`** — Reproducible 10,000-cycle deterministic fault-injection chaos & SQLite WAL `O(1)` vs. JSON `O(N)` scaling harness.

---

## Quickstart

### 1. Gradle Installation (`v0.2.0`)

**Via JitPack:**
```kotlin
repositories {
    mavenCentral()
    maven("https://jitpack.io")
}

dependencies {
    implementation("com.github.VamsiKrishna-Minnakanti.verisync-kt:verisync-core:v0.2.0")
    // Optional: 4-macro nutrition & Health Connect adapter
    implementation("com.github.VamsiKrishna-Minnakanti.verisync-kt:verisync-health-adapter:v0.2.0")
}
```

**Or via Local Maven (`publishToMavenLocal`, includes sources & Javadoc JARs):**
```bash
./gradlew :core:publishToMavenLocal :health-adapter:publishToMavenLocal
```

```kotlin
dependencies {
    implementation("io.github.vamsikrishna.verisync:verisync-core:0.2.0")
    implementation("io.github.vamsikrishna.verisync:verisync-health-adapter:0.2.0")
}
```

### 2. Prevent Confirmation Conflation, Gate Health Connect & Seal SHA-256 Lineage

```kotlin
import io.github.vamsikrishna.verisync.provenance.*

val auditChain = EpistemicAuditChain()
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
val decision = ExportSafetyGate.evaluate(portionConfirmed, kcalInterval, ExportPolicy.CLINICAL_HEALTH_STORE)
auditChain.appendExportEvaluation("meal-42", decision, kcalInterval, System.currentTimeMillis())
check(auditChain.verifyIntegrity() is AuditVerificationResult.Valid)
```

### 3. `O(1)` SQLite WAL Offline Sync, Poison-Pill Isolation & Owner Fencing

```kotlin
import io.github.vamsikrishna.verisync.sync.*
import kotlinx.serialization.builtins.serializer
import java.nio.file.Path

val engine = VeriSyncEngine(
    store = SqliteWalPartitionStore(Path.of("./verisync.db"), String.serializer()),
    transport = myApiTransport, // implements SyncTransport<T>
    retryPolicy = RetryBackoffPolicy.MOBILE_DEFAULT,
)

engine.switchOwner(OwnerScope.Authenticated("user-123"))
engine.upsert("meal-42", serializedMealJson) // O(1) ACID SQLite WAL commit (record + outbox)
engine.flushOutbox()                         // Stale-ACK fenced; 4xx poison pills quarantined to DLQ
engine.refreshFromRemote()                   // Pending edits & tombstones overlay stale server state
```

---

## Reproducible Verification & Benchmark Results (`v0.2.0`)

Verified via `./gradlew :core:test :health-adapter:test :benchmarks:run` (`seed = 20261221`, Java `17.0.12`, `Mac OS X aarch64`), including a **1,000-step randomized stateful SQLite WAL property fuzzer** (`VeriSyncPropertyFuzzTest`). Full artifacts: [`benchmarks/results/chaos-benchmark-report.md`](benchmarks/results/chaos-benchmark-report.md) and [`benchmarks/results/chaos-benchmark-results.json`](benchmarks/results/chaos-benchmark-results.json).

### 1. Fault-Injection Safety Comparison (10,000 Deterministic Cycles)

| Scenario | Cycles | Naive Baseline Failures | VeriSync Failures |
| :--- | ---: | ---: | ---: |
| Stale-ACK Mid-Flight Edit Loss | 2,500 | 2,500 (100.00%) | **0 (0.00%)** |
| Background Refresh Rollback / Tombstone Resurrection | 2,500 | 2,500 (100.00%) | **0 (0.00%)** |
| Mid-Flight Account Switch Cross-Account Leak | 2,000 | 2,000 (100.00%) | **0 (0.00%)** |
| AI Confirmation Conflation (Unverified Clinical Export) | 3,000 | 3,000 (100.00%) | **0 (0.00%)** |

### 2. Hot-Path Latency & Storage Scaling (500-Record Partition)

| Operation | Samples | p50 (µs) | p99 (µs) |
| :--- | ---: | ---: | ---: |
| Epistemic `confirmAxis` + `UncertaintyInterval` + `ExportSafetyGate` | 10,000 | **1.12 µs** | **2.79 µs** |
| `EpistemicAuditChain.appendTransition` (SHA-256) | 1,000 | **68.38 µs** | **729.25 µs** |
| `EpistemicAuditChain.verifyIntegrity` (1,000 SHA-256 entries) | 20 | **26.55 ms** | **112.24 ms** |
| Upsert @ 500 records — `AtomicFilePartitionStore` `O(N)` JSON | 100 | 882.21 µs | 1,755.58 µs |
| Upsert @ 500 records — **`SqliteWalPartitionStore` `O(1)` WAL** | 100 | **181.08 µs** *(4.87× faster)* | **405.67 µs** *(4.33× faster)* |

## Citing VeriSync

GitHub automatically generates BibTeX and APA citations via [`CITATION.cff`](CITATION.cff) (linked to ORCID `0009-0004-9758-5240`).

# VeriSync (`io.github.vamsikrishna.verisync`)

[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Release](https://img.shields.io/badge/Release-v0.4.0-06B6D4.svg)](https://github.com/VamsiKrishna-Minnakanti/verisync-kt/releases/tag/v0.4.0)
[![Kotlin Explicit API](https://img.shields.io/badge/Kotlin-Explicit_API-7F52FF.svg)](docs/ARCHITECTURE.md)
[![Swift 6](https://img.shields.io/badge/Swift-6.0_iOS_%7C_macOS-F05138.svg)](Package.swift)

**Multi-Axis Epistemic Provenance, SHA-256 Causal Audit Lineage, and Revision-Fenced SQLite WAL Offline Sync Engine for Android (Kotlin) and iOS (Swift 6)**

VeriSync is a cross-platform mobile SDK (`v0.4.0`, Kotlin `explicitApi()` + Swift 6 strict concurrency) designed to eliminate three silent failure modes in AI-assisted and offline-first mobile applications:

1. **Confirmation Conflation (Silent Hallucination Laundering):** When an LLM estimates multiple dimensions of a health or transaction record (portion mass, nutritional density per 100g, and hidden modifiers such as cooking oil), confirming one dimension must **never** silently mark AI-estimated reference values as verified truth or allow unverified estimates into clinical/health stores (Android Health Connect / Apple HealthKit).
2. **Single-Device Offline Sync & Isolation Races:** Under flaky mobile connectivity, out-of-order network ACKs, stale background refreshes, mid-flight `401` token expiry, poison-pill `4xx` rejections, and shared-device account switches routinely clobber unacknowledged edits, block outboxes, or leak records across user partitions.
3. **Unfenced Mobile AI Prompts & Tool Executions:** Outbound mobile LLM prompts and OCR transcripts frequently leak raw PII/PHI (SSNs, Luhn-valid card PANs, DOBs, Rx numbers, MRNs), while retried or stale-quote AI tool calls can double-execute or commit against outdated cart/clinical state.

See [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) for formal semilattice definitions, concurrency lock discipline, state-machine diagrams, and persistence tradeoffs.

---

## Modules & Packages

- **`:core` (`verisync-core:0.3.0`)** — Domain-agnostic Kotlin core (`kotlinx.coroutines`, `kotlinx.serialization`, `sqlite-jdbc`, Android API 26+ compatible):
  - `provenance`: Orthogonal `ProvenanceAxis`, `VerificationState`, `UncertaintyInterval`, formal `EpistemicLattice`, `EpistemicRecord`, `ExportSafetyGate`, and tamper-evident SHA-256 `EpistemicAuditChain`.
  - `sync`: `OwnerScope`, revision-fenced `OutboxMutation` with deletion tombstones, `DeadLetterMutation` poison-pill quarantine, `RetryBackoffPolicy`, `SqliteWalPartitionStore` (indexed row-level SQLite WAL), `AtomicFilePartitionStore`, `InMemoryPartitionStore`, and `VeriSyncEngine`.
  - `telemetry`: Zero-PII `VeriSyncTelemetry` & `TelemetrySnapshot`.
- **`:android-sqlite` (`verisync-android-sqlite:0.3.0`)** — Native Android `SQLiteOpenHelper` / `SQLiteDatabase` WAL implementation (`AndroidSqliteWalPartitionStore`) executing atomic write transactions on `Dispatchers.IO`.
- **`:agent-guard` (`verisync-agent-guard:0.4.0`)** — Deterministic on-device PII/PHI redaction (`OnDevicePiiRedactor` with Luhn card validation, ephemeral `RedactionVault`, `AgentPayloadGuard`) and quote-fenced transactional AI action guard (`AgentActionFence`, `StateQuoteHasher`, idempotent replay ledger).
- **`:health-adapter` (`verisync-health-adapter:0.4.0`)** — 4-macro (`kcal`, `protein`, `carbs`, `fat`) nutrition uncertainty & gated Android Health Connect `HealthConnectNutritionPayload` adapter.
- **`VeriSyncSwift` (`Package.swift`, iOS 15+ / macOS 13+)** — Zero-dependency Swift 6 `actor VeriSyncEngine` + native Apple `libsqlite3` WAL `SqliteWalPartitionStore`.
- **`:benchmarks`** — Reproducible 10,000-cycle deterministic fault-injection chaos & storage scaling harness.

---

## Quickstart

### 1. Android / Kotlin Installation (`v0.3.0`)

**Via JitPack:**
```kotlin
repositories {
    mavenCentral()
    maven("https://jitpack.io")
}

dependencies {
    implementation("com.github.VamsiKrishna-Minnakanti.verisync-kt:verisync-core:v0.4.0")
    // Native Android SQLiteDatabase WAL PartitionStore
    implementation("com.github.VamsiKrishna-Minnakanti.verisync-kt:verisync-android-sqlite:v0.4.0")
    // Optional: On-device PII/PHI redaction & transactional AI action fence
    implementation("com.github.VamsiKrishna-Minnakanti.verisync-kt:verisync-agent-guard:v0.4.0")
    // Optional: 4-macro nutrition & Health Connect adapter
    implementation("com.github.VamsiKrishna-Minnakanti.verisync-kt:verisync-health-adapter:v0.4.0")
}
```

### 2. iOS / macOS Installation via Swift Package Manager (`Package.swift`)

Add `https://github.com/VamsiKrishna-Minnakanti/verisync-kt` (`from: "0.3.0"`) in Xcode or your `Package.swift`:

```swift
dependencies: [
    .package(url: "https://github.com/VamsiKrishna-Minnakanti/verisync-kt.git", from: "0.3.0"),
]
```

```swift
import VeriSyncSwift

let store = try SqliteWalPartitionStore<MealPayload>(dbURL: dbURL)
let engine = VeriSyncEngine(store: store, transport: myTransport)

try await engine.switchOwner(.authenticated(accountId: "user-123"))
try await engine.upsertLocal(recordId: "meal-42", payload: meal)
try await engine.syncPending()
try await engine.refreshFromRemote()
```

### 3. Kotlin Offline Sync & SQLite WAL Quickstart

```kotlin
import io.github.vamsikrishna.verisync.android.AndroidSqliteWalPartitionStore
import io.github.vamsikrishna.verisync.sync.*
import kotlinx.serialization.builtins.serializer

val engine = VeriSyncEngine(
    store = AndroidSqliteWalPartitionStore(context, "verisync.db", String.serializer()),
    transport = myApiTransport, // implements SyncTransport<T>
    retryPolicy = RetryBackoffPolicy.MOBILE_DEFAULT,
)

engine.switchOwner(OwnerScope.Authenticated("user-123"))
engine.upsert("meal-42", serializedMealJson) // Atomic Android SQLite WAL commit (record + outbox)
engine.flushOutbox()                         // Stale-ACK fenced; 400/422 quarantined to DLQ
engine.refreshFromRemote()                   // Pending edits & tombstones overlay stale server state
```

---

## Reproducible Verification & Cross-Platform Benchmarks (`v0.3.0`)

Run locally:
- **Kotlin JVM + 1,000-op SQLite property fuzzer + 10,000-cycle chaos harness:** `./gradlew :core:test :health-adapter:test :benchmarks:run`
- **Android instrumented tests & on-device SQLite WAL benchmark:** `./gradlew :android-sqlite:connectedDebugAndroidTest`
- **Swift 6 concurrency tests & Apple `SQLite3` WAL benchmark:** `swift run -c release VeriSyncSwiftVerify`

### 1. Fault-Injection Safety Comparison (10,000 Deterministic Cycles)

| Scenario | Cycles | Naive Baseline Failures | VeriSync Failures |
| :--- | ---: | ---: | ---: |
| Stale-ACK Mid-Flight Edit Loss | 2,500 | 2,500 (100.00%) | **0 (0.00%)** |
| Background Refresh Rollback / Tombstone Resurrection | 2,500 | 2,500 (100.00%) | **0 (0.00%)** |
| Mid-Flight Account Switch Cross-Account Leak | 2,000 | 2,000 (100.00%) | **0 (0.00%)** |
| AI Confirmation Conflation (Unverified Clinical Export) | 3,000 | 3,000 (100.00%) | **0 (0.00%)** |

### 2. Cross-Platform Storage Scaling (500 Records, 20 Warm-Up + 100 Timed Sequential Writes)

| Runtime / Platform | JSON Snapshot p50 | SQLite WAL p50 | Speedup (p50) | SQLite WAL p99 |
| :--- | ---: | ---: | ---: | ---: |
| **Android 13 (API 33)** (`Pixel_8_API_33` arm64 emulator, `SQLiteDatabase`) | 13,720.29 µs (13.72 ms) | **845.21 µs (0.85 ms)** | **16.23×** | 89.42 ms *(emu I/O spike)* |
| **Swift 6 / Apple `libsqlite3`** (Apple Silicon arm64, `actor` + `SQLite3`) | 1,193.92 µs (1.19 ms) | **51.88 µs (0.05 ms)** | **23.02×** | **110.67 µs** |
| **Desktop JVM** (Apple Silicon, OpenJDK 17, `sqlite-jdbc 3.47.1.0`) | 768.71 µs (0.77 ms) | **119.17 µs (0.12 ms)** | **6.45×** | **192.75 µs** |

Full JVM benchmark artifacts: [`benchmarks/results/chaos-benchmark-report.md`](benchmarks/results/chaos-benchmark-report.md) and [`benchmarks/results/chaos-benchmark-results.json`](benchmarks/results/chaos-benchmark-results.json).

## Citing VeriSync

GitHub automatically generates BibTeX and APA citations via [`CITATION.cff`](CITATION.cff).

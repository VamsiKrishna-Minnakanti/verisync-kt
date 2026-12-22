# VeriSync Architecture Specification (`v0.2.0`)

## 1. Problem Statement & Threat / Failure Model

AI-assisted mobile health, nutrition, and regulated commerce applications fail silently along two orthogonal axes:

1. **Epistemic Confirmation Conflation (Silent Hallucination Laundering):**
   Multimodal LLMs infer multiple independent dimensions of a single mobile record (e.g., portion mass `QUANTITY`, per-100g nutritional density `REFERENCE_DENSITY`, and hidden cooking oil `LATENT_MODIFIER`). Collapsing human review into a single `verified: Boolean` flag causes confirming portion weight to mark unverified LLM nutritional density as verified clinical data — contaminating Android Health Connect / Apple HealthKit stores consumed by downstream clinical tools.
2. **Distributed Mobile State & Isolation Races:**
   On flaky cellular links and shared family devices, four concurrent failure modes routinely corrupt mobile caches:
   - **Stale-ACK Outbox Deletion:** `R1` ACK arrives after offline edit `R2` was written, deleting `R2` from the pending queue.
   - **Background Refresh Rollbacks & Zombie Deletes:** Stale `GET` snapshots overwrite unacknowledged local edits or resurrect locally deleted records.
   - **Mid-Flight Account-Switch Leakage & `401` Data Loss:** Late HTTP responses from User A land in User B's active partition, or token expiry wipes pending offline edits.
   - **Head-of-Line Poison-Pill Blocking:** A single non-retryable `400/422` payload rejection stalls every subsequent healthy mutation in the outbox.

---

## 2. Formal Epistemic Provenance Model (`provenance/`)

```mermaid
flowchart LR
    AI["AiEstimated(modelId, confidence, margin)<br/>Rank = 2 (Highest Uncertainty)"]
    USER["UserAdjusted(confirmedAtEpochMs)<br/>Rank = 1"]
    REF["ReferenceVerified(sourceAuthority, refId)<br/>Rank = 0 (Lowest Uncertainty)"]

    AI -->|"Per-Axis Confirm (Other Axes Preserved)"| USER
    USER -->|"Authoritative DB / Barcode Match"| REF
    AI -->|"Direct Barcode / Clinical Match"| REF
```

### Join-Semilattice Invariants (`EpistemicLattice`)
For any two states $a, b \in \text{VerificationState}$, the conservative join $a \sqcup b$ satisfies:
- **Commutativity:** $a \sqcup b = b \sqcup a$
- **Associativity:** $(a \sqcup b) \sqcup c = a \sqcup (b \sqcup c)$
- **Idempotency:** $a \sqcup a = a$
- **Monotonicity:** $\text{rank}(a \sqcup b) = \max(\text{rank}(a), \text{rank}(b))$, preventing aggregation from ever laundering `AiEstimated` into `ReferenceVerified`.

### Compounded Interval Propagation (`UncertaintyInterval`)
For non-negative portion mass interval $G = [g_L, g_E, g_U]$ and per-100g density interval $D = [d_L, d_E, d_U]$, exact interval multiplication computes:
$$M = \frac{G \otimes D}{100} = \left[\frac{g_L d_L}{100},\; \frac{g_E d_E}{100},\; \frac{g_U d_U}{100}\right]$$
applied independently across all four clinical macros (`kcal`, `protein`, `carbs`, `fat`).

### Tamper-Evident Causal Lineage (`EpistemicAuditChain`)
Every axis transition and `ExportSafetyGate` decision appends a SHA-256 hash-chained `AuditEntry`:
$$H_n = \text{SHA256}(\text{seq}_n \,\|\, \text{ts}_n \,\|\, \text{recordId} \,\|\, \text{eventType} \,\|\, \text{states} \,\|\, \text{interval} \,\|\, H_{n-1})$$
enabling $O(N)$ offline tamper verification with zero external cryptographic dependencies.

---

## 3. Concurrency, Revision Fencing & SQLite WAL Storage (`sync/`)

```mermaid
stateDiagram-v2
    [*] --> LOCAL_ONLY : Guest Partition
    LOCAL_ONLY --> SYNCED : switchOwner(Authenticated)
    SYNCED --> SYNCING : upsert / delete / flushOutbox
    SYNCING --> SYNCED : Exact revision ACK && outbox empty
    SYNCING --> ERROR : TransientFailure (Exponential Backoff + Jitter)
    SYNCING --> AUTH_EXPIRED : HTTP 401 (Outbox Preserved on Disk)
    SYNCING --> SYNCED : PermanentRejection 4xx -> deadLetterOutbox
    ERROR --> SYNCING : Retry after nextRetryAtEpochMs
    AUTH_EXPIRED --> SYNCING : Re-authenticated flushOutbox
```

### Lock Discipline & Non-Blocking I/O
`VeriSyncEngine` serializes in-memory and storage transitions under a single coroutine `Mutex` (`stateMutex`) while **always releasing the lock prior to network calls (`SyncTransport`)**. Upon network completion, mutations are committed only when `(owner, sessionEpoch)` matches the active session and `pendingOutbox[id].revision == ack.revision`.

### Storage Complexity & Tradeoffs

| Backend | Single-Record Upsert Complexity | Process-Death Atomicity | Best Fit |
| :--- | :---: | :---: | :--- |
| `InMemoryPartitionStore` | $O(1)$ | Volatile | Unit tests & chaos harnesses |
| `AtomicFilePartitionStore` | $O(N)$ full-file JSON rewrite | Atomic temp-file `ATOMIC_MOVE` | Tiny partitions (`< 50` items) |
| **`SqliteWalPartitionStore`** | **$O(1)$ indexed row upsert** | Single `BEGIN IMMEDIATE ... COMMIT` WAL txn | **Production mobile apps (`100–100,000+` records)** |

### Explicit Non-Goals
- **Not a multi-device CRDT text editor:** VeriSync models record-level last-successful-revision semantics with deterministic local pending overlay rather than character-level operational transforms.
- **No cloud vendor lock-in:** `SyncTransport<T>` is completely decoupled from Retrofit, Ktor, Firebase, or Supabase.

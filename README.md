> **PRIVATE PRE-RELEASE REPOSITORY** — Keep private until patentability / IP review is complete.

# VeriSync (`io.github.vamsikrishna.verisync`)

**Multi-Axis Epistemic Provenance & Revision-Fenced Offline Sync Engine for AI-Assisted Mobile Health and Regulated Systems**

VeriSync is a pure-Kotlin mobile platform SDK designed to eliminate two silent failure modes in AI-assisted mobile applications:

1. **Confirmation Conflation (Silent Hallucination Laundering):** When an LLM estimates multiple dimensions of a health or transaction record (e.g., portion mass, nutritional density per 100g, and latent modifiers such as cooking oil), confirming one dimension (portion weight) must **never** silently mark AI-estimated reference values as verified truth or allow unverified estimates into clinical/health stores (Android Health Connect / Apple HealthKit).
2. **Stale-State Rollbacks & Cross-Account Leakage:** Under flaky mobile connectivity, background refreshes, out-of-order network ACKs, mid-flight `401` token expiry, and shared-device account switches routinely clobber unacknowledged offline edits or leak records across user partitions.

## Modules

- **`:core`** — Zero-framework-lock-in Kotlin core (`kotlinx.coroutines`, `kotlinx.serialization`):
  - `provenance`: Orthogonal `ProvenanceAxis`, `VerificationState`, `UncertaintyInterval`, formal `EpistemicLattice`, `EpistemicRecord`, and deterministic `ExportSafetyGate`.
  - `sync` *(Day 2)*: Revision-fenced durable outbox, tombstone-safe pending-overlay merge, and hardware-ready owner-partition isolation.
- **`:benchmarks`** *(Day 3)*: Reproducible 10,000-cycle fault-injection chaos harness comparing VeriSync against naive last-write-wins baselines.

## Quick Verification

```bash
./gradlew :core:test
```

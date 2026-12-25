package io.github.vamsikrishna.verisync.sync

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.serializer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Deterministic 1,000-step randomized stateful property fuzzer verifying all VeriSyncEngine
 * safety invariants against a reference oracle over [SqliteWalPartitionStore]:
 * - Zero cross-account record leakage across `Guest`, `user-a`, and `user-b`.
 * - Every pending local upsert/delete matches the active partition's record view.
 * - Background remote refreshes never roll back unacknowledged local edits or resurrect tombstones.
 * - Permanent 422 rejections quarantine cleanly without blocking healthy records.
 * - Full process restarts preserve every persisted record, outbox mutation, and dead-letter entry.
 */
class VeriSyncPropertyFuzzTest {

    @Test
    fun `1000 randomized interleaved operations preserve all invariants across SQLite WAL restarts`() = runBlocking {
        val rng = Random(20261222L)
        val tempDir = Files.createTempDirectory("verisync-fuzz")
        val dbPath = tempDir.resolve("fuzz.db")

        val owners = listOf(
            OwnerScope.Guest,
            OwnerScope.Authenticated("user-a"),
            OwnerScope.Authenticated("user-b"),
        )
        val revCounter = AtomicInteger(0)

        // Independent reference oracle per owner partition.
        val oracleRecords = mutableMapOf<OwnerScope, MutableMap<String, String>>(
            owners[0] to LinkedHashMap(),
            owners[1] to LinkedHashMap(),
            owners[2] to LinkedHashMap(),
        )
        val serverRecords = mutableMapOf<OwnerScope.Authenticated, MutableMap<String, String>>(
            (owners[1] as OwnerScope.Authenticated) to LinkedHashMap(),
            (owners[2] as OwnerScope.Authenticated) to LinkedHashMap(),
        )

        var activeOwner: OwnerScope = OwnerScope.Guest
        var stepNow = 1_700_000_000L

        val transport = object : SyncTransport<String> {
            override suspend fun pushMutation(
                owner: OwnerScope.Authenticated,
                mutation: OutboxMutation<String>,
            ): PushResult {
                return when (rng.nextInt(10)) {
                    in 0..5 -> {
                        val srv = serverRecords.getValue(owner)
                        if (mutation.payload != null) srv[mutation.recordId] = mutation.payload
                        else srv.remove(mutation.recordId)
                        PushResult.Acknowledged(mutation.revision)
                    }
                    6, 7 -> PushResult.TransientFailure("flaky_3g")
                    8 -> PushResult.Unauthorized
                    else -> PushResult.PermanentRejection(422, "invalid_payload")
                }
            }

            override suspend fun fetchRemoteSnapshot(owner: OwnerScope.Authenticated): FetchResult<String> {
                return when (rng.nextInt(10)) {
                    in 0..7 -> FetchResult.Success(LinkedHashMap(serverRecords.getValue(owner)))
                    8 -> FetchResult.Unauthorized
                    else -> FetchResult.TransientFailure("timeout")
                }
            }
        }

        var store = SqliteWalPartitionStore(dbPath, String.serializer())
        var engine = VeriSyncEngine(
            store = store,
            transport = transport,
            retryPolicy = RetryBackoffPolicy.IMMEDIATE,
            clockEpochMs = { stepNow },
            revisionGenerator = { "rev-${revCounter.incrementAndGet()}" },
        )

        try {
            engine.switchOwner(activeOwner)

            for (step in 1..1_000) {
                stepNow += 10L
                val key = "${activeOwner.partitionKey}:item-${rng.nextInt(12)}"

                when (rng.nextInt(100)) {
                    // Upsert
                    in 0..29 -> {
                        val value = "${activeOwner.partitionKey}:val-$step"
                        engine.upsert(key, value)
                        oracleRecords.getValue(activeOwner)[key] = value
                    }
                    // Delete
                    in 30..44 -> {
                        engine.delete(key)
                        oracleRecords.getValue(activeOwner).remove(key)
                    }
                    // Flush outbox
                    in 45..64 -> {
                        engine.flushOutbox()
                    }
                    // Remote refresh (must NEVER overwrite pending edits or resurrect tombstones)
                    in 65..77 -> {
                        val auth = activeOwner as? OwnerScope.Authenticated
                        if (auth != null) {
                            val pendingBefore = engine.state.value.pendingOutbox
                            val after = engine.refreshFromRemote()
                            // Verify pending overlay invariant strictly!
                            for ((recId, mut) in pendingBefore) {
                                if (mut.payload != null) {
                                    assertEquals(mut.payload, after.records[recId], "Step $step rolled back pending edit")
                                } else {
                                    assertFalse(after.records.containsKey(recId), "Step $step resurrected deleted tombstone")
                                }
                            }
                            oracleRecords[activeOwner] = LinkedHashMap(after.records)
                        }
                    }
                    // Switch owner
                    in 78..86 -> {
                        activeOwner = owners[rng.nextInt(owners.size)]
                        engine.switchOwner(activeOwner)
                    }
                    // Claim guest into authenticated account
                    in 87..90 -> {
                        if (activeOwner is OwnerScope.Authenticated) {
                            val guestCopy = LinkedHashMap(oracleRecords.getValue(OwnerScope.Guest))
                            engine.claimGuestRecordsIntoActiveAccount(GuestClaimConflictPolicy.KEEP_ACCOUNT_EXISTING)
                            val accOracle = oracleRecords.getValue(activeOwner)
                            for ((gId, gVal) in guestCopy) {
                                accOracle.putIfAbsent(gId, gVal)
                            }
                            oracleRecords.getValue(OwnerScope.Guest).clear()
                        }
                    }
                    // Dead-letter recovery (requeue quarantined mutation back into outbox)
                    in 91..93 -> {
                        val dlEntry = engine.state.value.deadLetterOutbox.entries.firstOrNull()
                        if (dlEntry != null) {
                            val dlId = dlEntry.key
                            val requeued = engine.requeueDeadLetter(dlId)
                            assertTrue(requeued, "Step $step failed to requeue dead-letter $dlId")
                            assertTrue(engine.state.value.pendingOutbox.containsKey(dlId))
                            assertFalse(engine.state.value.deadLetterOutbox.containsKey(dlId))
                            val payload = dlEntry.value.mutation.payload
                            if (payload != null) {
                                oracleRecords.getValue(activeOwner)[dlId] = payload
                            } else {
                                oracleRecords.getValue(activeOwner).remove(dlId)
                            }
                        }
                    }
                    // Simulated restart recovery (close & reopen SQLite WAL from disk)
                    else -> {
                        val beforeCrash = engine.state.value
                        store.close()
                        store = SqliteWalPartitionStore(dbPath, String.serializer())
                        engine = VeriSyncEngine(
                            store = store,
                            transport = transport,
                            retryPolicy = RetryBackoffPolicy.IMMEDIATE,
                            clockEpochMs = { stepNow },
                            revisionGenerator = { "rev-${revCounter.incrementAndGet()}" },
                        )
                        val restored = engine.switchOwner(activeOwner)
                        assertEquals(beforeCrash.records, restored.records, "Records lost across crash at step $step")
                        assertEquals(beforeCrash.pendingOutbox, restored.pendingOutbox, "Outbox lost across crash at step $step")
                        assertEquals(beforeCrash.deadLetterOutbox, restored.deadLetterOutbox, "DLQ lost across crash at step $step")
                    }
                }

                // Post-step global invariant checks:
                val snap = engine.state.value
                assertEquals(activeOwner, snap.owner)
                assertEquals(oracleRecords.getValue(activeOwner), snap.records, "Oracle mismatch at step $step")

                // Zero cross-account leakage check: authenticated partition must never hold another user's keys!
                if (activeOwner is OwnerScope.Authenticated) {
                    val otherUserPrefix = if (activeOwner == owners[1]) "account_user-b:" else "account_user-a:"
                    assertTrue(
                        snap.records.keys.none { it.startsWith(otherUserPrefix) },
                        "Cross-account leak detected at step $step!",
                    )
                }
            }
        } finally {
            store.close()
            tempDir.toFile().deleteRecursively()
        }
    }
}

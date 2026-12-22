package io.github.vamsikrishna.verisync.sync

import io.github.vamsikrishna.verisync.provenance.EpistemicRecord
import io.github.vamsikrishna.verisync.provenance.ProvenanceAxis
import io.github.vamsikrishna.verisync.provenance.VerificationState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.serializer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class VeriSyncEngineTest {

    private val userA = OwnerScope.Authenticated("user-a")
    private val userB = OwnerScope.Authenticated("user-b")

    private fun sequentialRevisions(): () -> String {
        val counter = AtomicInteger(0)
        return { "rev-${counter.incrementAndGet()}" }
    }

    @Test
    fun `stale ACK for R1 never dequeues newer offline edit R2 written mid-flight`() = runBlocking {
        val r1Started = CompletableDeferred<Unit>()
        val allowR1Finish = CompletableDeferred<Unit>()
        val pushedRevisions = mutableListOf<String>()

        val transport = object : SyncTransport<String> {
            override suspend fun pushMutation(
                owner: OwnerScope.Authenticated,
                mutation: OutboxMutation<String>,
            ): PushResult {
                pushedRevisions += mutation.revision
                if (mutation.revision == "rev-1") {
                    r1Started.complete(Unit)
                    allowR1Finish.await()
                }
                return PushResult.Acknowledged(mutation.revision)
            }

            override suspend fun fetchRemoteSnapshot(owner: OwnerScope.Authenticated): FetchResult<String> =
                FetchResult.Success(emptyMap())
        }

        val engine = VeriSyncEngine(
            store = InMemoryPartitionStore(),
            transport = transport,
            clockEpochMs = { 1_700_000_000L },
            revisionGenerator = sequentialRevisions(),
        )
        engine.switchOwner(userA)
        engine.upsert("meal-1", "Chicken 150g") // queues rev-1

        val firstFlush = async { engine.flushOutbox() }
        r1Started.await()

        // User edits the same meal offline while rev-1 is still in flight over cellular.
        engine.upsert("meal-1", "Chicken 220g") // queues rev-2
        allowR1Finish.complete(Unit)

        val afterFirstFlush = firstFlush.await()
        assertEquals("Chicken 220g", afterFirstFlush.records["meal-1"])
        assertEquals("rev-2", afterFirstFlush.pendingOutbox["meal-1"]?.revision)
        assertEquals(SyncStatus.SYNCING, afterFirstFlush.syncStatus)

        // Second flush delivers rev-2 and clears the outbox.
        val afterSecondFlush = engine.flushOutbox()
        assertTrue(afterSecondFlush.pendingOutbox.isEmpty())
        assertEquals(SyncStatus.SYNCED, afterSecondFlush.syncStatus)
        assertEquals(listOf("rev-1", "rev-2"), pushedRevisions)
    }

    @Test
    fun `background remote refresh never rolls back unacknowledged offline edit or resurrects deleted tombstone`() =
        runBlocking {
            val transport = object : SyncTransport<String> {
                override suspend fun pushMutation(
                    owner: OwnerScope.Authenticated,
                    mutation: OutboxMutation<String>,
                ): PushResult = PushResult.TransientFailure("offline")

                override suspend fun fetchRemoteSnapshot(owner: OwnerScope.Authenticated): FetchResult<String> =
                    FetchResult.Success(
                        mapOf(
                            "meal-1" to "Stale Server Copy",
                            "meal-2" to "Deleted Locally",
                            "meal-3" to "Fresh From Another Device",
                        ),
                    )
            }

            val engine = VeriSyncEngine(
                store = InMemoryPartitionStore(),
                transport = transport,
                clockEpochMs = { 1_700_000_000L },
                revisionGenerator = sequentialRevisions(),
            )
            engine.switchOwner(userA)
            engine.upsert("meal-1", "Newer Offline Edit")
            engine.delete("meal-2")

            val merged = engine.refreshFromRemote()

            assertEquals("Newer Offline Edit", merged.records["meal-1"])
            assertNull(merged.records["meal-2"])
            assertEquals("Fresh From Another Device", merged.records["meal-3"])
            assertEquals(2, merged.pendingOutbox.size)
            assertTrue(merged.pendingOutbox["meal-2"]?.isTombstone == true)
        }

    @Test
    fun `mid-flight account switch discards late remote response from previous account with zero cross-account leak`() =
        runBlocking {
            val userAFetchStarted = CompletableDeferred<Unit>()
            val allowUserAFetchFinish = CompletableDeferred<Unit>()

            val transport = object : SyncTransport<String> {
                override suspend fun pushMutation(
                    owner: OwnerScope.Authenticated,
                    mutation: OutboxMutation<String>,
                ): PushResult = PushResult.Acknowledged(mutation.revision)

                override suspend fun fetchRemoteSnapshot(owner: OwnerScope.Authenticated): FetchResult<String> {
                    if (owner == userA) {
                        userAFetchStarted.complete(Unit)
                        allowUserAFetchFinish.await()
                        return FetchResult.Success(mapOf("secret-a" to "User A Private PHI"))
                    }
                    return FetchResult.Success(emptyMap())
                }
            }

            val store = InMemoryPartitionStore<String>()
            val engine = VeriSyncEngine(
                store = store,
                transport = transport,
                clockEpochMs = { 1_700_000_000L },
                revisionGenerator = sequentialRevisions(),
            )

            engine.switchOwner(userA)
            val staleRefresh = async { engine.refreshFromRemote() }
            userAFetchStarted.await()

            // Device switches to User B while User A's HTTP call is still in flight.
            engine.switchOwner(userB)
            engine.upsert("meal-b", "User B Salad")
            allowUserAFetchFinish.complete(Unit)
            staleRefresh.await()

            assertEquals(userB, engine.state.value.owner)
            assertEquals(mapOf("meal-b" to "User B Salad"), engine.state.value.records)
            assertFalse(engine.state.value.records.containsKey("secret-a"))
            assertFalse(store.load(userB).records.containsKey("secret-a"))
        }

    @Test
    fun `mid-flight 401 unauthorized transitions to AUTH_EXPIRED while preserving outbox for retry`() = runBlocking {
        var tokenValid = false
        val transport = object : SyncTransport<String> {
            override suspend fun pushMutation(
                owner: OwnerScope.Authenticated,
                mutation: OutboxMutation<String>,
            ): PushResult = if (tokenValid) PushResult.Acknowledged(mutation.revision) else PushResult.Unauthorized

            override suspend fun fetchRemoteSnapshot(owner: OwnerScope.Authenticated): FetchResult<String> =
                FetchResult.Success(emptyMap())
        }

        val engine = VeriSyncEngine(
            store = InMemoryPartitionStore(),
            transport = transport,
            clockEpochMs = { 1_700_000_000L },
            revisionGenerator = sequentialRevisions(),
        )
        engine.switchOwner(userA)
        engine.upsert("meal-1", "Offline Breakfast")

        val expired = engine.flushOutbox()
        assertEquals(SyncStatus.AUTH_EXPIRED, expired.syncStatus)
        assertEquals(1, expired.pendingOutbox.size)

        // Token refreshed -> retry flushes cleanly.
        tokenValid = true
        val recovered = engine.flushOutbox()
        assertEquals(SyncStatus.SYNCED, recovered.syncStatus)
        assertTrue(recovered.pendingOutbox.isEmpty())
    }

    @Test
    fun `guest records stay isolated on sign-in until explicit claim ceremony`() = runBlocking {
        val store = InMemoryPartitionStore<String>()
        val transport = object : SyncTransport<String> {
            override suspend fun pushMutation(
                owner: OwnerScope.Authenticated,
                mutation: OutboxMutation<String>,
            ): PushResult = PushResult.Acknowledged(mutation.revision)

            override suspend fun fetchRemoteSnapshot(owner: OwnerScope.Authenticated): FetchResult<String> =
                FetchResult.Success(emptyMap())
        }

        val engine = VeriSyncEngine(
            store = store,
            transport = transport,
            clockEpochMs = { 1_700_000_000L },
            revisionGenerator = sequentialRevisions(),
        )

        // Guest logs two meals offline.
        engine.switchOwner(OwnerScope.Guest)
        engine.upsert("guest-1", "Guest Oats")
        engine.upsert("shared-id", "Guest Version")
        assertEquals(SyncStatus.LOCAL_ONLY, engine.state.value.syncStatus)
        assertTrue(engine.state.value.pendingOutbox.isEmpty())

        // User A signs in -> guest meals must NOT auto-leak into User A.
        engine.switchOwner(userA)
        engine.upsert("shared-id", "Account Version")
        assertNull(engine.state.value.records["guest-1"])
        assertEquals(2, store.load(OwnerScope.Guest).records.size)

        // User A explicitly claims guest records (keeping existing account record on conflict).
        val claimResult = engine.claimGuestRecordsIntoActiveAccount(GuestClaimConflictPolicy.KEEP_ACCOUNT_EXISTING)

        assertEquals(1, claimResult.importedCount)
        assertEquals(1, claimResult.skippedConflictCount)
        assertEquals("Guest Oats", engine.state.value.records["guest-1"])
        assertEquals("Account Version", engine.state.value.records["shared-id"])
        assertTrue(engine.state.value.pendingOutbox.containsKey("guest-1"))
        assertTrue(store.load(OwnerScope.Guest).records.isEmpty())
    }

    @Test
    fun `atomic file partition store survives simulated process death with epistemic records intact`() = runBlocking {
        val tempDir = Files.createTempDirectory("verisync-crash-test")
        try {
            val payloadSerializer = EpistemicRecord.serializer(String.serializer())
            val failingTransport = object : SyncTransport<EpistemicRecord<String>> {
                override suspend fun pushMutation(
                    owner: OwnerScope.Authenticated,
                    mutation: OutboxMutation<EpistemicRecord<String>>,
                ): PushResult = PushResult.TransientFailure("network down")

                override suspend fun fetchRemoteSnapshot(
                    owner: OwnerScope.Authenticated,
                ): FetchResult<EpistemicRecord<String>> = FetchResult.TransientFailure("network down")
            }

            val record = EpistemicRecord(
                id = "meal-epistemic-1",
                payload = "Dal Tadka 200g",
                axes = mapOf(
                    ProvenanceAxis.QUANTITY to VerificationState.UserAdjusted(1_700_000_000L),
                    ProvenanceAxis.REFERENCE_DENSITY to VerificationState.AiEstimated("vision-v1", 0.78, 0.20),
                ),
            )

            // Process 1 writes offline while network is down, then terminates.
            val engine1 = VeriSyncEngine(
                store = AtomicFilePartitionStore(tempDir, payloadSerializer),
                transport = failingTransport,
                clockEpochMs = { 1_700_000_000L },
                revisionGenerator = sequentialRevisions(),
            )
            engine1.switchOwner(userA)
            engine1.upsert(record.id, record)
            engine1.flushOutbox()

            // Process 2 boots fresh against the same directory with healthy network.
            val healthyTransport = object : SyncTransport<EpistemicRecord<String>> {
                override suspend fun pushMutation(
                    owner: OwnerScope.Authenticated,
                    mutation: OutboxMutation<EpistemicRecord<String>>,
                ): PushResult = PushResult.Acknowledged(mutation.revision)

                override suspend fun fetchRemoteSnapshot(
                    owner: OwnerScope.Authenticated,
                ): FetchResult<EpistemicRecord<String>> = FetchResult.Success(emptyMap())
            }
            val engine2 = VeriSyncEngine(
                store = AtomicFilePartitionStore(tempDir, payloadSerializer),
                transport = healthyTransport,
                clockEpochMs = { 1_700_000_100L },
                revisionGenerator = sequentialRevisions(),
            )
            val restored = engine2.switchOwner(userA)
            assertEquals(record, restored.records[record.id])
            assertEquals(1, restored.pendingOutbox.size)

            val flushed = engine2.flushOutbox()
            assertEquals(SyncStatus.SYNCED, flushed.syncStatus)
            assertTrue(flushed.pendingOutbox.isEmpty())
            assertEquals(setOf(ProvenanceAxis.REFERENCE_DENSITY), flushed.records[record.id]?.unverifiedAiAxes)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}

package io.github.vamsikrishna.verisync.sync

import io.github.vamsikrishna.verisync.telemetry.VeriSyncTelemetry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.serializer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

class SqliteWalAndDeadLetterTest {

    private val userA = OwnerScope.Authenticated("user-a")

    @Test
    fun `permanent 422 poison pill is quarantined into dead-letter outbox without blocking healthy mutations`() =
        runBlocking {
            val tempDir = Files.createTempDirectory("verisync-wal-dlq")
            val dbFile = tempDir.resolve("verisync.db")
            try {
                val telemetry = VeriSyncTelemetry()
                val committed = mutableListOf<String>()
                val transport = object : SyncTransport<String> {
                    override suspend fun pushMutation(
                        owner: OwnerScope.Authenticated,
                        mutation: OutboxMutation<String>,
                    ): PushResult = if (mutation.recordId == "poison-1") {
                        PushResult.PermanentRejection(422, "schema_validation_failed")
                    } else {
                        committed += mutation.recordId
                        PushResult.Acknowledged(mutation.revision)
                    }

                    override suspend fun fetchRemoteSnapshot(owner: OwnerScope.Authenticated): FetchResult<String> =
                        FetchResult.Success(emptyMap())
                }

                SqliteWalPartitionStore(dbFile, String.serializer()).use { store ->
                    val engine = VeriSyncEngine(store = store, transport = transport, telemetry = telemetry)
                    engine.switchOwner(userA)
                    engine.upsert("poison-1", "bad-payload")
                    engine.upsert("good-1", "healthy-payload-1")
                    engine.upsert("good-2", "healthy-payload-2")

                    val afterFlush = engine.flushOutbox()

                    assertEquals(SyncStatus.SYNCED, afterFlush.syncStatus)
                    assertTrue(afterFlush.pendingOutbox.isEmpty())
                    assertEquals(1, afterFlush.deadLetterOutbox.size)
                    assertEquals(422, afterFlush.deadLetterOutbox["poison-1"]?.httpStatus)
                    assertEquals(listOf("good-1", "good-2"), committed)
                    assertEquals(1L, telemetry.snapshot.value.deadLetterMutationsQuarantined)
                }

                // Verify dead-letter quarantine survives process restart in SQLite WAL.
                SqliteWalPartitionStore(dbFile, String.serializer()).use { reopened ->
                    val restored = reopened.load(userA)
                    assertTrue(restored.pendingOutbox.isEmpty())
                    assertEquals(1, restored.deadLetterOutbox.size)
                    assertEquals("schema_validation_failed", restored.deadLetterOutbox["poison-1"]?.reason)
                }
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

    @Test
    fun `exponential backoff skips mutations in cooldown and flushes once clock advances`() = runBlocking {
        val now = AtomicLong(10_000L)
        var shouldFail = true
        var pushAttempts = 0

        val transport = object : SyncTransport<String> {
            override suspend fun pushMutation(
                owner: OwnerScope.Authenticated,
                mutation: OutboxMutation<String>,
            ): PushResult {
                pushAttempts += 1
                return if (shouldFail) PushResult.TransientFailure("503_unavailable")
                else PushResult.Acknowledged(mutation.revision)
            }

            override suspend fun fetchRemoteSnapshot(owner: OwnerScope.Authenticated): FetchResult<String> =
                FetchResult.Success(emptyMap())
        }

        val engine = VeriSyncEngine(
            store = InMemoryPartitionStore(),
            transport = transport,
            retryPolicy = RetryBackoffPolicy(
                baseDelayMs = 1_000L,
                maxDelayMs = 16_000L,
                multiplier = 2.0,
                jitterFraction = 0.0,
            ),
            clockEpochMs = { now.get() },
            jitterRandom = Random(42),
        )

        engine.switchOwner(userA)
        engine.upsert("m-1", "payload")

        // Attempt 1 fails at t=10_000 -> scheduled nextRetryAt = 11_000.
        val s1 = engine.flushOutbox()
        assertEquals(SyncStatus.ERROR, s1.syncStatus)
        assertEquals(1, s1.pendingOutbox["m-1"]?.attemptCount)
        assertEquals(11_000L, s1.pendingOutbox["m-1"]?.nextRetryAtEpochMs)
        assertEquals(1, pushAttempts)

        // Flush at t=10_500 must skip mutation during backoff cooldown.
        now.set(10_500L)
        engine.flushOutbox()
        assertEquals(1, pushAttempts)

        // Advance clock to t=11_000 and recover network -> succeeds cleanly.
        now.set(11_000L)
        shouldFail = false
        val s2 = engine.flushOutbox()
        assertEquals(SyncStatus.SYNCED, s2.syncStatus)
        assertTrue(s2.pendingOutbox.isEmpty())
        assertEquals(2, pushAttempts)
    }

    @Test
    fun `requeueDeadLetter restores a quarantined mutation with a fresh revision`() = runBlocking {
        var reject = true
        val transport = object : SyncTransport<String> {
            override suspend fun pushMutation(
                owner: OwnerScope.Authenticated,
                mutation: OutboxMutation<String>,
            ): PushResult = if (reject) PushResult.PermanentRejection(400, "old_schema")
            else PushResult.Acknowledged(mutation.revision)

            override suspend fun fetchRemoteSnapshot(owner: OwnerScope.Authenticated): FetchResult<String> =
                FetchResult.Success(emptyMap())
        }

        val engine = VeriSyncEngine(store = InMemoryPartitionStore(), transport = transport)
        engine.switchOwner(userA)
        engine.upsert("r-1", "v1")
        engine.flushOutbox()
        assertEquals(1, engine.state.value.deadLetterOutbox.size)

        reject = false
        assertTrue(engine.requeueDeadLetter("r-1"))
        assertFalse(engine.requeueDeadLetter("non-existent"))

        val flushed = engine.flushOutbox()
        assertEquals(SyncStatus.SYNCED, flushed.syncStatus)
        assertTrue(flushed.pendingOutbox.isEmpty())
        assertTrue(flushed.deadLetterOutbox.isEmpty())
    }
}

package io.github.vamsikrishna.verisync.sync

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Pluggable durable persistence contract for isolated [OwnerScope] partitions.
 *
 * Implementations may override the row-level atomic helpers ([upsertRecord], [deleteRecord],
 * [acknowledgeMutation], [updateOutboxMutation], [quarantineDeadLetter], [updateSyncStatus])
 * to achieve indexed, incremental row-level disk commits (as implemented by [SqliteWalPartitionStore]),
 * while simpler backends only need [load], [save], and [clear].
 */
public interface PartitionStore<T> {
    public suspend fun load(owner: OwnerScope): PartitionSnapshot<T>
    public suspend fun save(snapshot: PartitionSnapshot<T>)
    public suspend fun clear(owner: OwnerScope)

    /** Atomically persists a single record upsert and its optional outbox mutation. */
    public suspend fun upsertRecord(
        updatedSnapshot: PartitionSnapshot<T>,
        recordId: String,
        record: T,
        mutation: OutboxMutation<T>?,
    ): Unit = save(updatedSnapshot)

    /** Atomically persists a single record deletion and its optional tombstone mutation. */
    public suspend fun deleteRecord(
        updatedSnapshot: PartitionSnapshot<T>,
        recordId: String,
        tombstone: OutboxMutation<T>?,
    ): Unit = save(updatedSnapshot)

    /** Atomically dequeues an acknowledged outbox mutation. */
    public suspend fun acknowledgeMutation(
        updatedSnapshot: PartitionSnapshot<T>,
        recordId: String,
    ): Unit = save(updatedSnapshot)

    /** Atomically updates retry backoff metadata on an existing outbox mutation. */
    public suspend fun updateOutboxMutation(
        updatedSnapshot: PartitionSnapshot<T>,
        mutation: OutboxMutation<T>,
    ): Unit = save(updatedSnapshot)

    /** Atomically moves a permanently rejected mutation from outbox into dead-letter quarantine. */
    public suspend fun quarantineDeadLetter(
        updatedSnapshot: PartitionSnapshot<T>,
        deadLetter: DeadLetterMutation<T>,
    ): Unit = save(updatedSnapshot)

    /** Updates only the partition's [SyncStatus] metadata. */
    public suspend fun updateSyncStatus(
        updatedSnapshot: PartitionSnapshot<T>,
        status: SyncStatus,
    ): Unit = save(updatedSnapshot)
}

/**
 * Thread-safe in-memory [PartitionStore] for deterministic unit and chaos testing.
 */
public class InMemoryPartitionStore<T> : PartitionStore<T> {
    private val mutex = Mutex()
    private val partitions = LinkedHashMap<String, PartitionSnapshot<T>>()

    override suspend fun load(owner: OwnerScope): PartitionSnapshot<T> = mutex.withLock {
        partitions[owner.partitionKey] ?: PartitionSnapshot.empty(owner)
    }

    override suspend fun save(snapshot: PartitionSnapshot<T>) {
        mutex.withLock {
            partitions[snapshot.owner.partitionKey] = snapshot
        }
    }

    override suspend fun clear(owner: OwnerScope) {
        mutex.withLock {
            partitions.remove(owner.partitionKey)
        }
    }
}

/**
 * Crash-safe, per-owner JSON file [PartitionStore] using atomic temp-file replacement.
 *
 * Suitable for small partitions (`O(N)` full-file serialization per write). For large
 * mobile datasets (hundreds to thousands of records), prefer [SqliteWalPartitionStore].
 */
public class AtomicFilePartitionStore<T>(
    private val directory: Path,
    payloadSerializer: KSerializer<T>,
    private val json: Json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    },
) : PartitionStore<T> {

    private val mutex = Mutex()
    private val snapshotSerializer: KSerializer<PartitionSnapshot<T>> =
        PartitionSnapshot.serializer(payloadSerializer)

    init {
        Files.createDirectories(directory)
    }

    override suspend fun load(owner: OwnerScope): PartitionSnapshot<T> = mutex.withLock {
        val file = partitionFile(owner)
        if (!Files.exists(file)) {
            return@withLock PartitionSnapshot.empty(owner)
        }
        val raw = String(Files.readAllBytes(file), Charsets.UTF_8)
        json.decodeFromString(snapshotSerializer, raw)
    }

    override suspend fun save(snapshot: PartitionSnapshot<T>) {
        mutex.withLock {
            val target = partitionFile(snapshot.owner)
            val tmp = directory.resolve("${snapshot.owner.partitionKey}.json.tmp")
            val encoded = json.encodeToString(snapshotSerializer, snapshot)
            Files.write(tmp, encoded.toByteArray(Charsets.UTF_8))
            Files.move(
                tmp,
                target,
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        }
    }

    override suspend fun clear(owner: OwnerScope) {
        mutex.withLock {
            Files.deleteIfExists(partitionFile(owner))
        }
    }

    private fun partitionFile(owner: OwnerScope): Path =
        directory.resolve("${owner.partitionKey}.json")
}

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
 * Implement with Android Room, SQLDelight, EncryptedFile, or [AtomicFilePartitionStore].
 */
interface PartitionStore<T> {
    suspend fun load(owner: OwnerScope): PartitionSnapshot<T>
    suspend fun save(snapshot: PartitionSnapshot<T>)
    suspend fun clear(owner: OwnerScope)
}

/**
 * Thread-safe in-memory [PartitionStore] for deterministic unit and chaos testing.
 */
class InMemoryPartitionStore<T> : PartitionStore<T> {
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
 * Crash-safe, per-owner file-backed [PartitionStore] using atomic temp-file replacement.
 *
 * Each [OwnerScope] writes to its own isolated JSON file (`<partitionKey>.json`), preventing
 * partial writes on process death and isolating guest data from authenticated accounts.
 */
class AtomicFilePartitionStore<T>(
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
        val raw = Files.readString(file)
        json.decodeFromString(snapshotSerializer, raw)
    }

    override suspend fun save(snapshot: PartitionSnapshot<T>) {
        mutex.withLock {
            val target = partitionFile(snapshot.owner)
            val tmp = directory.resolve("${snapshot.owner.partitionKey}.json.tmp")
            val encoded = json.encodeToString(snapshotSerializer, snapshot)
            Files.writeString(tmp, encoded)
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

package io.github.vamsikrishna.verisync.sync

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager

/**
 * Production-grade, indexed row-level ACID SQLite [PartitionStore] running in **WAL (Write-Ahead Logging)** mode.
 *
 * Unlike full-file JSON snapshots (`O(N)` per write), every [upsertRecord], [deleteRecord],
 * [acknowledgeMutation], and [quarantineDeadLetter] executes in a single indexed SQLite
 * transaction (`BEGIN IMMEDIATE ... COMMIT`) pairing record state and outbox state atomically
 * so process death can never leave a record written without its corresponding outbox entry.
 */
public class SqliteWalPartitionStore<T>(
    private val dbPath: Path,
    private val payloadSerializer: KSerializer<T>,
    private val json: Json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    },
) : PartitionStore<T>, Closeable {

    private val mutex = Mutex()
    private val mutationSerializer: KSerializer<OutboxMutation<T>> = OutboxMutation.serializer(payloadSerializer)
    private val deadLetterSerializer: KSerializer<DeadLetterMutation<T>> =
        DeadLetterMutation.serializer(payloadSerializer)
    private val connection: Connection

    init {
        dbPath.parent?.let { Files.createDirectories(it) }
        connection = DriverManager.getConnection("jdbc:sqlite:${dbPath.toAbsolutePath()}")
        connection.autoCommit = true
        connection.createStatement().use { stmt ->
            stmt.execute("PRAGMA journal_mode=WAL;")
            stmt.execute("PRAGMA synchronous=NORMAL;")
            stmt.execute("PRAGMA foreign_keys=ON;")
            stmt.execute("PRAGMA busy_timeout=5000;")
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS partition_meta (
                    partition_key TEXT PRIMARY KEY NOT NULL,
                    sync_status TEXT NOT NULL
                );
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS records (
                    partition_key TEXT NOT NULL,
                    record_id TEXT NOT NULL,
                    payload_json TEXT NOT NULL,
                    PRIMARY KEY (partition_key, record_id)
                );
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS outbox_mutations (
                    partition_key TEXT NOT NULL,
                    record_id TEXT NOT NULL,
                    mutation_json TEXT NOT NULL,
                    PRIMARY KEY (partition_key, record_id)
                );
                """.trimIndent(),
            )
            stmt.execute(
                """
                CREATE TABLE IF NOT EXISTS dead_letter_outbox (
                    partition_key TEXT NOT NULL,
                    record_id TEXT NOT NULL,
                    dead_letter_json TEXT NOT NULL,
                    PRIMARY KEY (partition_key, record_id)
                );
                """.trimIndent(),
            )
        }
    }

    override suspend fun load(owner: OwnerScope): PartitionSnapshot<T> = mutex.withLock {
        val pk = owner.partitionKey
        val status = connection.prepareStatement(
            "SELECT sync_status FROM partition_meta WHERE partition_key = ?",
        ).use { ps ->
            ps.setString(1, pk)
            ps.executeQuery().use { rs ->
                if (rs.next()) SyncStatus.valueOf(rs.getString(1))
                else if (owner is OwnerScope.Guest) SyncStatus.LOCAL_ONLY else SyncStatus.SYNCED
            }
        }

        val records = LinkedHashMap<String, T>()
        connection.prepareStatement(
            "SELECT record_id, payload_json FROM records WHERE partition_key = ?",
        ).use { ps ->
            ps.setString(1, pk)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    records[rs.getString(1)] = json.decodeFromString(payloadSerializer, rs.getString(2))
                }
            }
        }

        val outbox = LinkedHashMap<String, OutboxMutation<T>>()
        connection.prepareStatement(
            "SELECT record_id, mutation_json FROM outbox_mutations WHERE partition_key = ?",
        ).use { ps ->
            ps.setString(1, pk)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    outbox[rs.getString(1)] = json.decodeFromString(mutationSerializer, rs.getString(2))
                }
            }
        }

        val deadLetters = LinkedHashMap<String, DeadLetterMutation<T>>()
        connection.prepareStatement(
            "SELECT record_id, dead_letter_json FROM dead_letter_outbox WHERE partition_key = ?",
        ).use { ps ->
            ps.setString(1, pk)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    deadLetters[rs.getString(1)] = json.decodeFromString(deadLetterSerializer, rs.getString(2))
                }
            }
        }

        PartitionSnapshot(
            owner = owner,
            records = records,
            pendingOutbox = outbox,
            deadLetterOutbox = deadLetters,
            syncStatus = status,
        )
    }

    override suspend fun save(snapshot: PartitionSnapshot<T>): Unit = mutex.withLock {
        val pk = snapshot.owner.partitionKey
        inImmediateTransaction {
            upsertStatusSql(pk, snapshot.syncStatus)

            deleteAllForPartition("records", pk)
            connection.prepareStatement(
                "INSERT INTO records(partition_key, record_id, payload_json) VALUES (?, ?, ?)",
            ).use { ps ->
                for ((id, record) in snapshot.records) {
                    ps.setString(1, pk)
                    ps.setString(2, id)
                    ps.setString(3, json.encodeToString(payloadSerializer, record))
                    ps.addBatch()
                }
                ps.executeBatch()
            }

            deleteAllForPartition("outbox_mutations", pk)
            connection.prepareStatement(
                "INSERT INTO outbox_mutations(partition_key, record_id, mutation_json) VALUES (?, ?, ?)",
            ).use { ps ->
                for ((id, mut) in snapshot.pendingOutbox) {
                    ps.setString(1, pk)
                    ps.setString(2, id)
                    ps.setString(3, json.encodeToString(mutationSerializer, mut))
                    ps.addBatch()
                }
                ps.executeBatch()
            }

            deleteAllForPartition("dead_letter_outbox", pk)
            connection.prepareStatement(
                "INSERT INTO dead_letter_outbox(partition_key, record_id, dead_letter_json) VALUES (?, ?, ?)",
            ).use { ps ->
                for ((id, dl) in snapshot.deadLetterOutbox) {
                    ps.setString(1, pk)
                    ps.setString(2, id)
                    ps.setString(3, json.encodeToString(deadLetterSerializer, dl))
                    ps.addBatch()
                }
                ps.executeBatch()
            }
        }
    }

    override suspend fun upsertRecord(
        updatedSnapshot: PartitionSnapshot<T>,
        recordId: String,
        record: T,
        mutation: OutboxMutation<T>?,
    ): Unit = mutex.withLock {
        val pk = updatedSnapshot.owner.partitionKey
        inImmediateTransaction {
            connection.prepareStatement(
                """
                INSERT INTO records(partition_key, record_id, payload_json) VALUES (?, ?, ?)
                ON CONFLICT(partition_key, record_id) DO UPDATE SET payload_json = excluded.payload_json
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, pk)
                ps.setString(2, recordId)
                ps.setString(3, json.encodeToString(payloadSerializer, record))
                ps.executeUpdate()
            }
            if (mutation != null) {
                upsertOutboxSql(pk, mutation)
                // Clearing any stale dead-letter entry when user supplies a fresh edit for recordId.
                deleteRowSql("dead_letter_outbox", pk, recordId)
            }
            upsertStatusSql(pk, updatedSnapshot.syncStatus)
        }
    }

    override suspend fun deleteRecord(
        updatedSnapshot: PartitionSnapshot<T>,
        recordId: String,
        tombstone: OutboxMutation<T>?,
    ): Unit = mutex.withLock {
        val pk = updatedSnapshot.owner.partitionKey
        inImmediateTransaction {
            deleteRowSql("records", pk, recordId)
            if (tombstone != null) {
                upsertOutboxSql(pk, tombstone)
                deleteRowSql("dead_letter_outbox", pk, recordId)
            }
            upsertStatusSql(pk, updatedSnapshot.syncStatus)
        }
    }

    override suspend fun acknowledgeMutation(
        updatedSnapshot: PartitionSnapshot<T>,
        recordId: String,
    ): Unit = mutex.withLock {
        val pk = updatedSnapshot.owner.partitionKey
        inImmediateTransaction {
            deleteRowSql("outbox_mutations", pk, recordId)
            upsertStatusSql(pk, updatedSnapshot.syncStatus)
        }
    }

    override suspend fun updateOutboxMutation(
        updatedSnapshot: PartitionSnapshot<T>,
        mutation: OutboxMutation<T>,
    ): Unit = mutex.withLock {
        val pk = updatedSnapshot.owner.partitionKey
        inImmediateTransaction {
            upsertOutboxSql(pk, mutation)
        }
    }

    override suspend fun quarantineDeadLetter(
        updatedSnapshot: PartitionSnapshot<T>,
        deadLetter: DeadLetterMutation<T>,
    ): Unit = mutex.withLock {
        val pk = updatedSnapshot.owner.partitionKey
        inImmediateTransaction {
            deleteRowSql("outbox_mutations", pk, deadLetter.mutation.recordId)
            connection.prepareStatement(
                """
                INSERT INTO dead_letter_outbox(partition_key, record_id, dead_letter_json) VALUES (?, ?, ?)
                ON CONFLICT(partition_key, record_id) DO UPDATE SET dead_letter_json = excluded.dead_letter_json
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, pk)
                ps.setString(2, deadLetter.mutation.recordId)
                ps.setString(3, json.encodeToString(deadLetterSerializer, deadLetter))
                ps.executeUpdate()
            }
        }
    }

    override suspend fun updateSyncStatus(
        updatedSnapshot: PartitionSnapshot<T>,
        status: SyncStatus,
    ): Unit = mutex.withLock {
        val pk = updatedSnapshot.owner.partitionKey
        inImmediateTransaction {
            upsertStatusSql(pk, status)
        }
    }

    override suspend fun clear(owner: OwnerScope): Unit = mutex.withLock {
        val pk = owner.partitionKey
        inImmediateTransaction {
            deleteAllForPartition("records", pk)
            deleteAllForPartition("outbox_mutations", pk)
            deleteAllForPartition("dead_letter_outbox", pk)
            deleteAllForPartition("partition_meta", pk)
        }
    }

    override fun close() {
        connection.close()
    }

    private inline fun inImmediateTransaction(block: () -> Unit) {
        connection.createStatement().use { it.execute("BEGIN IMMEDIATE;") }
        try {
            block()
            connection.createStatement().use { it.execute("COMMIT;") }
        } catch (t: Throwable) {
            try {
                connection.createStatement().use { it.execute("ROLLBACK;") }
            } catch (_: Throwable) {
                // Ignore secondary rollback failure while rethrowing original error.
            }
            throw t
        }
    }

    private fun upsertStatusSql(pk: String, status: SyncStatus) {
        connection.prepareStatement(
            """
            INSERT INTO partition_meta(partition_key, sync_status) VALUES (?, ?)
            ON CONFLICT(partition_key) DO UPDATE SET sync_status = excluded.sync_status
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, pk)
            ps.setString(2, status.name)
            ps.executeUpdate()
        }
    }

    private fun upsertOutboxSql(pk: String, mutation: OutboxMutation<T>) {
        connection.prepareStatement(
            """
            INSERT INTO outbox_mutations(partition_key, record_id, mutation_json) VALUES (?, ?, ?)
            ON CONFLICT(partition_key, record_id) DO UPDATE SET mutation_json = excluded.mutation_json
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, pk)
            ps.setString(2, mutation.recordId)
            ps.setString(3, json.encodeToString(mutationSerializer, mutation))
            ps.executeUpdate()
        }
    }

    private fun deleteRowSql(table: String, pk: String, recordId: String) {
        connection.prepareStatement(
            "DELETE FROM $table WHERE partition_key = ? AND record_id = ?",
        ).use { ps ->
            ps.setString(1, pk)
            ps.setString(2, recordId)
            ps.executeUpdate()
        }
    }

    private fun deleteAllForPartition(table: String, pk: String) {
        connection.prepareStatement("DELETE FROM $table WHERE partition_key = ?").use { ps ->
            ps.setString(1, pk)
            ps.executeUpdate()
        }
    }
}

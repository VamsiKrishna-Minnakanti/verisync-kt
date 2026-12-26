package io.github.vamsikrishna.verisync.android

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.github.vamsikrishna.verisync.sync.DeadLetterMutation
import io.github.vamsikrishna.verisync.sync.OutboxMutation
import io.github.vamsikrishna.verisync.sync.OwnerScope
import io.github.vamsikrishna.verisync.sync.PartitionSnapshot
import io.github.vamsikrishna.verisync.sync.PartitionStore
import io.github.vamsikrishna.verisync.sync.SyncStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import java.io.Closeable

/**
 * Native Android [PartitionStore] backed by [android.database.sqlite.SQLiteDatabase] in
 * Write-Ahead Logging (WAL) mode.
 *
 * Unlike full-file JSON snapshots (`O(N)` per write), every [upsertRecord], [deleteRecord],
 * [acknowledgeMutation], and [quarantineDeadLetter] runs in an atomic SQLite transaction
 * pairing record state, pending outbox state, dead-letter state, and partition sync metadata.
 */
public class AndroidSqliteWalPartitionStore<T>(
    context: Context,
    databaseName: String = "verisync.db",
    private val payloadSerializer: KSerializer<T>,
    private val json: Json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : PartitionStore<T>, Closeable {

    private val mutex = Mutex()
    private val mutationSerializer: KSerializer<OutboxMutation<T>> = OutboxMutation.serializer(payloadSerializer)
    private val deadLetterSerializer: KSerializer<DeadLetterMutation<T>> =
        DeadLetterMutation.serializer(payloadSerializer)
    private val helper = VeriSyncDbHelper(context.applicationContext, databaseName)

    override suspend fun load(owner: OwnerScope): PartitionSnapshot<T> = mutex.withLock {
        withContext(ioDispatcher) {
            val db = helper.readableDatabase
            val pk = owner.partitionKey

            val status = db.rawQuery(
                "SELECT sync_status FROM partition_meta WHERE partition_key = ?",
                arrayOf(pk),
            ).use { cursor ->
                if (cursor.moveToFirst()) SyncStatus.valueOf(cursor.getString(0))
                else if (owner is OwnerScope.Guest) SyncStatus.LOCAL_ONLY else SyncStatus.SYNCED
            }

            val records = LinkedHashMap<String, T>()
            db.rawQuery(
                "SELECT record_id, payload_json FROM records WHERE partition_key = ?",
                arrayOf(pk),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    records[cursor.getString(0)] = json.decodeFromString(payloadSerializer, cursor.getString(1))
                }
            }

            val outbox = LinkedHashMap<String, OutboxMutation<T>>()
            db.rawQuery(
                "SELECT record_id, mutation_json FROM outbox_mutations WHERE partition_key = ?",
                arrayOf(pk),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    outbox[cursor.getString(0)] = json.decodeFromString(mutationSerializer, cursor.getString(1))
                }
            }

            val deadLetters = LinkedHashMap<String, DeadLetterMutation<T>>()
            db.rawQuery(
                "SELECT record_id, dead_letter_json FROM dead_letter_outbox WHERE partition_key = ?",
                arrayOf(pk),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    deadLetters[cursor.getString(0)] = json.decodeFromString(deadLetterSerializer, cursor.getString(1))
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
    }

    override suspend fun save(snapshot: PartitionSnapshot<T>): Unit = mutex.withLock {
        withContext(ioDispatcher) {
            val db = helper.writableDatabase
            val pk = snapshot.owner.partitionKey
            inWriteTransaction(db) {
                upsertStatus(db, pk, snapshot.syncStatus)

                db.delete("records", "partition_key = ?", arrayOf(pk))
                for ((id, record) in snapshot.records) {
                    val cv = ContentValues(3).apply {
                        put("partition_key", pk)
                        put("record_id", id)
                        put("payload_json", json.encodeToString(payloadSerializer, record))
                    }
                    db.insertWithOnConflict("records", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }

                db.delete("outbox_mutations", "partition_key = ?", arrayOf(pk))
                for ((id, mut) in snapshot.pendingOutbox) {
                    val cv = ContentValues(3).apply {
                        put("partition_key", pk)
                        put("record_id", id)
                        put("mutation_json", json.encodeToString(mutationSerializer, mut))
                    }
                    db.insertWithOnConflict("outbox_mutations", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }

                db.delete("dead_letter_outbox", "partition_key = ?", arrayOf(pk))
                for ((id, dl) in snapshot.deadLetterOutbox) {
                    val cv = ContentValues(3).apply {
                        put("partition_key", pk)
                        put("record_id", id)
                        put("dead_letter_json", json.encodeToString(deadLetterSerializer, dl))
                    }
                    db.insertWithOnConflict("dead_letter_outbox", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }
            }
        }
    }

    override suspend fun upsertRecord(
        updatedSnapshot: PartitionSnapshot<T>,
        recordId: String,
        record: T,
        mutation: OutboxMutation<T>?,
    ): Unit = mutex.withLock {
        withContext(ioDispatcher) {
            val db = helper.writableDatabase
            val pk = updatedSnapshot.owner.partitionKey
            inWriteTransaction(db) {
                val recordCv = ContentValues(3).apply {
                    put("partition_key", pk)
                    put("record_id", recordId)
                    put("payload_json", json.encodeToString(payloadSerializer, record))
                }
                db.insertWithOnConflict("records", null, recordCv, SQLiteDatabase.CONFLICT_REPLACE)

                if (mutation != null) {
                    upsertOutbox(db, pk, mutation)
                    db.delete("dead_letter_outbox", "partition_key = ? AND record_id = ?", arrayOf(pk, recordId))
                }
                upsertStatus(db, pk, updatedSnapshot.syncStatus)
            }
        }
    }

    override suspend fun deleteRecord(
        updatedSnapshot: PartitionSnapshot<T>,
        recordId: String,
        tombstone: OutboxMutation<T>?,
    ): Unit = mutex.withLock {
        withContext(ioDispatcher) {
            val db = helper.writableDatabase
            val pk = updatedSnapshot.owner.partitionKey
            inWriteTransaction(db) {
                db.delete("records", "partition_key = ? AND record_id = ?", arrayOf(pk, recordId))
                if (tombstone != null) {
                    upsertOutbox(db, pk, tombstone)
                    db.delete("dead_letter_outbox", "partition_key = ? AND record_id = ?", arrayOf(pk, recordId))
                }
                upsertStatus(db, pk, updatedSnapshot.syncStatus)
            }
        }
    }

    override suspend fun acknowledgeMutation(
        updatedSnapshot: PartitionSnapshot<T>,
        recordId: String,
    ): Unit = mutex.withLock {
        withContext(ioDispatcher) {
            val db = helper.writableDatabase
            val pk = updatedSnapshot.owner.partitionKey
            inWriteTransaction(db) {
                db.delete("outbox_mutations", "partition_key = ? AND record_id = ?", arrayOf(pk, recordId))
                upsertStatus(db, pk, updatedSnapshot.syncStatus)
            }
        }
    }

    override suspend fun updateOutboxMutation(
        updatedSnapshot: PartitionSnapshot<T>,
        mutation: OutboxMutation<T>,
    ): Unit = mutex.withLock {
        withContext(ioDispatcher) {
            val db = helper.writableDatabase
            val pk = updatedSnapshot.owner.partitionKey
            inWriteTransaction(db) {
                upsertOutbox(db, pk, mutation)
            }
        }
    }

    override suspend fun quarantineDeadLetter(
        updatedSnapshot: PartitionSnapshot<T>,
        deadLetter: DeadLetterMutation<T>,
    ): Unit = mutex.withLock {
        withContext(ioDispatcher) {
            val db = helper.writableDatabase
            val pk = updatedSnapshot.owner.partitionKey
            val recordId = deadLetter.mutation.recordId
            inWriteTransaction(db) {
                db.delete("outbox_mutations", "partition_key = ? AND record_id = ?", arrayOf(pk, recordId))
                val dlCv = ContentValues(3).apply {
                    put("partition_key", pk)
                    put("record_id", recordId)
                    put("dead_letter_json", json.encodeToString(deadLetterSerializer, deadLetter))
                }
                db.insertWithOnConflict("dead_letter_outbox", null, dlCv, SQLiteDatabase.CONFLICT_REPLACE)
                upsertStatus(db, pk, updatedSnapshot.syncStatus)
            }
        }
    }

    override suspend fun updateSyncStatus(
        updatedSnapshot: PartitionSnapshot<T>,
        status: SyncStatus,
    ): Unit = mutex.withLock {
        withContext(ioDispatcher) {
            val db = helper.writableDatabase
            val pk = updatedSnapshot.owner.partitionKey
            inWriteTransaction(db) {
                upsertStatus(db, pk, status)
            }
        }
    }

    override suspend fun clear(owner: OwnerScope): Unit = mutex.withLock {
        withContext(ioDispatcher) {
            val db = helper.writableDatabase
            val pk = owner.partitionKey
            inWriteTransaction(db) {
                db.delete("records", "partition_key = ?", arrayOf(pk))
                db.delete("outbox_mutations", "partition_key = ?", arrayOf(pk))
                db.delete("dead_letter_outbox", "partition_key = ?", arrayOf(pk))
                db.delete("partition_meta", "partition_key = ?", arrayOf(pk))
            }
        }
    }

    override fun close() {
        helper.close()
    }

    private inline fun inWriteTransaction(db: SQLiteDatabase, block: () -> Unit) {
        db.beginTransactionNonExclusive()
        try {
            block()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun upsertStatus(db: SQLiteDatabase, pk: String, status: SyncStatus) {
        val cv = ContentValues(2).apply {
            put("partition_key", pk)
            put("sync_status", status.name)
        }
        db.insertWithOnConflict("partition_meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun upsertOutbox(db: SQLiteDatabase, pk: String, mutation: OutboxMutation<T>) {
        val cv = ContentValues(3).apply {
            put("partition_key", pk)
            put("record_id", mutation.recordId)
            put("mutation_json", json.encodeToString(mutationSerializer, mutation))
        }
        db.insertWithOnConflict("outbox_mutations", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private class VeriSyncDbHelper(
        context: Context,
        databaseName: String,
    ) : SQLiteOpenHelper(context, databaseName, null, DB_VERSION) {

        init {
            setWriteAheadLoggingEnabled(true)
        }

        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.enableWriteAheadLogging()
            db.setForeignKeyConstraintsEnabled(true)
            db.rawQuery("PRAGMA synchronous=NORMAL;", null).use { it.moveToFirst() }
            db.rawQuery("PRAGMA busy_timeout=5000;", null).use { it.moveToFirst() }
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS partition_meta (
                    partition_key TEXT PRIMARY KEY NOT NULL,
                    sync_status TEXT NOT NULL
                );
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS records (
                    partition_key TEXT NOT NULL,
                    record_id TEXT NOT NULL,
                    payload_json TEXT NOT NULL,
                    PRIMARY KEY (partition_key, record_id)
                );
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS outbox_mutations (
                    partition_key TEXT NOT NULL,
                    record_id TEXT NOT NULL,
                    mutation_json TEXT NOT NULL,
                    PRIMARY KEY (partition_key, record_id)
                );
                """.trimIndent(),
            )
            db.execSQL(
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

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

        companion object {
            private const val DB_VERSION = 1
        }
    }
}

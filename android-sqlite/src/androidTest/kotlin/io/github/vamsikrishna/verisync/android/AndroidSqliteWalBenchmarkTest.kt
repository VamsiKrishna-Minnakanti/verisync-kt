package io.github.vamsikrishna.verisync.android

import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.vamsikrishna.verisync.sync.AtomicFilePartitionStore
import io.github.vamsikrishna.verisync.sync.FetchResult
import io.github.vamsikrishna.verisync.sync.OutboxMutation
import io.github.vamsikrishna.verisync.sync.OwnerScope
import io.github.vamsikrishna.verisync.sync.PartitionSnapshot
import io.github.vamsikrishna.verisync.sync.PartitionStore
import io.github.vamsikrishna.verisync.sync.PushResult
import io.github.vamsikrishna.verisync.sync.SyncStatus
import io.github.vamsikrishna.verisync.sync.SyncTransport
import io.github.vamsikrishna.verisync.sync.VeriSyncEngine
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class AndroidSqliteWalBenchmarkTest {

    @Serializable
    data class BenchRecord(val title: String, val value: Int)

    @Test
    fun androidSqliteWalRestartAndDeadLetterIntegrity() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "verisync_integrity_${System.currentTimeMillis()}.db"
        context.deleteDatabase(dbName)

        val transport = object : SyncTransport<BenchRecord> {
            override suspend fun pushMutation(
                owner: OwnerScope.Authenticated,
                mutation: OutboxMutation<BenchRecord>,
            ): PushResult =
                if (mutation.recordId == "bad-1") {
                    PushResult.PermanentRejection(httpStatus = 422, reason = "Invalid schema")
                } else {
                    PushResult.Acknowledged(mutation.revision)
                }

            override suspend fun fetchRemoteSnapshot(
                owner: OwnerScope.Authenticated,
            ): FetchResult<BenchRecord> =
                FetchResult.Success(emptyMap())
        }

        val store1 = AndroidSqliteWalPartitionStore(context, dbName, BenchRecord.serializer())
        val engine = VeriSyncEngine(store = store1, transport = transport)
        engine.switchOwner(OwnerScope.Authenticated("android-user"))
        engine.upsert("bad-1", BenchRecord("Invalid", -1))
        engine.upsert("good-1", BenchRecord("Valid", 420))
        engine.flushOutbox(ignoreBackoff = true)
        store1.close()

        val store2 = AndroidSqliteWalPartitionStore(context, dbName, BenchRecord.serializer())
        val loaded = store2.load(OwnerScope.Authenticated("android-user"))
        store2.close()
        context.deleteDatabase(dbName)

        assertEquals(420, loaded.records["good-1"]?.value)
        assertTrue(loaded.pendingOutbox.isEmpty())
        assertEquals(422, loaded.deadLetterOutbox["bad-1"]?.httpStatus)
    }

    @Test
    fun benchmarkJsonSnapshotsVsAndroidSqliteWalAt500Records() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val jsonDir = File(context.cacheDir, "verisync_json_bench_${System.currentTimeMillis()}")
        jsonDir.mkdirs()
        val dbName = "verisync_wal_bench_${System.currentTimeMillis()}.db"
        context.deleteDatabase(dbName)

        val owner = OwnerScope.Authenticated("bench-android")
        val initialRecords = LinkedHashMap<String, BenchRecord>(500).apply {
            for (i in 0 until 500) {
                put("rec-$i", BenchRecord("Item $i", i * 10))
            }
        }
        val initialSnapshot = PartitionSnapshot(
            owner = owner,
            records = initialRecords,
            syncStatus = SyncStatus.SYNCED,
        )

        val jsonStore = AtomicFilePartitionStore(jsonDir.toPath(), BenchRecord.serializer())
        val walStore = AndroidSqliteWalPartitionStore(context, dbName, BenchRecord.serializer())
        jsonStore.save(initialSnapshot)
        walStore.save(initialSnapshot)

        suspend fun measureStore(store: PartitionStore<BenchRecord>): Pair<Double, Double> {
            var snap = initialSnapshot
            for (i in 0 until 20) {
                val id = "rec-${i % 500}"
                val rec = BenchRecord("Warmup $i", i)
                val mut = OutboxMutation(id, "warm-$i", owner, rec, i.toLong())
                snap = snap.copy(
                    records = snap.records + (id to rec),
                    pendingOutbox = snap.pendingOutbox + (id to mut),
                    syncStatus = SyncStatus.SYNCING,
                )
                store.upsertRecord(snap, id, rec, mut)
            }
            val timingsUs = DoubleArray(100)
            for (i in 0 until 100) {
                val id = "rec-${(i + 50) % 500}"
                val rec = BenchRecord("Timed $i", i + 1000)
                val mut = OutboxMutation(id, "timed-$i", owner, rec, i.toLong())
                snap = snap.copy(
                    records = snap.records + (id to rec),
                    pendingOutbox = snap.pendingOutbox + (id to mut),
                    syncStatus = SyncStatus.SYNCING,
                )
                val t0 = System.nanoTime()
                store.upsertRecord(snap, id, rec, mut)
                timingsUs[i] = (System.nanoTime() - t0) / 1_000.0
            }
            timingsUs.sort()
            return timingsUs[50] to timingsUs[99]
        }

        val (jsonP50, jsonP99) = measureStore(jsonStore)
        val (walP50, walP99) = measureStore(walStore)
        walStore.close()
        context.deleteDatabase(dbName)
        jsonDir.deleteRecursively()

        val speedup = jsonP50 / walP50
        val report = String.format(
            "ANDROID_BENCHMARK_RESULT device=%s api=%d json_p50=%.2f us json_p99=%.2f us wal_p50=%.2f us wal_p99=%.2f us speedup=%.2fx",
            Build.MODEL,
            Build.VERSION.SDK_INT,
            jsonP50,
            jsonP99,
            walP50,
            walP99,
            speedup,
        )
        Log.i("VeriSyncBenchmark", report)
        println(report)
        assertTrue("Expected WAL p50 ($walP50 us) < JSON p50 ($jsonP50 us)", walP50 < jsonP50)
    }
}

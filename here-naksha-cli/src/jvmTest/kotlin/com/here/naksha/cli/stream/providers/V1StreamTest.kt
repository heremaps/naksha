package com.here.naksha.cli.stream.providers

import com.here.naksha.cli.stream.StorageProviders
import com.here.naksha.cli.stream.SyncService
import naksha.base.Id
import naksha.base.NakshaError
import naksha.base.NakshaException
import naksha.base.Platform
import naksha.model.IStreamSession
import naksha.model.Naksha
import naksha.model.NakshaContext
import naksha.model.SessionOptions
import naksha.model.objects.NakshaStorage
import naksha.model.streaming.Stream
import naksha.model.streaming.StreamChunk
import naksha.model.streaming.StreamException
import naksha.model.streaming.StreamRequest
import naksha.model.streaming.StreamRequestBuilder
import naksha.psql.PgConfig
import naksha.psql.PgInstanceConfig
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class V1StreamTest {
    companion object {
        private lateinit var master: PgInstanceConfig

        @JvmStatic
        @BeforeAll
        fun database() {
            NakshaContext.currentContext().withAppId("v1-stream-test")
            master = System.getenv("NAKSHA_TEST_PSQL_DB_URL")?.let { PgInstanceConfig.fromUri(it) } ?: run {
                val storage = Naksha.useStorage(NakshaStorage.fromJSON("""{"id":"${Platform.getTestStorageId()}","className":"naksha.psql.PsqlTestStorage"}"""))
                Platform.proxy(storage.config.platformObject(), PgConfig::class).master
            }
            connect().use { it.createStatement().use { st -> st.execute("CREATE EXTENSION IF NOT EXISTS postgis") } }
        }

        private fun connect(): Connection =
            DriverManager.getConnection("jdbc:postgresql://${master.host}:${master.port}/${master.db}?sslmode=disable", master.user, master.password)
    }

    private val options = SessionOptions.from(NakshaContext.currentContext())
    private val quickRecovery = options.copyWithTimeouts(stmtTimeout = 500)
    private val schema = "v1stream_" + UUID.randomUUID().toString().replace("-", "")
    private lateinit var space: V1Space

    @BeforeEach
    fun createSchema() {
        connect().use { it.createStatement().use { st -> st.execute("CREATE SCHEMA $schema") } }
        space = V1Space("data")
    }

    @AfterEach
    fun dropSchema() {
        connect().use { it.createStatement().use { st -> st.execute("DROP SCHEMA IF EXISTS $schema CASCADE") } }
    }

    inner class V1Space(val table: String, history: Boolean = true, private val splits: List<Long> = emptyList()) {
        private var nextI = 1L
        private val versions = HashMap<String, Int>()
        private var currentTxn: String? = null
        var history = history
            set(value) {
                if (value) createHistory()
                field = value
            }

        init {
            sql("CREATE TABLE $schema.$table (jsondata jsonb, geo geometry(GeometryZ, 4326), i int8 NOT NULL)")
            if (history) createHistory()
        }

        private fun createHistory() {
            sql("CREATE TABLE IF NOT EXISTS $schema.${table}_hst (jsondata jsonb, geo geometry(GeometryZ, 4326), i int8 NOT NULL) PARTITION BY RANGE (i)")
            if (splits.isEmpty()) {
                sql("CREATE TABLE IF NOT EXISTS $schema.${table}_hst_all PARTITION OF $schema.${table}_hst FOR VALUES FROM (MINVALUE) TO (MAXVALUE)")
                return
            }
            val bounds = splits.map { "($it)" } + "(MAXVALUE)"
            for (n in splits.indices) {
                sql("CREATE TABLE $schema.${table}_hst_p$n PARTITION OF $schema.${table}_hst FOR VALUES FROM ${bounds[n]} TO ${bounds[n + 1]}")
            }
        }

        private fun sql(sql: String) = connect().use { it.createStatement().use { st -> st.execute(sql) } }

        private fun state(id: String, action: String, deleted: Boolean = false): Pair<String, Long> {
            val i = nextI++
            val version = versions.merge(id, 1, Int::plus)!!
            val json = """{"id":"$id","type":"Feature","momType":"Task","properties":{"name":"$id-$version","@ns:com:here:xyz":{"action":"$action",""" +
                """"version":$version,"deleted":$deleted,"tags":["isocc_usa","@admin4_port orchard"],"uuid":"${UUID.randomUUID()}",""" +
                """"puuid":"${UUID.randomUUID()}","txn":"${currentTxn ?: UUID.randomUUID()}","createdAt":1,"updatedAt":$i}}}"""
            return json to i
        }

        private fun toHistory(json: String, i: Long, z: Double = 0.0) {
            if (history) write("INSERT INTO $schema.${table}_hst (jsondata, geo, i) VALUES (?::jsonb, ST_SetSRID(ST_MakePoint(13.4, 52.5, ?), 4326), ?)", json, z, i)
        }

        fun create(id: String, z: Double = 0.0) {
            val (json, i) = state(id, "CREATE")
            write("INSERT INTO $schema.$table (jsondata, geo, i) VALUES (?::jsonb, ST_SetSRID(ST_MakePoint(13.4, 52.5, ?), 4326), ?)", json, z, i)
            toHistory(json, i, z)
        }

        fun update(id: String, deleted: Boolean = false) {
            val (json, i) = state(id, "UPDATE", deleted)
            write("UPDATE $schema.$table SET jsondata = ?::jsonb, i = ? WHERE jsondata->>'id' = ?", json, i, id)
            toHistory(json, i)
        }

        fun softDelete(id: String) = update(id, deleted = true)

        fun txn(txn: String = UUID.randomUUID().toString(), block: () -> Unit): String {
            currentTxn = txn
            try {
                block()
            } finally {
                currentTxn = null
            }
            return txn
        }

        fun commit(vararg txns: String) {
            sql(
                "CREATE SCHEMA IF NOT EXISTS xyz_config; CREATE TABLE IF NOT EXISTS xyz_config.transactions (i BIGSERIAL PRIMARY KEY NOT NULL, " +
                    "txid int8 NOT NULL, txi int8 NOT NULL, txts timestamptz NOT NULL, txn uuid NOT NULL, \"schema\" text COLLATE \"C\" NOT NULL, " +
                    "\"table\" text COLLATE \"C\" NOT NULL, commit_msg text COLLATE \"C\", commit_json jsonb, space text COLLATE \"C\", id int8, ts timestamptz)"
            )
            for (txn in txns) {
                write(
                    "INSERT INTO xyz_config.transactions (txid, txi, txts, txn, \"schema\", \"table\", id) VALUES (0, 0, now(), ?::uuid, ?, ?, " +
                        "(SELECT coalesce(max(id), 0) + 1 FROM xyz_config.transactions))", txn, schema, table
                )
            }
        }

        fun skip(count: Long) {
            nextI += count
        }

        fun delete(id: String) {
            val (json, i) = state(id, "DELETE")
            write("DELETE FROM $schema.$table WHERE jsondata->>'id' = ?", id)
            toHistory(json, i)
        }
    }

    private fun write(sql: String, vararg params: Any) {
        connect().use { c ->
            c.prepareStatement(sql).use { ps ->
                params.forEachIndexed { n, p -> ps.setObject(n + 1, p) }
                ps.executeUpdate()
            }
        }
    }

    private fun session(options: SessionOptions = this.options): IStreamSession {
        val builder = StorageProviders.load().get("naksha-v1").newConfigBuilder()
        listOf(master.host, master.db, master.port.toString(), master.user, master.password).forEach(builder::answer)
        return StorageProviders.load().get("naksha-v1").getStorage(builder.build()).newStreamSession(options)
    }

    private fun request(history: Boolean, deleted: Boolean, chunkSize: Int = 100, table: String = "data"): StreamRequest =
        StreamRequestBuilder("v1", schema, table).withQueryHistory(history).withQueryDeleted(deleted).withChunkSize(chunkSize).build()

    private fun ack(chunk: StreamChunk) {
        chunk.setTargets(1)
        chunk.acknowledge()
    }

    private fun chunks(stream: Stream): List<List<String>> {
        val result = ArrayList<List<String>>()
        while (stream.hasNext()) {
            val chunk = stream.next()
            result.add(chunk.tuples.map { it.id.toString() })
            ack(chunk)
        }
        return result
    }

    private fun read(request: StreamRequest): List<List<String>> = session().read(request).use { chunks(it) }

    private fun actions(request: StreamRequest): List<String> = session().read(request).use { stream ->
        val result = ArrayList<String>()
        while (stream.hasNext()) {
            val chunk = stream.next()
            chunk.tuples.forEach { result.add("${it.id}:${it.action}") }
            ack(chunk)
        }
        result
    }

    private fun scenario() {
        space.txn { listOf("a", "b", "c").forEach(space::create) }
        space.txn {
            space.update("a")
            space.delete("b")
        }
        space.txn { space.create("d") }
        space.txn { space.delete("d") }
        space.txn { space.create("d") }
    }

    @Test
    fun readsTheLatestStateInOrderOfI() {
        scenario()
        session().read(request(history = false, deleted = false)).use { stream ->
            val chunk = stream.next()
            assertEquals(listOf("c", "a", "d"), chunk.tuples.map { it.id.toString() })
            val a = chunk.tuples[1]
            assertEquals(-1L, a.version)
            val feature = a.feature as Map<*, *>
            assertEquals("a-2", (feature["properties"] as Map<*, *>)["name"])
            val geometry = feature["geometry"] as Map<*, *>
            assertEquals("Point", geometry["type"])
            assertEquals(listOf(13.4, 52.5, 0.0), (geometry["coordinates"] as List<*>).map { (it as Number).toDouble() })
            ack(chunk)
            assertFalse(stream.hasNext())
        }
    }

    @Test
    fun leavesHardDeletedFeaturesOutOfTheLatestState() {
        scenario()
        assertEquals(listOf(listOf("c", "a", "d")), read(request(history = false, deleted = true)))
    }

    @Test
    fun readsTheLatestStateAcrossSparseRangesOfI() {
        space.create("a")
        space.skip(250_000)
        space.create("b")
        space.skip(30_000_000)
        space.create("c")
        space.update("a")
        assertEquals(listOf(listOf("b", "c", "a")), read(request(history = false, deleted = false)))
        assertEquals(listOf(listOf("a"), listOf("b"), listOf("c"), listOf("a")), read(request(history = true, deleted = true)))
    }

    @Test
    fun readsTheHistoryPartitionByPartitionAndRecoversAtATransaction() {
        val split = V1Space("split", splits = listOf(0, 5))
        split.txn {
            split.create("a")
            split.create("b")
        }
        split.txn {
            split.create("c")
            split.update("a")
        }
        val t3 = split.txn { split.update("b") }
        split.txn {
            split.create("d")
            split.update("a")
        }
        val all = read(request(history = true, deleted = true, chunkSize = 1, table = "split"))
        assertEquals(listOf(listOf("a", "b"), listOf("c", "a"), listOf("b"), listOf("d", "a")), all)

        val stream = session(quickRecovery).read(request(history = true, deleted = true, table = "split"))
        ack(stream.next())
        ack(stream.next())
        stream.next()
        val recovery = stream.getRecoveryRequest()
        assertEquals("split_hst_p1", recovery.getRaw(V1Stream.PART))
        assertEquals(t3, recovery.getRaw(V1Stream.TXN))
        assertNull(recovery.getRaw(V1Stream.AFTER))
        stream.closeForRecovery()
        assertEquals(listOf(listOf("b"), listOf("d", "a")), read(recovery))
    }

    @Test
    fun readsTransactionsInTheOrderTheyWereCommitted() {
        val t1 = space.txn { space.create("a") }
        val t2 = space.txn { space.create("c") }
        space.txn(t1) { space.create("b") }
        assertEquals(listOf(listOf("a", "b"), listOf("c")), read(request(history = true, deleted = true)))
        space.commit(t2, t1)
        assertEquals(listOf(listOf("c"), listOf("a", "b")), read(request(history = true, deleted = true)))
    }

    @Test
    fun splitsATransactionChangingAFeatureTwiceAndRecoversInsideIt() {
        val t = space.txn {
            space.create("a")
            space.update("a")
            space.create("b")
        }
        assertEquals(listOf(listOf("a"), listOf("a", "b")), read(request(history = true, deleted = true)))

        val stream = session(quickRecovery).read(request(history = true, deleted = true))
        ack(stream.next())
        stream.next()
        val recovery = stream.getRecoveryRequest()
        assertEquals(t, recovery.getRaw(V1Stream.TXN))
        assertEquals(1L, (recovery.getRaw(V1Stream.AFTER) as Number).toLong())
        stream.closeForRecovery()
        assertEquals(listOf(listOf("a", "b")), read(recovery))
    }

    @Test
    fun readsTheHistoryAsOneChunkPerTransaction() {
        scenario()
        assertEquals(listOf(listOf("a", "b", "c"), listOf("a", "b"), listOf("d"), listOf("d"), listOf("d")), read(request(history = true, deleted = true)))
    }

    @Test
    fun skipsDeletesInTheHistoryWhenNotAskedFor() {
        scenario()
        assertEquals(listOf(listOf("a", "b", "c"), listOf("a"), listOf("d"), listOf("d")), read(request(history = true, deleted = false)))
    }

    @Test
    fun marksTheActionOfEveryState() {
        scenario()
        assertEquals(
            listOf("a:CREATE", "b:CREATE", "c:CREATE", "a:UPDATE", "b:DELETE", "d:CREATE", "d:DELETE", "d:CREATE"),
            actions(request(history = true, deleted = true)),
        )
        assertEquals(listOf("c:CREATE", "a:UPDATE", "d:CREATE"), actions(request(history = false, deleted = true)))
    }

    @Test
    fun readsRowsWrittenBeforeTheHistoryWasEnabledFromTheTable() {
        val late = V1Space("late", history = false)
        late.create("p")
        late.create("q")
        late.history = true
        late.update("p")
        late.create("r")
        assertEquals(listOf(listOf("q"), listOf("p"), listOf("r")), read(request(history = true, deleted = true, table = "late")))
    }

    @Test
    fun readsTheTableWhenThereIsNoHistory() {
        val plain = V1Space("plain", history = false)
        plain.create("x")
        plain.create("y")
        plain.update("x")
        assertEquals(listOf(listOf("y", "x")), read(request(history = true, deleted = true, table = "plain")))
    }

    @Test
    fun treatsSoftDeletedFeaturesAsDeleted() {
        listOf("a", "b", "c").forEach(space::create)
        space.softDelete("b")
        assertEquals(listOf(listOf("a", "c")), read(request(history = false, deleted = false)))
        assertEquals(listOf(listOf("a", "c", "b")), read(request(history = false, deleted = true)))
        assertEquals(listOf(listOf("a"), listOf("b"), listOf("c")), read(request(history = true, deleted = false)))
        assertEquals(listOf(listOf("a"), listOf("b"), listOf("c"), listOf("b")), read(request(history = true, deleted = true)))
        assertEquals(listOf("a:CREATE", "c:CREATE", "b:DELETE"), actions(request(history = false, deleted = true)))
    }

    @Test
    fun keepsTheShapeOfRealV1Features() {
        val urn = "urn:here::here:maptask:jira_id_PCI_FUI-163228"
        space.create(urn, z = 7.25)
        space.create("P3Cg2mzZIjSZuCfm", z = Double.NaN)
        session().read(request(history = false, deleted = false)).use { stream ->
            val chunk = stream.next()
            assertEquals(listOf(urn, "P3Cg2mzZIjSZuCfm"), chunk.tuples.map { it.id.toString() })
            val feature = chunk.tuples[0].feature as Map<*, *>
            assertEquals("Task", feature["momType"])
            val xyz = (feature["properties"] as Map<*, *>)["@ns:com:here:xyz"] as Map<*, *>
            assertEquals(listOf("isocc_usa", "@admin4_port orchard"), xyz["tags"])
            assertFalse(xyz.containsKey("puuid"))
            assertEquals(1, (xyz["changeCount"] as Number).toInt())
            fun z(n: Int) = ((((chunk.tuples[n].feature as Map<*, *>)["geometry"] as Map<*, *>)["coordinates"] as List<*>)[2] as Number).toDouble()
            assertEquals(7.25, z(0))
            assertEquals(0.0, z(1))
            ack(chunk)
        }
    }

    @Test
    fun recoversFromTheOldestUnacknowledgedChunkAndContinuesWithNewData() {
        (1..7).forEach { space.create("f$it") }
        val stream = session(quickRecovery).read(request(history = false, deleted = false, chunkSize = 2))
        val c1 = stream.next()
        val c2 = stream.next()
        stream.next()
        ack(c1)
        ack(c2)
        val recovery = stream.getRecoveryRequest()
        assertEquals(4L, (recovery.getRaw(V1Stream.AFTER) as Number).toLong())
        stream.closeForRecovery()

        val rest = session().read(recovery)
        assertEquals(listOf(listOf("f5", "f6"), listOf("f7")), chunks(rest))
        val end = rest.getRecoveryRequest()
        rest.close()

        space.create("f8")
        assertEquals(listOf(listOf("f8")), read(end))
    }

    @Test
    fun startsFromTheBeginningWhenTheFirstChunkIsUnacknowledged() {
        (1..3).forEach { space.create("f$it") }
        val stream = session(quickRecovery).read(request(history = false, deleted = false, chunkSize = 2))
        stream.next()
        assertNull(stream.getRecoveryRequest().getRaw(V1Stream.AFTER))
        stream.closeForRecovery()
    }

    @Test
    fun failsInsteadOfWaitingForALockedTable() {
        (1..3).forEach { space.create("f$it") }
        connect().use { locker ->
            locker.autoCommit = false
            locker.createStatement().use { it.execute("LOCK TABLE $schema.data IN ACCESS EXCLUSIVE MODE") }
            val stream = session(options.copyWithTimeouts(lockTimeout = 300)).read(request(history = false, deleted = false))
            val started = System.nanoTime()
            val e = assertFailsWith<StreamException> { stream.hasNext() }
            assertTrue(System.nanoTime() - started < 5_000_000_000L)
            assertNull(e.recoveryRequest.getRaw(V1Stream.AFTER))
            locker.rollback()
        }
    }

    @Test
    fun reportsAnUnknownTable() {
        val e = assertFailsWith<NakshaException> { session().read(request(history = false, deleted = false, table = "missing")) }
        assertEquals(NakshaError.COLLECTION_NOT_FOUND, e.error.code)
    }

    @Test
    fun rejectsVersions() {
        val r = StreamRequestBuilder("v1", schema, "data").withVersion(3).build()
        val e = assertFailsWith<NakshaException> { session().read(r) }
        assertEquals(NakshaError.ILLEGAL_ARGUMENT, e.error.code)
    }

    @Test
    fun syncsIntoTheNullTarget() {
        (1..57).forEach { space.create("f$it") }
        (1..10).forEach { space.update("f$it") }
        val target = StorageProviders.load().get("null").getStorage("{}").newStreamSession(options)
        val result = SyncService(1000, {}, {}).sync(session().read(request(history = true, deleted = true, chunkSize = 8)), listOf(SyncService.Target(target, Id("catalog"), Id("collection"))))
        assertEquals(67L, assertIs<SyncService.Done>(result).tuples())
    }
}

package com.here.naksha.cli.stream.providers

import com.here.naksha.cli.stream.StorageProviders
import com.here.naksha.lib.core.util.Hasher
import naksha.base.NakshaException
import naksha.base.Platform
import naksha.model.IStreamSession
import naksha.model.Naksha
import naksha.model.NakshaContext
import naksha.model.SessionOptions
import naksha.model.objects.NakshaStorage
import naksha.model.streaming.Stream
import naksha.model.streaming.StreamChunk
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
import kotlin.test.assertTrue

class DataHubDbStreamTest {
    companion object {
        private lateinit var master: PgInstanceConfig

        @JvmStatic
        @BeforeAll
        fun database() {
            NakshaContext.currentContext().withAppId("datahub-db-stream-test")
            master = System.getenv("NAKSHA_TEST_PSQL_DB_URL")?.let { PgInstanceConfig.fromUri(it) } ?: run {
                val storage = Naksha.useStorage(NakshaStorage.fromJSON("""{"id":"${Platform.getTestStorageId()}","className":"naksha.psql.PsqlTestStorage"}"""))
                Platform.proxy(storage.config.platformObject(), PgConfig::class).master
            }
            connect().use { it.createStatement().use { st -> st.execute("CREATE EXTENSION IF NOT EXISTS postgis") } }
        }

        private fun connect(): Connection =
            DriverManager.getConnection("jdbc:postgresql://${master.host}:${master.port}/${master.db}?sslmode=disable", master.user, master.password)
    }

    enum class Mode { NONE, COMPACT, FULL, VERSIONED }

    private val options = SessionOptions.from(NakshaContext.currentContext())
    private val schema = "dhstream_" + UUID.randomUUID().toString().replace("-", "")

    @BeforeEach
    fun createSchema() {
        val triggers = DataHubDbStreamTest::class.java.getResource("/datahub/history-triggers.sql")!!.readText()
        connect().use { c ->
            c.createStatement().use { st ->
                st.execute("CREATE SCHEMA $schema")
                st.execute("SET search_path = $schema, public")
                st.execute(triggers)
            }
        }
    }

    @AfterEach
    fun dropSchema() {
        connect().use { it.createStatement().use { st -> st.execute("DROP SCHEMA IF EXISTS $schema CASCADE") } }
    }

    inner class DhSpace(val space: String, val mode: Mode, val table: String = space) {
        private val uuids = HashMap<String, String>()
        private val created = HashMap<String, Long>()
        private var version = 0L
        private val t = "$schema.\"$table\""

        init {
            sql("CREATE TABLE $t (jsondata jsonb, geo geometry(GeometryZ, 4326), i BIGSERIAL)")
            if (mode != Mode.NONE) {
                sql(
                    "CREATE TABLE $schema.\"${table}_hst\" (uuid text NOT NULL, jsondata jsonb, geo geometry(GeometryZ, 4326)," +
                        (if (mode == Mode.VERSIONED) " vid text," else "") + " CONSTRAINT \"${table}_pkey\" PRIMARY KEY (uuid))"
                )
                val (event, ops, fn) = when (mode) {
                    Mode.VERSIONED -> Triple("AFTER", "INSERT OR UPDATE", "xyz_trigger_historywriter_versioned")
                    Mode.FULL -> Triple("BEFORE", "INSERT OR UPDATE OR DELETE", "xyz_trigger_historywriter_full")
                    else -> Triple("BEFORE", "UPDATE OR DELETE", "xyz_trigger_historywriter")
                }
                sql("CREATE TRIGGER \"TR_${table}_HISTORY_WRITER\" $event $ops ON $t FOR EACH ROW EXECUTE PROCEDURE $schema.$fn()")
            }
        }

        private fun sql(sql: String, vararg params: Any) = connect().use { c ->
            c.prepareStatement(sql).use { ps ->
                params.forEachIndexed { n, p -> ps.setObject(n + 1, p) }
                ps.execute()
            }
        }

        private fun json(id: String, ts: Long, puuid: String?): String {
            val uuid = UUID.randomUUID().toString()
            uuids[id] = uuid
            val v = if (mode == Mode.VERSIONED) ""","version":$version""" else ""
            val p = if (puuid != null) ""","puuid":"$puuid"""" else ""
            return """{"id":"$id","type":"Feature","properties":{"name":"$id@$ts","@ns:com:here:xyz":{"space":"$space","createdAt":${created[id]},""" +
                """"updatedAt":$ts,"uuid":"$uuid"$p,"tags":["t1"]$v}}}"""
        }

        private fun write() {
            if (mode == Mode.VERSIONED) version++
        }

        fun insert(ts: Long, vararg ids: String) {
            write()
            for (id in ids) {
                created[id] = ts
                sql("INSERT INTO $t (jsondata, geo) VALUES (?::jsonb, ST_SetSRID(ST_MakePoint(13.4, 52.5, 1.5), 4326))", json(id, ts, null))
            }
        }

        fun update(ts: Long, vararg ids: String) {
            write()
            for (id in ids) sql("UPDATE $t SET jsondata = ?::jsonb WHERE jsondata->>'id' = ?", json(id, ts, uuids[id]), id)
        }

        fun delete(ts: Long, vararg ids: String) {
            write()
            for (id in ids) {
                if (mode != Mode.VERSIONED) {
                    sql("DELETE FROM $t WHERE jsondata->>'id' = ?", id)
                    continue
                }
                sql(
                    "UPDATE $t SET jsondata = jsonb_set(jsondata, '{properties,@ns:com:here:xyz}', ((jsondata->'properties'->'@ns:com:here:xyz')::jsonb " +
                        "|| format('{\"uuid\": \"%s_deleted\"}', jsondata->'properties'->'@ns:com:here:xyz'->>'uuid')::jsonb) " +
                        "|| format('{\"version\": %s}', ?::int8)::jsonb || format('{\"updatedAt\": %s}', ?::int8)::jsonb || '{\"deleted\": true}'::jsonb) " +
                        "WHERE jsondata->>'id' = ?",
                    version, ts, id
                )
            }
        }

        fun flagOutdated(maxAllowedVersion: Long) = sql(
            "UPDATE $schema.\"${table}_hst\" SET jsondata = jsonb_set(jsondata, '{properties,@ns:com:here:xyz}', ((jsondata->'properties'->'@ns:com:here:xyz')::jsonb) " +
                "|| format('{\"lastVersion\" : %s }', (jsondata->'properties'->'@ns:com:here:xyz'->'version'))::jsonb || '{\"version\": 0}'::jsonb) " +
                "WHERE jsondata->'properties'->'@ns:com:here:xyz'->'version' <= '$maxAllowedVersion'::jsonb " +
                "AND jsondata->'properties'->'@ns:com:here:xyz'->'version' > '0'::jsonb"
        )

        fun scenario(): DhSpace {
            insert(1000, "a", "b")
            update(2000, "a")
            insert(3000, "c")
            update(3000, "b")
            delete(4000, "a")
            update(5000, "c")
            return this
        }
    }

    private fun session(): IStreamSession {
        val provider = StorageProviders.load().get("datahub-db")
        val builder = provider.newConfigBuilder()
        for (answer in listOf(master.host, master.db, master.port.toString(), master.user, master.password)) builder.answer(answer)
        return provider.getStorage(builder.build()).newStreamSession(options)
    }

    private fun request(space: String, history: Boolean = true, deleted: Boolean = true, chunkSize: Int = 100): StreamRequest =
        StreamRequestBuilder("dh", schema, space).withQueryHistory(history).withQueryDeleted(deleted).withChunkSize(chunkSize).build()

    private fun xyz(t: Any?): Map<*, *> = ((t as Map<*, *>)["properties"] as Map<*, *>)["@ns:com:here:xyz"] as Map<*, *>

    private fun describe(chunk: StreamChunk): String = chunk.tuples.joinToString(",") { "${it.id}:${it.action}" }

    private fun drain(stream: Stream, limit: Int = Int.MAX_VALUE): List<StreamChunk> {
        val chunks = ArrayList<StreamChunk>()
        while (chunks.size < limit && stream.hasNext()) {
            val c = stream.next()
            c.setTargets(1)
            c.acknowledge()
            chunks.add(c)
        }
        return chunks
    }

    private fun read(request: StreamRequest): List<StreamChunk> = session().use { s -> s.read(request).use { drain(it) } }

    private val timedHistory = listOf("a:CREATE,b:CREATE", "a:UPDATE", "a:DELETE", "b:UPDATE,c:CREATE", "c:UPDATE")

    @Test
    fun readsTheCompactHistoryOneWriteAtATime() {
        DhSpace("compact", Mode.COMPACT).scenario()
        val chunks = read(request("compact"))
        assertEquals(timedHistory, chunks.map(::describe))
        val lastStateOfA = xyz(chunks[1].tuples[0].feature)
        assertFalse(lastStateOfA.containsKey("deleted"))
        assertFalse(lastStateOfA.containsKey("puuid"))
        assertEquals(2000L, (lastStateOfA["updatedAt"] as Number).toLong())
        val tombstone = xyz(chunks[2].tuples[0].feature)
        assertEquals(true, tombstone["deleted"])
        assertEquals(1000L, (tombstone["createdAt"] as Number).toLong())
        assertEquals("b@3000", ((chunks[3].tuples[0].feature as Map<*, *>)["properties"] as Map<*, *>)["name"])
    }

    @Test
    fun readsTheFullHistoryOneWriteAtATime() {
        DhSpace("full", Mode.FULL).scenario()
        assertEquals(timedHistory, read(request("full")).map(::describe))
    }

    @Test
    fun readsTheGlobalVersionsOneVersionAtATime() {
        DhSpace("versioned", Mode.VERSIONED).scenario()
        val chunks = read(request("versioned"))
        assertEquals(listOf("a:CREATE,b:CREATE", "a:UPDATE", "c:CREATE", "b:UPDATE", "a:DELETE", "c:UPDATE"), chunks.map(::describe))
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L), chunks.map { (xyz(it.tuples[0].feature)["version"] as Number).toLong() })
        val tombstone = xyz(chunks[4].tuples[0].feature)
        assertEquals(4000L, (tombstone["updatedAt"] as Number).toLong())
        assertEquals(true, tombstone["deleted"])
    }

    @Test
    fun ordersPrunedGlobalVersionsByTheirRealVersion() {
        DhSpace("pruned", Mode.VERSIONED).scenario().flagOutdated(2)
        val chunks = read(request("pruned"))
        assertEquals(listOf("a:CREATE,b:CREATE", "a:UPDATE", "c:CREATE", "b:UPDATE", "a:DELETE", "c:UPDATE"), chunks.map(::describe))
        val first = xyz(chunks[0].tuples[0].feature)
        assertEquals(1L, (first["version"] as Number).toLong())
        assertFalse(first.containsKey("lastVersion"))
    }

    @Test
    fun skipsDeletesWhenAsked() {
        DhSpace("compact", Mode.COMPACT).scenario()
        assertEquals(listOf("a:CREATE,b:CREATE", "a:UPDATE", "b:UPDATE,c:CREATE", "c:UPDATE"), read(request("compact", deleted = false)).map(::describe))
        DhSpace("versioned", Mode.VERSIONED).scenario()
        assertEquals(listOf("a:CREATE,b:CREATE", "a:UPDATE", "c:CREATE", "b:UPDATE", "c:UPDATE"), read(request("versioned", deleted = false)).map(::describe))
    }

    @Test
    fun readsTheLatestStateOfEveryMode() {
        for (mode in Mode.entries) {
            val space = "latest_" + mode.name.lowercase()
            DhSpace(space, mode).scenario()
            val tuples = read(request(space, history = false)).flatMap { it.tuples.toList() }
            assertEquals(listOf("b", "c"), tuples.map { it.id.toString() }.sorted(), mode.name)
            assertTrue(tuples.all { it.action == null && !xyz(it.feature).containsKey("puuid") }, mode.name)
        }
    }

    @Test
    fun readsTheLatestStateWhenTheSpaceHasNoHistory() {
        DhSpace("plain", Mode.NONE).scenario()
        assertEquals(listOf("b", "c"), read(request("plain")).flatMap { c -> c.tuples.map { it.id.toString() } }.sorted())
    }

    @Test
    fun findsTheTableOfAHashedSpaceId() {
        DhSpace("my-space", Mode.COMPACT, Hasher.getHash("my-space")).scenario()
        assertEquals(timedHistory, read(request("my-space")).map(::describe))
    }

    @Test
    fun failsForAMissingSpace() {
        assertFailsWith<NakshaException> { session().use { it.read(request("missing")) } }
    }

    @Test
    fun readsHistorySpreadOverYears() {
        val space = DhSpace("sparse", Mode.FULL)
        val day = 86_400_000L
        val times = listOf(0L, 3 * day, 40 * day, 400 * day, 401 * day, 1500 * day)
        space.insert(times[0], "x")
        for (ts in times.drop(1)) space.update(ts, "x")
        val chunks = read(request("sparse"))
        assertEquals(times, chunks.map { (xyz(it.tuples[0].feature)["updatedAt"] as Number).toLong() })
    }

    @Test
    fun recoversAfterEveryChunk() {
        for (mode in listOf(Mode.COMPACT, Mode.FULL, Mode.VERSIONED)) {
            val space = "recover_" + mode.name.lowercase()
            DhSpace(space, mode).scenario()
            val all = read(request(space)).map(::describe)
            for (n in 1 until all.size) {
                val recovery = session().use { s ->
                    s.read(request(space)).use { stream ->
                        drain(stream, n)
                        stream.closeForRecovery()
                    }
                }
                assertEquals(all.drop(n), read(recovery).map(::describe), "${mode.name} after $n chunks")
            }
        }
    }

    @Test
    fun splitsAWriteOnTheChunkSizeOnlyForTheLatestState() {
        DhSpace("split", Mode.COMPACT).apply { insert(1000, "a", "b", "c") }
        assertEquals(listOf("a:CREATE,b:CREATE,c:CREATE"), read(request("split", chunkSize = 1)).map(::describe))
        assertEquals(3, read(request("split", history = false, chunkSize = 1)).size)
    }
}

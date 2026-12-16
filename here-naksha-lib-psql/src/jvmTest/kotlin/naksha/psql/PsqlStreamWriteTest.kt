package naksha.psql

import naksha.base.Action
import naksha.base.Id
import naksha.base.NakshaError
import naksha.base.Platform
import naksha.base.PlatformMap
import naksha.base.Version
import naksha.model.IStreamSession
import naksha.model.RandomFeatures.RandomFeatures_C.randomFeatures
import naksha.model.objects.NakshaFeature
import naksha.model.request.ReadFeatures
import naksha.model.request.Write
import naksha.model.request.WriteRequest
import naksha.model.streaming.Stream
import naksha.model.streaming.StreamChunk
import naksha.model.streaming.StreamRequest
import naksha.model.streaming.StreamRequestBuilder
import naksha.model.streaming.StreamTuple
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PsqlStreamWriteTest : PgTestBase(collection = null) {

    private class Chunks(session: IStreamSession) : Stream(session, StreamRequestBuilder("test", "test", "test").build()) {
        val acknowledged = ArrayList<StreamChunk>()
        val failures = ArrayList<NakshaError>()

        fun of(tuples: List<StreamTuple>): StreamChunk = StreamChunk(this, tuples.toTypedArray()).also { it.setTargets(1) }

        override fun acknowledge(chunk: StreamChunk) {
            acknowledged += chunk
        }

        override fun fail(chunk: StreamChunk, reason: NakshaError) {
            failures += reason
        }

        override val minVersion: Version get() = Version(0)
        override val unacknowledgedChunks: Array<StreamChunk> get() = emptyArray()
        override val acknowledgedChunks: Array<StreamChunk> get() = acknowledged.toTypedArray()
        override val estimatedChunks: Long get() = -1
        override val estimatedTuples: Long get() = -1
        override val acknowledgedTuples: Long get() = acknowledged.sumOf { it.tuples.size }.toLong()
        override val unacknowledgedTuples: Long get() = 0
        override val isRecoverable: Boolean get() = false
        override fun hasNext(): Boolean = false
        override fun isAcknowledged(timeoutMillis: Long): Boolean = true
        override fun next(): StreamChunk = throw NoSuchElementException()
        override fun next(timeoutMillis: Long): StreamChunk? = null
        override fun isClosed(): Boolean = false
        override fun close() {}
        override fun closeForRecovery(): StreamRequest = request
        override fun getRecoveryRequest(): StreamRequest = request
    }

    private fun session(): IStreamSession = storage.newStreamSession(newSessionOptions())

    private fun read(collectionId: String, deleted: Boolean = false): Map<String, NakshaFeature> =
        executeRead(ReadFeatures().apply {
            catalogId = catalog.id
            this.collectionId = collectionId
            queryDeleted = deleted
        }).features.map { it!! }.associateBy { it.id }

    private fun tuple(json: String, action: Action? = null): StreamTuple {
        val feature = Platform.fromJSON(json) as PlatformMap
        return StreamTuple(Id((feature as Map<*, *>)["id"] as String), feature, action = action)
    }

    @Test
    fun copiesACollectionWithUpdatesAndDeletes() {
        testWithCollection("streamWriteSource")
        val features = insertFeatures(randomFeatures(20)).features.map { it!! }
        executeWrite(WriteRequest().apply {
            for (f in features.take(5)) {
                val copy = f.copy<NakshaFeature>(true)
                copy.properties["alias"] = "updated"
                add(Write().updateFeature(collection, copy, true))
            }
        })
        executeWrite(WriteRequest().apply { add(Write().deleteFeatureById(collection, features.last().id)) })
        val target = "stream_write_copy"

        session().use { session ->
            val source = StreamRequestBuilder(storage.id, Id(catalog.id), Id(collection.id)).withChunkSize(7).build()
            session.read(source).use { stream ->
                while (stream.hasNext()) {
                    val chunk = stream.next()
                    chunk.setTargets(1)
                    session.write(chunk, Id(catalog.id), Id(target))
                    assertTrue(chunk.ok, "chunk not acknowledged")
                }
            }
        }

        val copied = read(target)
        assertEquals(features.dropLast(1).map { it.id }.toSet(), copied.keys)
        for (f in features.take(5)) assertEquals("updated", copied.getValue(f.id).properties["alias"])
        assertEquals(features[7].properties["alias"], copied.getValue(features[7].id).properties["alias"])
        assertTrue(read(target, deleted = true).containsKey(features.last().id))
    }

    @Test
    fun writesV1FeaturesAndTheirDeletes() {
        useCatalog(null)
        val target = "stream_write_v1"
        val id = "urn:here::here:maptask:jira_id_PCI_FUI-163228"
        val v1 = """{"id":"$id","type":"Feature","momType":"Task","geometry":{"type":"Point","coordinates":[133.7751,-25.2744,7.25]},
            |"properties":{"status":"OPEN","@ns:com:here:utm":{"tags":["isocc_usa"]},"@ns:com:here:xyz":{"txn":"00000000-3fa6-43ea-81a6-c80000000000",
            |"uuid":"00000000-2270-40a7-81a6-c90000000000","puuid":null,"action":"CREATE","version":3,"deleted":false,"space":"utm-e2e:maptask",
            |"tags":["isocc_usa","@admin4_port orchard"],"createdAt":1782406651928,"updatedAt":1782406655109}}}""".trimMargin()
        session().use { session ->
            val chunks = Chunks(session)
            session.write(chunks.of(listOf(tuple(v1, Action.CREATE))), Id(catalog.id), Id(target))
            assertEquals(emptyList(), chunks.failures)

            val written = read(target).getValue(id)
            assertEquals("Task", written["momType"])
            assertEquals("OPEN", written.properties["status"])
            assertEquals(listOf(133.7751, -25.2744, 7.25), (written["geometry"] as Map<*, *>)["coordinates"].let { c -> (c as List<*>).map { (it as Number).toDouble() } })

            session.write(chunks.of(listOf(tuple(v1, Action.DELETE))), Id(catalog.id), Id(target))
            assertEquals(emptyList(), chunks.failures)
            assertEquals(emptySet(), read(target).keys)
            assertEquals(2, chunks.acknowledged.size)
        }
    }

    @Test
    fun writingAChunkAgainChangesNothing() {
        useCatalog(null)
        val target = "stream_write_again"
        val tuples = (1..3).map { tuple("""{"id":"f$it","type":"Feature","properties":{"n":$it}}""") }
        session().use { session ->
            val chunks = Chunks(session)
            session.write(chunks.of(tuples), Id(catalog.id), Id(target))
            session.write(chunks.of(tuples), Id(catalog.id), Id(target))
            session.write(chunks.of(listOf(tuple("""{"id":"never-written","type":"Feature"}""", Action.DELETE))), Id(catalog.id), Id(target))
            assertEquals(emptyList(), chunks.failures)
            assertEquals(3, chunks.acknowledged.size)
        }
        assertEquals(setOf("f1", "f2", "f3"), read(target).keys)
    }

    @Test
    fun createsTheCatalogWhenItIsMissing() {
        val catalogId = "stream_write_new_" + Platform.currentMillis()
        session().use { session ->
            val chunks = Chunks(session)
            session.write(chunks.of(listOf(tuple("""{"id":"x","type":"Feature"}"""))), Id(catalogId), Id("created"))
            assertEquals(emptyList(), chunks.failures)
            assertEquals(1, chunks.acknowledged.size)
        }
        val written = executeRead(ReadFeatures().apply {
            this.catalogId = catalogId
            collectionId = "created"
        }).features.map { it!!.id }
        assertEquals(listOf("x"), written)
    }

    @Test
    fun keepsTheMetadataOfTheSource() {
        useCatalog(null)
        val target = "stream_write_meta"
        fun state(cc: Int, updatedAt: Long) = tuple(
            """{"id":"m1","type":"Feature","properties":{"n":$cc,"@ns:com:here:xyz":{"createdAt":1000,"updatedAt":$updatedAt,""" +
                """"changeCount":$cc,"author":"alice","authorTs":$updatedAt,"appId":"source-app"}}}"""
        )
        session().use { session ->
            val chunks = Chunks(session)
            session.write(chunks.of(listOf(state(1, 2000))), Id(catalog.id), Id(target))
            assertEquals(emptyList(), chunks.failures)
            val first = read(target).getValue("m1").properties["@ns:com:here:xyz"] as Map<*, *>
            session.write(chunks.of(listOf(state(2, 3000))), Id(catalog.id), Id(target))
            assertEquals(emptyList(), chunks.failures)
            val second = read(target).getValue("m1").properties["@ns:com:here:xyz"] as Map<*, *>
            for ((xyz, cc, updatedAt) in listOf(Triple(first, 1, 2000L), Triple(second, 2, 3000L))) {
                assertEquals(1000L, (xyz["createdAt"] as Number).toLong(), "createdAt in $xyz")
                assertEquals(updatedAt, (xyz["updatedAt"] as Number).toLong(), "updatedAt in $xyz")
                assertEquals(cc, (xyz["changeCount"] as Number).toInt(), "changeCount in $xyz")
                assertEquals("alice", xyz["author"], "author in $xyz")
                assertEquals(updatedAt, (xyz["authorTs"] as Number).toLong(), "authorTs in $xyz")
                assertEquals("source-app", xyz["appId"], "appId in $xyz")
            }
        }
    }
    @Test
    fun keepsTheMetadataOfDeletes() {
        useCatalog(null)
        val target = "stream_write_delete_meta"
        fun state(id: String, cc: Int, updatedAt: Long, author: String) = tuple(
            """{"id":"$id","type":"Feature","properties":{"n":$cc,"@ns:com:here:xyz":{"createdAt":1000,"updatedAt":$updatedAt,""" +
                """"changeCount":$cc,"author":"$author","authorTs":$updatedAt,"appId":"$author-app"}}}""",
            if (cc == 1) Action.CREATE else Action.DELETE,
        )
        session().use { session ->
            val chunks = Chunks(session)
            session.write(chunks.of(listOf(state("d1", 1, 2000, "alice"))), Id(catalog.id), Id(target))
            session.write(chunks.of(listOf(state("d1", 2, 5000, "bob"), state("never", 2, 5000, "bob"))), Id(catalog.id), Id(target))
            session.write(chunks.of(listOf(state("d1", 2, 5000, "bob"))), Id(catalog.id), Id(target))
            assertEquals(emptyList(), chunks.failures)
            assertEquals(3, chunks.acknowledged.size)
        }
        assertEquals(emptySet(), read(target).keys)
        val tombstone = read(target, deleted = true).getValue("d1")
        val xyz = tombstone.properties["@ns:com:here:xyz"] as Map<*, *>
        assertEquals("DELETE", xyz["action"])
        assertEquals(2, (tombstone.properties["n"] as Number).toInt())
        assertEquals(1000L, (xyz["createdAt"] as Number).toLong())
        assertEquals(5000L, (xyz["updatedAt"] as Number).toLong())
        assertEquals(2, (xyz["changeCount"] as Number).toInt())
        assertEquals("bob", xyz["author"])
        assertEquals("bob-app", xyz["appId"])
    }
    @Test
    fun countsDeletesOfSourcesWithoutChangeCount() {
        useCatalog(null)
        val target = "stream_write_delete_count"
        fun state(id: String, n: Int, action: Action) = tuple(
            """{"id":"$id","type":"Feature","properties":{"n":$n,"@ns:com:here:xyz":{"createdAt":1000,"updatedAt":${1000 + n}}}}""",
            action,
        )
        session().use { session ->
            val chunks = Chunks(session)
            session.write(chunks.of(listOf(state("a", 1, Action.CREATE), state("b", 1, Action.CREATE))), Id(catalog.id), Id(target))
            session.write(chunks.of(listOf(state("a", 2, Action.UPDATE))), Id(catalog.id), Id(target))
            session.write(chunks.of(listOf(state("a", 2, Action.DELETE), state("b", 1, Action.DELETE))), Id(catalog.id), Id(target))
            assertEquals(emptyList(), chunks.failures)
        }
        val deleted = read(target, deleted = true)
        for ((id, cc, updatedAt) in listOf(Triple("a", 3, 1002L), Triple("b", 2, 1001L))) {
            val xyz = deleted.getValue(id).properties["@ns:com:here:xyz"] as Map<*, *>
            assertEquals("DELETE", xyz["action"], "action of $id")
            assertEquals(cc, (xyz["changeCount"] as Number).toInt(), "changeCount of $id")
            assertEquals(updatedAt, (xyz["updatedAt"] as Number).toLong(), "updatedAt of $id")
        }
    }
    @Test
    fun keepsAMissingAppIdAndAuthorOfTheSource() {
        useCatalog(null)
        val target = "stream_write_null_app"
        session().use { session ->
            val chunks = Chunks(session)
            session.write(
                chunks.of(listOf(
                    tuple("""{"id":"n1","type":"Feature","properties":{"@ns:com:here:xyz":{"createdAt":1000,"updatedAt":2000,"appId":null,"author":null}}}"""),
                    tuple("""{"id":"n2","type":"Feature","properties":{"n":1}}"""),
                )),
                Id(catalog.id), Id(target),
            )
            assertEquals(emptyList(), chunks.failures)
        }
        val written = read(target)
        val source = written.getValue("n1").properties["@ns:com:here:xyz"] as Map<*, *>
        assertEquals(null, source["appId"])
        assertEquals(null, source["author"])
        val plain = written.getValue("n2").properties["@ns:com:here:xyz"] as Map<*, *>
        assertEquals(newSessionOptions().appId, plain["appId"])
    }
}

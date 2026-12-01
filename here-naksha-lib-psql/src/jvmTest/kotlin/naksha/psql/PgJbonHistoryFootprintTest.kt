package naksha.psql

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import naksha.base.Id
import naksha.base.Platform
import naksha.base.PlatformMap
import naksha.base.Version
import naksha.base.proxy
import naksha.jbon.JbBookBuilder
import naksha.jbon.JbBookBuilderConfig
import naksha.jbon.JbGzipPolicy
import naksha.model.Naksha
import naksha.model.objects.IndexList
import naksha.model.objects.MemberList
import naksha.model.objects.NakshaCatalog
import naksha.model.objects.NakshaCollection
import naksha.model.objects.NakshaFeature
import naksha.model.objects.StandardIndices
import naksha.model.objects.StandardMembers
import naksha.model.objects.StoreMode
import naksha.model.request.SuccessResponse
import naksha.model.request.Write
import naksha.model.request.WriteRequest
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Local history footprint through the public writer, with implicit indexes and a spatial GiST. @since 3.0 */
@JbonBucketFixtures
@EnabledIfEnvironmentVariable(named = "NAKSHA_JBON_HISTORY_DB_URL", matches = ".+")
class PgJbonHistoryFootprintTest {
  @Test
  fun measureHeadAndTwoRetainedUpdates() {
    val url = System.getenv("NAKSHA_JBON_HISTORY_DB_URL")
    assertEquals(url, System.getenv("NAKSHA_TEST_PSQL_DB_URL"), "both URLs must identify the same disposable database")
    val root = File(System.getenv("NAKSHA_JBON_LAYER_FIXTURES"))
    val fixtures = assertNotNull(root.listFiles()).filter { it.isDirectory }.sortedBy { it.name }
    assertTrue(fixtures.size in 1..6)
    val options = Naksha.useAdminOptions().withJbonGzipPolicy(JbGzipPolicy(128, 6))
    DriverManager.getConnection(url).use { jdbc ->
      jdbc.createStatement().use { sql ->
        sql.executeQuery("SELECT 1 FROM pg_namespace WHERE nspname = 'naksha~admin'").use { rows ->
          assertTrue(!rows.next(), "history size comparison requires a fresh disposable database")
        }
      }
      val config = PgConfig("jbon_history_footprint").apply {
        className = "naksha.psql.PgStorage"
        master = PgInstanceConfig.fromUri(url)
      }
      val storage = PgStorage(config, true, false)
      val catalog = NakshaCatalog(storage.id, "history_size")
      storage.newSession(options, false).use { writer ->
        assertIs<SuccessResponse>(writer.executeWrite(WriteRequest().add(Write().createCatalog(catalog))))
        writer.commit()
      }
      for ((dataset, directory) in fixtures.withIndex()) {
        val sampler = JbBookBuilder(JbBookBuilderConfig(bookLimit = 512, sampleStringPrefixes = true, sampleStructures = true))
        for (line in fixture(directory.resolve("train.jsonl"), 1024)) sampler.sample(parse(line))
        val book = sampler.build().apply { id = "history-book-$dataset" }
        val source = fixture(directory.resolve("holdout.jsonl"), 1024)
        assertTrue(source.isNotEmpty())
        val collection = NakshaCollection("history_$dataset", catalog.id).apply {
          databaseId = storage.id.text
          members = MemberList(StandardMembers.Geometry)
          indices = IndexList(StandardIndices.Geometry)
          setRaw("storeHistory", StoreMode.ON.text)
          defaultGlobalBookId = book.id
        }
        storage.newSession(options, false).use { writer ->
          writer.storeGlobalBook(book)
          assertIs<SuccessResponse>(writer.executeWrite(WriteRequest().add(Write().createCollection(collection))))
          writer.commit()
        }
        val relation = "${Id(catalog.id).schemaName().quotedName}.${Id(collection.id).tableName().quotedName}"
        for (generation in 0..2) {
          var ns = 0L
          storage.newSession(options, false).use { writer ->
            for (batch in source.chunked(256)) {
              val request = WriteRequest()
              for (line in batch) {
                val feature = parse(line)
                if (generation > 0) feature.setRaw("benchmarkRevision", generation)
                request.add(if (generation == 0) Write().createFeature(collection, feature)
                  else Write().updateFeature(collection, feature, atomic = false))
              }
              val start = System.nanoTime()
              val result = writer.executeWrite(request)
              writer.commit()
              ns += System.nanoTime() - start
              val list = assertIs<SuccessResponse>(result, "$result").featureTupleList
              assertEquals(batch.size, list.size)
              for (resultTuple in list) {
                assertNotNull(resultTuple?.tuple).globalBookTn?.let { assertEquals(Id(book.id).number, it.featureNumber) }
              }
            }
          }
          report(jdbc, dataset, generation, relation, source.size, ns)
        }
      }
    }
  }

  private fun report(jdbc: Connection, dataset: Int, generation: Int, relation: String, features: Int, ns: Long) {
    val literal = PgUtil.quoteLiteral(relation)
    val head = Version.HEAD.number
    jdbc.createStatement().use { sql ->
      sql.executeQuery("""
        SELECT count(*) FILTER (WHERE nv = $head), count(*) FILTER (WHERE nv <> $head),
               sum(octet_length(feature)) FILTER (WHERE nv = $head),
               coalesce(sum(octet_length(feature)) FILTER (WHERE nv <> $head), 0),
               sum(coalesce(octet_length(geo), 0)),
               (SELECT sum(pg_total_relation_size(relid)) FROM pg_partition_tree($literal::regclass)),
               (SELECT sum(pg_indexes_size(relid)) FROM pg_partition_tree($literal::regclass))
        FROM $relation
      """.trimIndent()).use { rows ->
        assertTrue(rows.next())
        assertEquals(features.toLong(), rows.getLong(1))
        assertEquals(features.toLong() * generation, rows.getLong(2))
        assertTrue(rows.getLong(6) > 0 && rows.getLong(7) > 0)
        println("JBON history: dataset=$dataset updates=$generation headRows=${rows.getLong(1)} archivedRows=${rows.getLong(2)} " +
          "headPayload=${rows.getLong(3)} archivedPayload=${rows.getLong(4)} twkbBytes=${rows.getLong(5)} " +
          "allocatedBytes=${rows.getLong(6)} indexBytes=${rows.getLong(7)} requestAndCommitNs=$ns")
      }
    }
  }

  private fun fixture(file: File, cap: Int): List<String> {
    assertTrue(file.length() <= 32L * 1024 * 1024)
    return file.useLines { it.filter(String::isNotBlank).take(cap).toList() }
  }

  private fun parse(json: String): NakshaFeature = (Platform.fromJSON(json) as PlatformMap).proxy(NakshaFeature::class)
}

package naksha.psql

import java.io.File
import java.sql.DriverManager
import naksha.base.Platform
import naksha.base.PlatformMap
import naksha.base.proxy
import naksha.jbon.JbBookBuilder
import naksha.jbon.JbBookBuilderConfig
import naksha.model.Naksha
import naksha.model.objects.IndexList
import naksha.model.objects.MemberList
import naksha.model.objects.NakshaCatalog
import naksha.model.objects.NakshaCollection
import naksha.model.objects.NakshaFeature
import naksha.model.objects.StandardMembers
import naksha.model.objects.StoreMode
import naksha.model.request.SuccessResponse
import naksha.model.request.Write
import naksha.model.request.WriteRequest
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Matched timings through the public PostgreSQL writer, not a prepared-UNNEST benchmark. @since 3.0 */
@JbonBucketFixtures
@EnabledIfEnvironmentVariable(named = "NAKSHA_TEST_WRITER_ENCODING_DB_URL", matches = ".+")
class PgWriterEncodingBenchmarkTest {
  @Test
  fun compareSerialAndAutomaticEncodingThroughWriter() {
    val url = System.getenv("NAKSHA_TEST_WRITER_ENCODING_DB_URL")
    assertEquals(url, System.getenv("NAKSHA_TEST_PSQL_DB_URL"))
    DriverManager.getConnection(url).use { jdbc ->
      jdbc.createStatement().use { sql ->
        sql.executeQuery("SELECT 1 FROM pg_namespace WHERE nspname = 'naksha~admin'").use { rows ->
          assertFalse(rows.next(), "requires fresh disposable database")
        }
      }
    }
    val config = PgConfig("writer_encoding_benchmark").apply {
      className = "naksha.psql.PgStorage"
      master = PgInstanceConfig.fromUri(url)
    }
    val storage = PgStorage(config, true, false)
    val options = Naksha.useAdminOptions()
    val catalog = NakshaCatalog(storage.id, "writer_encoding")
    storage.newSession(options, false).use { writer ->
      assertIs<SuccessResponse>(writer.executeWrite(WriteRequest().add(Write().createCatalog(catalog))))
      writer.commit()
    }
    val fixtures = assertNotNull(File(System.getenv("NAKSHA_JBON_INGEST_DIR")).listFiles())
      .filter { it.isDirectory }.sortedBy { it.name }
    assertTrue(fixtures.size in 1..8)
    for ((dataset, directory) in fixtures.withIndex()) {
      val builder = JbBookBuilder(JbBookBuilderConfig(bookLimit = 512, sampleStringPrefixes = true, sampleStructures = true))
      val training = HashSet<String>()
      for (line in fixture(directory.resolve("train.jsonl"))) {
        val feature = parse(line)
        assertTrue(training.add(feature.id), "duplicate training ID")
        builder.sample(feature)
      }
      val holdout = fixture(directory.resolve("holdout.jsonl"))
      assertTrue(holdout.size >= 128, "batch must exercise the automatic path")
      val book = builder.build().apply { id = "writer_book_$dataset" }
      storage.newSession(options, false).use { writer ->
        writer.storeGlobalBook(book)
        writer.commit()
      }
      val order = if (dataset % 2 == 0) listOf(false, true, true, false) else listOf(true, false, false, true)
      for ((trial, parallel) in order.withIndex()) {
        val collection = NakshaCollection("features_${dataset}_$trial", catalog.id).apply {
          databaseId = storage.id.text
          members = MemberList(StandardMembers.Geometry)
          indices = IndexList()
          setRaw("storeHistory", StoreMode.OFF.text)
          defaultGlobalBookId = book.id
        }
        storage.newSession(options, false).use { writer ->
          assertIs<SuccessResponse>(writer.executeWrite(WriteRequest().add(Write().createCollection(collection))))
          writer.commit()
        }
        var elapsed = 0L
        var bytes = 0L
        storage.newSession(options.copy(parallel = parallel), false).use { writer ->
          for (batch in holdout.chunked(1024)) {
            val request = WriteRequest()
            val ids = batch.map { line ->
              val feature = parse(line)
              assertTrue(feature.id !in training, "holdout must be disjoint by ID")
              request.add(Write().createFeature(collection, feature))
              feature.id
            }
            val start = System.nanoTime()
            val response = writer.executeWrite(request)
            writer.commit()
            elapsed += System.nanoTime() - start
            val list = assertIs<SuccessResponse>(response).featureTupleList
            assertEquals(ids, list.map { assertNotNull(it?.tuple).id.text })
            bytes += list.sumOf { assertNotNull(it?.tuple).featureBytes.size.toLong() }
          }
        }
        println("JBON writer: dataset=$dataset trial=$trial parallel=$parallel rows=${holdout.size} " +
          "requestAndCommitNs=$elapsed featuresPerSec=${holdout.size * 1_000_000_000L / elapsed} payloadBytes=$bytes")
      }
    }
  }

  private fun fixture(file: File): List<String> {
    assertTrue(file.length() in 1..32L * 1024 * 1024)
    return file.useLines { it.filter(String::isNotBlank).take(4096).toList() }
  }

  private fun parse(json: String): NakshaFeature = (Platform.fromJSON(json) as PlatformMap).proxy(NakshaFeature::class)
}

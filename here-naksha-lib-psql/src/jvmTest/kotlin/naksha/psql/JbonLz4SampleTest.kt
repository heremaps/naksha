package naksha.psql

import com.fasterxml.jackson.databind.ObjectMapper
import java.io.File
import java.sql.DriverManager
import naksha.base.AnyObject
import naksha.base.Id
import naksha.base.Platform
import naksha.base.PlatformMap
import naksha.base.proxy
import naksha.jbon.JbBookBuilder
import naksha.jbon.JbDecoder2
import naksha.jbon.JbEncoder2
import naksha.model.objects.NakshaFeature
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Local, bounded measurement; uses only a JDBC-session temp table and does not print feature data. @since 3.0 */
@JbonBucketFixtures
@EnabledIfEnvironmentVariable(named = "NAKSHA_JBON_SAMPLE_DIR", matches = ".+")
class JbonLz4SampleTest {
  @Test
  fun comparePackedJbonToPostgresLz4OnTheSameHoldoutRows() {
    val directory = File(System.getenv("NAKSHA_JBON_SAMPLE_DIR"))
    val sampler = JbBookBuilder()
    directory.resolve("train.jsonl").useLines { lines ->
      lines.filter { it.isNotBlank() }.take(4096).forEach { sampler.sample(parse(it).platformObject().proxy(NakshaFeature::class)) }
    }
    val book = sampler.build().snapshot(Id(1L))
    val rows = directory.resolve("holdout.jsonl").useLines { lines -> lines.filter { it.isNotBlank() }.take(1024).toList() }
    assertTrue(rows.isNotEmpty(), "holdout must contain features")
    val plain = JbEncoder2().apply { enableStringReferences = false; enableStructuredReferences = false }
    val withBook = JbEncoder2(book)
    val decoder = JbDecoder2(globalBook = book)
    val json = ObjectMapper()
    var plainNs = 0L
    var bookNs = 0L
    var decodeNs = 0L
    var gzipNs = 0L
    var inflatedDecodeNs = 0L
    var seekIdNs = 0L
    val warmRows = minOf(rows.size, 16)
    for (i in 0 until warmRows) {
      val feature = parse(rows[i])
      plain.buildTupleFromMap(feature)
      val bytes = withBook.buildTupleFromMap(feature)
      decoder.mapBytes(bytes).toAnyObject()
      decoder.mapBytes(bytes).seek(arrayOf("id"))
      decoder.mapBytes(Platform.gzipInflate(Platform.gzipDeflate(bytes))).toAnyObject()
    }
    val url = System.getenv("NAKSHA_TEST_PSQL_DB_URL") ?: error("disposable PostgreSQL URL required")
    DriverManager.getConnection(url).use { conn ->
      conn.autoCommit = false
      try {
        conn.createStatement().use { sql ->
          sql.execute("CREATE TEMP TABLE lz4_holdout (original bytea COMPRESSION lz4)")
          sql.execute("ALTER TABLE lz4_holdout ALTER COLUMN original SET STORAGE EXTENDED")
          sql.execute("CREATE TEMP TABLE jbon_holdout (raw_jbon bytea, book_jbon bytea, gzip_jbon bytea)")
          sql.execute("ALTER TABLE jbon_holdout ALTER COLUMN raw_jbon SET STORAGE EXTERNAL")
          sql.execute("ALTER TABLE jbon_holdout ALTER COLUMN book_jbon SET STORAGE EXTERNAL")
          sql.execute("ALTER TABLE jbon_holdout ALTER COLUMN gzip_jbon SET STORAGE EXTERNAL")
        }
        conn.prepareStatement("INSERT INTO lz4_holdout VALUES (?)").use { baseline ->
          for (line in rows) {
            baseline.setBytes(1, line.encodeToByteArray())
            baseline.addBatch()
          }
          assertEquals(rows.size, baseline.executeBatch().size)
        }
        conn.prepareStatement("INSERT INTO jbon_holdout VALUES (?, ?, ?)").use { insert ->
          for ((index, line) in rows.withIndex()) {
            val feature = parse(line)
            var start = System.nanoTime()
            val a = plain.buildTupleFromMap(feature)
            plainNs += System.nanoTime() - start
            start = System.nanoTime()
            val b = withBook.buildTupleFromMap(feature)
            bookNs += System.nanoTime() - start
            start = System.nanoTime()
            val zipped = Platform.gzipDeflate(b)
            gzipNs += System.nanoTime() - start
            start = System.nanoTime()
            val decoded = decoder.mapBytes(b).toAnyObject()
            decodeNs += System.nanoTime() - start
            // JSON objects are unordered; Jackson's tree equality still checks array element order.
            assertTrue(json.readTree(Platform.toJSON(feature)) == json.readTree(Platform.toJSON(decoded)), "round-trip mismatch at holdout row $index")
            start = System.nanoTime()
            decoder.mapBytes(Platform.gzipInflate(zipped)).toAnyObject()
            inflatedDecodeNs += System.nanoTime() - start
            start = System.nanoTime()
            val idFound = decoder.mapBytes(b).seek(arrayOf("id"))
            val decodedId = if (idFound) decoder.decodeSelected() else null
            seekIdNs += System.nanoTime() - start
            assertTrue(Platform.toJSON(feature.getRaw("id")) == Platform.toJSON(decodedId), "cursor ID mismatch at holdout row $index")
            insert.setBytes(1, a)
            insert.setBytes(2, b)
            insert.setBytes(3, zipped)
            insert.addBatch()
          }
          assertEquals(rows.size, insert.executeBatch().size)
        }
        conn.createStatement().use { sql ->
          sql.executeQuery("""SELECT (SELECT count(*) FROM lz4_holdout),
              (SELECT count(*) FROM lz4_holdout WHERE pg_column_compression(original) = 'lz4'),
              (SELECT sum(pg_column_size(original)) FROM lz4_holdout), sum(pg_column_size(raw_jbon)),
              sum(pg_column_size(book_jbon)), sum(pg_column_size(gzip_jbon)) FROM jbon_holdout""").use { result ->
            assertTrue(result.next())
            assertEquals(rows.size, result.getInt(1))
            assertTrue(result.getInt(2) > 0, "baseline must actually contain PostgreSQL LZ4-compressed rows")
            println("JBON holdout: rows=${rows.size} warmRows=$warmRows bookSlots=${book.length} lz4Rows=${result.getInt(2)} " +
              "baselineBytes=${result.getLong(3)} rawBytes=${result.getLong(4)} bookBytes=${result.getLong(5)} gzipBytes=${result.getLong(6)} " +
              "encodeNoBookNs=$plainNs encodeBookNs=$bookNs decodeBookNs=$decodeNs gzipNs=$gzipNs " +
              "inflatedDecodeNs=$inflatedDecodeNs seekIdNs=$seekIdNs")
          }
        }
      } finally {
        conn.rollback()
      }
    }
  }

  private fun parse(json: String): AnyObject = (Platform.fromJSON(json) as PlatformMap).proxy(AnyObject::class)
}

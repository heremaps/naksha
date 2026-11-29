package naksha.psql

import java.io.File
import java.sql.DriverManager
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** PostgreSQL TOAST LZ4 reference for compact JSON stored as bytea, not a reconstruction of an older schema. @since 3.0 */
@JbonBucketFixtures
@EnabledIfEnvironmentVariable(named = "NAKSHA_JBON_LAYER_LZ4_URL", matches = ".+")
class JbonLayerLz4Test {
  @Test
  fun measurePostgresLz4OnTheSameHoldouts() {
    val url = System.getenv("NAKSHA_JBON_LAYER_LZ4_URL")
    assertEquals(url, System.getenv("NAKSHA_TEST_PSQL_DB_URL"), "both URLs must identify the same disposable database")
    val root = File(System.getenv("NAKSHA_JBON_LAYER_FIXTURES"))
    val fixtures = assertNotNull(root.listFiles()).filter { it.isDirectory && it.name.matches(Regex("[0-9]{3}")) }.sortedBy { it.name }
    assertTrue(fixtures.size in 1..96)
    DriverManager.getConnection(url).use { conn ->
      conn.autoCommit = false
      try {
        conn.createStatement().use { sql ->
          sql.execute("CREATE TEMP TABLE jbon_lz4_census (feature bytea COMPRESSION lz4)")
          sql.execute("ALTER TABLE pg_temp.jbon_lz4_census ALTER COLUMN feature SET STORAGE EXTENDED")
        }
        conn.prepareStatement("INSERT INTO pg_temp.jbon_lz4_census VALUES (?)").use { insert ->
          for (directory in fixtures) {
            val input = directory.resolve("holdout.jsonl")
            assertTrue(input.length() <= 32L * 1024 * 1024)
            if (input.length() == 0L) continue
            var count = 0
            var original = 0L
            input.useLines { lines ->
              for (line in lines.filter(String::isNotBlank).take(4096)) {
                val encoded = line.encodeToByteArray()
                original += encoded.size
                count++
                insert.setBytes(1, encoded)
                insert.addBatch()
                if (count % 64 == 0) assertEquals(64, insert.executeBatch().size)
              }
            }
            if (count % 64 > 0) assertEquals(count % 64, insert.executeBatch().size)
            if (count == 0) continue
            conn.createStatement().use { sql ->
              sql.executeQuery("""
                SELECT count(*), sum(octet_length(feature)), sum(pg_column_size(feature)),
                       count(*) FILTER (WHERE pg_column_compression(feature) = 'lz4')
                FROM pg_temp.jbon_lz4_census
              """.trimIndent()).use { rows ->
                assertTrue(rows.next())
                assertEquals(count, rows.getInt(1))
                assertEquals(original, rows.getLong(2))
                println("JBON layer LZ4: fixture=${directory.name} rows=$count json=$original stored=${rows.getLong(3)} compressedRows=${rows.getInt(4)}")
              }
              sql.execute("TRUNCATE pg_temp.jbon_lz4_census")
            }
          }
        }
      } finally {
        conn.rollback()
      }
    }
  }
}

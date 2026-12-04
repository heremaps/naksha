package naksha.psql

import java.sql.DriverManager
import naksha.base.Id
import naksha.base.NakshaException
import naksha.jbon.JbDecoder
import naksha.jbon.JbGzipPolicy
import naksha.model.Naksha
import naksha.model.objects.IndexList
import naksha.model.objects.Member
import naksha.model.objects.MemberList
import naksha.model.objects.MemberRetain
import naksha.model.objects.MemberType
import naksha.model.objects.NakshaCatalog
import naksha.model.objects.NakshaCollection
import naksha.model.objects.NakshaFeature
import naksha.model.request.ErrorResponse
import naksha.model.request.FeatureTuple
import naksha.model.request.SuccessResponse
import naksha.model.request.Write
import naksha.model.request.WriteRequest
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@EnabledIfEnvironmentVariable(named = "NAKSHA_TEST_RETAIN_DB_URL", matches = ".+")
class PgRetainWriteTest {
  @Test
  fun writerRetainsValuesAndKeepsOrderedLargeWritesAtomic() {
    val url = System.getenv("NAKSHA_TEST_RETAIN_DB_URL")
    assertEquals(url, System.getenv("NAKSHA_TEST_PSQL_DB_URL"))
    DriverManager.getConnection(url).use { jdbc ->
      jdbc.createStatement().use { sql ->
        sql.executeQuery("SELECT 1 FROM pg_namespace WHERE nspname = 'naksha~admin'").use { rows ->
          assertFalse(rows.next(), "requires a fresh disposable database")
        }
      }
    }
    val config = PgConfig("retain_probe").apply { className = "naksha.psql.PgStorage"; master = PgInstanceConfig.fromUri(url) }
    val storage = PgStorage(config, true, false)
    val options = Naksha.useAdminOptions().withJbonGzipPolicy(JbGzipPolicy(Int.MAX_VALUE))
    val catalog = NakshaCatalog(storage.id, "retain_catalog")
    val collection = NakshaCollection("features", catalog.id).apply {
      databaseId = storage.id.text
      indices = IndexList()
      members = MemberList(
        Member("on_value", MemberType.INT32).withRetain(MemberRetain.ON),
        Member("off_value", MemberType.INT32).withRetain(MemberRetain.OFF),
        Member("always_value", MemberType.INT32).withRetain(MemberRetain.ALWAYS),
        Member("processed_always", MemberType.INT32).withRetain(MemberRetain.ALWAYS),
        Member("processed_off", MemberType.INT32).withRetain(MemberRetain.OFF),
        Member("processed_removal", MemberType.INT32).withRetain(MemberRetain.ALWAYS),
        Member("binary_plain", MemberType.BYTE_ARRAY).apply { storageCompression = false },
        Member("binary_compressible", MemberType.BYTE_ARRAY).apply { storageCompression = true },
      )
    }
    storage.newSession(options, false).use { writer ->
      assertIs<SuccessResponse>(writer.executeWrite(WriteRequest().add(Write().createCatalog(catalog))
        .add(Write().createCollection(collection))))
      writer.commit()
    }
    val ids = (140 downTo 1).map { "retain-$it" }
    val states = storage.newSession(options, false).use { writer ->
      val processed = ArrayList<String>()
      val owner = Thread.currentThread()
      writer.processors.addProcessor("processed_always") { session, _, feature, _, value ->
        assertSame(owner, Thread.currentThread(), "member processor must execute on the owning session thread")
        assertSame(writer, session)
        processed.add(assertIs<String>(feature.getRaw("id")))
        if (value == 17) 23L else "invalid processor result"
      }
      writer.processors.addProcessor("processed_off") { _, _, _, _, _ -> "invalid processor result" }
      writer.processors.addProcessor("processed_removal") { _, _, _, _, _ -> null }
      val batch = WriteRequest()
      for ((i, id) in ids.withIndex()) batch.add(Write().createFeature(collection, feature(id, i % 2 == 0)))
      val created = assertIs<SuccessResponse>(writer.executeWrite(batch)).featureTupleList
      writer.commit()
      assertEquals(ids, created.map { assertNotNull(it?.tuple).id.text })
      assertEquals(ids, processed)

      val updatedRequest = WriteRequest()
      for ((i, id) in ids.withIndex()) updatedRequest.add(Write().updateFeature(collection, feature(id, i % 2 == 0), false))
      val updated = assertIs<SuccessResponse>(writer.executeWrite(updatedRequest)).featureTupleList
      writer.commit()
      assertEquals(ids, updated.map { assertNotNull(it?.tuple).id.text })

      val rejected = WriteRequest()
      for (i in ids.indices) rejected.add(Write().createFeature(collection, feature(if (i == 80) ids[0] else "rejected-$i", true)))
      assertIs<ErrorResponse>(writer.executeWrite(rejected))
      writer.commit()
      val binary = NakshaFeature("binary-probe").apply {
        properties.setRaw("binary_plain", ByteArray(16_384) { 0x41 })
        properties.setRaw("binary_compressible", ByteArray(16_384) { 0x41 })
      }
      assertIs<SuccessResponse>(writer.executeWrite(WriteRequest().add(Write().createFeature(collection, binary))))
      writer.commit()
      updated.map { assertNotNull(it?.tuple).tupleNumber }
    }

    Naksha.cache.clear(storage)
    val cold = PgStorage(config, false, false)
    cold.newSession(options, true).use { reader ->
      val refs = listOf(FeatureTuple(states[0]), FeatureTuple(states[1]))
      reader.loadTuples(refs)
      for ((i, ref) in refs.withIndex()) {
        val tuple = assertNotNull(ref.tuple)
        val expected = if (i == 0) 17 else "not an integer"
        val decoded = tuple.decodeFeature(null)
        assertEquals(expected, decoded.properties.getRaw("on_value"))
        assertEquals(expected, decoded.properties.getRaw("always_value"))
        assertEquals(expected as? Int, decoded.properties.getRaw("off_value"))
        val decoder = JbDecoder().mapBytes(tuple.featureBytes)
        assertTrue(decoder.seek(arrayOf("properties", "always_value")))
        assertEquals(expected, decoder.decodeSelected())
        assertEquals(expected as? Int, tuple.membersBook["always_value"])
        assertEquals(if (i == 0) 23 else "not an integer", decoded.properties.getRaw("processed_always"))
        assertEquals(if (i == 0) 23 else null, tuple.membersBook["processed_always"])
        if (i == 0) {
          assertEquals(true, decoder.seek(arrayOf("properties", "processed_always")))
          assertFailsWith<NakshaException> { decoder.decodeSelected() } // The valid result is a member reference, not a literal.
        }
        assertNull(decoded.properties.getRaw("processed_off"))
        assertNull(decoded.properties.getRaw("processed_removal"))
        if (i == 1) assertNull(tuple.membersBook["on_value"])
      }
    }
    DriverManager.getConnection(url).use { jdbc ->
      val schema = Id(catalog.id).schemaName().quotedName
      val table = Id(collection.id).tableName().quotedName
      val tableName = PgUtil.quoteLiteral("$schema.$table")
      jdbc.createStatement().use { sql ->
        sql.executeQuery("SELECT count(*) FROM $schema.$table WHERE id LIKE 'rejected-%'").use { rows ->
          rows.next(); assertEquals(0, rows.getInt(1))
        }
        sql.executeQuery("SELECT attname, attstorage FROM pg_attribute WHERE attrelid = $tableName::regclass " +
          "AND attname IN ('feature', 'binary_plain', 'binary_compressible')").use { rows ->
          val actual = HashMap<String, String>()
          while (rows.next()) actual[rows.getString(1)] = rows.getString(2)
          assertEquals(mapOf("feature" to "e", "binary_plain" to "e", "binary_compressible" to "x"), actual)
        }
        sql.executeQuery("SELECT pg_column_compression(binary_plain), pg_column_compression(binary_compressible), " +
          "octet_length(binary_plain), octet_length(binary_compressible) FROM $schema.$table WHERE id = 'binary-probe'").use { rows ->
          assertTrue(rows.next())
          assertNull(rows.getString(1), "EXTERNAL binary column must not be compressed")
          assertNotNull(rows.getString(2), "EXTENDED binary column should compress this repetitive value")
          assertEquals(16_384, rows.getInt(3))
          assertEquals(16_384, rows.getInt(4))
        }
        sql.executeQuery("""
          SELECT decoded#>>'{properties,on_value}', decoded#>>'{properties,always_value}', decoded#>>'{properties,off_value}'
          FROM (SELECT "naksha~admin".naksha_feature(t) AS decoded FROM $schema.$table AS t WHERE id = 'retain-139' ORDER BY nv DESC LIMIT 1) AS selected
        """.trimIndent()).use { rows ->
          assertTrue(rows.next())
          assertEquals("not an integer", rows.getString(1))
          assertEquals("not an integer", rows.getString(2))
          assertNull(rows.getString(3))
        }
      }
    }
  }

  private fun feature(id: String, matching: Boolean): NakshaFeature = NakshaFeature(id).apply {
    val value = if (matching) 17 else "not an integer"
    properties.setRaw("on_value", value)
    properties.setRaw("off_value", value)
    properties.setRaw("always_value", value)
    properties.setRaw("processed_always", value)
    properties.setRaw("processed_off", 17)
    properties.setRaw("processed_removal", 17)
  }
}

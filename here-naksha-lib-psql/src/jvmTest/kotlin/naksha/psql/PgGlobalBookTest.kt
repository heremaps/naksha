package naksha.psql

import java.sql.DriverManager
import naksha.base.AnyObject
import naksha.base.Id
import naksha.base.NakshaException
import naksha.geo.SpPoint
import naksha.jbon.JbDecoder
import naksha.jbon.JbGzipPolicy
import naksha.model.Naksha
import naksha.model.TagMap
import naksha.model.objects.IndexList
import naksha.model.objects.Member
import naksha.model.objects.MemberList
import naksha.model.objects.MemberRetain
import naksha.model.objects.MemberType
import naksha.model.objects.NakshaBook
import naksha.model.objects.NakshaCatalog
import naksha.model.objects.NakshaCollection
import naksha.model.objects.NakshaFeature
import naksha.model.objects.StandardMembers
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
import kotlin.test.assertTrue

@EnabledIfEnvironmentVariable(named = "NAKSHA_TEST_GLOBAL_BOOK_DB_URL", matches = ".+")
class PgGlobalBookTest {
  @Test
  fun commitsBookAndColdReaderDecodesRowsUsingStoredBookNumber() {
    val url = System.getenv("NAKSHA_TEST_GLOBAL_BOOK_DB_URL")
    assertEquals(url, System.getenv("NAKSHA_TEST_PSQL_DB_URL"), "both URLs must identify the same disposable database")
    DriverManager.getConnection(url).use { jdbc ->
      jdbc.createStatement().use { sql ->
        sql.executeQuery("SELECT 1 FROM pg_namespace WHERE nspname = 'naksha~admin'").use { rows ->
          assertFalse(rows.next(), "requires fresh database; this test never clears schemas")
        }
      }
    }
    val config = PgConfig("global_book_probe").apply {
      className = "naksha.psql.PgStorage"
      master = PgInstanceConfig.fromUri(url)
    }
    val storage = PgStorage(config, true, false)
    val options = Naksha.useAdminOptions()
    val text = "long repeated static value supplied by the global book"
    val shape = AnyObject().apply { setRaw("detail", "a long descriptive value found only within the object") }
    val id = Id("example-global-book")
    val rollbackId = Id("rolled-back-book")
    storage.newSession(options, false).use { writer ->
      val staged = writer.storeGlobalBook(NakshaBook(rollbackId.text).apply { memberValues.add(text) })
      assertEquals(staged, writer.getGlobalBook(rollbackId))
      storage.newSession(options, true).use { reader -> assertNull(reader.getGlobalBook(rollbackId)) }
      writer.rollback()
    }
    storage.newSession(options, true).use { reader -> assertNull(reader.getGlobalBook(rollbackId)) }

    val catalog = NakshaCatalog(storage.id, "global_book_catalog")
    val collection = NakshaCollection("features_with_books", catalog.id).apply {
      databaseId = storage.id.text
      members = MemberList(
        Member("wide", MemberType.INT64).withRetain(MemberRetain.OFF),
        Member("flag", MemberType.BOOLEAN).withRetain(MemberRetain.OFF),
        Member("attributes", MemberType.TAG_MAP).withRetain(MemberRetain.OFF),
        StandardMembers.Geometry.copy<Member>(recursive = true).withRetain(MemberRetain.OFF),
      )
      indices = IndexList()
      defaultGlobalBookId = id.text
    }
    val featureId = "book-backed-feature"
    fun featureWithMembers(id: String) = NakshaFeature(id).apply {
      setRaw("message", text)
      setRaw("body", shape)
      setRaw("inline_wide", Long.MIN_VALUE)
      properties.setRaw("wide", Long.MAX_VALUE)
      properties.setRaw("flag", false)
      properties.setRaw("attributes", TagMap("source", "fixture"))
      geometry = SpPoint(8.5, 50.25)
    }
    val state = storage.newSession(options.withJbonGzipPolicy(JbGzipPolicy(Int.MAX_VALUE)), false).use { writer ->
      val snapshot = writer.storeGlobalBook(NakshaBook(id.text).apply { memberValues.add(text); memberValues.add(shape) })
      assertEquals(id.number, snapshot.featureNumber)
      val result = writer.executeWrite(WriteRequest()
        .add(Write().createCatalog(catalog))
        .add(Write().createCollection(collection))
        .add(Write().createFeature(collection, featureWithMembers(featureId))))
      val tuple = assertNotNull(assertIs<SuccessResponse>(result, "$result").featureTupleList[2]?.tuple)
      assertEquals(id.number, tuple.globalBookTn?.featureNumber)
      writer.commit()
      tuple.tupleNumber
    }

    val cold = PgStorage(config, false, false)
    assertNull(cold.database.cachedGlobalBook(id.number), "new storage must have an empty book cache")
    Naksha.cache.clear(storage)
    val matchedSize = cold.newSession(options, true).use { reader ->
      val reference = FeatureTuple(state)
      reader.loadTuples(listOf(reference))
      val stored = assertNotNull(reference.tuple)
      assertEquals(id.number, stored.globalBookTn?.featureNumber)
      assertEquals(text, stored.decodeFeature(null).getRaw("message"))
      val decoder = JbDecoder().open(stored)
      assertTrue(decoder.seek(arrayOf("message")))
      assertEquals(text, decoder.decodeSelected())
      assertFalse(decoder.seek(arrayOf("not-present")))
      assertEquals(text, assertNotNull(cold.database.cachedGlobalBook(id.number))[0])
      val withoutBook = stored.copy(globalBook = null)
      assertFailsWith<NakshaException>("the payload must contain an actual reference, not a literal fallback") {
        withoutBook.decodeFeature(null)
      }
      stored.featureBytes.size
    }

    val noStructure = cold.newSession(options.withStructuredReferences(false).withJbonGzipPolicy(JbGzipPolicy(Int.MAX_VALUE)), false).use { writer ->
      val result = writer.executeWrite(WriteRequest().add(Write().createFeature(collection,
        featureWithMembers("text-backed-feature"))))
      val tuple = assertNotNull(assertIs<SuccessResponse>(result, "$result").featureTupleList[0]?.tuple)
      writer.commit()
      tuple.tupleNumber
    }
    Naksha.cache.clear(cold)
    cold.newSession(options, true).use { reader ->
      val reference = FeatureTuple(noStructure)
      reader.loadTuples(listOf(reference))
      val stored = assertNotNull(reference.tuple)
      assertTrue(stored.featureBytes.size > matchedSize, "disabling matches should write the structure inline")
      assertEquals(id.number, stored.globalBookTn?.featureNumber)
      val decoded = stored.decodeFeature(null)
      assertEquals(text, decoded.getRaw("message"))
      assertEquals(shape.getRaw("detail"), assertIs<AnyObject>(decoded["body"]).getRaw("detail"))
      assertFailsWith<NakshaException> { stored.copy(globalBook = null).decodeFeature(null) }
    }

    val denseMessage = "independent compressible content outside the global book ".repeat(10)
    val denseState = cold.newSession(options.withJbonGzipPolicy(JbGzipPolicy(128, 9)), false).use { writer ->
      val result = writer.executeWrite(WriteRequest().add(Write().createFeature(collection,
        NakshaFeature("dense-policy-feature").apply { setRaw("message", denseMessage) })))
      val tuple = assertNotNull(assertIs<SuccessResponse>(result, "$result").featureTupleList[0]?.tuple)
      writer.commit()
      tuple.tupleNumber
    }
    Naksha.cache.clear(cold)
    cold.newSession(options, true).use { reader ->
      val reference = FeatureTuple(denseState)
      reader.loadTuples(listOf(reference))
      val tuple = assertNotNull(reference.tuple)
      assertEquals(0x1f.toByte(), tuple.featureBytes[0])
      assertEquals(0x8b.toByte(), tuple.featureBytes[1])
      assertEquals(denseMessage, tuple.decodeFeature(null).getRaw("message"))
    }

    val replacementId = Id("replacement-global-book")
    val replacementText = "second repeated static value supplied by the replacement book"
    val catalogNumber = Id(catalog.id).intValue
    val collectionNumber = Id(collection.id).intValue
    val secondState = cold.newSession(options, false).use { writer ->
      assertNotNull(writer.getMemberMap(catalogNumber, collectionNumber))
      assertEquals(id.number, writer.getDefaultBookOf(catalogNumber, collectionNumber)?.featureNumber)
      writer.storeGlobalBook(NakshaBook(replacementId.text).apply { memberValues.add(replacementText) })
      val definition = assertNotNull(writer.getCollectionByNumber(catalog, collectionNumber)).copy<NakshaCollection>(recursive = true)
      definition.defaultGlobalBookId = replacementId.text
      val result = writer.executeWrite(WriteRequest().add(Write().updateCollection(definition, atomic = true)))
      assertIs<SuccessResponse>(result, "$result")
      cold.newSession(options, true).use { reader ->
        assertEquals(id.number, reader.getDefaultBookOf(catalogNumber, collectionNumber)?.featureNumber,
          "other sessions must see the previous default until commit")
      }
      writer.commit()
      assertEquals(replacementId.number, writer.getDefaultBookOf(catalogNumber, collectionNumber)?.featureNumber)
      val write = writer.executeWrite(WriteRequest().add(Write().createFeature(definition,
        NakshaFeature("replacement-book-feature").apply { setRaw("message", replacementText) })))
      val tuple = assertNotNull(assertIs<SuccessResponse>(write, "$write").featureTupleList[0]?.tuple)
      assertEquals(replacementId.number, tuple.globalBookTn?.featureNumber)
      writer.commit()
      tuple.tupleNumber
    }

    val reread = PgStorage(config, false, false)
    Naksha.cache.clear(cold)
    reread.newSession(options, true).use { reader ->
      val oldRef = FeatureTuple(state)
      val newRef = FeatureTuple(secondState)
      reader.loadTuples(listOf(oldRef, newRef))
      assertEquals(text, assertNotNull(oldRef.tuple).decodeFeature(null).getRaw("message"))
      assertEquals(replacementText, assertNotNull(newRef.tuple).decodeFeature(null).getRaw("message"))
      assertEquals(replacementId.number, reader.getDefaultBookOf(catalogNumber, collectionNumber)?.featureNumber)
    }

    // Use a fresh direct JDBC backend; the whole-row call must load the Kotlin module and old book on its own.
    DriverManager.getConnection(url).use { jdbc ->
      val relation = "${Id(catalog.id).schemaName().quotedName}.${Id(collection.id).tableName().quotedName}"
      jdbc.createStatement().use { sql ->
        sql.executeUpdate("""UPDATE $relation SET attributes = '{"n":9223372036854775807,"fraction":1.00000000000000000001}'::jsonb WHERE id = 'book-backed-feature'""")
        jdbc.isReadOnly = true
        jdbc.autoCommit = false
        sql.executeQuery("""
          SELECT id, decoded->>'message', decoded#>>'{body,detail}', decoded#>>'{geometry,type}',
                 decoded#>>'{geometry,coordinates,0}', decoded#>>'{properties,wide}', decoded#>>'{properties,flag}',
                 decoded#>>'{properties,attributes,n}', decoded#>>'{properties,attributes,fraction}',
                 jsonb_typeof(decoded#>'{properties,wide}'), decoded->>'inline_wide',
                 jsonb_typeof(decoded->'inline_wide'), get_byte(feature, 0), decoded->>'id'
          FROM (SELECT id, feature, "naksha~admin".naksha_feature(t.*) AS decoded FROM $relation AS t LIMIT 10) AS sample
        """.trimIndent()).use { rows ->
          val messages = HashMap<String, String>()
          while (rows.next()) {
            val storedId = rows.getString(1)
            messages[storedId] = rows.getString(2)
            assertEquals(storedId, rows.getString(14))
            if (storedId == featureId) {
              assertEquals(shape.getRaw("detail"), rows.getString(3))
              assertEquals("Point", rows.getString(4))
              assertEquals("8.5", rows.getString(5))
              assertEquals(Long.MAX_VALUE.toString(), rows.getString(6))
              assertEquals("false", rows.getString(7))
              assertEquals(Long.MAX_VALUE.toString(), rows.getString(8))
              assertEquals("1.00000000000000000001", rows.getString(9))
              assertEquals("number", rows.getString(10))
              assertEquals(Long.MIN_VALUE.toString(), rows.getString(11))
              assertEquals("number", rows.getString(12))
              assertTrue(rows.getInt(13) != 0x1f)
            }
            if (storedId == "dense-policy-feature") assertEquals(0x1f, rows.getInt(13))
          }
          assertEquals(mapOf(featureId to text, "text-backed-feature" to text, "dense-policy-feature" to denseMessage,
            "replacement-book-feature" to replacementText), messages)
        }
        jdbc.rollback()
      }
    }

    val unusedId = "unused-default-book-feature"
    reread.newSession(options, false).use { writer ->
      assertEquals(replacementId.number, writer.getDefaultBookOf(catalogNumber, collectionNumber)?.featureNumber)
      val result = writer.executeWrite(WriteRequest().add(Write().createFeature(collection,
        NakshaFeature(unusedId).apply { setRaw("message", "an unrelated literal") })))
      val unused = assertNotNull(assertIs<SuccessResponse>(result).featureTupleList[0]?.tuple)
      assertNull(unused.globalBookTn)
      assertNull(unused.globalBook)
      writer.commit()

      val definition = assertNotNull(writer.getCollectionByNumber(catalog, collectionNumber)).copy<NakshaCollection>(recursive = true)
      definition.defaultGlobalBookId = null
      assertIs<SuccessResponse>(writer.executeWrite(WriteRequest().add(Write().updateCollection(definition, atomic = true))))
      writer.commit()
      assertNull(writer.getDefaultBookOf(catalogNumber, collectionNumber))
      val cleared = writer.executeWrite(WriteRequest().add(Write().createFeature(definition,
        NakshaFeature("after-clear").apply { setRaw("message", replacementText) })))
      assertNull(assertNotNull(assertIs<SuccessResponse>(cleared).featureTupleList[0]?.tuple).globalBookTn)
      writer.commit()
    }
    val afterClear = PgStorage(config, false, false)
    Naksha.cache.clear(storage)
    afterClear.newSession(options, true).use { reader ->
      assertNull(reader.getDefaultBookOf(catalogNumber, collectionNumber))
      val oldRef = FeatureTuple(secondState)
      reader.loadTuples(listOf(oldRef))
      assertEquals(replacementText, assertNotNull(oldRef.tuple).decodeFeature(null).getRaw("message"))
    }

    val relation = "${Id(catalog.id).schemaName().quotedName}.${Id(collection.id).tableName().quotedName}"
    DriverManager.getConnection(url).use { jdbc ->
      jdbc.prepareStatement("SELECT gbfn FROM $relation WHERE id = ?").use { query ->
        query.setString(1, unusedId)
        query.executeQuery().use { rows ->
          assertTrue(rows.next())
          assertNull(rows.getObject(1), "An unused selected book must persist SQL NULL")
        }
      }
      // Simulate a damaged dependency without updating or deleting an immutable book row.
      jdbc.prepareStatement("UPDATE $relation SET gbfn = ? WHERE id = ?").use { update ->
        update.setLong(1, 987654L)
        update.setString(2, featureId)
        assertEquals(1, update.executeUpdate())
      }
    }
    val broken = PgStorage(config, false, false)
    Naksha.cache.clear(storage)
    // Test the decoder's error directly rather than the parallel scheduler's ExecutionException wrapper.
    broken.newSession(options.copy(parallel = false), true).use { reader ->
      val error = assertFailsWith<NakshaException> { reader.loadTuples(listOf(FeatureTuple(state))) }
      assertTrue(error.message.orEmpty().contains("missing global book 987654"))
    }
  }
}

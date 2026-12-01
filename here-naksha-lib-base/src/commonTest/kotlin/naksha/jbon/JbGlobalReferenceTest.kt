package naksha.jbon

import naksha.base.Action
import naksha.base.AnyList
import naksha.base.AnyObject
import naksha.base.Id
import naksha.model.objects.NakshaBook
import naksha.model.objects.NakshaFeature
import naksha.model.objects.StandardMembers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class JbGlobalReferenceTest {
  @Test
  fun tracksExactKeyValueAndEmbeddedReferencesAndResetsBetweenPayloads() {
    val book = JbBook(BookType.GLOBAL_BOOK, arrayOf("routing:classification", "bookOnlyKey"))
    val encoder = JbEncoder(book)
    encoder.buildTupleFromMap(AnyObject().apply { setRaw("message", "routing:classification") })
    assertTrue(encoder.usedGlobalBook)
    encoder.buildTupleFromMap(AnyObject().apply { setRaw("message", "unrelated text") })
    assertFalse(encoder.usedGlobalBook)
    encoder.buildTupleFromMap(AnyObject().apply { setRaw("message", "routing:classification:unseen") })
    assertTrue(encoder.usedGlobalBook, "an embedded prefix alone needs the global book")
    encoder.buildTupleFromMap(AnyObject().apply { setRaw("bookOnlyKey", true) })
    assertTrue(encoder.usedGlobalBook, "a referenced key alone needs the global book")
    encoder.clear()
    assertFalse(encoder.usedGlobalBook)
  }

  @Test
  fun structuredArrayMatchingIgnoresNestedObjectKeyOrderButNotArrayOrder() {
    val original = AnyObject().apply { setRaw("north", true); setRaw("south", false) }
    val reordered = AnyObject().apply { setRaw("south", false); setRaw("north", true) }
    val stored = AnyList().apply { add(original); add(17) }
    val match = AnyList().apply { add(reordered); add(17) }
    val reversed = AnyList().apply { add(17); add(reordered) }
    val book = JbBook(BookType.GLOBAL_BOOK, arrayOf(stored))
    val encoder = JbEncoder(book)
    for ((value, shouldMatch) in listOf(match to true, reversed to false)) {
      assertEquals(if (shouldMatch) 0 else -1, book.indexOfValue(value))
      val bytes = encoder.buildTupleFromMap(AnyObject().apply { setRaw("array", value) })
      assertEquals(shouldMatch, encoder.usedGlobalBook)
      val restored = assertIs<AnyList>(JbDecoder(book).mapBytes(bytes).toAnyObject()["array"])
      val mapIndex = if (shouldMatch) 0 else 1
      assertEquals(17, restored[1 - mapIndex])
      val objectValue = assertIs<AnyObject>(restored[mapIndex])
      assertEquals(true, objectValue["north"])
      assertEquals(false, objectValue["south"])
    }
  }

  @Test
  fun removesUnusedPreparedBookDependencyWithoutMutatingTheFeature() {
    val map = MemberMapBuilder(1L, 2, 3).apply { for (member in StandardMembers.MANDATORY) add(member) }.build()
    val book = NakshaBook("42").apply { memberValues.add("routing:classification") }.snapshot(Id(1L))
    for ((text, expected) in listOf("unrelated text" to null, "routing:classification:unseen" to 42L)) {
      val feature = NakshaFeature("17").apply { setRaw("message", text) }
      val (prepared, plan) = JbEncoder.copyEncoding(feature, map, 4L, globalBook = book, action = Action.CREATE)
      val path = StandardMembers.GlobalBookFeatureNumber.path
      assertEquals(42L, prepared.getPath(path))
      val tuple = JbEncoder.encode(prepared, plan.copy(gzip = false))
      assertEquals(expected, tuple.globalBookTn?.featureNumber)
      assertEquals(expected, tuple.globalBook?.featureNumber)
      val decoded = tuple.decodeFeature(null)
      assertEquals(text, decoded["message"])
      assertEquals(expected, StandardMembers.GlobalBookFeatureNumber.get(decoded))
      assertEquals(42L, prepared.getPath(path), "encoding must not clear the caller's prepared path")
    }
  }
}

package naksha.jbon

import naksha.base.Action
import naksha.base.AnyObject
import naksha.base.Id
import naksha.base.TupleNumber
import naksha.model.objects.JsonPath
import naksha.model.objects.Member
import naksha.model.objects.MemberRetain
import naksha.model.objects.MemberType
import naksha.model.objects.NakshaBook
import naksha.model.objects.NakshaFeature
import naksha.model.objects.StandardMembers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JbEncodingTest {
  @Test
  fun preparedTupleCanSkipStructuredReferencesButKeepStringReferences() {
    val shape = AnyObject().apply { setRaw("detail", "unrelated descriptive value stored in the object") }
    val text = "long string supplied by the global book"
    val book = NakshaBook("training-book").apply { memberValues.add(shape); memberValues.add(text) }.snapshot(Id(1L))
    val map = MemberMapBuilder(1L, 2, 3).apply { for (member in StandardMembers.MANDATORY) add(member) }.build()
    val input = NakshaFeature("7").apply { setRaw("body", shape); setRaw("message", text) }
    val (prepared, encoding) = JbEncoder.copyEncoding(input, map, 4L, globalBook = book)
    val compressed = JbEncoder.encode(prepared, encoding.copy(gzip = false))
    val textOnly = JbEncoder.encode(prepared, encoding.copy(gzip = false, enableStructuredReferences = false))
    assertTrue(compressed.featureBytes.size < textOnly.featureBytes.size)
    for (tuple in listOf(compressed, textOnly)) {
      val feature = tuple.decodeFeature(null)
      assertEquals(text, feature.getRaw("message"))
      assertTrue(JbValueMatch.equal(shape, feature["body"]))
      assertFailsWith<naksha.base.NakshaException> { tuple.copy(globalBook = null).decodeFeature(null) }
    }
  }

  @Test
  fun prepareCopiesOnlyTheTouchedBranchesAndKeepsTheWireStageSeparate() {
    val map = MemberMapBuilder(1L, 2, 3).apply {
      for (member in StandardMembers.MANDATORY) add(member)
      add(Member("status", MemberType.INT32, JsonPath("properties", "status")).apply { retain = MemberRetain.ON })
    }.build()
    val prior = TupleNumber(1L, 2, 3, 7L, 4L)
    val input = NakshaFeature("7").apply {
      tupleNumber = prior
      setRaw(StandardMembers.TN, prior)
      properties.setRaw("status", "retain this mismatch")
    }
    val (prepared, encoding) = JbEncoder.copyEncoding(input, map, 8L, action = Action.UPDATE, atomic = true)
    assertEquals(prior, encoding.previousTupleNumber)
    assertEquals(prior, input.tupleNumber)
    assertEquals(prior, input.getRaw(StandardMembers.TN))
    assertEquals("retain this mismatch", input.properties.getRaw("status"))
    val retained = JbEncoder.encode(prepared, encoding.copy(gzip = false))
    assertEquals(Action.UPDATE, retained.action)
    assertEquals(0, map.indexOfPath(arrayOf("properties", "status")))
    assertEquals(1, retained.membersBook.length)
    assertEquals("status", retained.membersBook.getNameAt(0))
    assertEquals("7", retained.id.text)
    assertEquals("retain this mismatch", retained.decodeFeature(null).properties.getRaw("status"))

    val (dropped, dropEncoding) = JbEncoder.copyEncoding(input, map, 8L, retain = MemberRetain.OFF,
      action = Action.UPDATE, atomic = true)
    assertEquals("retain this mismatch", input.properties.getRaw("status"))
    assertNull(JbEncoder.encode(dropped, dropEncoding).decodeFeature(null).properties.getRaw("status"))
  }
}

package naksha.jbon

import naksha.base.AnyObject
import naksha.model.objects.NakshaFeature
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JbBookBuilderTest {
  @Test
  fun mergesWorkerSamplesAndKeepsRepeatableHighValueStrings() {
    val a = JbBookBuilder(32, 4)
    val b = JbBookBuilder(32, 4)
    val whole = JbBookBuilder(32, 4)
    val repeat = "same identifier-like string in all sample values"
    for (i in 0 until 12) {
      val sample = NakshaFeature((i + 1).toString()).apply {
        setRaw("unique", "one-off-$i")
        setRaw("value", repeat)
      }
      (if (i % 2 == 0) a else b).sample(sample)
      whole.sample(sample)
    }
    val merged = JbBookBuilder.merge(a, b).build().memberValues
    assertEquals(whole.build().memberValues.toList(), merged.toList())
    assertEquals(repeat, merged.first())
    assertFalse(merged.any { (it as? String)?.startsWith("one-off-") == true })
  }

  @Test
  fun boundedSamplingKeepsHotValuesAcrossManyUniqueCandidates() {
    val sampler = JbBookBuilder(8, 3)
    for (i in 0 until 500) {
      sampler.sample(NakshaFeature((i + 1).toString()).apply {
        setRaw("noise", "varied content that appears only once $i")
        setRaw("hot", "shared constant appears in every input")
      })
    }
    val book = sampler.build()
    assertTrue(book.length <= 3)
    assertEquals("shared constant appears in every input", book[0])
  }

  @Test
  fun structuredLookupChecksExactEqualityAndDoesNotHideRelocatedDescendants() {
    val value = AnyObject().apply { setRaw("a", "hello"); setRaw("b", "FB") }
    val reordered = AnyObject().apply { setRaw("b", "FB"); setRaw("a", "hello") }
    val collision = AnyObject().apply { setRaw("b", "Ea"); setRaw("a", "hello") }
    val book = JbBook(BookType.GLOBAL_BOOK, arrayOf(value))
    assertEquals(0, book.indexOfValue(reordered))
    assertEquals(-1, book.indexOfValue(collision))

    val encoder = JbEncoder2(book)
    encoder.encodeValue(reordered)
    assertEquals(1, encoder.end)
    assertEquals(0x20, encoder.getInt8(0).toInt() and 0xff)
    encoder.clear()
    encoder.enableStructuredReferences = false
    encoder.encodeValue(reordered)
    assertTrue(encoder.end > 1)

    encoder.enableStructuredReferences = true
    encoder.enableStringReferences = false
    val feature = AnyObject().apply { setRaw("p", reordered) }
    val plan = JbMemberReferenceBuilder().add(arrayOf("p", "b"), 0).build()
    val bytes = encoder.withMemberReferences(plan).buildTupleFromMap(feature)
    val members = JbBook(BookType.MEMBER_BOOK, arrayOf("relocated"), arrayOf("b"))
    val result = JbDecoder2(book, members).mapBytes(bytes).toAnyObject()
    assertEquals("relocated", (result["p"] as AnyObject)["b"])
  }
}

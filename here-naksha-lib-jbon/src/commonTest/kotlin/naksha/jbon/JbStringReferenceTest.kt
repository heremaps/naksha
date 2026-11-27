package naksha.jbon

import naksha.base.AnyObject
import naksha.base.NakshaException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class JbStringReferenceTest {
  private class SparseGlobalBook(private val index: Int, private val text: String) : IBook by HeapBook(BookType.GLOBAL_BOOK) {
    override fun indexOfString(string: String): Int = if (string == text) index else -1
    override fun getStringAt(index: Int): String? = if (this.index == index) text else null
  }

  private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

  private fun encoded(encoder: JbEncoder2): ByteArray = ByteArray(encoder.end) { encoder.getInt8(it) }

  @Test
  fun directReferenceUsesSmallestWidthAndCanBeSkippedWithoutABook() {
    val text = "an exact string; no splitting"
    val cases = listOf(
      63 to bytes(0xbd, 0xbf),
      64 to bytes(0xbe, 0x80, 0x40),
      16383 to bytes(0xbe, 0xbf, 0xff),
      16384 to bytes(0xbf, 0x80, 0x00, 0x40, 0x00),
      0x3fff_ffff to bytes(0xbf, 0xbf, 0xff, 0xff, 0xff),
    )
    for ((index, wire) in cases) {
      val book = SparseGlobalBook(index, text)
      val encoder = JbEncoder2(book)
      encoder.encodeValue(text)
      assertContentEquals(wire, encoded(encoder), "index $index")
      encoder.encodeValue(3)
      val decoder = JbDecoder2().mapBytes(encoded(encoder))
      val next = decoder.unitSize(0)
      assertEquals(wire.size, next)
      assertEquals(3, decoder.decodeValueAt(next))
      assertFailsWith<NakshaException> { decoder.decodeValueAt(0) }
      decoder.globalBook = book
      assertEquals(text, decoder.decodeValueAt(0))
    }
  }

  @Test
  fun constReferencesUseTheSpecifiedSlotsAndEmbeddedReferencesStillWork() {
    val encoder = JbEncoder2()
    encoder.encodeValue("UTF-8")
    assertContentEquals(bytes(0xbd, 0xd4), encoded(encoder))
    encoder.clear()
    encoder.encodeValue("naksha/int128")
    assertContentEquals(bytes(0xbe, 0xc0, 0x40), encoded(encoder))
    encoder.clear()
    encoder.encodeString("UTF-8")
    assertContentEquals(bytes(0x85, 0x55, 0x54, 0x46, 0x2d, 0x38), encoded(encoder))

    val decoder = JbDecoder2()
    assertEquals("UTF-8", decoder.mapBytes(bytes(0xbd, 0xd4)).decodeValueAt(0))
    assertEquals("UTF-8.", decoder.mapBytes(bytes(0x82, 0xd6, 20)).decodeValueAt(0))
    assertEquals("naksha/int128", decoder.mapBytes(bytes(0xbe, 0xc0, 0x40)).decodeValueAt(0))
    assertEquals(null, decoder.mapBytes(bytes(0x3c, 20)).decodeValueAt(0)) // Ordinary const ref stays undefined.
  }

  @Test
  fun memberAndGlobalStringReferencesDoNotReadElementSlots() {
    val members = HeapBook(BookType.MEMBER_BOOK).apply { put("member name", 42) }
    val global = HeapBook(BookType.GLOBAL_BOOK).apply { put("global key", 10) }
    val decoder = JbDecoder2(global, members)
    assertEquals("member name", decoder.mapBytes(bytes(0xbd, 0x40)).decodeValueAt(0))
    assertEquals(42, decoder.mapBytes(bytes(0x34, 0)).decodeValueAt(0))
    val feature = AnyObject().apply { setRaw("global key", true); setRaw("repeated value", "repeated value") }
    decoder.mapBytes(JbEncoder2(global).buildTupleFromMap(feature))
    assertEquals(true, decoder.toAnyObject().getRaw("global key"))
    assertEquals("repeated value", decoder.toAnyObject().getRaw("repeated value"))
    decoder.mapBytes(bytes(0xbd, 0))
    assertFailsWith<NakshaException> { decoder.decodeValueAt(0) } // No local book after remapping.
  }

  @Test
  fun rejectsMalformedReferencesAndReferencesInStringTables() {
    val decoder = JbDecoder2(membersBook = HeapBook(BookType.MEMBER_BOOK))
    for (wire in listOf(
      bytes(0xbd, 0x40), // members index out of bounds
      bytes(0xbd, 0xc3), // reserved const slot
      bytes(0x82, 0xc6, 3), // reserved const slot in a substring
      bytes(0x82, 0xc4, 0), // missing global string book in a substring
      bytes(0xbe, 0x80), // truncated direct reference
      bytes(0x81, 0xc6, 20), // substring reference must not consume the next unit
      bytes(0xd5, 3, 0x01, 0xbd, 0xd4), // direct reference in the local string table
      bytes(0xd5, 4, 0x01, 0x82, 0xc6, 20), // embedded reference in the local string table
    )) {
      decoder.mapBytes(wire)
      assertFailsWith<NakshaException> { decoder.decodeValueAt(0) }
    }
  }

  @Test
  fun embeddedCompressionPreservesPunctuationAndPrefixAtNonzeroOffsets() {
    val global = HeapBook(BookType.GLOBAL_BOOK).apply { put("hello", 1); put("urn:here", 2) }
    val encoder = JbEncoder2(global)
    encoder.encodeValue(3)
    val punctuation = encoder.encodeText("hello!")
    val prefix = encoder.encodeText("urn:here:type!")
    val decoder = JbDecoder2(global).mapBytes(encoded(encoder))
    assertTrue(decoder.unitSize(punctuation) < "hello!".length + 1)
    assertEquals("hello!", decoder.decodeValueAt(punctuation))
    // The compressed tail may reference the local book; decode the whole tuple to load it.
    assertContentEquals(bytes(0xdc, 1), encoded(encoder).copyOfRange(prefix + 1, prefix + 3))
    val feature = AnyObject().apply { setRaw("prefix", "urn:here:type!") }
    decoder.mapBytes(encoder.buildTupleFromMap(feature))
    assertEquals("urn:here:type!", decoder.toAnyObject().getRaw("prefix"))
  }
}

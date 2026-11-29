package naksha.jbon

import naksha.base.AnyObject
import naksha.base.NakshaException
import naksha.base.Platform
import naksha.base.PlatformListApi.PlatformListApiCompanion.array_set
import naksha.base.PlatformMapApi.PlatformMapApiCompanion.map_set
import naksha.base.Symbols
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JbStringReferenceTest {
  private class SparseGlobalBook(private val index: Int, private val text: String) : IBook by HeapBook(BookType.GLOBAL_BOOK) {
    override val length: Int get() = index + 1
    override fun get(index: Int): Any? = getStringAt(index)
    override fun indexOfValue(value: Any?): Int = if (value == text) index else -1
    override fun getStringAt(index: Int): String? = if (this.index == index) text else null
  }

  private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

  private fun encoded(encoder: JbEncoder2): ByteArray = ByteArray(encoder.end) { encoder.getInt8(it) }

  @Test
  fun ordinaryReferenceUsesSmallestWidthAndCanBeSkippedWithoutABook() {
    val text = "an exact string; no splitting"
    val cases = listOf(
      15 to bytes(0x2f),
      16 to bytes(0x38, 0x10),
      255 to bytes(0x38, 0xff),
      256 to bytes(0x39, 0x01, 0x00),
      65535 to bytes(0x39, 0xff, 0xff),
      65536 to bytes(0x3a, 0x01, 0x00, 0x00),
      16777216 to bytes(0x3b, 0x01, 0x00, 0x00, 0x00),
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
    assertContentEquals(bytes(0x3c, 20), encoded(encoder))
    encoder.clear()
    encoder.encodeValue("naksha/int128")
    assertContentEquals(bytes(0x3c, 64), encoded(encoder))
    encoder.clear()
    encoder.encodeString("UTF-8")
    assertContentEquals(bytes(0x85, 0x55, 0x54, 0x46, 0x2d, 0x38), encoded(encoder))

    val decoder = JbDecoder2()
    assertEquals("UTF-8", decoder.mapBytes(bytes(0x3c, 20)).decodeValueAt(0))
    assertEquals("UTF-8.", decoder.mapBytes(bytes(0x82, 0xd6, 20)).decodeValueAt(0))
    assertEquals("naksha/int128", decoder.mapBytes(bytes(0x3c, 64)).decodeValueAt(0))
  }

  @Test
  fun wholeStringReferencesAddressValuesNotNames() {
    val members = HeapBook(BookType.MEMBER_BOOK).apply { put("member name", 42) }
    val global = JbBook(BookType.GLOBAL_BOOK, arrayOf("global key"), arrayOf("slot name"))
    val decoder = JbDecoder2(global, members)
    assertEquals(42, decoder.mapBytes(bytes(0x10)).decodeValueAt(0))
    assertEquals("global key", decoder.mapBytes(bytes(0x20)).decodeValueAt(0))
    val feature = AnyObject().apply { setRaw("global key", true); setRaw("repeated value", "repeated value") }
    decoder.mapBytes(JbEncoder2(global).buildTupleFromMap(feature))
    assertEquals(true, decoder.toAnyObject().getRaw("global key"))
    assertEquals("repeated value", decoder.toAnyObject().getRaw("repeated value"))
    decoder.mapBytes(bytes(0x30, 0))
    assertFailsWith<NakshaException> { decoder.decodeValueAt(0) } // No local book after remapping.
  }

  @Test
  fun rejectsMalformedReferences() {
    val decoder = JbDecoder2(membersBook = HeapBook(BookType.MEMBER_BOOK))
    for (wire in listOf(
      bytes(0x10), // members index out of bounds
      bytes(0x3c, 3), // reserved const slot
      bytes(0x82, 0xc6, 3), // reserved const slot in a substring
      bytes(0x82, 0xc4, 0), // missing global string book in a substring
      bytes(0x39, 0x80), // truncated ordinary reference
      bytes(0x81, 0xc6, 20), // substring reference must not consume the next unit
      bytes(0xd5, 3, 0x01), // retired Dictionary structure
    )) {
      decoder.mapBytes(wire)
      assertFailsWith<NakshaException> { decoder.decodeValueAt(0) }
    }
  }

  @Test
  fun embeddedCompressionPreservesPunctuationAndPrefixAtNonzeroOffsets() {
    val global = HeapBook(BookType.GLOBAL_BOOK).apply { put("hello-slot", "hello"); put("prefix-slot", "urn:here") }
    val encoder = JbEncoder2(global)
    encoder.encodeValue(3)
    val punctuation = encoder.encodeText("hello!")
    val prefix = encoder.encodeText("urn:here:type!")
    val decoder = JbDecoder2(global).mapBytes(encoded(encoder))
    assertTrue(decoder.unitSize(punctuation) < "hello!".length + 1)
    assertEquals("hello!", decoder.decodeValueAt(punctuation))
    assertContentEquals(bytes(0xdc, 1), encoded(encoder).copyOfRange(prefix + 1, prefix + 3))
    val feature = AnyObject().apply { setRaw("prefix", "urn:here:type!") }
    decoder.mapBytes(encoder.buildTupleFromMap(feature))
    assertEquals("urn:here:type!", decoder.toAnyObject().getRaw("prefix"))
  }

  @Test
  fun unrelatedBookDoesNotInternUnmatchedValueWords() {
    val book = JbBook(BookType.GLOBAL_BOOK, arrayOf("irrelevant"))
    val texts = listOf("alpha bravo charlie", "déjà unicode🙂 tally", "one two", "three xx", "multiple:levels:without:match!")
    val feature = AnyObject().apply { for ((i, text) in texts.withIndex()) setRaw("item$i", text) }
    val baseline = JbEncoder().buildTupleFromMap(feature)
    val packed = JbEncoder(book).buildTupleFromMap(feature)
    assertContentEquals(baseline, packed)
    val decoded = JbDecoder(book).mapBytes(packed).toAnyObject()
    for ((i, text) in texts.withIndex()) assertEquals(text, decoded.getRaw("item$i"))
  }

  @Test
  fun objectEncodingUsesBackingEntriesInTheirOriginalOrder() {
    val visible = AnyObject().apply {
      setRaw("second", "recorded first")
      setRaw("first", null)
      setRaw("data", byteArrayOf(1, -2, 3))
      setRaw("child", AnyObject().apply { setRaw("inner", 8) })
    }
    val custom = object : AnyObject() {
      override val entries get() = visible.entries
    }.apply { setRaw("hidden", true) }
    val encoder = JbEncoder()
    val decoded = JbDecoder().mapBytes(encoder.buildTupleFromMap(visible)).toAnyObject()
    assertEquals(listOf("second", "first", "data", "child"), decoded.keys.toList())
    val backing = JbDecoder().mapBytes(encoder.buildTupleFromMap(custom)).toAnyObject()
    assertEquals(listOf("hidden"), backing.keys.toList())
    assertEquals(true, backing.getRaw("hidden"))
  }

  @Test
  fun encodingAndMatchingRawContainersDoesNotBindProxies() {
    val rawObject = Platform.newMap()
    val rawList = Platform.newList()
    map_set(rawObject, "text", "a longer value for a global structured entry")
    array_set(rawList, 0, rawObject)
    val root = AnyObject().apply { setRaw("list", rawList) }
    val bookValue = AnyObject().apply { setRaw("text", "a longer value for a global structured entry") }
    val book = JbBook(BookType.GLOBAL_BOOK, arrayOf(bookValue))
    val symbol = Platform.DEFAULT_SYMBOL
    assertFalse(Symbols.has(rawObject, symbol))
    assertFalse(Symbols.has(rawList, symbol))
    val literal = JbEncoder().buildTupleFromMap(root)
    val referenced = JbEncoder(book).buildTupleFromMap(root)
    assertTrue(referenced.size < literal.size)
    assertFalse(Symbols.has(rawObject, symbol))
    assertFalse(Symbols.has(rawList, symbol))
    val decodedLiteral = JbDecoder().mapBytes(literal).toAnyObject()
    val decodedRef = JbDecoder(book).mapBytes(referenced).toAnyObject()
    assertEquals(Platform.toJSON(decodedLiteral), Platform.toJSON(decodedRef))
  }
}

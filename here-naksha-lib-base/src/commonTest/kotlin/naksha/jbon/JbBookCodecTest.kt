package naksha.jbon

import naksha.base.AnyObject
import naksha.base.Id
import naksha.base.NakshaException
import naksha.base.Platform.PlatformCompanion.UNDEFINED
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

class JbBookCodecTest {
  @Test
  fun separateBookRoundTripsItsIdentityNamesAndValues() {
    val source = AnyObject().apply { setRaw("data", byteArrayOf(1, 2)) }
    val names = arrayOf("label", "score", "extra", "deleted")
    val book = JbBook(BookType.GLOBAL_BOOK, arrayOf("Main Street", 42, source, UNDEFINED), names,
      Id.textToNumber("db"), "db", 17L)
    names[0] = "mutated"
    (source.getRaw("data") as ByteArray)[0] = 9
    val encoded = JbEncoder2.encodeBook(book)
    assertEquals(0xc6, encoded[0].toInt() and 0xcf)
    assertEquals(encoded.size, JbDecoder2().mapBytes(encoded).unitSize(0))
    val decoded = JbDecoder2.decodeBook(encoded)
    assertEquals(BookType.GLOBAL_BOOK, decoded.bookType)
    assertEquals("db", decoded.databaseId)
    assertEquals(17L, decoded.featureNumber)
    assertNull(decoded.id)
    assertEquals("label", decoded.getNameAt(0))
    assertEquals("Main Street", decoded.getStringAt(0))
    assertNull(decoded.getStringAt(1))
    assertEquals(42, decoded[1])
    val read = (decoded[2] as AnyObject).getRaw("data") as ByteArray
    assertContentEquals(byteArrayOf(1, 2), read)
    read[0] = 8
    assertContentEquals(byteArrayOf(1, 2), (decoded[2] as AnyObject).getRaw("data") as ByteArray)
    assertSame(UNDEFINED, decoded[3])
    assertFailsWith<NakshaException> { JbDecoder2.decodeBook(encoded + byteArrayOf(0)) }
  }

  @Test
  fun objectBoundarySeparatesOptionalLocalBookAndDecoderResetsOnReuse() {
    val decoder = JbDecoder2()
    val encoded = JbEncoder2().buildTupleFromMap(AnyObject().apply { setRaw("key", "value") })
    decoder.mapBytes(encoded)
    val objectSize = decoder.unitSize(0)
    assertEquals(0xc6, encoded[objectSize].toInt() and 0xcf)
    assertEquals("value", decoder.toAnyObject().getRaw("key"))
    assertNotNull(decoder.localBook)
    assertEquals(0, decoder.mapBytes(byteArrayOf(0xc3.toByte())).toAnyObject().size)
    assertNull(decoder.localBook)
    assertFailsWith<NakshaException> { decoder.mapBytes(encoded + byteArrayOf(0)).toAnyObject() }
    assertFailsWith<NakshaException> { decoder.mapBytes(byteArrayOf(0xd3.toByte(), 2, 0x43)).toAnyObject() }
  }

  @Test
  fun structureSizeIncludesTheHeaderAtWidthTransitions() {
    val cases = listOf(253 to 2, 254 to 3, 65532 to 3, 65533 to 5)
    for ((length, header) in cases) {
      val encoder = JbEncoder2()
      encoder.encodeByteArray(ByteArray(length))
      val bytes = ByteArray(encoder.end) { encoder.getInt8(it) }
      val decoder = JbDecoder2().mapBytes(bytes)
      assertEquals(length + header, decoder.unitSize(0))
      assertEquals(length, (decoder.decodeValueAt(0) as ByteArray).size)
    }
  }
}

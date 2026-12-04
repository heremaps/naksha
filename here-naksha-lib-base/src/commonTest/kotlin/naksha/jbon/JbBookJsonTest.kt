package naksha.jbon

import naksha.base.AnyList
import naksha.base.AnyObject
import naksha.base.Id
import naksha.base.NakshaException
import naksha.base.Platform
import naksha.base.PlatformMap
import naksha.base.proxy
import naksha.model.objects.NakshaBook
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull

class JbBookJsonTest {
  private val database = Id(17L)

  @Test
  fun restoresJsonNativeSlotsForEveryBookKind() {
    val values = """["Main Street",null,true,42,"Main Street",{"children":["north",null,{"visible":false}]}]"""
    val names = arrayOf("label", "missing", "visible", "count", "duplicate", "details")
    for (kind in listOf(BookType.LOCAL_BOOK, BookType.MEMBER_BOOK, BookType.GLOBAL_BOOK)) {
      val namesField = if (kind == BookType.LOCAL_BOOK) "" else ",\"memberNames\":[${names.joinToString(",") { "\"$it\"" }}]"
      val source = parse("""{"id":"42","book_type":${kind.typeNumber},"memberValues":$values$namesField}""")
      val original = source.snapshot(database)
      val materialized = original.decodeNakshaBook()
      val restored = parse(Platform.toJSON(materialized)).snapshot(database)
      val binary = JbEncoder.encodeBook(original)
      val restoredFromBinary = parse(Platform.toJSON(JbDecoder.decodeBook(binary).decodeNakshaBook())).snapshot(database)

      assertEquals("42", materialized.id)
      assertNull(materialized.tupleNumber)
      assertEquals(kind, restored.bookType)
      assertEquals(17L, restored.databaseNumber)
      assertEquals(42L, restored.featureNumber)
      assertEquals(6, restored.length)
      assertEquals(kind != BookType.LOCAL_BOOK, restored.hasNames())
      for (i in names.indices) assertEquals(if (restored.hasNames()) names[i] else null, restored.getNameAt(i))
      assertEquals("Main Street", restored[0])
      assertNull(restored[1])
      assertEquals(true, restored[2])
      assertEquals(42, restored[3])
      assertEquals("Main Street", restored[4])
      val details = assertIs<AnyObject>(restored[5])
      val children = assertIs<AnyList>(details["children"])
      assertNull(children[1])
      assertEquals(false, assertIs<AnyObject>(children[2])["visible"])
      assertContentEquals(binary, JbEncoder.encodeBook(restored))
      assertContentEquals(binary, JbEncoder.encodeBook(restoredFromBinary))
    }
  }

  @Test
  fun restoredGlobalBookKeepsStringAndStructuredReferences() {
    val source = parse("""{"id":"42","book_type":2,"memberValues":["northbound routing corridor",{"name":"signal at the junction","lanes":3}]}""")
    val original = source.snapshot(database)
    val restored = parse(Platform.toJSON(original.decodeNakshaBook())).snapshot(database)
    val feature = AnyObject().apply {
      setRaw("message", "northbound routing corridor")
      setRaw("detail", original[1])
    }
    val bytes = JbEncoder(original).buildTupleFromMap(feature)
    assertEquals(0, restored.indexOfValue("northbound routing corridor"))
    assertEquals(1, restored.indexOfValue(original[1]))
    assertContentEquals(bytes, JbEncoder(restored).buildTupleFromMap(feature))
    assertEquals(Platform.toJSON(feature), Platform.toJSON(JbDecoder(restored).mapBytes(bytes).toAnyObject()))
  }

  @Test
  fun rejectsInvalidMemberNamesWhenSnapshottingRestoredJson() {
    for (names in listOf("", """, "memberNames":["onlyOne"]""", """, "memberNames":["duplicate","duplicate"]""")) {
      val restored = parse("""{"id":"42","book_type":1,"memberValues":[1,null]$names}""")
      assertFailsWith<NakshaException> { restored.snapshot(database) }
    }
  }

  @Test
  fun plainJsonRestoreDoesNotInterpretJbonTypeMarkers() {
    val json = """{"id":"42","book_type":2,"memberValues":[
      {"@type":"naksha:tagmap","kind":"road"},
      {"@type":"naksha:object","kind":"road"},
      "data:naksha/int64,9223372036854775807"
    ]}"""
    val book = parse(json).snapshot(database)
    for ((i, type) in listOf("tagmap", "object").withIndex()) {
      val value = assertIs<AnyObject>(book[i])
      assertEquals("naksha:$type", value["@type"])
      val encoder = JbEncoder()
      val at = encoder.encodeValue(value)
      assertEquals(JB2_STRUCT_OBJECT, encoder.getInt8(at).toInt() and JB2_STRUCT_TYPE_MASK)
    }
    assertEquals("data:naksha/int64,9223372036854775807", book[2])
  }

  @Test
  fun binaryBookPreservesByteArrayTypeButFeatureJsonDoesNot() {
    val source = NakshaBook("42").apply { memberValues.add(byteArrayOf(1, -2, 3)) }
    val book = source.snapshot(database)
    val binary = JbDecoder.decodeBook(JbEncoder.encodeBook(book))
    assertContentEquals(byteArrayOf(1, -2, 3), assertIs<ByteArray>(binary[0]))
    assertContentEquals(byteArrayOf(1, -2, 3), assertIs<ByteArray>(book.decodeNakshaBook()[0]))

    val restored = parse(Platform.toJSON(source)).snapshot(database)
    assertEquals(1, restored.length)
    assertFalse(restored[0] is ByteArray)
  }

  @Test
  fun reservedMapTagCannotBeWrittenOrRead() {
    val encoder = JbEncoder()
    val start = encoder.startStruct()
    assertFailsWith<NakshaException> { encoder.endStruct(JB2_STRUCT_RESERVED_MAP, start) }
    for (bytes in listOf(byteArrayOf(0xc1.toByte()), byteArrayOf(0xd1.toByte(), 4, 0x81.toByte(), 0x61))) {
      val decoder = JbDecoder().mapBytes(bytes)
      assertFailsWith<NakshaException> { decoder.unitSize(0) }
      assertFailsWith<NakshaException> { decoder.decodeValueAt(0) }
    }
  }

  @Test
  fun featureJsonAndJbonRoundTripNestedValuesAndLiteralTypeProperties() {
    val json = """{"id":"42","@type":["naksha:object",5],"emptyObject":{},"emptyArray":[],"children":["Schön 🧭",null,true,false,-2147483648,2147483647,1.25,{"@type":"naksha:tagmap","label":"literal"}]}"""
    val feature = assertIs<PlatformMap>(Platform.fromJSON(json)).proxy(AnyObject::class)
    val bytes = JbEncoder().buildTupleFromMap(feature)
    val restored = JbDecoder().mapBytes(bytes).toAnyObject()
    val text = Platform.toJSON(restored)
    val parsedAgain = assertIs<PlatformMap>(Platform.fromJSON(text)).proxy(AnyObject::class)
    assertEquals(Platform.toJSON(feature), text)
    assertContentEquals(bytes, JbEncoder().buildTupleFromMap(parsedAgain))
  }

  @Test
  fun tagMapAndTagListWireTypesRemainReadableAsJsonContainers() {
    val map = AnyObject().apply { setRaw("surface", "paved") }
    val list = AnyList().apply { add("priority"); add("verified") }
    val encoder = JbEncoder().apply { enableStringReferences = false }
    val mapAt = encoder.encodeTagMap(map)
    val listAt = encoder.encodeTagList(list)
    assertEquals(JB2_STRUCT_TAG_MAP, encoder.getInt8(mapAt).toInt() and JB2_STRUCT_TYPE_MASK)
    assertEquals(JB2_STRUCT_TAG_LIST, encoder.getInt8(listAt).toInt() and JB2_STRUCT_TYPE_MASK)
    val decoder = JbDecoder().mapBytes(ByteArray(encoder.end) { encoder.getInt8(it) })
    val decodedMap = assertIs<AnyObject>(decoder.decodeValueAt(mapAt))
    val decodedList = assertIs<AnyList>(decoder.decodeValueAt(listAt))
    assertEquals(Platform.toJSON(map), Platform.toJSON(decodedMap))
    assertEquals(Platform.toJSON(list), Platform.toJSON(decodedList))
  }

  private fun parse(json: String): NakshaBook = assertIs<PlatformMap>(Platform.fromJSON(json)).proxy(NakshaBook::class)
}

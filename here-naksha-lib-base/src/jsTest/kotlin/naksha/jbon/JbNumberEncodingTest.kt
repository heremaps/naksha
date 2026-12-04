package naksha.jbon

import naksha.base.NakshaException
import kotlin.js.JSON
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class JbNumberEncodingTest {
  @Test
  fun choosesNumericWidthWithoutLosingJavaScriptJsonValues() {
    val cases = listOf(
      Triple("42", JB2_INT8, 42),
      Triple("2147483647", JB2_INT32, Int.MAX_VALUE),
      Triple("-2147483648", JB2_INT32, Int.MIN_VALUE),
      Triple("2147483648", JB2_INT64, 2147483648L),
      Triple("9007199254740991", JB2_INT64, 9007199254740991L),
      Triple("9007199254740992", JB2_FLOAT64, 9007199254740992.0),
      Triple("1.25", JB2_FLOAT32, 1.25),
      Triple("1.1", JB2_FLOAT64, 1.1),
    )
    for ((literal, tag, expected) in cases) {
      val (actualTag, decoded) = encodeAndDecode(JSON.parse<Any>(literal))
      assertEquals(tag, actualTag, literal)
      assertEquals(expected, decoded, literal)
    }
  }

  @Test
  fun preservesNegativeZeroInTheFloatPayload() {
    val (tag, decoded) = encodeAndDecode(JSON.parse<Any>("-0"))
    assertEquals(JB2_FLOAT32, tag)
    assertTrue(js("Object.is(decoded, -0)").unsafeCast<Boolean>())
  }

  @Test
  fun preservesSignedInt64BoundariesAndRejectsOversizeBigInts() {
    for (number in listOf(Long.MIN_VALUE, Long.MAX_VALUE)) {
      val (tag, decoded) = encodeAndDecode(number)
      assertEquals(JB2_INT64, tag)
      assertEquals(number, decoded)
    }
    val encoder = JbEncoder()
    assertFailsWith<NakshaException> { encoder.encodeValue(js("BigInt('9223372036854775808')")) }
    assertFailsWith<NakshaException> { encoder.encodeValue(js("BigInt('-9223372036854775809')")) }
    assertEquals(0, encoder.end)
  }

  private fun encodeAndDecode(value: Any): Pair<Int, Any?> {
    val encoder = JbEncoder()
    val at = encoder.encodeValue(value)
    val bytes = ByteArray(encoder.end) { encoder.getInt8(it) }
    return (bytes[at].toInt() and 0xff) to JbDecoder().mapBytes(bytes).decodeValueAt(at)
  }
}

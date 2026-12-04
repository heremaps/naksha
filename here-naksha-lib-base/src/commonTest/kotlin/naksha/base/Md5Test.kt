package naksha.base

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class Md5Test {
  @Test
  fun stableAcrossTargetsForIdentifiersAndMultipleBlocks() {
    val vectors = listOf(
      "" to "d41d8cd98f00b204e9800998ecf8427e",
      "abc" to "900150983cd24fb0d6963f7d28e17f72",
      "abcdefghijklmnopqrstuvwxyz" to "c3fcd3d76192e4007dfb496cca67e13b",
      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789" to "d174ab98d277d9f5a5611c2c9f419d9f",
      "1234567890".repeat(8) to "57edf4a22be3c955ac49da2e2107b67a",
    )
    for ((value, expected) in vectors) {
      val bytes = Platform.md5(value)
      val hex = buildString { for (byte in bytes) append((byte.toInt() and 0xff).toString(16).padStart(2, '0')) }
      assertEquals(expected, hex)
      assertContentEquals(bytes, Platform.md5(value.encodeToByteArray()))
    }
  }
}

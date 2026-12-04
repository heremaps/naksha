package naksha.base

import kotlin.math.abs
import kotlin.math.sin

/** RFC 1321 MD5 for compatibility with Naksha's existing numeric Id derivation. Not for security decisions. @since 3.0 */
internal object JsMd5 {
  private val shifts = intArrayOf(7, 12, 17, 22, 5, 9, 14, 20, 4, 11, 16, 23, 6, 10, 15, 21)
  private val constants = IntArray(64) { (abs(sin(it + 1.0)) * 4294967296.0).toLong().toInt() }

  fun digest(bytes: ByteArray): ByteArray {
    val words = IntArray(16)
    var a0 = 0x67452301
    var b0 = 0xefcdab89u.toInt()
    var c0 = 0x98badcfeu.toInt()
    var d0 = 0x10325476
    val length = bytes.size.toLong()
    val bitLength = length shl 3
    val padded = (length + 72) and -64L
    var offset = 0L
    while (offset < padded) {
      for (word in words.indices) {
        var value = 0
        for (byte in 0..3) {
          val pos = offset + word * 4 + byte
          val octet = when {
            pos < length -> bytes[pos.toInt()].toInt() and 0xff
            pos == length -> 0x80
            pos >= padded - 8 -> (bitLength ushr ((pos - (padded - 8)).toInt() * 8)).toInt() and 0xff
            else -> 0
          }
          value = value or (octet shl (byte * 8))
        }
        words[word] = value
      }
      var a = a0
      var b = b0
      var c = c0
      var d = d0
      for (round in 0..63) {
        val f: Int
        val index: Int
        when (round ushr 4) {
          0 -> { f = (b and c) or (b.inv() and d); index = round }
          1 -> { f = (d and b) or (d.inv() and c); index = (5 * round + 1) and 15 }
          2 -> { f = b xor c xor d; index = (3 * round + 5) and 15 }
          else -> { f = c xor (b or d.inv()); index = (7 * round) and 15 }
        }
        val sum = a + f + constants[round] + words[index]
        a = d
        d = c
        c = b
        b += sum.rotateLeft(shifts[(round ushr 4) * 4 + (round and 3)])
      }
      a0 += a
      b0 += b
      c0 += c
      d0 += d
      offset += 64
    }
    val state = intArrayOf(a0, b0, c0, d0)
    return ByteArray(16) { i -> (state[i ushr 2] ushr ((i and 3) * 8)).toByte() }
  }
}

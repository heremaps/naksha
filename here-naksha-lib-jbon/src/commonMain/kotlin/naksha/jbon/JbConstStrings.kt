package naksha.jbon

/** The immutable `const` string table defined in JBON2.md. Unassigned slots are reserved. @since 3.0 */
internal object JbConstStrings {
  private val strings = arrayOfNulls<String>(103).apply {
    this[0] = "US-ASCII"
    this[1] = "ISO-8859-1"
    this[2] = "ISO-8859-2"
    this[5] = "ISO-8859-5"
    this[6] = "Shift_JIS"
    this[7] = "EUC-JP"
    this[8] = "GBK"
    this[9] = "Big5"
    this[10] = "KOI8-R"
    this[15] = "ISO-8859-15"
    this[16] = "Windows-1251"
    this[17] = "Windows-1252"
    this[20] = "UTF-8"
    this[21] = "UTF-16"
    this[22] = "UTF-16BE"
    this[23] = "UTF-16LE"
    this[24] = "UTF-32"
    this[25] = "UTF-32BE"
    this[26] = "UTF-32LE"
    this[29] = "charset"
    this[30] = "Naksha"
    this[31] = "GeoJSON"
    this[32] = "JSON"
    this[33] = "properties"
    this[34] = "geometry"
    this[35] = "referencePoint"
    this[36] = "@ns:com:here:xyz"
    this[40] = "application/octet-stream"
    this[41] = "application/jbon"
    this[42] = "application/twkb"
    this[43] = "naksha/timestamp"
    this[44] = "naksha/bool"
    this[50] = "application/text"
    this[51] = "application/json"
    this[52] = "application/json64"
    this[53] = "application/jsonc"
    this[54] = "application/jsonc64"
    this[55] = "application/jsonx"
    this[60] = "naksha/int8"
    this[61] = "naksha/int16"
    this[62] = "naksha/int32"
    this[63] = "naksha/int64"
    this[64] = "naksha/int128"
    this[70] = "naksha/int8a"
    this[71] = "naksha/int16a"
    this[72] = "naksha/int32a"
    this[73] = "naksha/int64a"
    this[74] = "naksha/int128a"
    this[80] = "naksha/float8"
    this[81] = "naksha/float16"
    this[82] = "naksha/float32"
    this[83] = "naksha/float64"
    this[84] = "naksha/float128"
    this[90] = "application/float8a"
    this[91] = "application/float16a"
    this[92] = "application/float32a"
    this[93] = "application/float64a"
    this[94] = "application/float128a"
    this[100] = "content-encoding"
    this[101] = "GZIP"
    this[102] = "LZ4"
  }

  private val indices = HashMap<String, Int>().apply {
    for (index in strings.indices) {
      val value = strings[index] ?: continue
      put(value, index)
    }
  }

  operator fun get(index: Int): String? = strings.getOrNull(index)

  fun indexOf(value: String): Int = indices[value] ?: -1
}

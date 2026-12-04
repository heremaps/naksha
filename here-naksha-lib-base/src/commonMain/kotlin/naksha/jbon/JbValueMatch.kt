package naksha.jbon

import naksha.base.PlatformList
import naksha.base.PlatformListApi.PlatformListApiCompanion.array_get
import naksha.base.PlatformListApi.PlatformListApiCompanion.array_get_length
import naksha.base.PlatformMap
import naksha.base.PlatformMapApi.PlatformMapApiCompanion.map_contains_key
import naksha.base.PlatformMapApi.PlatformMapApiCompanion.map_get
import naksha.base.PlatformMapApi.PlatformMapApiCompanion.map_iterator
import naksha.base.PlatformMapApi.PlatformMapApiCompanion.map_key_iterator
import naksha.base.PlatformMapApi.PlatformMapApiCompanion.map_size

/** Bounded fingerprints and exact comparisons over the backing containers. @since 3.0 */
internal object JbValueMatch {
  const val MAX_CHILDREN = 12
  const val MAX_DEPTH = 2

  fun isStructured(value: Any?): Boolean = when (jbRawValue(value)) {
    is ByteArray -> false
    is PlatformMap, is PlatformList -> true
    else -> false
  }

  fun fingerprint(value: Any?): Int? = fingerprint(value, MAX_DEPTH)

  /** Cheap order-independent key signature; equality still compares keys and values. @since 3.0 */
  fun keySignature(value: Any?): Int? {
    val map = jbRawValue(value) as? PlatformMap ?: return null
    var signature = 31 * map_size(map)
    val keys = map_key_iterator(map)
    while (true) {
      val next = keys.next()
      if (next.done) return signature
      val key = next.value as? String ?: return null
      signature += key.hashCode().rotateLeft(13) xor key.length
    }
  }

  private fun fingerprint(value: Any?, depth: Int): Int? = when (val raw = jbRawValue(value)) {
    null -> 1
    is String -> 31 * raw.hashCode() + 2
    is Boolean -> if (raw) 3 else 4
    is Int -> 31 * raw + 5
    is Long -> 31 * raw.hashCode() + 6
    is ByteArray -> null
    is PlatformMap -> fingerprintObject(raw, depth)
    is PlatformList -> fingerprintArray(raw, depth)
    else -> null
  }

  private fun fingerprintObject(map: PlatformMap, depth: Int): Int? {
    val size = map_size(map)
    if (depth <= 0 || size > MAX_CHILDREN) return null
    var hash = 7 + 31 * size
    if (!visitObject(map) { key, item ->
      val valueHash = fingerprint(item, depth - 1) ?: return null
      hash += 31 * key.hashCode() xor valueHash.rotateLeft(9)
      true
    }) return null
    return hash
  }

  private fun fingerprintArray(list: PlatformList, depth: Int): Int? {
    val size = array_get_length(list)
    if (depth <= 0 || size > MAX_CHILDREN) return null
    var hash = 8
    for (i in 0 until size) hash = 31 * hash + (fingerprint(array_get(list, i), depth - 1) ?: return null)
    return hash
  }

  fun equal(a: Any?, b: Any?): Boolean = equal(a, b, MAX_DEPTH)

  private fun equal(a: Any?, b: Any?, depth: Int): Boolean {
    val rawB = jbRawValue(b)
    return when (val rawA = jbRawValue(a)) {
      null -> rawB == null
      is String -> rawB is String && rawA == rawB
      is Boolean -> rawB is Boolean && rawA == rawB
      is Int -> rawB is Int && rawA == rawB
      is Long -> rawB is Long && rawA == rawB
      is ByteArray -> false
      is PlatformMap -> {
        if (depth <= 0 || rawB !is PlatformMap || map_size(rawA) != map_size(rawB)) return false
        visitObject(rawA) { key, item -> map_contains_key(rawB, key) && equal(item, map_get(rawB, key), depth - 1) }
      }
      is PlatformList -> {
        val size = array_get_length(rawA)
        if (depth <= 0 || rawB !is PlatformList || size != array_get_length(rawB)) return false
        for (i in 0 until size) if (!equal(array_get(rawA, i), array_get(rawB, i), depth - 1)) return false
        true
      }
      else -> false
    }
  }

  private inline fun visitObject(map: PlatformMap, visit: (String, Any?) -> Boolean): Boolean {
    val iterator = map_iterator(map)
    while (true) {
      val next = iterator.next()
      if (next.done) return true
      val entry = next.value
      val key = array_get(entry, 0) as? String ?: return false
      if (!visit(key, array_get(entry, 1))) return false
    }
  }
}

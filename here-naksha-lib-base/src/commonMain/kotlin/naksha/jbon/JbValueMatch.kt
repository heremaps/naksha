package naksha.jbon

import naksha.base.ITagList
import naksha.base.ITagMap
import naksha.base.ListProxy
import naksha.base.MapProxy
import naksha.geo.SpGeometry

/** Bounded, order-independent Object fingerprints. Fingerprints are never used as proof of equality. @since 3.0 */
internal object JbValueMatch {
  private const val MAX_CHILDREN = 12
  private const val MAX_DEPTH = 2

  fun isStructured(value: Any?): Boolean =
    (value is MapProxy<*, *> && value !is ITagMap && value !is SpGeometry) || (value is ListProxy<*> && value !is ITagList)

  fun fingerprint(value: Any?): Int? = fingerprint(value, MAX_DEPTH)

  private fun fingerprint(value: Any?, depth: Int): Int? {
    return when (value) {
      null -> 1
      is String -> 31 * value.hashCode() + 2
      is Boolean -> if (value) 3 else 4
      is Int -> 31 * value + 5
      is Long -> 31 * value.hashCode() + 6
      is MapProxy<*, *> -> {
        if (depth <= 0 || !isStructured(value) || value.size > MAX_CHILDREN) return null
        var hash = 7 + 31 * value.size
        for (entry in value) {
          val key = entry.key as? String ?: return null
          val valueHash = fingerprint(entry.value, depth - 1) ?: return null
          hash += 31 * key.hashCode() xor valueHash.rotateLeft(9)
        }
        hash
      }
      is ListProxy<*> -> {
        if (depth <= 0 || value is ITagList || value.size > MAX_CHILDREN) return null
        var hash = 8
        for (item in value) hash = 31 * hash + (fingerprint(item, depth - 1) ?: return null)
        hash
      }
      else -> null
    }
  }

  fun equal(a: Any?, b: Any?): Boolean = equal(a, b, MAX_DEPTH)

  private fun equal(a: Any?, b: Any?, depth: Int): Boolean {
    return when (a) {
      null -> b == null
      is String -> b is String && a == b
      is Boolean -> b is Boolean && a == b
      is Int -> b is Int && a == b
      is Long -> b is Long && a == b
      is MapProxy<*, *> -> {
        if (depth <= 0 || b !is MapProxy<*, *> || !isStructured(a) || !isStructured(b) || a.size != b.size) return false
        @Suppress("UNCHECKED_CAST")
        val other = b as MapProxy<String, Any>
        for (entry in a) {
          val key = entry.key as? String ?: return false
          if (!other.containsKey(key) || !equal(entry.value, other[key], depth - 1)) return false
        }
        true
      }
      is ListProxy<*> -> {
        if (depth <= 0 || b !is ListProxy<*> || a is ITagList || b is ITagList || a.size != b.size) return false
        for (i in a.indices) if (!equal(a[i], b[i], depth - 1)) return false
        true
      }
      else -> false
    }
  }
}

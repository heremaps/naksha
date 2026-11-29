package naksha.jbon

import naksha.base.AnyList
import naksha.base.AnyObject
import naksha.base.ITagList
import naksha.base.ITagMap
import naksha.base.ListProxy
import naksha.base.MapProxy
import naksha.base.PlatformListApi.PlatformListApiCompanion.array_get
import naksha.base.PlatformMapApi.PlatformMapApiCompanion.map_iterator
import naksha.base.PlatformMapApi.PlatformMapApiCompanion.map_key_iterator
import naksha.geo.SpGeometry

/** Bounded, order-independent Object fingerprints. Fingerprints are never used as proof of equality. @since 3.0 */
internal object JbValueMatch {
  const val MAX_CHILDREN = 12
  const val MAX_DEPTH = 2

  fun isStructured(value: Any?): Boolean =
    (value is MapProxy<*, *> && value !is ITagMap && value !is SpGeometry) || (value is ListProxy<*> && value !is ITagList)

  fun fingerprint(value: Any?): Int? = fingerprint(value, MAX_DEPTH)

  /** Cheap order-independent key signature; equality is still checked using keys and values. @since 3.0 */
  fun keySignature(value: MapProxy<*, *>): Int? {
    var signature = 31 * value.size
    if (value::class == AnyObject::class) {
      val objectValue = value as AnyObject
      val keys = map_key_iterator(objectValue.platformObject())
      while (true) {
        val next = keys.next()
        if (next.done) return signature
        val key = objectValue.toKey(next.value) ?: return null
        signature += key.hashCode().rotateLeft(13) xor key.length
      }
    }
    for (entry in value) {
      val key = entry.key as? String ?: return null
      signature += key.hashCode().rotateLeft(13) xor key.length
    }
    return signature
  }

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
        if (!visitObject(value) { key, item ->
          val valueHash = fingerprint(item, depth - 1) ?: return null
          hash += 31 * key.hashCode() xor valueHash.rotateLeft(9)
          true
        }) return null
        hash
      }
      is ListProxy<*> -> {
        if (depth <= 0 || value is ITagList || value.size > MAX_CHILDREN) return null
        var hash = 8
        if (value::class == AnyList::class) {
          val size = value.size
          for (i in 0 until size) hash = 31 * hash + (fingerprint(value[i], depth - 1) ?: return null)
        } else {
          for (item in value) hash = 31 * hash + (fingerprint(item, depth - 1) ?: return null)
        }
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
        visitObject(a) { key, item -> other.containsKey(key) && equal(item, other[key], depth - 1) }
      }
      is ListProxy<*> -> {
        if (depth <= 0 || b !is ListProxy<*> || a is ITagList || b is ITagList || a.size != b.size) return false
        for (i in a.indices) if (!equal(a[i], b[i], depth - 1)) return false
        true
      }
      else -> false
    }
  }

  private inline fun visitObject(value: MapProxy<*, *>, visit: (String, Any?) -> Boolean): Boolean {
    // Only the plain proxy guarantees that the public entries are the backing entries.
    if (value::class == AnyObject::class) {
      val objectValue = value as AnyObject
      val iterator = map_iterator(objectValue.platformObject())
      while (true) {
        val next = iterator.next()
        if (next.done) return true
        val entry = next.value
        val key = objectValue.toKey(array_get(entry, 0)) ?: return false
        if (!visit(key, objectValue.toValue(key, array_get(entry, 1)))) return false
      }
    }
    for (entry in value) {
      val key = entry.key as? String ?: return false
      if (!visit(key, entry.value)) return false
    }
    return true
  }
}

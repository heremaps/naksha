package naksha.jbon

import naksha.base.ITagList
import naksha.base.ITagMap
import naksha.base.ListProxy
import naksha.base.MapProxy
import naksha.base.Platform
import naksha.base.PlatformList
import naksha.base.PlatformMap
import naksha.base.PlatformObject
import naksha.base.Symbols
import naksha.geo.SpGeometry

/** Use raw containers unless an already-bound type carries a distinct wire representation. Never box a new proxy. @since 3.0 */
internal fun jbRawValue(value: Any?): Any? = when (value) {
  is ByteArray, is SpGeometry, is ITagMap, is ITagList -> value
  is MapProxy<*, *> -> value.platformObject()
  is ListProxy<*> -> value.platformObject()
  is PlatformMap, is PlatformList -> when (val bound = Symbols.get(value as PlatformObject, Platform.DEFAULT_SYMBOL)) {
    is SpGeometry, is ITagMap, is ITagList -> bound
    else -> value
  }
  else -> value
}

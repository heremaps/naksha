package naksha.psql

import naksha.base.AnyObject
import naksha.jbon.JbEncoding
import naksha.model.Tuple

internal const val PG_TUPLE_ENCODING_SAMPLE_COUNT = 8

/** Payload-only work; jobs must never access the owning write session or connection. @since 3.0 */
internal expect object PgTupleEncoder {
  val supported: Boolean
  fun encode(jobs: List<Pair<AnyObject, JbEncoding>>): List<Tuple>
}

package naksha.psql

import naksha.base.AnyObject
import naksha.jbon.JbEncoder
import naksha.jbon.JbEncoding
import naksha.model.Tuple

internal actual object PgTupleEncoder {
  actual val supported: Boolean = false
  actual fun encode(jobs: List<Pair<AnyObject, JbEncoding>>): List<Tuple> =
    jobs.map { (feature, encoding) -> JbEncoder.encode(feature, encoding) }
}

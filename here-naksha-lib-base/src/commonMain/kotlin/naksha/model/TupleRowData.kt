package naksha.model

import naksha.base.TupleNumber
import naksha.base.Version
import kotlin.js.JsExport

/** Fixed row metadata. None of these fields occupies an ordinal in the custom members book. @since 3.0 */
@Suppress("OPT_IN_USAGE")
@JsExport
data class TupleRowData(
  val tn: TupleNumber,
  val textId: String?,
  val nextVersion: Long = Version.HEAD.number,
  val globalBookFeatureNumber: Long? = null,
)

package naksha.jbon

import naksha.base.TupleNumber
import naksha.base.illegalArg
import naksha.model.TupleRowData
import naksha.model.objects.JsonPath
import kotlin.js.JsExport
import kotlin.jvm.JvmOverloads

/** Prepared row inputs. The predecessor is a write expectation, not part of the feature payload. @since 3.0 */
@Suppress("OPT_IN_USAGE")
@JsExport
data class JbEncoding @JvmOverloads constructor(
  val membersBook: IBook,
  val globalBook: IBook? = null,
  val memberReferences: JbMemberReferencePlan? = null,
  val previousTupleNumber: TupleNumber? = null,
  val gzip: Boolean = true,
  val retainedMembers: RetainedMembers? = null,
  val rowData: TupleRowData? = null,
  val memberSlots: MemberSlotMap? = null,
  /** Emit exact object/array references when available; string and member references are independent. @since 3.0 */
  val enableStructuredReferences: Boolean = true,
  /** Applies when [gzip] is enabled. Ineffective compression always falls back to the raw payload. @since 3.0 */
  val gzipPolicy: JbGzipPolicy = JbGzipPolicy.DEFAULT,
  /** Path where preparation projected the selected global book number. Omit this projection if no global reference is emitted. @since 3.0 */
  val globalBookMemberPath: JsonPath? = null,
)

/** Controls optional per-feature GZIP; it does not change the read format or compress the TWKB column. @since 3.0 */
@JsExport
data class JbGzipPolicy @JvmOverloads constructor(val minBytes: Int = 1000, val level: Int = 6) {
  init {
    if (minBytes < 0 || level !in 1..9) throw illegalArg("GZIP requires non-negative minBytes and level 1–9")
  }

  companion object {
    val DEFAULT = JbGzipPolicy()
    /** Size-first writes: try maximum-effort GZIP from 128 bytes and keep raw if smaller. @since 3.0 */
    val SIZE_FIRST = JbGzipPolicy(128, 9)
  }
}

/** Immutable mask of slots intentionally left inline in the prepared feature. @since 3.0 */
@JsExport
class RetainedMembers(slots: BooleanArray) {
  private val retained = slots.copyOf()
  fun contains(slot: Int): Boolean = retained.getOrElse(slot) { false }
}

/** Route canonical declaration indices into dense custom book slots. Negative slots are row metadata. @since 3.0 */
@JsExport
class MemberSlotMap(slots: IntArray) {
  private val indexes = slots.copyOf()
  fun customIndex(slot: Int): Int = indexes.getOrElse(slot) { -1 }
}

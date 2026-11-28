package naksha.jbon

import naksha.base.TupleNumber
import naksha.model.TupleRowData
import kotlin.js.JsExport

/** Prepared row inputs. The predecessor is a write expectation, not part of the feature payload. @since 3.0 */
@Suppress("OPT_IN_USAGE")
@JsExport
data class JbEncoding(
  val membersBook: IBook,
  val globalBook: IBook? = null,
  val memberReferences: JbMemberReferencePlan? = null,
  val previousTupleNumber: TupleNumber? = null,
  val gzip: Boolean = true,
  val retainedMembers: RetainedMembers? = null,
  val rowData: TupleRowData? = null,
  val memberSlots: MemberSlotMap? = null,
)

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

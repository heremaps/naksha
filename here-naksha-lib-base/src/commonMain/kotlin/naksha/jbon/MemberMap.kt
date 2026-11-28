package naksha.jbon

import naksha.base.illegalArg
import naksha.model.CompiledMemberLayout
import naksha.model.objects.Member
import naksha.model.objects.MemberList
import naksha.model.objects.MemberRetain
import naksha.model.objects.StandardMembers
import kotlin.js.JsExport

/** An immutable collection-scoped path map available to applications preparing their own tuples. @since 3.0 */
@Suppress("OPT_IN_USAGE")
@JsExport
open class MemberMap(
  val databaseNumber: Long,
  val catalogNumber: Int,
  val collectionNumber: Int,
  internal val layout: CompiledMemberLayout,
) {
  val size: Int get() = layout.customBookLayout.size
  fun indexOfPath(path: Array<Any?>): Int = layout.customSlots.customIndex(layout.references.memberIndex(path))
  fun retainAt(slot: Int): MemberRetain = layout.customEntryAt(slot).retain
}

/** The same compiled slots with symbolic member names. @since 3.0 */
@JsExport
class NamedMemberMap internal constructor(map: MemberMap) : MemberMap(map.databaseNumber, map.catalogNumber, map.collectionNumber, map.layout) {
  fun nameAt(slot: Int): String = layout.customEntryAt(slot).name
}

/** Builder for application-supplied member declarations. Copies each declaration before compilation. @since 3.0 */
@JsExport
open class MemberMapBuilder(val databaseNumber: Long, val catalogNumber: Int, val collectionNumber: Int) {
  private val members = MemberList()

  fun add(member: Member): MemberMapBuilder = apply { members.add(member.copy<Member>(recursive = true)) }

  open fun build(): MemberMap {
    val names = HashSet<String>()
    for (member in members) if (member != null) names.add(member.name)
    for (mandatory in StandardMembers.MANDATORY) {
      if (mandatory.name !in names) throw illegalArg("Member map requires ${mandatory.name}")
    }
    return MemberMap(databaseNumber, catalogNumber, collectionNumber, CompiledMemberLayout(members))
  }
}

/** Builder for the named view of a member map. @since 3.0 */
@JsExport
class NamedMemberMapBuilder(databaseNumber: Long, catalogNumber: Int, collectionNumber: Int) :
  MemberMapBuilder(databaseNumber, catalogNumber, collectionNumber) {
  override fun build(): NamedMemberMap = NamedMemberMap(super.build())
}

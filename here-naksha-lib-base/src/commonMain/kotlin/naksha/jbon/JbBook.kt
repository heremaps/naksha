package naksha.jbon

import naksha.base.AnyList
import naksha.base.AnyObject
import naksha.base.Id
import naksha.base.ListProxy
import naksha.base.MapProxy
import naksha.base.PlatformList
import naksha.base.PlatformListApi.PlatformListApiCompanion.array_get_length
import naksha.base.PlatformMap
import naksha.base.PlatformMapApi.PlatformMapApiCompanion.map_size
import naksha.base.TupleNumber
import naksha.base.Platform.PlatformCompanion.UNDEFINED
import naksha.base.illegalArg
import naksha.base.proxy
import kotlin.js.JsExport

/** An owned JBON2 value table. Names are metadata, not addressable values. @since 3.0 */
@Suppress("OPT_IN_USAGE")
@JsExport
class JbBook(
  override val bookType: BookType,
  memberValues: Array<Any?>,
  memberNames: Array<String>? = null,
  override val databaseNumber: Long? = null,
  val databaseId: String? = null,
  override val featureNumber: Long? = null,
  override val id: String? = null,
) : IBook {
  private val values = Array(memberValues.size) { copyValue(memberValues[it], 0) }
  private val names = memberNames?.copyOf()
  private val nameSlots = HashMap<String, Int>()
  private val stringSlots = HashMap<String, Int>()
  private val structuredSlots = HashMap<Int, ArrayList<Int>>()
  private val objectKeySignatures = HashSet<Int>()
  private var objectKeySignaturesComplete = true
  private var objectWidths = 0
  private var arrayWidths = 0

  /** Whether this snapshot indexes any non-string structured values for exact lookup. @since 3.0 */
  val hasStructuredSlots: Boolean get() = structuredSlots.isNotEmpty()

  /** Isolate the backing proxies and their lazy caches for a separate encoding worker. @since 3.0 */
  fun forEncodingWorker(): JbBook = if (!hasStructuredSlots) this else
    JbBook(bookType, values, names, databaseNumber, databaseId, featureNumber, id)

  init {
    if ((databaseNumber == null) != (featureNumber == null)) throw illegalArg("Book identity requires both numbers")
    verifyIdentity(databaseNumber, databaseId)
    verifyIdentity(featureNumber, id)
    if (bookType == BookType.MEMBER_BOOK && names == null) throw illegalArg("Members book requires names")
    if (names != null) {
      if (names.size != values.size) throw illegalArg("Book names and values must have the same size")
      for (i in names.indices) if (nameSlots.put(names[i], i) != null) throw illegalArg("Duplicate book member name: ${names[i]}")
    }
    for (i in values.indices) {
      val value = values[i]
      if (value is String) {
        if (value !in stringSlots) stringSlots[value] = i
      } else if (JbValueMatch.isStructured(value)) {
        val hash = JbValueMatch.fingerprint(value) ?: continue
        structuredSlots.getOrPut(hash) { ArrayList() }.add(i)
        when (val raw = jbRawValue(value)) {
          is PlatformMap -> {
            objectWidths = objectWidths or (1 shl map_size(raw))
            val signature = JbValueMatch.keySignature(value)
            if (signature == null) objectKeySignaturesComplete = false
            else objectKeySignatures.add(signature)
          }
          is PlatformList -> arrayWidths = arrayWidths or (1 shl array_get_length(raw))
        }
      }
    }
  }

  override val length: Int get() = values.size
  override fun get(index: Int): Any? = copyValue(values.getOrNull(index), 0)
  internal fun valueForEncoding(index: Int): Any? = values[index]
  override fun getStringAt(index: Int): String? = values.getOrNull(index) as? String
  override fun indexOfValue(value: Any?): Int {
    if (value is String) return stringSlots[value] ?: -1
    if (value is ByteArray) return -1
    if (!hasStructuredSlots) return -1
    val raw = jbRawValue(value)
    if (!canMatchWidth(raw)) return -1
    if (objectKeySignaturesComplete && raw is PlatformMap) {
      val signature = JbValueMatch.keySignature(raw)
      if (signature != null && signature !in objectKeySignatures) return -1
    }
    val hash = JbValueMatch.fingerprint(raw) ?: return -1
    val slots = structuredSlots[hash] ?: return -1
    for (i in 0 until minOf(slots.size, 16)) {
      val slot = slots[i]
      if (JbValueMatch.equal(values[slot], raw)) return slot
    }
    return -1
  }

  private fun canMatchWidth(value: Any?): Boolean {
    val mask: Int
    val width: Int
    when (value) {
      is PlatformMap -> {
        mask = objectWidths
        if (mask == 0) return false
        width = map_size(value)
      }
      is PlatformList -> {
        mask = arrayWidths
        if (mask == 0) return false
        width = array_get_length(value)
      }
      else -> return false
    }
    return width in 0..JbValueMatch.MAX_CHILDREN && (mask and (1 shl width)) != 0
  }
  override fun hasNames(): Boolean = names != null
  override fun indexOfName(name: String): Int = nameSlots[name] ?: -1
  override fun getNameAt(index: Int): String? = names?.getOrNull(index)

  companion object {
    private fun verifyIdentity(number: Long?, text: String?) {
      if (number == null || number >= 0L) {
        if (text != null) throw illegalArg("A book ID may have text only when its number is negative")
      } else if (text == null || Id.textToNumber(text) != number) {
        throw illegalArg("A negative book number requires its matching text ID")
      }
    }

    internal fun copyValue(value: Any?, depth: Int): Any? {
      if (depth > 64) throw illegalArg("Book value is nested too deeply")
      if (value === UNDEFINED) return value
      return when (value) {
        null, is Boolean, is Number, is String, is Char, is TupleNumber -> value
        is ByteArray -> value.copyOf()
        is Array<*> -> Array(value.size) { copyValue(value[it], depth + 1) }
        is MapProxy<*, *> -> {
          val copy = AnyObject()
          for ((key, item) in value) {
            if (key !is String) throw illegalArg("Book object keys must be strings")
            copy.setRaw(key, copyValue(item, depth + 1))
          }
          copy.platformObject().proxy(value::class)
        }
        is ListProxy<*> -> {
          val copy = AnyList()
          for (item in value) copy.add(copyValue(item, depth + 1))
          copy.platformObject().proxy(value::class)
        }
        else -> throw illegalArg("Unsupported JBON2 book value: ${value::class}")
      }
    }
  }
}

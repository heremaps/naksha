package naksha.jbon

import naksha.base.ListProxy
import naksha.base.MapProxy
import naksha.base.illegalArg
import naksha.model.objects.NakshaBook
import naksha.model.objects.NakshaFeature
import kotlin.js.JsExport
import kotlin.js.JsStatic
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/** Thread-confined heavy-hitter sampler. Holds only candidate strings, never the input features. @since 3.0 */
@Suppress("OPT_IN_USAGE")
@JsExport
class JbBookBuilder @JvmOverloads constructor(
  private val candidateLimit: Int = 32768,
  private val bookLimit: Int = 4096,
  private val maxStringLength: Int = 2048,
  private val maxNodesPerSample: Int = 100000,
) {
  private class Candidate(val bytes: Int, var count: Long)

  private val strings = HashMap<String, Candidate>()
  private var remaining = 0

  init {
    if (candidateLimit !in 1..1_000_000 || bookLimit !in 1..candidateLimit || maxStringLength < 3 || maxNodesPerSample < 1) {
      throw illegalArg("Invalid global-book sampling limits")
    }
  }

  /** Count keys and exact string values from one sample, with bounded traversal. @since 3.0 */
  fun sample(feature: NakshaFeature) {
    remaining = maxNodesPerSample
    visit(feature, 0)
  }

  private fun visit(value: Any?, depth: Int) {
    if (depth > 32 || remaining <= 0) return
    remaining--
    when (value) {
      is String -> record(value, 1L)
      is MapProxy<*, *> -> {
        for (entry in value) {
          if (remaining <= 0) break
          val key = entry.key
          if (key is String) record(key, 1L)
          visit(entry.value, depth + 1)
        }
      }
      is ListProxy<*> -> for (item in value) {
        if (remaining <= 0) break
        visit(item, depth + 1)
      }
    }
  }

  private fun record(text: String, occurrences: Long) {
    if (text.length !in 3..maxStringLength || JbConstStrings.indexOf(text) >= 0) return
    val candidate = strings[text]
    if (candidate != null) {
      candidate.count = if (Long.MAX_VALUE - candidate.count < occurrences) Long.MAX_VALUE else candidate.count + occurrences
      return
    }
    strings[text] = Candidate(literalSize(text), occurrences)
    if (strings.size > candidateLimit + maxOf(1, candidateLimit / 4)) prune()
  }

  private fun ranked(): List<String> = strings.keys.sortedWith(compareByDescending<String> { key ->
    val candidate = strings.getValue(key)
    (candidate.bytes - 2) * candidate.count.toDouble() - candidate.bytes
  }.thenBy { it })

  private fun prune() {
    val list = ranked()
    for (i in candidateLimit until list.size) strings.remove(list[i])
  }

  /** Build a book in estimated savings order; earlier slots have shorter references. @since 3.0 */
  fun build(): NakshaBook = NakshaBook().apply {
    featureType = NakshaBook.FEATURE_TYPE
    val values = memberValues
    for (key in ranked()) {
      val index = values.size
      if (index >= bookLimit) break
      val refBytes = when {
        index < 16 -> 1
        index < 256 -> 2
        index < 65536 -> 3
        else -> 4
      }
      val candidate = strings.getValue(key)
      if ((candidate.bytes - refBytes) * candidate.count.toDouble() > candidate.bytes) values.add(key)
    }
  }

  companion object {
    /** Merge independent worker summaries without modifying the inputs. Pruned candidates cannot be recovered. @since 3.0 */
    @JvmStatic
    @JsStatic
    fun merge(a: JbBookBuilder, b: JbBookBuilder): JbBookBuilder {
      if (a.candidateLimit != b.candidateLimit || a.bookLimit != b.bookLimit || a.maxStringLength != b.maxStringLength ||
        a.maxNodesPerSample != b.maxNodesPerSample) throw illegalArg("Global-book sampling limits differ")
      val result = JbBookBuilder(a.candidateLimit, a.bookLimit, a.maxStringLength, a.maxNodesPerSample)
      for (key in a.ranked()) result.record(key, a.strings.getValue(key).count)
      for (key in b.ranked()) result.record(key, b.strings.getValue(key).count)
      result.prune()
      return result
    }

    private fun literalSize(value: String): Int {
      var index = 0
      var size = 0
      while (index < value.length) {
        val ch = value[index++]
        size += when {
          ch.code < 128 -> 1
          ch.code < 8320 -> 2
          else -> {
            if (ch.isHighSurrogate() && index < value.length && value[index].isLowSurrogate()) index++
            3
          }
        }
      }
      return size + when {
        size <= 60 -> 1
        size <= JB2_STRING_SIZE_BYTE_MAX -> 2
        size <= 65535 -> 3
        else -> 5
      }
    }
  }
}

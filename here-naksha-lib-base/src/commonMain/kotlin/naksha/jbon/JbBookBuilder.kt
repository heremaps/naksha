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

/** Thread-confined sampler. Holds candidate strings and optional small subtree copies, never the input features. @since 3.0 */
@Suppress("OPT_IN_USAGE")
@JsExport
class JbBookBuilder @JvmOverloads constructor(
  private val candidateLimit: Int = 32768,
  private val bookLimit: Int = 4096,
  private val maxStringLength: Int = 2048,
  private val maxNodesPerSample: Int = 100000,
  private val sampleStringPrefixes: Boolean = false,
  private val sampleStructures: Boolean = false,
  private val maxStructuredSlots: Int = 128,
) {
  private class Candidate(val bytes: Int, var count: Long)
  private class StructuredCandidate(val hash: Int, val value: Any, val bytes: Int, var count: Long)

  private val strings = HashMap<String, Candidate>()
  private val structures = LinkedHashMap<Int, MutableList<StructuredCandidate>>()
  private val structureCandidateLimit = minOf(candidateLimit, 1024)
  private var structureCount = 0
  private var remaining = 0

  init {
    if (candidateLimit !in 1..1_000_000 || bookLimit !in 1..candidateLimit || maxStringLength < 3 ||
      maxNodesPerSample < 1 || maxStructuredSlots !in 0..128) {
      throw illegalArg("Invalid global-book sampling limits")
    }
  }

  /** Count keys, exact string values and optional colon-delimited prefixes, with bounded traversal. @since 3.0 */
  fun sample(feature: NakshaFeature) {
    remaining = maxNodesPerSample
    visit(feature, 0, sampleStructures && maxStructuredSlots > 0)
  }

  private fun visit(value: Any?, depth: Int, structuresAllowed: Boolean) {
    if (depth > 32 || remaining <= 0) return
    remaining--
    if (depth > 0 && structuresAllowed && value != null && JbValueMatch.isStructured(value)) {
      val bytes = estimateStructure(value, JbValueMatch.MAX_DEPTH)
      if (bytes in 12..512) {
        val hash = JbValueMatch.fingerprint(value)
        if (hash != null) recordStructure(hash, value, bytes, 1L)
      }
    }
    when (value) {
      is String -> {
        // Distinct spellings sharing a prefix are useful; repeated whole values favor exact slots.
        val samplePrefixes = sampleStringPrefixes && value.length in 6..maxStringLength && value !in strings
        record(value, 1L)
        if (samplePrefixes) recordPrefixes(value)
      }
      is MapProxy<*, *> -> {
        for (entry in value) {
          if (remaining <= 0) break
          val key = entry.key
          if (key is String) record(key, 1L)
          visit(entry.value, depth + 1, structuresAllowed && !(depth == 0 && key == "geometry"))
        }
      }
      is ListProxy<*> -> for (item in value) {
        if (remaining <= 0) break
        visit(item, depth + 1, structuresAllowed)
      }
    }
  }

  private fun recordStructure(hash: Int, value: Any, bytes: Int, occurrences: Long) {
    val bucket = structures.getOrPut(hash) { ArrayList() }
    for (candidate in bucket) {
      if (JbValueMatch.equal(candidate.value, value)) {
        candidate.count += minOf(occurrences, Long.MAX_VALUE - candidate.count)
        return
      }
    }
    if (bucket.size >= 16) return
    val copy = JbBook.copyValue(value, 0) ?: return
    bucket.add(StructuredCandidate(hash, copy, bytes, occurrences))
    structureCount++
    if (structureCount > structureCandidateLimit + maxOf(1, structureCandidateLimit / 4)) pruneStructures()
  }

  private fun rankedStructures(): List<StructuredCandidate> = structures.values.flatten().sortedWith(
    compareByDescending<StructuredCandidate> { (it.bytes - 3) * it.count.toDouble() - it.bytes }.thenBy { it.hash })

  private fun pruneStructures() {
    val ranked = rankedStructures()
    for (i in structureCandidateLimit until ranked.size) {
      val candidate = ranked[i]
      val bucket = structures.getValue(candidate.hash)
      bucket.remove(candidate)
      if (bucket.isEmpty()) structures.remove(candidate.hash)
      structureCount--
    }
  }

  private fun recordPrefixes(text: String) {
    val wordChars = JbEncoder.wordUnicode
    var start = -1
    var colon = -1
    for (i in 0..text.length) {
      val ch = if (i < text.length) text[i].code else 0
      if (ch < wordChars.size && wordChars[ch]) {
        if (start < 0) start = i
        if (ch == ':'.code && i - start in 4..64) colon = i
      } else if (start >= 0) {
        if (colon >= 0) record(text.substring(start, colon), 1L)
        start = -1
        colon = -1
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
    val structured = if (structureCount == 0) emptyList() else rankedStructures()
      .filter { it.count >= 3 && (it.bytes / 2 - 3) * it.count.toDouble() > it.bytes }
      .take(minOf(bookLimit / 4, maxStructuredSlots))
    val stringLimit = bookLimit - structured.size
    for (key in ranked()) {
      val index = values.size
      if (index >= stringLimit) break
      val refBytes = when {
        index < 16 -> 1
        index < 256 -> 2
        index < 65536 -> 3
        else -> 4
      }
      val candidate = strings.getValue(key)
      if ((candidate.bytes - refBytes) * candidate.count.toDouble() > candidate.bytes) values.add(key)
    }
    for (candidate in structured) values.add(JbBook.copyValue(candidate.value, 0))
  }

  companion object {
    /** Merge independent worker summaries without modifying the inputs. Pruned candidates cannot be recovered. @since 3.0 */
    @JvmStatic
    @JsStatic
    fun merge(a: JbBookBuilder, b: JbBookBuilder): JbBookBuilder {
      if (a.candidateLimit != b.candidateLimit || a.bookLimit != b.bookLimit || a.maxStringLength != b.maxStringLength ||
        a.maxNodesPerSample != b.maxNodesPerSample || a.sampleStringPrefixes != b.sampleStringPrefixes ||
        a.sampleStructures != b.sampleStructures || a.maxStructuredSlots != b.maxStructuredSlots) {
        throw illegalArg("Global-book sampling settings differ")
      }
      val result = JbBookBuilder(a.candidateLimit, a.bookLimit, a.maxStringLength, a.maxNodesPerSample,
        a.sampleStringPrefixes, a.sampleStructures, a.maxStructuredSlots)
      for (key in a.ranked()) result.record(key, a.strings.getValue(key).count)
      for (key in b.ranked()) result.record(key, b.strings.getValue(key).count)
      result.prune()
      for (candidate in a.rankedStructures()) result.recordStructure(candidate.hash, candidate.value, candidate.bytes, candidate.count)
      for (candidate in b.rankedStructures()) result.recordStructure(candidate.hash, candidate.value, candidate.bytes, candidate.count)
      result.pruneStructures()
      return result
    }

    // Same depth/type/child bounds as structural matching, plus a small literal-byte ceiling for sample copies.
    private fun estimateStructure(value: Any?, depth: Int): Int {
      return when (value) {
        null, is Boolean -> 1
        is Int -> JbEncoder.sizeOfIntEncoding(value)
        is Long -> 9
        is String -> if (value.length > 256) -1 else literalSize(value)
        is MapProxy<*, *> -> {
          if (depth <= 0 || !JbValueMatch.isStructured(value) || value.size > JbValueMatch.MAX_CHILDREN) return -1
          var size = 3
          for (entry in value) {
            val key = entry.key as? String ?: return -1
            if (key.length > 256) return -1
            val child = estimateStructure(entry.value, depth - 1)
            if (child < 0) return -1
            size += literalSize(key) + child
            if (size > 512) return -1
          }
          size
        }
        is ListProxy<*> -> {
          if (depth <= 0 || !JbValueMatch.isStructured(value) || value.size > JbValueMatch.MAX_CHILDREN) return -1
          var size = 3
          for (item in value) {
            val child = estimateStructure(item, depth - 1)
            if (child < 0) return -1
            size += child
            if (size > 512) return -1
          }
          size
        }
        else -> -1
      }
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

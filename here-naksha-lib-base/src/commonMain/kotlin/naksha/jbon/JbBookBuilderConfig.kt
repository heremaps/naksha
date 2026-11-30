package naksha.jbon

import naksha.base.illegalArg
import kotlin.js.JsExport
import kotlin.jvm.JvmOverloads

/**
 * Immutable global-book training settings. Share one instance among builders whose samples will be merged. All budgets are per builder, not shared across workers, and none preallocates its full capacity. These settings guide training; they do not guarantee a particular book size or compression ratio.
 *
 * @since 3.0
 */
@JsExport
data class JbBookBuilderConfig @JvmOverloads constructor(
  /**
   * Maximum total entries in the finished book, regardless of either candidate budget. The builder may use fewer slots if not enough candidates show estimated savings. A higher value may produce a larger book to store and load; later slots require wider references. Compare actual compressed bytes and encode throughput on a holdout before increasing it. Zero produces an empty book without scanning features.
   */
  val bookLimit: Int = 65536,
  /**
   * Target number of distinct string candidates to keep after pruning. The pool grows about 25% above this target before pruning, and sorting uses additional temporary memory. A higher target preserves more rare candidates and their counts, but retains more string data and makes pruning, merging, and building more expensive. This is a count, not a byte budget. Measure peak heap and build time before going above 1,000,000 per worker. Zero disables string candidate collection.
   */
  val candidateLimit: Int = if (bookLimit > Int.MAX_VALUE / 4) Int.MAX_VALUE else bookLimit * 4,
  /**
   * Maximum length in UTF-16 code units for keys and whole string values in the string pool. Longer values are also skipped for prefix scanning. Raising this can retain much larger strings and increases the work to scan or encode them. Values below three disable string candidates; this setting does not affect strings inside structured candidates.
   */
  val maxStringLength: Int = 2048,
  /**
   * Maximum number of values visited per feature, including the root and containers. Object keys can be counted without consuming a separate visit. A higher budget lets a wide feature contribute more observations and take more time to sample, but doesn't change the traversal depth limit of 32. Zero disables sampling.
   */
  val maxNodesPerSample: Int = 100000,
  /** Also collect colon-delimited prefixes from eligible string values. They compete for the same candidate and book slots as whole strings, and scanning for them adds training work. */
  val sampleStringPrefixes: Boolean = false,
  /**
   * Also collect small, exactly repeated objects and arrays, excluding the feature root and its geometry subtree. This adds fingerprinting, comparisons, and candidate copies. Training uses the encoder's matching bounds (up to two container levels and 12 children per container), accepts estimates of 12–512 bytes, and keeps at most 16 distinct candidates per fingerprint to bound collision work. This switch does not enable or disable runtime matching.
   */
  val sampleStructures: Boolean = true,
  /**
   * Maximum structured entries in the finished book. By default this is a quarter of [bookLimit], up to 128; an explicit value can reserve up to the whole book. Selected structures take slots away from strings and can increase book size and runtime matching work. Zero disables structure training. When using `copy` to change [bookLimit], set this explicitly if you want to recompute the default.
   */
  val maxStructuredSlots: Int = minOf(bookLimit / 4, 128),
  /**
   * Target structured candidates to keep after pruning, separate from [candidateLimit]. Defaults to the smaller of [candidateLimit] and 1,024. The pool can temporarily grow about 25% above this target. Higher values retain more copied subtrees and can make ranking and merging slower. Zero disables the structured pool. When using `copy` to change [candidateLimit], set this explicitly if you want to recompute the default.
   */
  val structuredCandidateLimit: Int = minOf(candidateLimit, 1024),
) {
  init {
    if (candidateLimit < 0 || bookLimit < 0 || maxStringLength < 0 || maxNodesPerSample < 0 ||
      maxStructuredSlots < 0 || structuredCandidateLimit < 0) {
      throw illegalArg("Global-book sampling budgets must not be negative")
    }
  }

  companion object {
    /** Shared settings used by builders created without an explicit configuration. @since 3.0 */
    val DEFAULT = JbBookBuilderConfig()
  }
}

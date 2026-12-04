package naksha.psql

import java.util.IdentityHashMap
import naksha.base.AnyObject
import naksha.base.Platform
import naksha.base.fn.Fn1
import naksha.jbon.JbBook
import naksha.jbon.JbEncoder
import naksha.jbon.JbEncoding
import naksha.model.Tuple

internal actual object PgTupleEncoder {
  actual val supported: Boolean
    get() = Platform.maxParallelWorkers > 1 && Runtime.getRuntime().availableProcessors() >= 2

  actual fun encode(jobs: List<Pair<AnyObject, JbEncoding>>): List<Tuple> {
    if (!supported) return jobs.map { (feature, encoding) -> JbEncoder.encode(feature, encoding) }
    val encoded = Platform.runParallelAdaptive(jobs.toTypedArray(), arrayOfNulls<Tuple>(jobs.size),
      sampleCount = PG_TUPLE_ENCODING_SAMPLE_COUNT,
      prepareWorkers = Fn1 { count -> prepareWorkers(jobs, count) },
      process = Fn1 { (feature, encoding) -> JbEncoder.encode(feature, encoding) })
    return encoded.map { checkNotNull(it) }
  }

  private fun prepareWorkers(jobs: List<Pair<AnyObject, JbEncoding>>, count: Int): Array<Fn1<Tuple?, Pair<AnyObject, JbEncoding>>>? {
    val structuredBooks = IdentityHashMap<JbBook, Boolean>()
    for ((_, encoding) in jobs) {
      // Only registered immutable book snapshots have a known worker-isolation contract.
      if (encoding.globalBook != null && encoding.globalBook !is JbBook) return null
      val book = encoding.globalBook as? JbBook ?: continue
      if (encoding.enableStructuredReferences && book.hasStructuredSlots) structuredBooks[book] = true
    }
    return Array(count) {
      val books = IdentityHashMap<JbBook, JbBook>()
      for (book in structuredBooks.keys) books[book] = book.forEncodingWorker()
      Fn1 { (feature, encoding) ->
        val book = encoding.globalBook
        val workerBook = (book as? JbBook)?.let { books[it] }
        if (workerBook == null) JbEncoder.encode(feature, encoding) else
          JbEncoder.encode(feature, encoding.copy(globalBook = workerBook)).copy(globalBook = book)
      }
    }
  }

}

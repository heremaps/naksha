package naksha.psql

import java.util.ArrayDeque
import java.util.IdentityHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Semaphore
import naksha.base.AnyObject
import naksha.base.JvmList
import naksha.base.JvmMap
import naksha.base.Platform
import naksha.base.TupleNumber
import naksha.jbon.JbBook
import naksha.jbon.JbEncoder
import naksha.jbon.JbEncoding
import naksha.model.Tuple

internal actual object PgTupleEncoder {
  private val workers = Semaphore(minOf(2, maxOf(0, Runtime.getRuntime().availableProcessors() - 1)))

  actual val supported: Boolean
    get() = Runtime.getRuntime().availableProcessors() >= 2

  actual fun encode(jobs: List<Pair<AnyObject, JbEncoding>>): List<Tuple> {
    if (!supported || jobs.size < 128 || !workers.tryAcquire()) return encodeRange(jobs, 0, jobs.size)
    try {
      if (!canShareWork(jobs)) return encodeRange(jobs, 0, jobs.size)
      return encodeParallel(jobs)
    } finally {
      workers.release()
    }
  }

  private fun encodeParallel(jobs: List<Pair<AnyObject, JbEncoding>>): List<Tuple> {
    val middle = jobs.size / 2
    val workerBooks = IdentityHashMap<JbBook, JbBook>()
    // Copy structured book proxy graphs before submitting work; ordinary string lookups are immutable.
    for (i in middle until jobs.size) {
      val encoding = jobs[i].second
      val book = encoding.globalBook as? JbBook ?: continue
      if (encoding.enableStructuredReferences && book.hasStructuredSlots && !workerBooks.containsKey(book)) {
        workerBooks[book] = book.forEncodingWorker()
      }
    }
    val suffix = CompletableFuture.supplyAsync { encodeRange(jobs, middle, jobs.size, workerBooks) }
    val prefix = try {
      encodeRange(jobs, 0, middle)
    } catch (failure: Throwable) {
      // Join outstanding work, but always surface the earlier input's error.
      runCatching { suffix.join() }
      throw failure
    }
    try {
      prefix.addAll(suffix.join())
    } catch (failure: CompletionException) {
      throw failure.cause ?: failure
    }
    return prefix
  }

  private fun encodeRange(
    jobs: List<Pair<AnyObject, JbEncoding>>, start: Int, end: Int, workerBooks: Map<JbBook, JbBook> = emptyMap(),
  ): ArrayList<Tuple> {
    val tuples = ArrayList<Tuple>(end - start)
    for (i in start until end) {
      val (feature, encoding) = jobs[i]
      val book = encoding.globalBook
      val workerBook = (book as? JbBook)?.let { workerBooks[it] }
      tuples.add(if (workerBook == null) JbEncoder.encode(feature, encoding) else
        JbEncoder.encode(feature, encoding.copy(globalBook = workerBook)).copy(globalBook = book))
    }
    return tuples
  }

  internal fun canShareWork(jobs: List<Pair<AnyObject, JbEncoding>>): Boolean {
    // Platform proxies can materialize symbol caches while reading. Only split disjoint, bounded graphs.
    val seen = IdentityHashMap<Any, Boolean>()
    val pending = ArrayDeque<Any>()
    var inspected = 0
    var approximateBytes = 0L
    for ((feature, encoding) in jobs) {
      val book = encoding.globalBook
      if (book != null && book !is JbBook) return false
      pending.add(feature.platformObject())
      while (pending.isNotEmpty()) {
        if (++inspected > 400_000 || approximateBytes > 32L * 1024 * 1024) return false
        val raw = Platform.unbox(pending.removeLast())
        if (raw === Platform.UNDEFINED) continue
        when (raw) {
          is JvmMap -> {
            if (seen.put(raw, true) != null || raw.size > 400_000 - inspected - pending.size) return false
            for (entry in raw) {
              val key = entry.key as? String ?: return false
              approximateBytes += key.length * 2L
              entry.value?.let(pending::addLast)
            }
          }
          is JvmList -> {
            if (seen.put(raw, true) != null || raw.size > 400_000 - inspected - pending.size) return false
            for (value in raw) value?.let(pending::addLast)
          }
          is ByteArray -> approximateBytes += raw.size
          is String -> approximateBytes += raw.length * 2L
          is Byte, is Short, is Int, is Long, is Float, is Double, is Boolean, is Char, is TupleNumber, null -> Unit
          else -> return false
        }
      }
    }
    return approximateBytes <= 32L * 1024 * 1024
  }
}

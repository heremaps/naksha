package naksha.psql

import java.util.ArrayDeque
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Benchmark-only prefetch. The caller owns writes and commits; workers never use a database connection. @since 3.0 */
internal object PgJbonIngestPipeline {
  private class Batch<I>(val rows: List<I>, val sourceBytes: Long)
  private class Work<O>(val rows: List<O>, val elapsedNs: Long)
  private class Pending<O>(val sourceBytes: Long, val work: List<Future<Work<O>>>)

  fun <I, O> run(
    rows: List<I>, batchSize: Int, workers: Int, sourceByteLimit: Long,
    sourceSize: (I) -> Int, encode: (I) -> O, consume: (List<O>, Long) -> Unit,
    prefetchBatches: Int = 2,
  ) {
    check(prefetchBatches in 1..2)
    val batches = ArrayList<Batch<I>>()
    var first = 0
    var bytes = 0L
    for (i in rows.indices) {
      val size = sourceSize(rows[i])
      check(size in 0..sourceByteLimit) { "one input row exceeds the prefetch budget" }
      if (i - first == batchSize || bytes + size > sourceByteLimit) {
        batches.add(Batch(rows.subList(first, i), bytes))
        first = i
        bytes = 0L
      }
      bytes += size
    }
    if (first < rows.size) batches.add(Batch(rows.subList(first, rows.size), bytes))
    if (workers == 0) {
      for (batch in batches) {
        val work = encodeRows(batch.rows, encode)
        consume(work.rows, work.elapsedNs)
      }
      return
    }

    Executors.newFixedThreadPool(workers).use { pool ->
      val pending = ArrayDeque<Pending<O>>(prefetchBatches)
      var sourceInFlight = 0L
      var next = 0
      try {
        while (next < batches.size || pending.isNotEmpty()) {
          while (next < batches.size && pending.size < prefetchBatches) {
            val batch = batches[next]
            if (sourceInFlight + batch.sourceBytes > sourceByteLimit) break
            val chunkSize = maxOf(16, (batch.rows.size + workers * 4 - 1) / (workers * 4))
            val work = batch.rows.chunked(chunkSize) { chunk ->
              // Kotlin's transform overload reuses its chunk list, so hand off an owned copy.
              val owned = chunk.toList()
              pool.submit(Callable { encodeRows(owned, encode) })
            }
            pending.addLast(Pending(batch.sourceBytes, work))
            sourceInFlight += batch.sourceBytes
            next++
          }
          val batch = pending.removeFirst()
          val encoded = ArrayList<O>()
          var elapsedNs = 0L
          for (future in batch.work) {
            val work = future.get()
            encoded.addAll(work.rows)
            elapsedNs += work.elapsedNs
          }
          consume(encoded, elapsedNs)
          sourceInFlight -= batch.sourceBytes
        }
      } finally {
        // Do not wait on queued work after a writer or worker failure.
        pool.shutdownNow()
      }
    }
  }

  private fun <I, O> encodeRows(rows: List<I>, encode: (I) -> O): Work<O> {
    val start = System.nanoTime()
    val encoded = rows.map(encode)
    return Work(encoded, System.nanoTime() - start)
  }
}

package naksha.base

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.atomic.AtomicInteger
import naksha.base.fn.Fn1

/** Eager parallel work and adaptive CPU chunks. @since 3.0 */
internal object JvmParallelWork {
  private val activeWorkers = AtomicInteger()
  private val executor = if (Runtime.version().feature() >= 27) Executors.newVirtualThreadPerTaskExecutor()
    else ForkJoinPool.commonPool()

  fun <A, Z> runAll(input: Array<A>, output: Array<Z?>, process: Fn1<Z?, A>): Array<Z?> {
    val size = input.size
    val result = if (output.size < size) output.copyOf(size) else output.also { it.fill(null) }
    if (size == 0) return result
    val pending = ArrayList<CompletableFuture<Void>>(size)
    var firstFailure: Throwable? = null
    try {
      for (i in input.indices) pending.add(CompletableFuture.runAsync({ result[i] = process.call(input[i]) }, executor))
    } catch (failure: Throwable) {
      firstFailure = failure
    }
    for (future in pending) {
      try {
        future.join()
      } catch (failure: CompletionException) {
        if (firstFailure == null) firstFailure = failure.cause ?: failure
      }
    }
    firstFailure?.let { throw ExecutionException(it) }
    return result
  }

  fun <A, Z> runAdaptive(
    input: Array<A>, output: Array<Z?>, sampleCount: Int, targetChunkNs: Long, maximum: Int,
    prepareWorkers: Fn1<Array<Fn1<Z?, A>>?, Int>?, process: Fn1<Z?, A>,
  ): Array<Z?> {
    if (sampleCount <= 0 || targetChunkNs <= 0) throw illegalArg("Sample count and target chunk duration must be positive")
    val size = input.size
    val result = if (output.size < size) output.copyOf(size) else output.also { it.fill(null) }
    val available = minOf(maximum, Runtime.getRuntime().availableProcessors()) - 1
    if (available == 0 || size - sampleCount <= 1) {
      for (i in input.indices) result[i] = process.call(input[i])
      return result
    }
    val measured = LongArray(sampleCount)
    for (i in measured.indices) {
      val started = System.nanoTime()
      result[i] = process.call(input[i])
      measured[i] = maxOf(1L, System.nanoTime() - started)
    }
    measured.sort()
    val middle = measured.size / 2
    val median = if (measured.size % 2 == 0) measured[middle - 1] + (measured[middle] - measured[middle - 1]) / 2
      else measured[middle]
    val remaining = size - sampleCount
    val wanted = participants(median, remaining, targetChunkNs, available + 1) - 1
    val reserved = if (wanted > 0) reserve(wanted, available) else 0
    if (reserved == 0) {
      for (i in sampleCount until size) result[i] = process.call(input[i])
      return result
    }

    try {
      val workers = prepareWorkers?.call(reserved)
      if (prepareWorkers != null && workers == null) {
        for (i in sampleCount until size) result[i] = process.call(input[i])
        return result
      }
      if (workers != null && workers.size != reserved) throw illegalArg("Incorrect number of prepared parallel workers")
      val chunks = reserved + 1
      fun offset(i: Int): Int = sampleCount + (remaining.toLong() * i / chunks).toInt()
      val pending = ArrayList<CompletableFuture<Void>>(reserved)
      var firstFailure: Throwable? = null
      try {
        for (w in 0 until reserved) {
          val worker = workers?.get(w) ?: process
          pending.add(CompletableFuture.runAsync({
            for (i in offset(w + 1) until offset(w + 2)) result[i] = worker.call(input[i])
          }, executor))
        }
      } catch (failure: Throwable) {
        firstFailure = failure
      }
      if (firstFailure == null) {
        try {
          for (i in sampleCount until offset(1)) result[i] = process.call(input[i])
        } catch (failure: Throwable) {
          firstFailure = failure
        }
      }
      // Join all submitted work; if multiple chunks failed, report the earliest input's failure.
      for (future in pending) {
        try {
          future.join()
        } catch (failure: CompletionException) {
          if (firstFailure == null) firstFailure = failure.cause ?: failure
        }
      }
      firstFailure?.let { throw it }
      return result
    } finally {
      activeWorkers.addAndGet(-reserved)
    }
  }

  internal fun participants(medianNs: Long, remaining: Int, targetChunkNs: Long, maximum: Int): Int {
    if (remaining <= 1 || maximum <= 1) return 1
    val work = if (medianNs > Long.MAX_VALUE / remaining) Long.MAX_VALUE else medianNs * remaining
    val whole = work / targetChunkNs
    val extra = if (work % targetChunkNs >= targetChunkNs - targetChunkNs / 2) 1 else 0
    return minOf(maximum.toLong(), remaining.toLong(), (whole + extra).coerceAtLeast(1L)).toInt()
  }

  private fun reserve(wanted: Int, limit: Int): Int {
    while (true) {
      val active = activeWorkers.get()
      val count = minOf(wanted, limit - active)
      if (count <= 0) return 0
      if (activeWorkers.compareAndSet(active, active + count)) return count
    }
  }
}

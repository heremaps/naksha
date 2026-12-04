package naksha.base

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicIntegerArray
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ParallelResultsTest {
  @Test
  fun eagerWorkKeepsInputOrder() {
    val size = Runtime.getRuntime().availableProcessors() * 4 + 17
    val calls = AtomicIntegerArray(size)
    val output = Platform.runParallel(Array(size) { it }, arrayOfNulls<Int>(size)) { i ->
      calls.incrementAndGet(i)
      if (i % 3 == 0) null else -i
    }
    assertContentEquals(Array<Int?>(size) { if (it % 3 == 0) null else -it }, output)
    for (i in 0 until size) assertEquals(1, calls.get(i))
  }

  @Test
  fun adaptiveWorkSamplesOnceAndCanRunSerialWithoutPreparingWorkers() {
    val calls = AtomicIntegerArray(12)
    val thread = Thread.currentThread()
    val input = Array(12) { it }
    val out = Platform.runParallelAdaptive(input, arrayOfNulls<Int>(14), sampleCount = 8, targetChunkNs = Long.MAX_VALUE,
      prepareWorkers = { error("tiny estimated job must not prepare workers") }) { i ->
      assertSame(thread, Thread.currentThread())
      calls.incrementAndGet(i)
      if (i == 0) null else i * 2
    }
    assertContentEquals(Array<Int?>(14) { if (it in 1..11) it * 2 else null }, out)
    for (i in input.indices) assertEquals(1, calls.get(i))
  }

  @Test
  fun adaptiveWorkHonorsCapAndReportsTheEarliestFailure() {
    val old = Platform.maxParallelWorkers
    Platform.maxParallelWorkers = 2
    try {
      val firstFailure = IllegalStateException("earlier input")
      val secondFailure = IllegalArgumentException("later input")
      val error = assertFailsWith<IllegalStateException> {
        Platform.runParallelAdaptive(Array(16) { it }, arrayOfNulls<Int>(16), sampleCount = 2, targetChunkNs = 1,
          prepareWorkers = { count ->
            assertEquals(1, count)
            arrayOf(naksha.base.fn.Fn1<Int?, Int> { throw secondFailure })
        }) { i -> if (i == 3) throw firstFailure else i }
      }
      assertSame(firstFailure, error)
    } finally {
      Platform.maxParallelWorkers = old
    }
  }

  @Test
  fun durationRoundsToBalancedParticipantsRatherThanStartingTinyTailChunks() {
    assertEquals(2, JvmParallelWork.participants(370_000, 120, 25_000_000, 8))
    assertEquals(1, JvmParallelWork.participants(52_000, 504, 25_000_000, 8))
    assertEquals(3, JvmParallelWork.participants(141_000, 504, 25_000_000, 8))
    assertEquals(2, JvmParallelWork.participants(Long.MAX_VALUE, 512, 25_000_000, 2))
  }

  @Test
  fun waitsForSlowResultAfterAnotherInputReturnsNull() {
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
    val fast = CountDownLatch(1)
    val executor = Executors.newSingleThreadExecutor()
    try {
      val result = executor.submit<Array<String?>> {
        Platform.runParallel(arrayOf(0, 1), arrayOfNulls<String>(2)) { input ->
          if (input == 0) {
            fast.countDown()
            null
          } else {
            started.countDown()
            assertTrue(release.await(10, TimeUnit.SECONDS))
            "slow"
          }
        }
      }
      assertTrue(started.await(5, TimeUnit.SECONDS))
      assertTrue(fast.await(5, TimeUnit.SECONDS))
      assertFailsWith<TimeoutException> { result.get(250, TimeUnit.MILLISECONDS) }
      release.countDown()
      assertContentEquals(arrayOf(null, "slow"), result.get(5, TimeUnit.SECONDS))
    } finally {
      release.countDown()
      executor.shutdownNow()
    }
  }
}

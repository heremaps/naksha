package naksha.psql

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PgJbonIngestPipelineTest {
  @Test
  fun consumesInInputOrderOnTheCallingThread() {
    val owner = Thread.currentThread()
    val expected = (1..180).toList()
    for (workers in listOf(0, 1, 4)) {
      val actual = ArrayList<Int>()
      PgJbonIngestPipeline.run(expected, batchSize = 120, workers = workers, sourceByteLimit = 101,
        sourceSize = { 2 }, encode = {
          assertEquals(workers == 0, owner === Thread.currentThread())
          it * 2
        }, consume = { batch, _ ->
          assertTrue(owner === Thread.currentThread())
          assertTrue(batch.size <= 50)
          actual.addAll(batch)
        })
      assertEquals(expected.map { it * 2 }, actual)
    }
  }

  @Test
  fun rejectsABatchWhoseSingleInputCannotFit() {
    assertFailsWith<IllegalStateException> {
      PgJbonIngestPipeline.run(listOf(101), batchSize = 32, workers = 2, sourceByteLimit = 100,
        sourceSize = { it }, encode = { it }, consume = { _, _ -> error("must not consume") })
    }
  }

  @Test
  fun oneBatchModeDoesNotStartLaterInputsBeforeTheOwnerConsumesTheBatch() {
    val written = AtomicInteger()
    PgJbonIngestPipeline.run((1..80).toList(), batchSize = 40, workers = 2, sourceByteLimit = 1024,
      sourceSize = { 1 }, encode = {
        if (it > 40) assertEquals(40, written.get())
        it
      }, consume = { batch, _ -> written.addAndGet(batch.size) }, prefetchBatches = 1)
    assertEquals(80, written.get())
  }
}

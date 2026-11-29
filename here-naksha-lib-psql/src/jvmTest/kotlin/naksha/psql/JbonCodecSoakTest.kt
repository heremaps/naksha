package naksha.psql

import java.io.File
import naksha.base.AnyObject
import naksha.base.Id
import naksha.base.Platform
import naksha.base.PlatformMap
import naksha.base.proxy
import naksha.jbon.JbBookBuilder
import naksha.jbon.JbDecoder
import naksha.jbon.JbEncoder
import naksha.model.objects.NakshaFeature
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import kotlin.test.Test
import kotlin.test.assertTrue

/** Sustained one-worker codec and object-reuse test over bounded local samples. No database or production import. @since 3.0 */
@JbonBucketFixtures
@EnabledIfEnvironmentVariable(named = "NAKSHA_JBON_SOAK_SECONDS", matches = "[1-9][0-9]*")
class JbonCodecSoakTest {
  @Test
  fun sustainedBookEncodeDecodeAndSeek() {
    val seconds = System.getenv("NAKSHA_JBON_SOAK_SECONDS").toLong()
    assertTrue(seconds in 1..86400, "soak duration must be between 1 second and one day")
    val directory = File(System.getenv("NAKSHA_JBON_SAMPLE_DIR") ?: error("Sample directory required"))
    val sampler = JbBookBuilder()
    directory.resolve("train.jsonl").useLines { lines ->
      lines.filter { it.isNotBlank() }.take(4096).forEach { sampler.sample(parse(it).platformObject().proxy(NakshaFeature::class)) }
    }
    val book = sampler.build().snapshot(Id(1L))
    val features = directory.resolve("holdout.jsonl").useLines { lines ->
      lines.filter { it.isNotBlank() }.take(256).map(::parse).toList()
    }
    assertTrue(features.isNotEmpty(), "soak requires holdout data")
    val expected = features.map(Platform::toJSON)
    val encoder = JbEncoder(book)
    val decoder = JbDecoder(globalBook = book)
    val idPath = arrayOf<Any?>("id")
    val runtime = Runtime.getRuntime()
    val start = System.nanoTime()
    val duration = seconds * 1_000_000_000L
    val deadline = start + duration
    var windowEnd = start + 60_000_000_000L
    var windowStart = start
    var transformed = 0L
    var windowRows = 0L
    var rawBytes = 0L
    var gzipBytes = 0L
    var encodeNs = 0L
    var gzDecodeNs = 0L
    var index = 0
    do {
      val feature = features[index]
      var tick = System.nanoTime()
      val bytes = encoder.buildTupleFromMap(feature)
      encodeNs += System.nanoTime() - tick
      val gzip = Platform.gzipDeflate(bytes)
      tick = System.nanoTime()
      val decoded = decoder.mapBytes(Platform.gzipInflate(gzip)).decode()
      gzDecodeNs += System.nanoTime() - tick
      // Prime stride so a repeated holdout cycle does not always check the same row.
      if (transformed % 257 == 0L) {
        assertTrue(expected[index] == Platform.toJSON(decoded), "soak round-trip mismatch after $transformed rows")
        val hasId = decoder.mapBytes(bytes).seek(idPath)
        val selected = if (hasId) decoder.decodeSelected() else null
        assertTrue(Platform.toJSON(feature.getRaw("id")) == Platform.toJSON(selected), "soak cursor mismatch after $transformed rows")
      }
      rawBytes += bytes.size
      gzipBytes += gzip.size
      transformed++
      windowRows++
      if (++index == features.size) index = 0
      val now = System.nanoTime()
      if (now >= windowEnd || now >= deadline) {
        println("JBON soak: seconds=${(now-start)/1_000_000_000} windowNs=${now-windowStart} " +
          "rows=$windowRows totalRows=$transformed rawBytes=$rawBytes gzipBytes=$gzipBytes " +
          "encodeNs=$encodeNs inflateDecodeNs=$gzDecodeNs usedHeapBytes=${runtime.totalMemory()-runtime.freeMemory()}")
        windowRows = 0L
        rawBytes = 0L
        gzipBytes = 0L
        encodeNs = 0L
        gzDecodeNs = 0L
        windowStart = now
        windowEnd = now + 60_000_000_000L
      }
    } while (now < deadline)
  }

  private fun parse(json: String): AnyObject = (Platform.fromJSON(json) as PlatformMap).proxy(AnyObject::class)
}

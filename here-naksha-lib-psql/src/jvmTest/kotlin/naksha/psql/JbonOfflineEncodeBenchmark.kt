package naksha.psql

import java.io.File
import naksha.base.Action
import naksha.base.Id
import naksha.base.Platform
import naksha.base.PlatformMap
import naksha.base.proxy
import naksha.geo.GeoUtil
import naksha.jbon.JbBookBuilder
import naksha.jbon.JbBookBuilderConfig
import naksha.jbon.JbEncoder
import naksha.jbon.MemberMapBuilder
import naksha.model.Tuple
import naksha.model.objects.NakshaFeature
import naksha.model.objects.StandardMembers
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Local CPU benchmark for producing JBON2 + separate TWKB payloads; writes neither files nor S3. @since 3.0 */
@JbonBucketFixtures
@EnabledIfEnvironmentVariable(named = "NAKSHA_JBON_OFFLINE_DIR", matches = ".+")
class JbonOfflineEncodeBenchmark {
  private class Source(val feature: NakshaFeature, val bytes: Int)
  private class Payload(val tuple: Tuple, val geometry: ByteArray?)
  private class Trial(val rows: Long, val bytes: Long, val nanos: Long)

  @Test
  fun compareCpuScalingWithAndWithoutExactStructureMatches() {
    val root = File(System.getenv("NAKSHA_JBON_OFFLINE_DIR"))
    val fixtures = assertNotNull(root.listFiles()).filter { it.isDirectory }.sortedBy { it.name }
    assertTrue(fixtures.size in 1..6)
    val slotLimit = System.getenv("NAKSHA_JBON_OFFLINE_STRUCTURE_SLOTS")?.toInt() ?: 128
    val seconds = System.getenv("NAKSHA_JBON_OFFLINE_SECONDS")?.toInt() ?: 2
    assertTrue(slotLimit >= 0 && seconds in 1..15)
    val policies = listOf(false, true).flatMap { match -> listOf(0, 1, 2, 4, 8).map { match to it } }
    for ((dataset, directory) in fixtures.withIndex()) {
      val sampler = JbBookBuilder(JbBookBuilderConfig(bookLimit = 512, sampleStringPrefixes = true, sampleStructures = true,
        maxStructuredSlots = slotLimit))
      val trainingIds = HashSet<String>()
      for (line in fixture(directory.resolve("train.jsonl"))) {
        val feature = parse(line)
        trainingIds.add(feature.id)
        sampler.sample(feature)
      }
      val book = sampler.build().apply { id = "offline-comparison" }.snapshot(Id(1L))
      val inputs = fixture(directory.resolve("holdout.jsonl")).map { Source(parse(it), it.encodeToByteArray().size) }
      val ids = HashSet<String>()
      for (input in inputs) assertTrue(input.feature.id !in trainingIds && ids.add(input.feature.id))
      val map = MemberMapBuilder(1L, 2, 3).apply {
        for (member in StandardMembers.MANDATORY) add(member)
        add(StandardMembers.Geometry)
      }.build()
      val results = HashMap<Pair<Boolean, Int>, MutableList<Trial>>()
      val baselineBytes = HashMap<Boolean, Long>()
      fun encode(source: Source, match: Boolean): Payload {
        val (feature, encoding) = JbEncoder.copyEncoding(source.feature, map, 4L, globalBook = book, action = Action.CREATE)
        val tuple = JbEncoder.encode(feature, if (match) encoding else encoding.copy(enableStructuredReferences = false))
        return Payload(tuple, tuple.getSpatial(StandardMembers.Geometry)?.let { GeoUtil.toTWKB(it) })
      }
      val rng = Random(330 + dataset)
      var structuredSlots = 0
      for (i in 0 until book.length) if (book.getStringAt(i) == null) structuredSlots++
      for (match in listOf(false, true)) {
        for (source in inputs.take(16)) {
          val result = encode(source, match)
          assertEquals(source.feature.id, result.tuple.decodeFeature(null).id)
          if (source.feature.geometry != null) assertNotNull(GeoUtil.fromTWKB(result.geometry))
        }
      }
      repeat(3) {
        for ((match, workers) in policies.shuffled(rng)) {
          var rowCount = 0L
          var byteCount = 0L
          val start = System.nanoTime()
          do {
            var inputIndex = 0
            var passBytes = 0L
            PgJbonIngestPipeline.run(inputs, batchSize = 512, workers = workers, sourceByteLimit = 16L * 1024 * 1024,
              sourceSize = { it.bytes }, encode = { encode(it, match) }, consume = { payloads, _ ->
                for (payload in payloads) {
                  assertEquals(inputs[inputIndex++].feature.id, payload.tuple.id.text)
                  passBytes += payload.tuple.featureBytes.size + (payload.geometry?.size ?: 0)
                }
              })
            assertEquals(inputs.size, inputIndex)
            val known = baselineBytes.putIfAbsent(match, passBytes)
            if (known != null) assertEquals(known, passBytes)
            rowCount += inputs.size
            byteCount += passBytes
          } while (System.nanoTime() - start < seconds * 1_000_000_000L)
          results.getOrPut(match to workers) { ArrayList() }.add(Trial(rowCount, byteCount, System.nanoTime() - start))
        }
      }
      for (policy in policies) {
        val samples = results.getValue(policy)
        val (match, workers) = policy
        val rates = samples.map { it.rows * 1_000_000_000L / it.nanos }.sorted()
        val byteRates = samples.map { it.bytes * 1_000_000_000L / it.nanos }.sorted()
        println("JBON offline: dataset=$dataset matchStructures=$match workers=$workers structuredSlots=$structuredSlots " +
          "featuresPerSec=${rates[1]} outputBytesPerSec=${byteRates[1]} bytesPerPass=${baselineBytes.getValue(match)}")
      }
    }
  }

  private fun fixture(file: File): List<String> {
    assertTrue(file.length() in 1..32L * 1024 * 1024)
    return file.useLines { it.filter(String::isNotBlank).take(4096).toList() }.also { assertTrue(it.isNotEmpty()) }
  }

  private fun parse(json: String): NakshaFeature = (Platform.fromJSON(json) as PlatformMap).proxy(NakshaFeature::class)
}

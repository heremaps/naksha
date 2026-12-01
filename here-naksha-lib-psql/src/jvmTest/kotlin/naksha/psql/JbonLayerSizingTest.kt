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
import naksha.model.objects.NakshaFeature
import naksha.model.objects.StandardMembers
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Local payload census. No SQL, S3, or archive writes. @since 3.0 */
@JbonBucketFixtures
@EnabledIfEnvironmentVariable(named = "NAKSHA_JBON_LAYER_FIXTURES", matches = ".+")
class JbonLayerSizingTest {
  private data class Profile(val name: String, val slots: Int, val structures: Boolean, val maxStructuredSlots: Int = 128)
  private class Source(val feature: NakshaFeature, val bytes: Int)

  @Test
  fun compareLayerPayloadAndBookBytes() {
    val fixtures = assertNotNull(File(System.getenv("NAKSHA_JBON_LAYER_FIXTURES")).listFiles())
      .filter { it.isDirectory && it.name.matches(Regex("[0-9]{3}")) }.sortedBy { it.name }
    assertTrue(fixtures.size in 1..96)
    val profiles = arrayListOf(Profile("none", 0, false), Profile("strings512", 512, false),
      Profile("structures512", 512, true), Profile("structures4096", 4096, true))
    if (System.getenv("NAKSHA_JBON_LAYER_DEFAULT_PROFILE") == "true") {
      profiles.add(Profile("builderDefault", JbBookBuilderConfig.DEFAULT.bookLimit, JbBookBuilderConfig.DEFAULT.sampleStructures))
    }
    if (System.getenv("NAKSHA_JBON_LAYER_EXTENDED_PROFILES") == "true") {
      profiles.add(Profile("strings4096", 4096, false))
      profiles.add(Profile("structures16", 512, true, maxStructuredSlots = 16))
    }
    val map = MemberMapBuilder(1L, 2, 3).apply {
      for (member in StandardMembers.MANDATORY) add(member)
      add(StandardMembers.Geometry)
    }.build()
    for (directory in fixtures) {
      val training = fixture(directory.resolve("train.jsonl"))
      val holdout = fixture(directory.resolve("holdout.jsonl"))
      if (holdout.isEmpty()) continue
      val ids = HashSet<String>()
      for (row in training) ids.add(row.feature.id)
      for (row in holdout) assertTrue(ids.add(row.feature.id), "training and holdout IDs must be disjoint; no duplicates in holdout")
      val json = holdout.sumOf { it.bytes.toLong() }
      val baselineDecoded = HashMap<Int, Any?>()
      for (profile in profiles) {
        if (profile.slots > 0 && training.isEmpty()) continue
        val book = train(training, profile)
        val bookBytes = book?.let { JbEncoder.encodeBook(it).size } ?: 0
        var plain = 0L
        var gzip6Policy = 0L
        var gzip6All = 0L
        var gzip9All = 0L
        var geometry = 0L
        var geometriesMissing = 0
        var hashedId = 0L
        var fixed = 0L
        var prepareAndRawEncodeNs = 0L
        var gzip6Ns = 0L
        var gzip9Ns = 0L
        for ((index, row) in holdout.withIndex()) {
          var start = System.nanoTime()
          val (feature, encoding) = JbEncoder.copyEncoding(row.feature, map, 4L, globalBook = book, action = Action.CREATE)
          val tuple = JbEncoder.encode(feature, encoding.copy(gzip = false))
          val raw = tuple.featureBytes
          val twkb = tuple.getSpatial(StandardMembers.Geometry)?.let { GeoUtil.toTWKB(it) }
          prepareAndRawEncodeNs += System.nanoTime() - start
          if (twkb == null && row.feature.geometry != null) geometriesMissing++
          geometry += twkb?.size ?: 0
          hashedId += if (tuple.tupleNumber.featureNumber < 0L) tuple.id.text.encodeToByteArray().size else 0
          fixed += if (tuple.globalBookTn == null) 24 else 32 // fn, version, nv; plus gbfn only when referenced.
          plain += raw.size
          start = System.nanoTime()
          val standard = if (raw.size >= 128) Platform.gzipDeflate(raw) else raw
          gzip6Ns += System.nanoTime() - start
          start = System.nanoTime()
          val dense = if (raw.size >= 128) Platform.gzipDeflateAtLevel(raw, 9) else raw
          gzip9Ns += System.nanoTime() - start
          gzip6Policy += if (raw.size >= 1000) minOf(standard.size, raw.size) else raw.size
          gzip6All += minOf(standard.size, raw.size)
          gzip9All += minOf(dense.size, raw.size)
          if (index % 73 == 0) {
            val decoded = tuple.decodeFeature(null)
            assertEquals(row.feature.id, decoded.id)
            StandardMembers.GlobalBookFeatureNumber.delete(decoded)
            val normalized = Platform.fromJSON(Platform.toJSON(decoded))
            if (book == null) baselineDecoded[index] = normalized
            else assertTrue(sameJson(baselineDecoded[index], normalized),
              "trained book changed decoded content in fixture ${directory.name}, row $index, profile ${profile.name}")
            if (twkb != null) assertNotNull(GeoUtil.fromTWKB(twkb))
            if (dense !== raw) assertTrue(raw.contentEquals(Platform.gzipInflate(dense)))
          }
        }
        var structured = 0
        if (book != null) for (i in 0 until book.length) if (book.getStringAt(i) == null) structured++
        println("JBON layer: fixture=${directory.name} profile=${profile.name} train=${training.size} rows=${holdout.size} " +
          "json=$json rawJbon=$plain gzip6Policy=$gzip6Policy gzip6All=$gzip6All gzip9All=$gzip9All " +
          "twkb=$geometry geometriesMissing=$geometriesMissing hashedId=$hashedId fixed=$fixed bookBytes=$bookBytes bookSlots=${book?.length ?: 0} " +
          "structuredSlots=$structured prepareAndRawEncodeNs=$prepareAndRawEncodeNs gzip6Ns=$gzip6Ns gzip9Ns=$gzip9Ns")
      }
    }
  }

  private fun train(training: List<Source>, profile: Profile): naksha.jbon.JbBook? {
    if (profile.slots == 0) return null
    val builder = if (profile.name == "builderDefault") JbBookBuilder() else JbBookBuilder(JbBookBuilderConfig(
      bookLimit = profile.slots, sampleStringPrefixes = true, sampleStructures = profile.structures,
      maxStructuredSlots = profile.maxStructuredSlots))
    for (row in training) builder.sample(row.feature)
    return builder.build().apply { id = "layer-sizing-book" }.snapshot(Id(1L))
  }

  private fun sameJson(a: Any?, b: Any?): Boolean = when (a) {
    is Map<*, *> -> b is Map<*, *> && a.size == b.size && a.entries.all { b.containsKey(it.key) && sameJson(it.value, b[it.key]) }
    is List<*> -> b is List<*> && a.size == b.size && a.indices.all { sameJson(a[it], b[it]) }
    else -> a == b
  }

  private fun fixture(file: File): List<Source> {
    assertTrue(file.length() <= 32L * 1024 * 1024)
    return file.useLines { lines ->
      lines.filter { it.isNotBlank() }.take(4096).map { line ->
        Source((Platform.fromJSON(line) as PlatformMap).proxy(NakshaFeature::class), line.encodeToByteArray().size)
      }.toList()
    }
  }
}

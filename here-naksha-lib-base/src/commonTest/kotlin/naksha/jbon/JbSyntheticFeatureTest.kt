package naksha.jbon

import naksha.base.AnyObject
import naksha.base.Id
import naksha.base.Platform
import naksha.base.PlatformMap
import naksha.base.proxy
import naksha.geo.SpLineString
import naksha.geo.SpPoint
import naksha.geo.SpPolygon
import naksha.model.RandomFeatures
import naksha.model.objects.NakshaFeature
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class JbSyntheticFeatureTest {
  @Test
  fun seededProfilesAreRepeatableAndUseDistinctSyntheticIds() {
    val first = features(RandomFeatures.seeded(17))
    val same = features(RandomFeatures.seeded(17))
    val other = features(RandomFeatures.seeded(29))
    assertIs<SpLineString>(first[0].geometry)
    assertIs<SpPolygon>(first[1].geometry)
    assertIs<SpPoint>(first[2].geometry)
    assertEquals(listOf("RoadSegment", "lane.LaneGroup", "Place"), first.map { it.momType })
    for (i in first.indices) {
      assertEquals(Platform.toJSON(first[i]), Platform.toJSON(same[i]))
      assertNotEquals(first[i].id, other[i].id)
      assertNotEquals(Platform.toJSON(first[i].geometry), Platform.toJSON(other[i].geometry))
    }
  }

  @Test
  fun trainedBookIsUsedOnHeldOutFeaturesAndSupportsRoundTripAndIdSeek() {
    val training = RandomFeatures.seeded(73)
    val holdout = RandomFeatures.seeded(149)
    val builder = JbBookBuilder(JbBookBuilderConfig(bookLimit = 64, sampleStructures = true))
    repeat(24) {
      for (feature in features(training)) builder.sample(feature)
    }
    val book = builder.build().apply { id = "42" }.snapshot(Id(1L))
    val encoder = JbEncoder(book)
    val decoder = JbDecoder(book)
    repeat(8) {
      for (feature in features(holdout)) {
        // Use the JSON object representation so this tests JBON on both JVM and JS without requiring TWKB encoding.
        val json = Platform.toJSON(feature)
        val input = (Platform.fromJSON(json) as PlatformMap).proxy(AnyObject::class)
        val bytes = encoder.buildTupleFromMap(input)
        assertTrue(encoder.usedGlobalBook, "expected a trained-book reference for ${feature.id}")
        assertEquals(Platform.toJSON(input), Platform.toJSON(decoder.mapBytes(bytes).toAnyObject()))
        assertTrue(decoder.mapBytes(bytes).seek(arrayOf("id")))
        assertEquals(feature.id, decoder.decodeSelected())
      }
    }
  }

  private fun features(generator: RandomFeatures): List<NakshaFeature> =
    listOf(generator.createRoadSegment(), generator.createLaneGroup(), generator.createPlace())
}

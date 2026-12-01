package naksha.jbon

import naksha.base.AnyObject
import naksha.base.AnyList
import naksha.base.Id
import naksha.base.NakshaException
import naksha.model.objects.NakshaFeature
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JbBookBuilderTest {
  @Test
  fun mergesWorkerSamplesAndKeepsRepeatableHighValueStrings() {
    val config = JbBookBuilderConfig(candidateLimit = 32, bookLimit = 4)
    val a = JbBookBuilder(config)
    val b = JbBookBuilder(config)
    val whole = JbBookBuilder(config)
    val repeat = "same identifier-like string in all sample values"
    for (i in 0 until 12) {
      val sample = NakshaFeature((i + 1).toString()).apply {
        setRaw("unique", "one-off-$i")
        setRaw("value", repeat)
      }
      (if (i % 2 == 0) a else b).sample(sample)
      whole.sample(sample)
    }
    val summary = JbBookBuilder.merge(a, b)
    assertSame(config, summary.config)
    val merged = summary.build().memberValues
    assertEquals(whole.build().memberValues.toList(), merged.toList())
    assertEquals(repeat, merged.first())
    assertFalse(merged.any { (it as? String)?.startsWith("one-off-") == true })
  }

  @Test
  fun mergeRequiresSharedConfigurationIdentity() {
    val config = JbBookBuilderConfig(bookLimit = 16)
    val copy = config.copy()
    assertEquals(config, copy)
    assertFailsWith<NakshaException> { JbBookBuilder.merge(JbBookBuilder(config), JbBookBuilder(copy)) }
    assertSame(JbBookBuilderConfig.DEFAULT, JbBookBuilder.merge(JbBookBuilder(), JbBookBuilder()).config)
  }

  @Test
  fun acceptsLargeBudgetsWithoutAllocatingThemUpFront() {
    val config = JbBookBuilderConfig(candidateLimit = 2_000_000, bookLimit = Int.MAX_VALUE,
      maxStringLength = Int.MAX_VALUE, maxNodesPerSample = Int.MAX_VALUE,
      sampleStructures = true, maxStructuredSlots = Int.MAX_VALUE, structuredCandidateLimit = Int.MAX_VALUE)
    val builder = JbBookBuilder(config)
    repeat(4) {
      builder.sample(NakshaFeature().apply { setRaw("testValue", "a string worth keeping in the book") })
    }
    assertTrue(builder.build().memberValues.contains("a string worth keeping in the book"))
    assertFalse(JbBookBuilder.shouldPrune(1, Int.MAX_VALUE))
    assertFalse(JbBookBuilder.shouldPrune(125, 100))
    assertTrue(JbBookBuilder.shouldPrune(126, 100))
    assertFailsWith<NakshaException> { config.copy(candidateLimit = -1) }
  }

  @Test
  fun structuredBudgetsAreIndependentAndCanUseMoreThan128Slots() {
    val config = JbBookBuilderConfig(candidateLimit = 0, bookLimit = 140, sampleStructures = true,
      maxStructuredSlots = 160, structuredCandidateLimit = 160)
    val builder = JbBookBuilder(config)
    val disabled = JbBookBuilder(config.copy(structuredCandidateLimit = 0))
    val emptyBook = JbBookBuilder(config.copy(bookLimit = 0))
    for (i in 0 until 150) {
      val value = AnyObject().apply { setRaw("description", "repeated structured candidate $i") }
      val feature = NakshaFeature().apply { setRaw("configuration", value) }
      repeat(4) {
        builder.sample(feature)
        disabled.sample(feature)
        emptyBook.sample(feature)
      }
    }
    val book = builder.build()
    assertEquals(140, book.length)
    assertTrue(book.memberValues.all(JbValueMatch::isStructured))
    assertEquals(0, disabled.build().length)
    assertEquals(0, emptyBook.build().length)
    assertEquals(16, JbBookBuilderConfig(bookLimit = 64).maxStructuredSlots)
  }

  @Test
  fun boundedSamplingKeepsHotValuesAcrossManyUniqueCandidates() {
    val sampler = JbBookBuilder(JbBookBuilderConfig(candidateLimit = 8, bookLimit = 3))
    for (i in 0 until 500) {
      sampler.sample(NakshaFeature((i + 1).toString()).apply {
        setRaw("noise", "varied content that appears only once $i")
        setRaw("hot", "shared constant appears in every input")
      })
    }
    val book = sampler.build()
    assertTrue(book.length <= 3)
    assertEquals("shared constant appears in every input", book[0])
  }

  @Test
  fun equalFrequencyFavorsWholeLongStringOverShortWords() {
    val sampler = JbBookBuilder(JbBookBuilderConfig(bookLimit = 1))
    repeat(8) {
      sampler.sample(NakshaFeature().apply {
        setRaw("full", "foo bar green blue")
        setRaw("short", "green")
      })
    }
    assertEquals("foo bar green blue", sampler.build()[0])
  }

  @Test
  fun optionalStructuredTrainingMergesAndRoundTripsRepeatedSmallStructures() {
    val config = JbBookBuilderConfig(bookLimit = 64, sampleStructures = true)
    val left = JbBookBuilder(config)
    val right = JbBookBuilder(config)
    val limited = JbBookBuilder(config.copy(maxStructuredSlots = 1))
    val names = AnyList().apply { add("green traffic light"); add("keep-overhead-clear") }
    val objectValue = AnyObject().apply { setRaw("indication", "signal at the junction"); setRaw("laneCount", 3) }
    repeat(20) { i ->
      val sample = NakshaFeature().apply { setRaw("names", names); setRaw("configuration", objectValue) }
      (if (i % 2 == 0) left else right).sample(sample)
      limited.sample(sample)
    }
    assertEquals(1, limited.build().memberValues.count(JbValueMatch::isStructured))
    val trained = JbBookBuilder.merge(left, right).build().apply { id = "trained" }.snapshot(Id(1L))
    val reloaded = JbDecoder.decodeBook(JbEncoder.encodeBook(trained))
    assertTrue(reloaded.indexOfValue(names) >= 0)
    assertTrue(reloaded.indexOfValue(objectValue) >= 0)
    val feature = AnyObject().apply { setRaw("names", names); setRaw("configuration", objectValue) }
    val raw = JbEncoder(reloaded).apply { enableStructuredReferences = false }.buildTupleFromMap(feature)
    val packed = JbEncoder(reloaded).buildTupleFromMap(feature)
    assertTrue(packed.size < raw.size)
    val decoded = JbDecoder(reloaded).mapBytes(packed).toAnyObject()
    assertTrue(JbValueMatch.equal(names, decoded["names"]))
    assertTrue(JbValueMatch.equal(objectValue, decoded["configuration"]))
  }

  @Test
  fun optionalPrefixTrainingCompressesUnseenValuesWithoutChangingTheirText() {
    val whole = JbBookBuilder(JbBookBuilderConfig.DEFAULT.copy(sampleStringPrefixes = false))
    val prefixes = JbBookBuilder()
    val prefix = "urn:example:transport"
    for (suffix in listOf("First", "Second", "Third", "Fourth")) {
      val feature = NakshaFeature().apply { setRaw("testValue", "$prefix:$suffix") }
      whole.sample(feature)
      prefixes.sample(feature)
    }
    val baseline = whole.build().apply { id = "baseline" }.snapshot(Id(1L))
    val book = prefixes.build().apply { id = "prefixes" }.snapshot(Id(1L))
    assertEquals(-1, baseline.indexOfValue(prefix))
    assertTrue(book.indexOfValue(prefix) >= 0)
    val heldOutText = "$prefix:Unseen!"
    val feature = AnyObject().apply { setRaw("testValue", heldOutText) }
    val compressed = JbEncoder(book).buildTupleFromMap(feature)
    assertTrue(compressed.size < JbEncoder(baseline).buildTupleFromMap(feature).size)
    assertEquals(heldOutText, JbDecoder(book).mapBytes(compressed).toAnyObject().getRaw("testValue"))
  }

  @Test
  fun structuredLookupChecksExactEqualityAndDoesNotHideRelocatedDescendants() {
    val value = AnyObject().apply { setRaw("a", "hello"); setRaw("b", "FB") }
    val reordered = AnyObject().apply { setRaw("b", "FB"); setRaw("a", "hello") }
    val collision = AnyObject().apply { setRaw("b", "Ea"); setRaw("a", "hello") }
    val book = JbBook(BookType.GLOBAL_BOOK, arrayOf(value))
    assertEquals(0, book.indexOfValue(reordered))
    assertEquals(-1, book.indexOfValue(collision))

    val encoder = JbEncoder2(book)
    encoder.encodeValue(reordered)
    assertEquals(1, encoder.end)
    assertEquals(0x20, encoder.getInt8(0).toInt() and 0xff)
    encoder.clear()
    encoder.enableStructuredReferences = false
    encoder.encodeValue(reordered)
    assertTrue(encoder.end > 1)

    encoder.enableStructuredReferences = true
    encoder.enableStringReferences = false
    val feature = AnyObject().apply { setRaw("p", reordered) }
    val plan = JbMemberReferenceBuilder().add(arrayOf("p", "b"), 0).build()
    val bytes = encoder.withMemberReferences(plan).buildTupleFromMap(feature)
    val members = JbBook(BookType.MEMBER_BOOK, arrayOf("relocated"), arrayOf("b"))
    val result = JbDecoder2(book, members).mapBytes(bytes).toAnyObject()
    assertEquals("relocated", (result["p"] as AnyObject)["b"])
  }

  @Test
  fun fingerprintsIgnoreObjectOrderButPreserveArrayOrderAndMissingKeys() {
    val list = AnyList().apply { add("one"); add("two") }
    val original = AnyObject().apply { setRaw("array", list); setRaw("presentNull", null) }
    val reordered = AnyObject().apply { setRaw("presentNull", null); setRaw("array", list) }
    val reversed = AnyObject().apply {
      setRaw("array", AnyList().apply { add("two"); add("one") })
      setRaw("presentNull", null)
    }
    val differentKey = AnyObject().apply { setRaw("array", list); setRaw("wrongNull", null) }
    val book = JbBook(BookType.GLOBAL_BOOK, arrayOf(original))
    assertEquals(0, book.indexOfValue(reordered))
    assertEquals(-1, book.indexOfValue(reversed))
    assertEquals(-1, book.indexOfValue(differentKey))

    val first = AnyObject().apply { setRaw("FB", "common value") }
    val second = AnyObject().apply { setRaw("Ea", "common value") }
    assertEquals(JbValueMatch.keySignature(first), JbValueMatch.keySignature(second))
    assertEquals(-1, JbBook(BookType.GLOBAL_BOOK, arrayOf(first)).indexOfValue(second))
  }
}

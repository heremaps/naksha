package naksha.model

import naksha.base.NakshaException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DataEncodingTest {
  @Test
  fun supportsOnlyTheTwoJbon2EncodingsWithoutReassigningTheirTags() {
    assertSame(DataEncoding.JBON2, DataEncoding.fromValue(4))
    assertSame(DataEncoding.JBON2_GZIP, DataEncoding.fromValue(5))
    assertSame(DataEncoding.JBON2, DataEncoding.fromString("jbon2"))
    assertSame(DataEncoding.JBON2_GZIP, DataEncoding.fromString("jbon2_gzip"))
    assertFalse(DataEncoding.JBON2.gzip)
    assertTrue(DataEncoding.JBON2_GZIP.gzip)
    for (tag in 0..3) assertFailsWith<NakshaException> { DataEncoding.fromValue(tag) }
    for (name in arrayOf("JBON", "JBON_GZIP", "JSON", "JSON_GZIP")) {
      assertFailsWith<NakshaException> { DataEncoding.fromString(name) }
    }
  }
}

package naksha.jbon

import naksha.base.Action
import naksha.base.NakshaException
import naksha.base.Platform
import naksha.model.objects.NakshaFeature
import naksha.model.objects.StandardMembers
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class JbGzipPolicyTest {
  @Test
  fun densePolicyCompressesBelowDefaultCutoffWithoutChangingDecodedFeature() {
    val map = MemberMapBuilder(1L, 2, 3).apply { for (member in StandardMembers.MANDATORY) add(member) }.build()
    val message = "static description for compression; ".repeat(12)
    val input = NakshaFeature("7").apply { setRaw("message", message) }
    val (prepared, encoding) = JbEncoder.copyEncoding(input, map, 4L, action = Action.CREATE)
    val raw = JbEncoder.encode(prepared, encoding.copy(gzip = false)).featureBytes
    assertTrue(raw.size in 128..999)
    assertContentEquals(raw, JbEncoder.encode(prepared, encoding).featureBytes)
    val dense = JbEncoder.encode(prepared, encoding.copy(gzipPolicy = JbGzipPolicy(128, 9)))
    assertTrue(dense.featureBytes.size < raw.size)
    assertContentEquals(raw, Platform.gzipInflate(dense.featureBytes))
    assertEquals(message, dense.decodeFeature(null).getRaw("message"))
    assertContentEquals(raw, JbEncoder.encode(prepared, encoding.copy(gzip = false, gzipPolicy = JbGzipPolicy(128, 9))).featureBytes)
    assertFailsWith<NakshaException> { JbGzipPolicy(-1, 6) }
    assertFailsWith<NakshaException> { JbGzipPolicy(128, 10) }
  }
}
